package cn.devcxl.photosync.tethered

import java.io.File

import android.app.Application
import android.graphics.Bitmap

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

import cn.devcxl.photosync.data.TetheredPhotoCommitter
import cn.devcxl.photosync.data.TetheredPhotoIngestor
import cn.devcxl.photosync.data.TetheredIngestResult
import cn.devcxl.photosync.data.entity.PhotoEntity
import cn.devcxl.photosync.editor.cloud.CloudConsentStore
import cn.devcxl.photosync.editor.cloud.CloudEditCommand
import cn.devcxl.photosync.editor.cloud.CloudEditError
import cn.devcxl.photosync.editor.cloud.CloudEditExecutor
import cn.devcxl.photosync.editor.cloud.CloudEditMode
import cn.devcxl.photosync.editor.cloud.CloudEditOutcome
import cn.devcxl.photosync.editor.cloud.CloudEditProvider
import cn.devcxl.photosync.editor.cloud.CloudEditRequest
import cn.devcxl.photosync.editor.cloud.CloudEditResult
import cn.devcxl.photosync.editor.cloud.CloudConnectionResult
import cn.devcxl.photosync.editor.cloud.CloudGeometryDigest
import cn.devcxl.photosync.editor.cloud.CloudJobStage
import cn.devcxl.photosync.editor.cloud.CloudMaskMode
import cn.devcxl.photosync.editor.cloud.CloudProviderCapabilities
import cn.devcxl.photosync.editor.cloud.CloudProviderKind
import cn.devcxl.photosync.editor.cloud.CloudProviderProfile
import cn.devcxl.photosync.editor.cloud.CloudProviderSource
import cn.devcxl.photosync.editor.cloud.PromptTemplate
import cn.devcxl.photosync.editor.cloud.TetherCloudFailureState
import cn.devcxl.photosync.editor.contract.EditStore
import cn.devcxl.photosync.editor.contract.PhotoEditRecord
import cn.devcxl.photosync.editor.contract.UserPresetRecord
import cn.devcxl.photosync.editor.domain.CloudEditLayerRef
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditGraphJsonCodec
import cn.devcxl.photosync.editor.domain.GeometryOps
import cn.devcxl.photosync.editor.domain.ToneOps

