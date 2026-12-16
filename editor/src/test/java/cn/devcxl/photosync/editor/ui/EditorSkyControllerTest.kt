package cn.devcxl.photosync.editor.ui

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast

import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditParameterKey
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.ProceduralSkyPreset
import cn.devcxl.photosync.editor.domain.SkyAssetType
import cn.devcxl.photosync.editor.domain.SkyCustomAssetStore
import cn.devcxl.photosync.editor.domain.SkyOps
import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.lut.CubeLutStore
import cn.devcxl.photosync.editor.render.EditorGlRenderer
import cn.devcxl.photosync.editor.render.EditorPreviewSession
import cn.devcxl.photosync.editor.render.EditorSource
import cn.devcxl.photosync.editor.settings.EditorSettings
import cn.devcxl.photosync.editor.ui.panels.AiInferenceBarController
import cn.devcxl.photosync.editor.vision.SkyMask
import cn.devcxl.photosync.editor.vision.SkySegmentation
import cn.devcxl.photosync.editor.vision.SkySegmenter
import cn.devcxl.photosync.editor.vision.SubjectImage

/**
 * Seam under test: [EditorSkyController] — a `< 3 %` segmentation restores the neutral sky instead
 * of keeping a half-built group, and deleting an imported asset clears the graph that referenced it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EditorSkyControllerTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var application: Application
    private lateinit var scope: CoroutineScope
    private lateinit var session: EditorPreviewSession
    private lateinit var feedback: RecordingFeedback

    @Before
    fun setUp() {
        application = RuntimeEnvironment.getApplication()
        feedback = RecordingFeedback()
        ShadowToast.reset()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        session = EditorPreviewSession(
            renderer = EditorGlRenderer(),
            cacheDir = temporaryFolder.newFolder("cache"),
            photoId = 1L,
            lutStore = CubeLutStore(temporaryFolder.root),
            filesDir = temporaryFolder.root
        )
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun shouldRestoreTheNeutralSky_whenSegmentationFindsLessThanThreePercent() {
        val undo = EditorUndoController(
            EditGraph(
                sky = SkyOps(
                    assetType = SkyAssetType.PROCEDURAL,
                    assetIdOrRelPath = ProceduralSkyPreset.CLEAR_BLUE.wireId
                )
            )
        )
        val controller = controller(
            undo = undo,
            segmenter = FixedSkySegmenter(maskOf(0.01f)),
            sourceProvider = { tinySource() }
        )

        val applied = runBlocking { controller.applySkyWhenMaskAvailable(proceduralSky()) }

        assertFalse(applied)
        assertEquals(SkyOps(), undo.currentGraph.sky)
        assertEquals(
            listOf(application.getString(R.string.editor_sky_no_sky_hint)),
            feedback.messages
        )
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test
    fun shouldReportDeleteFailureThroughFeedbackWithoutDialogOrToast_whenAssetDoesNotExist() {
        val controller = controller(undo = EditorUndoController(), segmenter = FixedSkySegmenter(maskOf(0.0f)))

        controller.requestDeleteCustom("not-a-sha")

        assertNull("sky deletion confirmation moved inline; no dialog may open", ShadowDialog.getLatestDialog())
        assertEquals(
            listOf(application.getString(R.string.editor_sky_import_failed)),
            feedback.messages
        )
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test
    fun shouldDeleteTheImportedAssetAndClearTheGraphInline_whenDeletingACustomSky() {
        val store = SkyCustomAssetStore(temporaryFolder.root)
        val asset = checkNotNull(store.importJpeg(jpegOf(64, 64), 64, 64))
        val undo = EditorUndoController(
            EditGraph(
                sky = SkyOps(
                    assetType = SkyAssetType.CUSTOM,
                    assetIdOrRelPath = asset.relativePath,
                    assetSha256 = asset.sha256
                )
            )
        )
        val controller = controller(undo = undo, segmenter = FixedSkySegmenter(maskOf(0.0f)))

        controller.requestDeleteCustom(asset.sha256)

        assertNull("inline sky deletion must not open an AlertDialog", ShadowDialog.getLatestDialog())
        assertFalse(store.contains(asset.sha256))
        assertEquals(SkyOps(), undo.currentGraph.sky)
    }

    @Test
    fun shouldDiscardLateSegmentationResult_whenDeletingCustomSkyMidSegmentation() {
        val store = SkyCustomAssetStore(temporaryFolder.root)
        val asset = checkNotNull(store.importJpeg(jpegOf(64, 64), 64, 64))
        val customSky = SkyOps(
            assetType = SkyAssetType.CUSTOM,
            assetIdOrRelPath = asset.relativePath,
            assetSha256 = asset.sha256
        )
        val undo = EditorUndoController(EditGraph(sky = customSky))
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val committed = mutableListOf<EditGraph>()
        var uiRefreshes = 0
        val controller = controller(
            undo = undo,
            segmenter = GatedSkySegmenter(maskOf(0.5f), started, release),
            sourceProvider = { tinySource() },
            onGraphCommitted = { graph, _ -> committed += graph },
            onUiRefresh = { uiRefreshes++ }
        )

        controller.select(customSky)
        assertTrue("segmentation should start", started.await(5, TimeUnit.SECONDS))
        controller.requestDeleteCustom(asset.sha256)

        assertFalse(store.contains(asset.sha256))
        assertEquals(SkyOps(), undo.currentGraph.sky)
        assertEquals(1, committed.size)
        assertEquals(1, uiRefreshes)

        release.countDown()
        joinScope()

        assertFalse("deleted asset must not be recreated", store.contains(asset.sha256))
        assertEquals("late result must not restore the deleted sky", SkyOps(), undo.currentGraph.sky)
        assertEquals("late result must not add a graph commit", 1, committed.size)
        assertEquals("late result must not refresh UI state", 1, uiRefreshes)
        assertTrue("late result must not show stale feedback", feedback.messages.isEmpty())

        // A fresh selection after the deletion still segments and commits normally.
        controller.select(proceduralSky())
        joinScope()
        assertEquals(SkyAssetType.PROCEDURAL, undo.currentGraph.sky.assetType)
        assertEquals(2, committed.size)
    }

    @Test
    fun shouldKeepNewSkySegmentationRunning_whenDeletingDifferentCustomSky() {
        val store = SkyCustomAssetStore(temporaryFolder.root)
        val assetA = checkNotNull(store.importJpeg(jpegOf(64, 64), 64, 64))
        val assetB = checkNotNull(store.importJpeg(jpegOf(80, 64), 80, 64))
        val undo = EditorUndoController(
            EditGraph(
                sky = SkyOps(
                    assetType = SkyAssetType.CUSTOM,
                    assetIdOrRelPath = assetA.relativePath,
                    assetSha256 = assetA.sha256
                )
            )
        )
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val committed = mutableListOf<EditGraph>()
        val controller = controller(
            undo = undo,
            segmenter = GatedSkySegmenter(maskOf(0.6f), started, release),
            sourceProvider = { tinySource() },
            onGraphCommitted = { graph, _ -> committed += graph }
        )

        controller.select(
            SkyOps(
                assetType = SkyAssetType.CUSTOM,
                assetIdOrRelPath = assetB.relativePath,
                assetSha256 = assetB.sha256
            )
        )
        assertTrue("new sky segmentation should start", started.await(5, TimeUnit.SECONDS))
        controller.requestDeleteCustom(assetA.sha256)

        assertFalse(store.contains(assetA.sha256))
        assertTrue(store.contains(assetB.sha256))
        assertEquals(SkyOps(), undo.currentGraph.sky)

        release.countDown()
        joinScope()

        assertEquals(SkyAssetType.CUSTOM, undo.currentGraph.sky.assetType)
        assertEquals(assetB.sha256, undo.currentGraph.sky.assetSha256)
        assertTrue(undo.currentGraph.sky.maskRef.isNotBlank())
        assertEquals(2, committed.size)
    }

    @Test
    fun shouldDiscardLateImportAndCleanupRecreatedAsset_whenDeletingDuplicateSkyMidImport() {
        val jpeg = importableJpegBytes(64, 64)
        val store = SkyCustomAssetStore(temporaryFolder.root)
        val quality = EditorSettings(application).previewCacheJpegQuality
        val seeded = checkNotNull(
            SkyImportPipeline.import(ByteArrayInputStream(jpeg), store, quality)
        )
        val customSky = SkyOps(
            assetType = SkyAssetType.CUSTOM,
            assetIdOrRelPath = seeded.relativePath,
            assetSha256 = seeded.sha256
        )
        val undo = EditorUndoController()
        val committed = mutableListOf<EditGraph>()
        var uiRefreshes = 0
        val controller = controller(
            undo = undo,
            segmenter = FixedSkySegmenter(maskOf(0.5f)),
            sourceProvider = { tinySource() },
            onGraphCommitted = { graph, _ -> committed += graph },
            onUiRefresh = { uiRefreshes++ }
        )
        // Seed a committed custom-sky mask so the old quick path could reuse lastMaskRef after
        // deleting the asset and resurrect it from a stale import callback.
        controller.select(customSky)
        joinScope()
        assertEquals(SkyAssetType.CUSTOM, undo.currentGraph.sky.assetType)
        assertTrue(undo.currentGraph.sky.maskRef.isNotBlank())

        val importStarted = CountDownLatch(1)
        val importRelease = CountDownLatch(1)
        val gatedInput = GatedInputStream(jpeg, importStarted, importRelease)
        controller.importSky(gatedInput)
        assertTrue("import IO should start", importStarted.await(5, TimeUnit.SECONDS))
        assertFalse("stream must stay open during async import IO", gatedInput.isClosed)
        val committedAfterSeed = committed.size
        val refreshesBeforeDelete = uiRefreshes

        controller.requestDeleteCustom(seeded.sha256)
        assertFalse(store.contains(seeded.sha256))
        assertEquals(SkyOps(), undo.currentGraph.sky)
        val committedAfterDelete = committed.size
        val refreshesAfterDelete = uiRefreshes
        assertEquals(committedAfterSeed + 1, committedAfterDelete)
        assertEquals(refreshesBeforeDelete + 1, refreshesAfterDelete)

        importRelease.countDown()
        joinScope()

        assertFalse("stale import must not recreate the deleted asset", store.contains(seeded.sha256))
        assertEquals("stale import must not write the deleted sky back", SkyOps(), undo.currentGraph.sky)
        assertEquals("stale import must not add a graph commit", committedAfterDelete, committed.size)
        assertEquals("stale import must not refresh UI", refreshesAfterDelete, uiRefreshes)
        assertTrue("stale import must not show feedback", feedback.messages.isEmpty())
        assertTrue(controller.assets().none { it.sha256 == seeded.sha256 })
        assertTrue(gatedInput.isClosed)
        assertEquals(1, gatedInput.closeCount)
        assertNoTempSkyFiles()

        // A fresh import after the deletion still completes and selects normally.
        val freshInput = GatedInputStream(jpeg)
        controller.importSky(freshInput)
        joinScope()
        val imported = controller.assets().singleOrNull()
        assertTrue("fresh import must be stored", imported != null && store.contains(imported.sha256))
        assertEquals(SkyAssetType.CUSTOM, undo.currentGraph.sky.assetType)
        assertEquals(imported!!.sha256, undo.currentGraph.sky.assetSha256)
        assertTrue(feedback.messages.contains(application.getString(R.string.editor_sky_imported)))
        assertTrue(committed.size > committedAfterDelete)
        assertTrue(freshInput.isClosed)
        assertEquals(1, freshInput.closeCount)
        assertNoTempSkyFiles()
    }

    @Test
    fun shouldDiscardCanceledReimportAndCleanTemp_whenAssetDeletedBeforeLateCompletion() {
        val jpeg = importableJpegBytes(64, 64)
        val store = SkyCustomAssetStore(temporaryFolder.root)
        val quality = EditorSettings(application).previewCacheJpegQuality
        val seeded = checkNotNull(
            SkyImportPipeline.import(ByteArrayInputStream(jpeg), store, quality)
        )
        val undo = EditorUndoController(
            EditGraph(
                sky = SkyOps(
                    assetType = SkyAssetType.CUSTOM,
                    assetIdOrRelPath = seeded.relativePath,
                    assetSha256 = seeded.sha256
                )
            )
        )
        val controller = controller(
            undo = undo,
            segmenter = FixedSkySegmenter(maskOf(0.5f)),
            sourceProvider = { tinySource() }
        )
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val input = GatedInputStream(jpeg, started, release)

        controller.importSky(input)
        assertTrue("re-import IO should start", started.await(5, TimeUnit.SECONDS))
        assertFalse("stream stays open during re-import IO", input.isClosed)

        controller.cancel()
        assertTrue("cancel must close the owned stream immediately", input.isClosed)
        assertEquals(1, input.closeCount)
        controller.requestDeleteCustom(seeded.sha256)
        assertFalse(store.contains(seeded.sha256))
        assertEquals(SkyOps(), undo.currentGraph.sky)

        release.countDown()
        joinScope()

        assertFalse("canceled re-import must not recreate deleted A", store.contains(seeded.sha256))
        assertEquals(SkyOps(), undo.currentGraph.sky)
        assertTrue(controller.assets().none { it.sha256 == seeded.sha256 })
        assertTrue(feedback.messages.isEmpty())
        assertEquals(1, input.closeCount)
        assertNoTempSkyFiles()

        val fresh = GatedInputStream(jpeg)
        controller.importSky(fresh)
        joinScope()
        val imported = controller.assets().singleOrNull()
        assertTrue(imported != null && store.contains(imported.sha256))
        assertEquals(imported!!.sha256, undo.currentGraph.sky.assetSha256)
        assertEquals(listOf(application.getString(R.string.editor_sky_imported)), feedback.messages)
        assertEquals(1, fresh.closeCount)
        assertNoTempSkyFiles()
    }

    @Test
    fun shouldNotResurrectDeletedAOrDeleteNewBImport_whenALateImportCompletes() {
        val jpegA = importableJpegBytes(64, 64)
        val jpegB = importableJpegBytes(80, 64)
        val store = SkyCustomAssetStore(temporaryFolder.root)
        val quality = EditorSettings(application).previewCacheJpegQuality
        val seededA = checkNotNull(
            SkyImportPipeline.import(ByteArrayInputStream(jpegA), store, quality)
        )
        val undo = EditorUndoController(
            EditGraph(
                sky = SkyOps(
                    assetType = SkyAssetType.CUSTOM,
                    assetIdOrRelPath = seededA.relativePath,
                    assetSha256 = seededA.sha256
                )
            )
        )
        val bCommitted = CountDownLatch(1)
        val committed = mutableListOf<EditGraph>()
        val controller = controller(
            undo = undo,
            segmenter = FixedSkySegmenter(maskOf(0.5f)),
            sourceProvider = { tinySource() },
            onGraphCommitted = { graph, _ ->
                committed += graph
                if (graph.sky.assetType == SkyAssetType.CUSTOM &&
                    graph.sky.assetSha256 != seededA.sha256
                ) {
                    bCommitted.countDown()
                }
            }
        )
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val inputA = GatedInputStream(jpegA, started, release)

        controller.importSky(inputA)
        assertTrue("A import IO should start", started.await(5, TimeUnit.SECONDS))
        controller.requestDeleteCustom(seededA.sha256)
        assertFalse(store.contains(seededA.sha256))
        assertEquals(SkyOps(), undo.currentGraph.sky)

        val inputB = GatedInputStream(jpegB)
        controller.importSky(inputB)
        assertTrue("new B import must commit", bCommitted.await(5, TimeUnit.SECONDS))
        val assetB = controller.assets().singleOrNull()
        assertNotNull("B must be the only listed asset", assetB)
        assetB!!
        assertTrue(store.contains(assetB.sha256))
        assertEquals(assetB.sha256, undo.currentGraph.sky.assetSha256)
        assertTrue("superseded A stream must close immediately", inputA.isClosed)

        release.countDown()
        joinScope()

        assertFalse("late A must not resurrect deleted A", store.contains(seededA.sha256))
        assertTrue("late A must not delete active B target", store.contains(assetB.sha256))
        assertEquals(assetB.sha256, undo.currentGraph.sky.assetSha256)
        assertEquals(1, inputA.closeCount)
        assertEquals(1, inputB.closeCount)
        assertTrue(controller.assets().none { it.sha256 == seededA.sha256 })
        assertNoTempSkyFiles()
    }

    @Test
    fun shouldKeepInFlightImportRunning_whenDeletingUnrelatedAsset() {
        val jpegA = importableJpegBytes(64, 64)
        val store = SkyCustomAssetStore(temporaryFolder.root)
        val quality = EditorSettings(application).previewCacheJpegQuality
        val seededA = checkNotNull(
            SkyImportPipeline.import(ByteArrayInputStream(jpegA), store, quality)
        )
        val unrelated = checkNotNull(store.importJpeg(jpegOf(64, 48), 64, 48))
        val undo = EditorUndoController(
            EditGraph(
                sky = SkyOps(
                    assetType = SkyAssetType.CUSTOM,
                    assetIdOrRelPath = unrelated.relativePath,
                    assetSha256 = unrelated.sha256
                )
            )
        )
        val controller = controller(
            undo = undo,
            segmenter = FixedSkySegmenter(maskOf(0.5f)),
            sourceProvider = { tinySource() }
        )
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val input = GatedInputStream(jpegA, started, release)

        controller.importSky(input)
        assertTrue("A import IO should start", started.await(5, TimeUnit.SECONDS))
        controller.requestDeleteCustom(unrelated.sha256)

        assertFalse(store.contains(unrelated.sha256))
        assertTrue(store.contains(seededA.sha256))
        assertEquals(SkyOps(), undo.currentGraph.sky)
        assertFalse("unrelated delete must not cancel the active import", input.isClosed)

        release.countDown()
        joinScope()

        assertTrue(store.contains(seededA.sha256))
        assertEquals(SkyAssetType.CUSTOM, undo.currentGraph.sky.assetType)
        assertEquals(seededA.sha256, undo.currentGraph.sky.assetSha256)
        assertTrue(feedback.messages.contains(application.getString(R.string.editor_sky_imported)))
        assertEquals(1, input.closeCount)
        assertNoTempSkyFiles()
    }

    @Test
    fun shouldCloseOwnedStreamOnImportDecodeFailure() {
        val controller = controller(
            undo = EditorUndoController(),
            segmenter = FixedSkySegmenter(maskOf(0.5f))
        )
        val input = GatedInputStream(byteArrayOf(1, 2, 3, 4))

        controller.importSky(input)
        joinScope()

        assertTrue(input.isClosed)
        assertEquals(1, input.closeCount)
        assertEquals(
            listOf(application.getString(R.string.editor_sky_import_failed)),
            feedback.messages
        )
        assertNoTempSkyFiles()
    }

    @Test
    fun shouldNotDismissNewerAiProgress_whenDeletingSkyDuringSegmentation() {
        val store = SkyCustomAssetStore(temporaryFolder.root)
        val asset = checkNotNull(store.importJpeg(jpegOf(64, 64), 64, 64))
        val undo = EditorUndoController(
            EditGraph(
                sky = SkyOps(
                    assetType = SkyAssetType.CUSTOM,
                    assetIdOrRelPath = asset.relativePath,
                    assetSha256 = asset.sha256
                )
            )
        )
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val barHost = RecordingBarHost()
        val bar = AiInferenceBarController(barHost) { }
        val controller = controller(
            undo = undo,
            segmenter = GatedSkySegmenter(maskOf(0.5f), started, release),
            sourceProvider = { tinySource() },
            inferenceBar = bar
        )

        controller.select(
            SkyOps(
                assetType = SkyAssetType.CUSTOM,
                assetIdOrRelPath = asset.relativePath,
                assetSha256 = asset.sha256
            )
        )
        assertTrue("segmentation should start", started.await(5, TimeUnit.SECONDS))
        assertTrue(bar.isVisible)
        assertEquals(application.getString(R.string.editor_sky_segmentation_label), barHost.label)

        // Another AI task takes over the shared progress bar while sky segmentation is in flight.
        bar.show("RAW denoise", initialProgress = 35)
        assertEquals("RAW denoise", barHost.label)
        assertEquals(35, barHost.progressValue)

        controller.requestDeleteCustom(asset.sha256)

        assertTrue("newer AI task progress must stay visible", bar.isVisible)
        assertTrue(barHost.barVisible)
        assertEquals("RAW denoise", barHost.label)
        assertEquals(35, barHost.progressValue)

        release.countDown()
        joinScope()

        assertFalse(store.contains(asset.sha256))
        assertEquals(SkyOps(), undo.currentGraph.sky)
        assertTrue(bar.isVisible)
        assertEquals("RAW denoise", barHost.label)
        assertEquals(35, barHost.progressValue)
    }

    @Test
    fun shouldDismissOwnedSkyProgress_whenDeletingSkyDuringSegmentation() {
        val store = SkyCustomAssetStore(temporaryFolder.root)
        val asset = checkNotNull(store.importJpeg(jpegOf(64, 64), 64, 64))
        val undo = EditorUndoController(
            EditGraph(
                sky = SkyOps(
                    assetType = SkyAssetType.CUSTOM,
                    assetIdOrRelPath = asset.relativePath,
                    assetSha256 = asset.sha256
                )
            )
        )
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val barHost = RecordingBarHost()
        val bar = AiInferenceBarController(barHost) { }
        val controller = controller(
            undo = undo,
            segmenter = GatedSkySegmenter(maskOf(0.5f), started, release),
            sourceProvider = { tinySource() },
            inferenceBar = bar
        )

        controller.select(
            SkyOps(
                assetType = SkyAssetType.CUSTOM,
                assetIdOrRelPath = asset.relativePath,
                assetSha256 = asset.sha256
            )
        )
        assertTrue("segmentation should start", started.await(5, TimeUnit.SECONDS))
        assertTrue(bar.isVisible)
        assertEquals(application.getString(R.string.editor_sky_segmentation_label), barHost.label)

        controller.requestDeleteCustom(asset.sha256)

        assertFalse("owned sky progress must be dismissed on delete", bar.isVisible)
        assertFalse(barHost.barVisible)
        release.countDown()
        joinScope()
        assertEquals(SkyOps(), undo.currentGraph.sky)
        assertFalse(store.contains(asset.sha256))
    }

    private fun assertNoTempSkyFiles() {
        val directory = File(temporaryFolder.root, SkyCustomAssetStore.SKIES_DIR)
        val temps = directory.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
        assertTrue("stale temp files must be removed: $temps", temps.isEmpty())
    }

    private fun controller(
        undo: EditorUndoController,
        segmenter: SkySegmenter,
        sourceProvider: () -> EditorSource? = { null },
        onGraphCommitted: (EditGraph, EditParameterKey) -> Unit = { _, _ -> },
        onUiRefresh: () -> Unit = {},
        inferenceBar: AiInferenceBarController? = null
    ): EditorSkyController = EditorSkyController(
        context = application,
        filesDir = temporaryFolder.root,
        photoId = 1L,
        undoController = undo,
        previewSession = session,
        inferenceBar = inferenceBar ?: AiInferenceBarController(
            host = object : AiInferenceBarController.Host {
                override fun setVisible(visible: Boolean) = Unit
                override fun setLabel(label: CharSequence) = Unit
                override fun setProgress(percent: Int) = Unit
            },
            onCancelRequested = {}
        ),
        scope = scope,
        onGraphEdited = { _, _ -> },
        onGraphCommitted = onGraphCommitted,
        onUiRefresh = onUiRefresh,
        feedback = feedback,
        segmenter = segmenter,
        sourceProvider = sourceProvider
    )

    private fun joinScope() {
        runBlocking {
            withTimeout(5_000) {
                while (true) {
                    val children = scope.coroutineContext.job.children.toList()
                    if (children.isEmpty()) break
                    children.forEach { it.join() }
                }
            }
        }
    }

    private fun proceduralSky(): SkyOps = SkyOps(
        assetType = SkyAssetType.PROCEDURAL,
        assetIdOrRelPath = ProceduralSkyPreset.CLEAR_BLUE.wireId
    )

    private fun tinySource(): EditorSource {
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(80, 140, 210))
        }
        return EditorSource.BitmapSource(full = bitmap, proxy = bitmap)
    }

    private fun importableJpegBytes(width: Int, height: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(40, 120, 200))
        }
        return try {
            ByteArrayOutputStream().use { output ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 92, output)
                output.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun maskOf(skyFraction: Float): SkyMask {
        val width = 8
        val height = 8
        val skyRows = (height * skyFraction).toInt()
        val probability = FloatArray(width * height) { index ->
            if (index / width < skyRows) 1.0f else 0.0f
        }
        return SkyMask(width, height, probability, SkyMask.coverageOf(probability))
    }

    /** Minimal JPEG: SOI, one SOF0 carrying [width] x [height], EOI. */
    private fun jpegOf(width: Int, height: Int): ByteArray = byteArrayOf(
        0xFF.toByte(), 0xD8.toByte(),
        0xFF.toByte(), 0xC0.toByte(),
        0x00, 0x11,
        0x08,
        (height ushr 8).toByte(), height.toByte(),
        (width ushr 8).toByte(), width.toByte(),
        0x03, 0x01, 0x11, 0x00, 0x02, 0x11, 0x01, 0x03, 0x11, 0x01,
        0xFF.toByte(), 0xD9.toByte()
    )

    private class RecordingFeedback : EditorFeedback {
        val messages = mutableListOf<String>()

        override fun show(messageRes: Int) {
            messages += RuntimeEnvironment.getApplication().getString(messageRes)
        }

        override fun show(message: CharSequence) {
            messages += message.toString()
        }
    }

    private class FixedSkySegmenter(private val mask: SkyMask) : SkySegmenter {
        override fun segment(image: SubjectImage): Result<SkySegmentation> =
            Result.success(SkySegmentation(mask, mask.coverageRatio >= SkyMask.MIN_USABLE_COVERAGE))
    }

    private class GatedSkySegmenter(
        private val mask: SkyMask,
        private val started: CountDownLatch,
        private val release: CountDownLatch
    ) : SkySegmenter {
        override fun segment(image: SubjectImage): Result<SkySegmentation> {
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            return Result.success(
                SkySegmentation(mask, mask.coverageRatio >= SkyMask.MIN_USABLE_COVERAGE)
            )
        }
    }

    private class RecordingBarHost : AiInferenceBarController.Host {
        var barVisible = false
        var label = ""
        var progressValue = -1

        override fun setVisible(visible: Boolean) {
            barVisible = visible
        }

        override fun setLabel(label: CharSequence) {
            this.label = label.toString()
        }

        override fun setProgress(percent: Int) {
            progressValue = percent
        }
    }

    private class GatedInputStream(
        private val payload: ByteArray,
        private val started: CountDownLatch? = null,
        private val release: CountDownLatch? = null
    ) : InputStream() {
        private var position = 0
        private var gateReleased = started == null
        private val closeCounter = AtomicInteger(0)

        val closeCount: Int
            get() = closeCounter.get()

        val isClosed: Boolean
            get() = closeCounter.get() > 0

        override fun read(): Int {
            val single = ByteArray(1)
            return if (read(single, 0, 1) <= 0) -1 else single[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (!gateReleased) {
                gateReleased = true
                started?.countDown()
                release?.await(5, TimeUnit.SECONDS)
            }
            if (position >= payload.size) return -1
            val count = minOf(length, payload.size - position)
            System.arraycopy(payload, position, buffer, offset, count)
            position += count
            return count
        }

        override fun close() {
            closeCounter.incrementAndGet()
        }
    }
}