/**
 * Seam under test: [TetheredCloudAutoEditor] — serial FIFO cloud edits after tethered ingest,
 * execution-time preconditions, live template reads, layer persistence, failure markers and deleted
 * photo cleanup.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TetheredCloudAutoEditorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var application: Application
    private lateinit var scope: CoroutineScope
    private lateinit var consent: CloudConsentStore
    private lateinit var providers: FakeProviderSource
    private lateinit var editStore: FakeEditStore
    private lateinit var existingPhotos: MutableSet<Long>
    private lateinit var templates: MutableList<PromptTemplate>
    private lateinit var executorCalls: MutableList<Long>
    private lateinit var executor: (Long, CloudEditCommand) -> suspend () -> CloudEditOutcome
    private lateinit var renderPreviewCalls: MutableList<Pair<Long, EditGraph>>
    private lateinit var renderPreviewResult: (Long) -> String?
    private lateinit var deletedAssets: MutableList<Long>
    private lateinit var deletedLayerAssets: MutableList<String>
    private lateinit var updatedPhotos: MutableList<Long>
    private lateinit var onRenderPreview: (Long) -> Unit
    private lateinit var startupCleanup: suspend () -> Unit
    private lateinit var renderFrameResult: () -> Bitmap?

    @Before
    fun setUp() {
        application = RuntimeEnvironment.getApplication()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        consent = CloudConsentStore(application)
        consent.reset()
        consent.resetAutoTether()
        consent.acceptAutoTether()
        TetherCloudFailureState.clearAll()
        providers = FakeProviderSource()
        editStore = FakeEditStore()
        existingPhotos = mutableSetOf(1L, 2L, 7L)
        templates = mutableListOf(PromptTemplate("tpl", "Template", "make it cinematic"))
        executorCalls = mutableListOf()
        executor = { _, _ -> { CloudEditOutcome.Failed(CloudEditError.Server(500)) } }
        renderPreviewCalls = mutableListOf()
        renderPreviewResult = { photoId -> "/cache/edits/$photoId/cloud_preview.jpg" }
        deletedAssets = mutableListOf()
        deletedLayerAssets = mutableListOf()
        updatedPhotos = mutableListOf()
        onRenderPreview = {}
        startupCleanup = {}
        renderFrameResult = { Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888) }
    }

    @After
    fun tearDown() {
        scope.cancel()
        consent.resetAutoTether()
        TetherCloudFailureState.clearAll()
    }

    private fun editor(): TetheredCloudAutoEditor = TetheredCloudAutoEditor(
        scope = scope,
        editStore = editStore,
        photoExists = { photoId -> photoId in existingPhotos },
        providers = providers,
        consent = consent,
        loadTemplates = { templates.toList() },
        executorFactory = { photoId ->
            CloudEditExecutor { command, _ ->
                executorCalls += photoId
                executor(photoId, command).invoke()
            }
        },
        renderFrame = { _, _, _ -> renderFrameResult() },
        renderPreview = { photoId, _, _, graph ->
            renderPreviewCalls += photoId to graph
            onRenderPreview(photoId)
            renderPreviewResult(photoId)
        },
        deletePhotoAssets = { photoId -> deletedAssets += photoId },
        deleteAsset = { relativePath -> deletedLayerAssets += relativePath },
        awaitStartupCleanup = startupCleanup,
        onUpdated = { photoId -> updatedPhotos += photoId }
    )

    private fun layer(geometry: GeometryOps = GeometryOps()): CloudEditLayerRef = CloudEditLayerRef(
        imageRelPath = "edits/7/cloud_layer_${"a".repeat(64)}.png",
        sha256 = "a".repeat(64),
        opacity = 100,
        geometryDigest = CloudGeometryDigest.digest(geometry),
        providerTag = "openai"
    )

    private fun record(photoId: Long, graph: EditGraph = EditGraph()): PhotoEditRecord {
        val record = PhotoEditRecord(
            photoId = photoId,
            schemaVersion = EditGraph.CURRENT_SCHEMA_VERSION,
            graphJson = EditGraphJsonCodec.encode(graph),
            previewCachePath = "/cache/edits/$photoId/local.jpg",
            updatedAt = 1L
        )
        editStore.records[photoId] = record
        return record
    }

    @Test
    fun shouldProcessQueuedPhotosSeriallyInFifoOrder() = runBlocking {
        record(1L)
        record(2L)
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<CloudEditOutcome>()
        val secondDone = CompletableDeferred<Unit>()
        executor = { photoId, _ ->
            if (photoId == 1L) {
                {
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                }
            } else {
                {
                    secondDone.complete(Unit)
                    CloudEditOutcome.Applied(layer())
                }
            }
        }
        val editor = editor()

        editor.schedule(1L, "tpl", "/photos/1.jpg", isRaw = false)
        firstStarted.await()
        editor.schedule(2L, "tpl", "/photos/2.jpg", isRaw = false)

        assertEquals("the second photo must wait for the first", listOf(1L), executorCalls)

        releaseFirst.complete(CloudEditOutcome.Applied(layer()))
        secondDone.await()

        assertEquals(listOf(1L, 2L), executorCalls)
        assertEquals(listOf(1L, 2L), editStore.saves.map { it.photoId })
    }

    @Test
    fun shouldReadTheCurrentTemplateBody_whenTheTaskStarts() = runBlocking {
        record(1L)
        record(2L)
        val releaseFirst = CompletableDeferred<CloudEditOutcome>()
        val secondDone = CompletableDeferred<Unit>()
        val commands = mutableListOf<Pair<Long, CloudEditCommand>>()
        executor = { photoId, command ->
            commands += photoId to command
            if (photoId == 1L) {
                { releaseFirst.await() }
            } else {
                {
                    secondDone.complete(Unit)
                    CloudEditOutcome.Applied(layer())
                }
            }
        }
        val editor = editor()

        editor.schedule(1L, "tpl", "/photos/1.jpg", isRaw = false)
        editor.schedule(2L, "tpl", "/photos/2.jpg", isRaw = false)
        templates[0] = PromptTemplate("tpl", "Template", "updated body")
        releaseFirst.complete(CloudEditOutcome.Applied(layer()))
        secondDone.await()

        assertEquals("make it cinematic", commands[0].second.prompt)
        assertEquals("updated body", commands[1].second.prompt)
        val second = commands[1].second
        assertEquals(CloudEditMode.WHOLE_IMAGE, second.mode)
        assertNull(second.negativePrompt)
    }

    @Test
    fun shouldWriteCloudLayerAndRefreshPreview_whenTheEditSucceeds() = runBlocking {
        val graph = EditGraph(tone = ToneOps(contrast = 12))
        record(7L, graph)
        TetherCloudFailureState.markFailed(7L)
        val resultLayer = layer(graph.geometry)
        val commands = mutableListOf<CloudEditCommand>()
        executor = { _, command ->
            commands += command
            { CloudEditOutcome.Applied(resultLayer) }
        }
        val editor = editor()

        editor.schedule(7L, "tpl", "/photos/7.ARW", isRaw = true)

        val command = commands.single()
        assertEquals(CloudEditMode.WHOLE_IMAGE, command.mode)
        assertEquals("make it cinematic", command.prompt)
        assertNull(command.negativePrompt)
        assertEquals(graph.geometry, command.geometry)
        assertEquals(1, renderPreviewCalls.size)
        val updatedGraph = renderPreviewCalls.single().second
        assertEquals(resultLayer, updatedGraph.cloudLayer)
        val saved = editStore.saves.single()
        assertEquals(7L, saved.photoId)
        assertEquals(resultLayer, saved.graph.cloudLayer)
        assertEquals(graph, saved.graph.copy(cloudLayer = null))
        assertEquals("/cache/edits/7/cloud_preview.jpg", saved.previewPath)
        assertEquals(listOf(7L), updatedPhotos)
        assertFalse(TetherCloudFailureState.isFailed(7L))
        assertEquals(resultLayer, editStore.records[7L]?.let { record ->
            EditGraphJsonCodec.decode(record.graphJson)?.cloudLayer
        })
    }

    @Test
    fun shouldKeepLocalPreviewAndMarkFailureWithoutRetrying_whenTheProviderFails() = runBlocking {
        record(1L)
        record(2L)
        val releaseFirst = CompletableDeferred<CloudEditOutcome>()
        val secondDone = CompletableDeferred<Unit>()
        executor = { photoId, _ ->
            if (photoId == 1L) {
                { releaseFirst.await() }
            } else {
                {
                    secondDone.complete(Unit)
                    CloudEditOutcome.Applied(layer())
                }
            }
        }
        val editor = editor()

        editor.schedule(1L, "tpl", "/photos/1.jpg", isRaw = false)
        editor.schedule(2L, "tpl", "/photos/2.jpg", isRaw = false)
        releaseFirst.complete(CloudEditOutcome.Failed(CloudEditError.Timeout()))
        secondDone.await()

        assertEquals("a failed photo must not be retried", listOf(1L, 2L), executorCalls)
        assertTrue(TetherCloudFailureState.isFailed(1L))
        assertFalse(TetherCloudFailureState.isFailed(2L))
        assertEquals("only the successful photo is saved", listOf(2L), editStore.saves.map { it.photoId })
        assertEquals(listOf(2L), updatedPhotos)
    }

    @Test
    fun shouldDiscardTheResultAndCleanAssets_whenThePhotoIsDeletedDuringTheRequest() = runBlocking {
        record(7L)
        executor = { _, _ ->
            {
                existingPhotos.remove(7L)
                CloudEditOutcome.Applied(layer())
            }
        }
        val editor = editor()

        editor.schedule(7L, "tpl", "/photos/7.jpg", isRaw = false)

        assertTrue(editStore.saves.isEmpty())
        assertEquals(listOf(7L), deletedAssets)
        assertTrue(renderPreviewCalls.isEmpty())
        assertFalse(TetherCloudFailureState.isFailed(7L))
    }

    @Test
    fun shouldSkipWhenCloudIsDisabled() = runBlocking {
        record(7L)
        providers.enabled = false
        validatorOnly()

        editor().schedule(7L, "tpl", "/photos/7.jpg", isRaw = false)

        assertTrue(executorCalls.isEmpty())
        assertTrue(editStore.saves.isEmpty())
        assertFalse(TetherCloudFailureState.isFailed(7L))
    }

    @Test
    fun shouldSkipWhenTheActiveProviderIsUnavailable() = runBlocking {
        record(7L)
        providers.providerReady = false
        validatorOnly()

        editor().schedule(7L, "tpl", "/photos/7.jpg", isRaw = false)

        assertTrue(executorCalls.isEmpty())
        assertTrue(editStore.saves.isEmpty())
        assertFalse(TetherCloudFailureState.isFailed(7L))
    }

    @Test
    fun shouldSkipWhenAutoTetherConsentWasNotAccepted() = runBlocking {
        record(7L)
        consent.resetAutoTether()
        validatorOnly()

        editor().schedule(7L, "tpl", "/photos/7.jpg", isRaw = false)

        assertTrue(executorCalls.isEmpty())
        assertTrue(editStore.saves.isEmpty())
        assertFalse(TetherCloudFailureState.isFailed(7L))
    }

    @Test
    fun shouldSkipWhenTheTemplateIsMissing() = runBlocking {
        record(7L)
        templates.clear()
        validatorOnly()

        editor().schedule(7L, "missing", "/photos/7.jpg", isRaw = false)

        assertTrue(executorCalls.isEmpty())
        assertTrue(editStore.saves.isEmpty())
        assertFalse(TetherCloudFailureState.isFailed(7L))
    }

    @Test
    fun shouldSkipWithoutFailureMarker_whenProviderBecomesUnavailableDuringTheRequest() = runBlocking {
        record(7L)
        executor = { _, _ -> { CloudEditOutcome.ProviderUnavailable } }

        editor().schedule(7L, "tpl", "/photos/7.jpg", isRaw = false)

        assertEquals(listOf(7L), executorCalls)
        assertFalse(TetherCloudFailureState.isFailed(7L))
        assertTrue(editStore.saves.isEmpty())
    }

    @Test
    fun shouldNotHoldTheIngestMutexWhileACloudTaskRuns() = runBlocking {
        editStore.presets["p1"] = UserPresetRecord(
            id = "p1",
            name = "Cloud preset",
            graphSubsetJson = EditGraphJsonCodec.encode(EditGraph()),
            isBuiltin = false,
            cloudTemplateId = "tpl"
        )
        editStore.activePresetId = "p1"
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<CloudEditOutcome>()
        val secondDone = CompletableDeferred<Unit>()
        executor = { photoId, _ ->
            if (photoId == 1L) {
                {
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                }
            } else {
                {
                    secondDone.complete(Unit)
                    CloudEditOutcome.Applied(layer())
                }
            }
        }
        val committer = object : TetheredPhotoCommitter {
            private var nextId = 1L

            override suspend fun commit(
                photo: PhotoEntity,
                stagedPreview: File?,
                graphJson: String?
            ): Long {
                val photoId = nextId++
                existingPhotos += photoId
                return photoId
            }
        }
        val ingestor = TetheredPhotoIngestor(
            editStore = editStore,
            committer = committer,
            stagingDir = tempFolder.root,
            renderPreview = { _, _, _, _ -> null },
            cloudScheduler = editor()
        )

        val first = ingestor.onFileDownloaded(
            tempFolder.newFile("first.jpg"),
            objectHandle = null,
            isRaw = false,
            isJpeg = true
        )
        firstStarted.await()
        val second = ingestor.onFileDownloaded(
            tempFolder.newFile("second.jpg"),
            objectHandle = null,
            isRaw = false,
            isJpeg = true
        )

        assertEquals(1L, (first as TetheredIngestResult.Ingested).photoId)
        assertEquals(
            "the second ingest must not wait for the first cloud request",
            2L,
            (second as TetheredIngestResult.Ingested).photoId
        )
        assertEquals("the second cloud request must stay queued", listOf(1L), executorCalls)

        releaseFirst.complete(CloudEditOutcome.Failed(CloudEditError.Server(500)))
        secondDone.await()

        assertEquals(listOf(1L, 2L), executorCalls)
    }

    @Test
    fun shouldKeepTheLocalPreviewAndMarkFailure_whenPreviewRenderFails() = runBlocking {
        val graph = EditGraph(tone = ToneOps(contrast = 8))
        val original = record(7L, graph)
        val resultLayer = layer(graph.geometry)
        executor = { _, _ -> { CloudEditOutcome.Applied(resultLayer) } }
        renderPreviewResult = { null }
        val editor = editor()

        editor.schedule(7L, "tpl", "/photos/7.jpg", isRaw = false)

        assertTrue(editStore.saves.isEmpty())
        assertEquals(original, editStore.records[7L])
        assertTrue(TetherCloudFailureState.isFailed(7L))
        assertEquals(listOf(resultLayer.imageRelPath), deletedLayerAssets)
        assertTrue(updatedPhotos.isEmpty())
    }

    @Test
    fun shouldDiscardTheResult_whenAUserEditLandsDuringThePreviewRender() = runBlocking {
        val graph = EditGraph(tone = ToneOps(contrast = 8))
        val original = record(7L, graph)
        val newer = EditGraph(tone = ToneOps(contrast = 40))
        val preview = tempFolder.newFile("stale_preview.jpg").absolutePath
        executor = { _, _ -> { CloudEditOutcome.Applied(layer(graph.geometry)) } }
        renderPreviewResult = { preview }
        onRenderPreview = { record(7L, newer) }
        val editor = editor()

        editor.schedule(7L, "tpl", "/photos/7.jpg", isRaw = false)

        assertTrue(editStore.saves.isEmpty())
        assertEquals(
            EditGraphJsonCodec.decode(checkNotNull(editStore.records[7L]).graphJson),
            newer
        )
        assertFalse(original == editStore.records[7L])
        assertFalse(TetherCloudFailureState.isFailed(7L))
        assertTrue(deletedLayerAssets.contains("edits/7/cloud_layer_${"a".repeat(64)}.png"))
        assertFalse("the stale preview must not be left behind", File(preview).exists())
    }

    @Test
    fun shouldDiscardTheResult_whenThePhotoIsDeletedDuringThePreviewRender() = runBlocking {
        record(7L)
        val preview = tempFolder.newFile("deleted_preview.jpg").absolutePath
        executor = { _, _ -> { CloudEditOutcome.Applied(layer()) } }
        renderPreviewResult = { preview }
        onRenderPreview = { existingPhotos.remove(7L) }
        val editor = editor()

        editor.schedule(7L, "tpl", "/photos/7.jpg", isRaw = false)

        assertTrue(editStore.saves.isEmpty())
        assertEquals(listOf(7L), deletedAssets)
        assertFalse(File(preview).exists())
        assertFalse(TetherCloudFailureState.isFailed(7L))
    }

    @Test
    fun shouldNotUploadALaterEnabledPhoto_whenCloudWasDisabledAtScheduleTime() = runBlocking {
        record(7L)
        record(2L)
        providers.enabled = false
        val editor = editor()

        editor.schedule(7L, "tpl", "/photos/7.jpg", isRaw = false)
        providers.enabled = true
        assertTrue(executorCalls.isEmpty())
        assertTrue(editStore.saves.isEmpty())

        editor.schedule(2L, "tpl", "/photos/2.jpg", isRaw = false)

        assertEquals(listOf(2L), executorCalls)
    }

    @Test
    fun shouldSkipAQueuedTask_whenCloudIsDisabledBeforeItStarts() = runBlocking {
        record(1L)
        record(2L)
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<CloudEditOutcome>()
        executor = { photoId, _ ->
            if (photoId == 1L) {
                {
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                }
            } else {
                { CloudEditOutcome.Applied(layer()) }
            }
        }
        val editor = editor()

        editor.schedule(1L, "tpl", "/photos/1.jpg", isRaw = false)
        firstStarted.await()
        editor.schedule(2L, "tpl", "/photos/2.jpg", isRaw = false)
        providers.enabled = false
        releaseFirst.complete(CloudEditOutcome.Applied(layer()))

        assertEquals("the queued photo must not be sent after the switch turned off", listOf(1L), executorCalls)
        assertEquals(listOf(1L), editStore.saves.map { it.photoId })
    }

    @Test
    fun shouldSkipAQueuedTask_whenItsTemplateIsDeletedBeforeItStarts() = runBlocking {
        record(1L)
        record(2L)
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<CloudEditOutcome>()
        executor = { photoId, _ ->
            if (photoId == 1L) {
                {
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                }
            } else {
                { CloudEditOutcome.Applied(layer()) }
            }
        }
        val editor = editor()

        editor.schedule(1L, "tpl", "/photos/1.jpg", isRaw = false)
        firstStarted.await()
        editor.schedule(2L, "tpl", "/photos/2.jpg", isRaw = false)
        templates.clear()
        releaseFirst.complete(CloudEditOutcome.Applied(layer()))

        assertEquals(listOf(1L), executorCalls)
        assertEquals(listOf(1L), editStore.saves.map { it.photoId })
    }

    @Test
    fun shouldContinueWithTheNextPhoto_whenOneTaskCancelsItself() = runBlocking {
        record(1L)
        record(2L)
        val firstGate = CompletableDeferred<Unit>()
        val secondDone = CompletableDeferred<Unit>()
        executor = { photoId, _ ->
            if (photoId == 1L) {
                {
                    firstGate.await()
                    throw kotlinx.coroutines.CancellationException("task timeout")
                }
            } else {
                {
                    secondDone.complete(Unit)
                    CloudEditOutcome.Applied(layer())
                }
            }
        }
        val editor = editor()

        editor.schedule(1L, "tpl", "/photos/1.jpg", isRaw = false)
        editor.schedule(2L, "tpl", "/photos/2.jpg", isRaw = false)
        firstGate.complete(Unit)
        secondDone.await()

        assertEquals(listOf(1L, 2L), executorCalls)
        assertTrue(TetherCloudFailureState.isFailed(1L))
        assertFalse(TetherCloudFailureState.isFailed(2L))
        assertEquals(listOf(2L), editStore.saves.map { it.photoId })
    }

    @Test
    fun shouldNotMarkFailure_whenThePhotoIsDeletedBeforeTheRequestFails() = runBlocking {
        record(7L)
        executor = { _, _ ->
            {
                existingPhotos.remove(7L)
                CloudEditOutcome.Failed(CloudEditError.Timeout())
            }
        }
        val editor = editor()

        editor.schedule(7L, "tpl", "/photos/7.jpg", isRaw = false)

        assertEquals(listOf(7L), executorCalls)
        assertFalse(TetherCloudFailureState.isFailed(7L))
        assertTrue(editStore.saves.isEmpty())
    }

    @Test
    fun shouldWaitForTheStartupCleanupBeforePublishing_whenATaskIsReady() = runBlocking {
        record(7L)
        val cleanupGate = CompletableDeferred<Unit>()
        startupCleanup = { cleanupGate.await() }
        executor = { _, _ -> { CloudEditOutcome.Applied(layer()) } }
        val editor = editor()

        editor.schedule(7L, "tpl", "/photos/7.jpg", isRaw = false)

        assertTrue("no cloud request may publish before the orphan sweep completes", executorCalls.isEmpty())
        cleanupGate.complete(Unit)

        assertEquals(listOf(7L), executorCalls)
        assertEquals(listOf(7L), editStore.saves.map { it.photoId })
    }

    @Test
    fun shouldMarkFailureAndContinue_whenRenderingTheUploadFrameThrows() = runBlocking {
        record(1L)
        record(2L)
        renderFrameResult = { throw java.io.IOException("decode failed") }
        executor = { _, _ -> { CloudEditOutcome.Applied(layer()) } }
        val editor = editor()

        editor.schedule(1L, "tpl", "/photos/1.jpg", isRaw = false)

        assertTrue(TetherCloudFailureState.isFailed(1L))
        assertTrue(executorCalls.isEmpty())
        assertTrue(editStore.saves.isEmpty())

        renderFrameResult = { Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888) }
        editor.schedule(2L, "tpl", "/photos/2.jpg", isRaw = false)

        assertEquals(listOf(2L), executorCalls)
        assertEquals(listOf(2L), editStore.saves.map { it.photoId })
    }

    private fun validatorOnly() {
        executor = { _, _ -> { CloudEditOutcome.Failed(CloudEditError.Unknown(null)) } }
    }

    private class FakeProviderSource(
        var enabled: Boolean = true,
        var providerReady: Boolean = true
    ) : CloudProviderSource {
        override fun isCloudEnabled(): Boolean = enabled

        override fun activeProfile(): CloudProviderProfile? = CloudProviderProfile(
            profileId = "p1",
            displayName = "Provider",
            kind = CloudProviderKind.OPENAI_COMPATIBLE,
            baseUrl = "https://example.test"
        )

        override fun createProvider(): Result<CloudEditProvider> =
            if (providerReady) Result.success(FakeProvider) else Result.failure(
                IllegalStateException("No provider")
            )
    }

    private object FakeProvider : CloudEditProvider {
        override val kind: CloudProviderKind = CloudProviderKind.OPENAI_COMPATIBLE
        override val capabilities: CloudProviderCapabilities = CloudProviderCapabilities(
            maskMode = CloudMaskMode.NONE,
            maxImages = 1,
            maxUploadBytes = 32L * 1024L * 1024L,
            supportsNegativePrompt = false,
            supportsSeed = false,
            blocking = true
        )

        override suspend fun edit(
            request: CloudEditRequest,
            onStage: (CloudJobStage) -> Unit
        ): CloudEditResult = CloudEditResult.Failure(CloudEditError.Unknown(null))

        override suspend fun testConnection(): CloudConnectionResult =
            CloudConnectionResult.Reachable(1L)
    }

    private class FakeEditStore : EditStore {
        val records = mutableMapOf<Long, PhotoEditRecord>()
        val saves = mutableListOf<SavedEdit>()
        val presets = mutableMapOf<String, UserPresetRecord>()
        var activePresetId: String? = null

        override suspend fun getEditForPhoto(photoId: Long): PhotoEditRecord? = records[photoId]

        override suspend fun saveEditForPhoto(
            photoId: Long,
            graph: EditGraph,
            previewCachePath: String?
        ) {
            saves += SavedEdit(photoId, graph, previewCachePath)
            records[photoId] = PhotoEditRecord(
                photoId = photoId,
                schemaVersion = EditGraph.CURRENT_SCHEMA_VERSION,
                graphJson = EditGraphJsonCodec.encode(graph),
                previewCachePath = previewCachePath,
                updatedAt = 2L
            )
        }

        override suspend fun deleteEditForPhoto(photoId: Long) {
            records.remove(photoId)
        }

        override fun observeEditedPhotoMap(): Flow<Map<Long, PhotoEditRecord>> = flowOf(emptyMap())

        override fun observePresets(): Flow<List<UserPresetRecord>> = flowOf(emptyList())

        override suspend fun listPresets(): List<UserPresetRecord> = emptyList()

        override suspend fun getPreset(id: String): UserPresetRecord? = presets[id]

        override suspend fun savePreset(preset: UserPresetRecord) = Unit

        override suspend fun renamePreset(id: String, newName: String) = Unit

        override suspend fun deletePreset(id: String) = Unit

        override fun getLiveTetherPresetId(): String? = activePresetId

        override fun setLiveTetherPresetId(presetId: String?) {
            activePresetId = presetId
        }

        override fun observeLiveTetherPresetId(): Flow<String?> = flowOf(null)
    }

    private data class SavedEdit(
        val photoId: Long,
        val graph: EditGraph,
        val previewPath: String?
    )
}
