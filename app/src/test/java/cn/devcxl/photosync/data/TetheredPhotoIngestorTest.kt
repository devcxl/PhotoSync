package cn.devcxl.photosync.data

import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

import cn.devcxl.photosync.data.entity.PhotoEntity
import cn.devcxl.photosync.editor.contract.EditStore
import cn.devcxl.photosync.editor.contract.PhotoEditRecord
import cn.devcxl.photosync.editor.contract.UserPresetRecord
import cn.devcxl.photosync.editor.domain.BuiltinPresets
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditGraphJsonCodec
import cn.devcxl.photosync.editor.domain.PortraitOps
import cn.devcxl.photosync.editor.domain.SkinOps
import cn.devcxl.photosync.editor.domain.SkyAssetType
import cn.devcxl.photosync.editor.domain.SkyOps
import cn.devcxl.photosync.editor.domain.SubjectBackgroundMode
import cn.devcxl.photosync.editor.domain.SubjectOps
import cn.devcxl.photosync.editor.domain.ToneOps
import cn.devcxl.photosync.editor.render.TetheredSkyPreparation
import cn.devcxl.photosync.editor.render.TetheredSkyPresetPreparer
import cn.devcxl.photosync.editor.render.TetheredSubjectPreparation
import cn.devcxl.photosync.editor.render.TetheredSubjectPresetPreparer
import cn.devcxl.photosync.editor.vision.SubjectMask

/**
 * Seam under test: [TetheredPhotoIngestor] — the `LiveTetherPreset` auto-apply and single-transaction
 * commit contract.
 */
class TetheredPhotoIngestorTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private companion object {
        /** A PTP object handle, recorded so the photo can still be deleted from the camera. */
        const val CAMERA_HANDLE = 0x10042
    }

    private class FakeEditStore(
        private val presets: Map<String, UserPresetRecord> = emptyMap(),
        var activePresetId: String? = null
    ) : EditStore {
        override suspend fun getEditForPhoto(photoId: Long): PhotoEditRecord? = null

        override suspend fun saveEditForPhoto(
            photoId: Long,
            graph: EditGraph,
            previewCachePath: String?
        ) = Unit

        override suspend fun deleteEditForPhoto(photoId: Long) = Unit

        override fun observeEditedPhotoMap(): Flow<Map<Long, PhotoEditRecord>> = flowOf(emptyMap())

        override fun observePresets(): Flow<List<UserPresetRecord>> = flowOf(presets.values.toList())

        override suspend fun listPresets(): List<UserPresetRecord> = presets.values.toList()

        override suspend fun getPreset(id: String): UserPresetRecord? = presets[id]

        override suspend fun savePreset(preset: UserPresetRecord) = Unit

        override suspend fun renamePreset(id: String, newName: String) = Unit

        override suspend fun deletePreset(id: String) = Unit

        var livePresetReads = 0

        override fun getLiveTetherPresetId(): String? {
            livePresetReads++
            return activePresetId
        }

        override fun setLiveTetherPresetId(presetId: String?) {
            activePresetId = presetId
        }

        override fun observeLiveTetherPresetId(): Flow<String?> = flowOf(activePresetId)
    }

    /** Records what the ingestor asked for and answers with deterministic photo ids. */
    private class RecordingCommitter(
        private val nextId: (PhotoEntity) -> Long = { 7L }
    ) : TetheredPhotoCommitter {
        val commits = mutableListOf<Commit>()
        var stagedPreviewAtCommit: File? = null

        data class Commit(val photo: PhotoEntity, val stagedPreview: File?, val graphJson: String?)

        override suspend fun commit(photo: PhotoEntity, stagedPreview: File?, graphJson: String?): Long {
            stagedPreviewAtCommit = stagedPreview
            commits += Commit(photo, stagedPreview, graphJson)
            return nextId(photo)
        }
    }

    /** A non-identity graph with one tone axis set, i.e. something a preset can actually apply. */
    private fun gradedGraph(contrast: Int = 0, glow: Int = 0): EditGraph =
        EditGraph(tone = ToneOps(contrast = contrast, glow = glow))

    private fun preset(
        id: String,
        graph: EditGraph,
        cloudTemplateId: String? = null
    ): UserPresetRecord = UserPresetRecord(
        id = id,
        name = id,
        graphSubsetJson = EditGraphJsonCodec.encode(graph),
        isBuiltin = cloudTemplateId == null,
        cloudTemplateId = cloudTemplateId
    )

    private fun ingestor(
        editStore: EditStore,
        committer: TetheredPhotoCommitter,
        livePresetApplyAi: () -> Boolean = { true },
        cloudScheduler: TetheredCloudScheduler? = null,
        renderPreview: suspend (String, Boolean, EditGraph, File) -> File? = { _, _, _, _ -> null }
    ): TetheredPhotoIngestor = TetheredPhotoIngestor(
        editStore = editStore,
        committer = committer,
        stagingDir = temporaryFolder.root,
        renderPreview = renderPreview,
        livePresetApplyAi = livePresetApplyAi,
        cloudScheduler = cloudScheduler
    )

    private fun sourceFile(name: String = "DSC04821.ARW"): File {
        val file = File(temporaryFolder.root, name)
        file.createNewFile()
        return file
    }

    @Test
    fun shouldSerializeTheStageAndCommitPipeline_whenTwoDownloadsArriveTogether() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val presetStore = FakeEditStore(
            presets = mapOf("gated" to preset("gated", gradedGraph(contrast = 10))),
            activePresetId = "gated"
        )
        val gated = TetheredPhotoIngestor(
            editStore = presetStore,
            committer = RecordingCommitter(),
            stagingDir = temporaryFolder.root,
            renderPreview = { _, _, _, _ ->
                peak.set(maxOf(peak.get(), active.incrementAndGet()))
                entered.complete(Unit)
                release.await()
                active.decrementAndGet()
                null
            }
        )
        val firstFile = sourceFile("first.ARW")
        val secondFile = sourceFile("second.ARW")

        val first = launch(Dispatchers.Default) {
            gated.onFileDownloaded(firstFile, 1, isRaw = true, isJpeg = false)
        }
        entered.await()
        val second = launch(Dispatchers.Default) {
            gated.onFileDownloaded(secondFile, 2, isRaw = true, isJpeg = false)
        }
        delay(50)
        assertEquals("the second ingest must wait for the first", 1, active.get())

        release.complete(Unit)
        first.join()
        second.join()

        assertEquals("two previews must never render at the same time", 1, peak.get())
    }

    @Test
    fun shouldApplyLiveTetherPreset_whenOneIsActive() = runBlocking {
        val presetGraph = EditGraph(tone = ToneOps(exposure = 0.8f, contrast = 12))
        val store = FakeEditStore(
            presets = mapOf("p1" to preset("p1", presetGraph)),
            activePresetId = "p1"
        )
        val staged = File(temporaryFolder.root, "preview_1.jpg").apply { createNewFile() }
        val committer = RecordingCommitter()
        val ingestor = ingestor(store, committer) { _, _, _, _ -> staged }

        val result = ingestor.onFileDownloaded(sourceFile(), objectHandle = CAMERA_HANDLE, isRaw = true, isJpeg = false)

        val ingested = result as TetheredIngestResult.Ingested
        assertEquals(7L, ingested.photoId)
        assertEquals("p1", ingested.presetId)
        assertTrue(ingested.hasEdit)
        val commit = committer.commits.single()
        assertEquals(staged, commit.stagedPreview)
        assertEquals(presetGraph, EditGraphJsonCodec.decode(commit.graphJson ?: ""))
    }

    @Test
    fun shouldSkipPreset_whenLiveTetherPresetIsNull() = runBlocking {
        val store = FakeEditStore(activePresetId = null)
        val committer = RecordingCommitter()
        var rendered = 0
        val ingestor = ingestor(store, committer) { _, _, _, _ ->
            rendered++
            null
        }

        val result = ingestor.onFileDownloaded(sourceFile(), objectHandle = CAMERA_HANDLE, isRaw = false, isJpeg = true)

        val ingested = result as TetheredIngestResult.Ingested
        assertEquals(7L, ingested.photoId)
        assertNull(ingested.presetId)
        assertEquals(0, rendered)
        assertNull(committer.commits.single().graphJson)
        assertNull(committer.commits.single().stagedPreview)
    }

    @Test
    fun shouldImportUngraded_whenPresetRowIsMissing() = runBlocking {
        val store = FakeEditStore(activePresetId = "does_not_exist")
        val committer = RecordingCommitter()
        val ingestor = ingestor(store, committer)

        val result = ingestor.onFileDownloaded(sourceFile(), objectHandle = CAMERA_HANDLE, isRaw = true, isJpeg = false)

        assertNull((result as TetheredIngestResult.Ingested).presetId)
        assertNull(committer.commits.single().graphJson)
    }

    @Test
    fun shouldImportUngraded_whenPresetGraphIsIdentity() = runBlocking {
        val store = FakeEditStore(
            presets = mapOf("empty" to preset("empty", EditGraph())),
            activePresetId = "empty"
        )
        val committer = RecordingCommitter()
        val ingestor = ingestor(store, committer)

        val result = ingestor.onFileDownloaded(sourceFile(), objectHandle = CAMERA_HANDLE, isRaw = true, isJpeg = false)

        assertNull((result as TetheredIngestResult.Ingested).presetId)
        assertNull(committer.commits.single().graphJson)
    }

    @Test
    fun shouldReportDuplicateAndDropPreview_whenInsertIsIgnored() = runBlocking {
        val store = FakeEditStore(
            presets = mapOf("p1" to preset("p1", gradedGraph(contrast = 4))),
            activePresetId = "p1"
        )
        val staged = File(temporaryFolder.root, "preview_dup.jpg").apply { createNewFile() }
        val committer = RecordingCommitter(nextId = { -1L })
        val ingestor = ingestor(store, committer) { _, _, _, _ -> staged }

        val result = ingestor.onFileDownloaded(sourceFile(), objectHandle = CAMERA_HANDLE, isRaw = true, isJpeg = false)

        assertEquals(TetheredIngestResult.Duplicate, result)
        assertTrue("a duplicate insert must delete its staged preview", !staged.exists())
    }

    @Test
    fun shouldIgnoreNonPhotoFiles_whenExtensionIsNeitherRawNorJpeg() = runBlocking {
        val store = FakeEditStore(activePresetId = "p1")
        val committer = RecordingCommitter()
        val ingestor = ingestor(store, committer)

        val result = ingestor.onFileDownloaded(
            sourceFile("notes.txt"),
            objectHandle = CAMERA_HANDLE,
            isRaw = false,
            isJpeg = false
        )

        assertEquals(TetheredIngestResult.Ignored, result)
        assertTrue(committer.commits.isEmpty())
    }

    @Test
    fun shouldImportUngraded_whenPreviewRenderFails() = runBlocking {
        val store = FakeEditStore(
            presets = mapOf("p1" to preset("p1", gradedGraph(glow = 9))),
            activePresetId = "p1"
        )
        val committer = RecordingCommitter()
        val ingestor = ingestor(store, committer) { _, _, _, _ -> null }

        val result = ingestor.onFileDownloaded(sourceFile(), objectHandle = CAMERA_HANDLE, isRaw = true, isJpeg = false)

        val ingested = result as TetheredIngestResult.Ingested
        assertNull(ingested.presetId)
        assertTrue("no preview means no bound edit", !ingested.hasEdit)
        assertNull(committer.commits.single().stagedPreview)
        assertNull(committer.commits.single().graphJson)
    }

    @Test
    fun shouldPropagateCancellationAndRemoveStaging_whenPreviewRenderIsCancelled() {
        val store = FakeEditStore(
            presets = mapOf("p1" to preset("p1", gradedGraph(glow = 9))),
            activePresetId = "p1"
        )
        val committer = RecordingCommitter()
        var jobDir: File? = null
        val ingestor = ingestor(store, committer) { _, _, _, outDir ->
            jobDir = outDir
            outDir.mkdirs()
            File(outDir, "partial").writeText("partial")
            throw CancellationException("cancelled")
        }

        assertThrows(CancellationException::class.java) {
            runBlocking {
                ingestor.onFileDownloaded(sourceFile(), CAMERA_HANDLE, isRaw = true, isJpeg = false)
            }
        }
        assertTrue(committer.commits.isEmpty())
        assertTrue(jobDir?.exists() == false)
    }

    @Test
    fun shouldPropagateCancellationAndRemoveStaging_whenCommitIsCancelled() {
        val store = FakeEditStore(
            presets = mapOf("p1" to preset("p1", gradedGraph(contrast = 4))),
            activePresetId = "p1"
        )
        val committer = object : TetheredPhotoCommitter {
            override suspend fun commit(photo: PhotoEntity, stagedPreview: File?, graphJson: String?): Long {
                throw CancellationException("cancelled")
            }
        }
        var jobDir: File? = null
        val ingestor = ingestor(store, committer) { _, _, _, outDir ->
            jobDir = outDir
            outDir.mkdirs()
            File(outDir, "preview.jpg").apply { writeText("preview") }
        }

        assertThrows(CancellationException::class.java) {
            runBlocking {
                ingestor.onFileDownloaded(sourceFile(), CAMERA_HANDLE, isRaw = true, isJpeg = false)
            }
        }
        assertTrue(jobDir?.exists() == false)
    }

    @Test
    fun shouldSkipBothAiPreparers_whenLivePresetApplyAiIsDisabled() = runBlocking {
        val presetGraph = EditGraph(
            tone = ToneOps(contrast = 12, glow = 4),
            subject = SubjectOps(bgMode = SubjectBackgroundMode.SOLID),
            sky = SkyOps(assetType = SkyAssetType.PROCEDURAL, assetIdOrRelPath = "builtin-sunset")
        )
        val store = FakeEditStore(
            presets = mapOf("p1" to preset("p1", presetGraph)),
            activePresetId = "p1"
        )
        var subjectCalls = 0
        var skyCalls = 0
        var aiRenderCalls = 0
        var traditionalRenderCalls = 0
        val staged = File(temporaryFolder.root, "preview_traditional.jpg").apply { createNewFile() }
        val committer = RecordingCommitter()
        val ingestor = TetheredPhotoIngestor(
            editStore = store,
            committer = committer,
            stagingDir = temporaryFolder.root,
            renderPreview = { _, _, _, _ ->
                traditionalRenderCalls++
                staged
            },
            subjectPreparer = object : TetheredSubjectPresetPreparer {
                override suspend fun prepare(
                    sourcePath: String,
                    isRaw: Boolean,
                    graph: EditGraph
                ): TetheredSubjectPreparation? {
                    subjectCalls++
                    return null
                }
            },
            skyPreparer = object : TetheredSkyPresetPreparer {
                override suspend fun prepare(
                    sourcePath: String,
                    isRaw: Boolean,
                    graph: EditGraph
                ): TetheredSkyPreparation? {
                    skyCalls++
                    return null
                }
            },
            renderPreviewWithAi = { _, _, _, _, _, _ ->
                aiRenderCalls++
                staged
            },
            livePresetApplyAi = { false }
        )

        val result = ingestor.onFileDownloaded(
            sourceFile(),
            objectHandle = CAMERA_HANDLE,
            isRaw = true,
            isJpeg = false
        )

        val ingested = result as TetheredIngestResult.Ingested
        assertEquals("p1", ingested.presetId)
        assertEquals(0, subjectCalls)
        assertEquals(0, skyCalls)
        assertEquals(0, aiRenderCalls)
        assertEquals(1, traditionalRenderCalls)
        val committed = checkNotNull(EditGraphJsonCodec.decode(committer.commits.single().graphJson ?: ""))
        assertEquals("the traditional tone axes must survive", 12, committed.tone.contrast)
        assertEquals(SubjectOps(), committed.subject)
        assertEquals(SkyOps(), committed.sky)
    }

    @Test
    fun shouldAnnounceCommittedPhotoId_whenIngestSucceeds() = runBlocking {
        val store = FakeEditStore(activePresetId = null)
        val announced = mutableListOf<TetheredIngestResult>()
        val ingestor = TetheredPhotoIngestor(
            editStore = store,
            committer = RecordingCommitter(),
            stagingDir = temporaryFolder.root,
            renderPreview = { _, _, _, _ -> null },
            onIngested = { result -> announced += result }
        )

        ingestor.onFileDownloaded(sourceFile(), objectHandle = CAMERA_HANDLE, isRaw = false, isJpeg = true)

        assertEquals(1, announced.size)
        assertEquals(7L, (announced.single() as TetheredIngestResult.Ingested).photoId)
    }

    @Test
    fun shouldRecordCameraObjectHandle_whenIngesting() = runBlocking {
        val committer = RecordingCommitter()
        val ingestor = ingestor(FakeEditStore(), committer)

        ingestor.onFileDownloaded(sourceFile(), objectHandle = CAMERA_HANDLE, isRaw = true, isJpeg = false)

        assertEquals(0x10042, committer.commits.single().photo.objectHandle)
    }

    @Test
    fun shouldIngestRawCr3WithRawPreviewPath_whenRawMediaKindIsUsed() = runBlocking {
        val store = FakeEditStore(
            presets = mapOf("p1" to preset("p1", gradedGraph(contrast = 4))),
            activePresetId = "p1"
        )
        val committer = RecordingCommitter()
        val renderRawFlags = mutableListOf<Boolean>()
        val ingestor = ingestor(store, committer) { _, isRaw, _, _ ->
            renderRawFlags += isRaw
            null
        }
        val file = sourceFile("IMG_0001.CR3")

        val result = ingestor.onFileDownloaded(
            file,
            objectHandle = null,
            isRaw = true,
            isJpeg = false
        )

        val ingested = result as TetheredIngestResult.Ingested
        assertEquals(7L, ingested.photoId)
        assertEquals(listOf(true), renderRawFlags)
        val photo = committer.commits.single().photo
        assertEquals(file.absolutePath, photo.path)
        assertEquals("IMG_0001.CR3", photo.name)
    }

    @Test
    fun shouldBuildValidPresetJson_whenApplyingABuiltin() = runBlocking {
        val spec = BuiltinPresets.specs().first { it.id == BuiltinPresets.FILM_CHROME_ID }
        val builtin = UserPresetRecord(
            id = spec.id,
            name = spec.id,
            graphSubsetJson = spec.graphSubsetJson,
            isBuiltin = true,
            createdAt = spec.createdAt
        )
        val store = FakeEditStore(
            presets = mapOf(builtin.id to builtin),
            activePresetId = builtin.id
        )
        val staged = File(temporaryFolder.root, "preview_builtin.jpg").apply { createNewFile() }
        val committer = RecordingCommitter()
        val ingestor = ingestor(store, committer) { _, _, _, _ -> staged }

        ingestor.onFileDownloaded(sourceFile(), objectHandle = CAMERA_HANDLE, isRaw = true, isJpeg = false)

        val committed = checkNotNull(EditGraphJsonCodec.decode(committer.commits.single().graphJson ?: ""))
        assertTrue(committed.effects.grain.amount > 0)
        assertEquals(builtin.graphSubsetJson, EditGraphJsonCodec.encode(committed))
    }

    @Test
    fun shouldCommitLocalPreviewBeforeSchedulingCloudEdit_whenPresetCarriesTemplate() = runBlocking {
        val presetGraph = gradedGraph(contrast = 8)
        val store = FakeEditStore(
            presets = mapOf("p1" to preset("p1", presetGraph, cloudTemplateId = "tpl_a")),
            activePresetId = "p1"
        )
        val events = mutableListOf<String>()
        val staged = File(temporaryFolder.root, "preview_cloud.jpg").apply { createNewFile() }
        val committer = object : TetheredPhotoCommitter {
            override suspend fun commit(photo: PhotoEntity, stagedPreview: File?, graphJson: String?): Long {
                events += "commit"
                return 9L
            }
        }
        val scheduled = mutableListOf<ScheduledCloud>()
        val ingestor = ingestor(
            store,
            committer,
            renderPreview = { _, _, _, _ ->
                events += "localPreview"
                staged
            },
            cloudScheduler = { photoId, templateId, sourcePath, isRaw ->
                events += "schedule"
                scheduled += ScheduledCloud(photoId, templateId, sourcePath, isRaw)
            }
        )
        val file = sourceFile("DSC09001.ARW")

        val result = ingestor.onFileDownloaded(file, objectHandle = CAMERA_HANDLE, isRaw = true, isJpeg = false)

        val ingested = result as TetheredIngestResult.Ingested
        assertEquals(9L, ingested.photoId)
        assertEquals("p1", ingested.presetId)
        assertTrue(ingested.hasEdit)
        assertEquals(listOf("localPreview", "commit", "schedule"), events)
        assertEquals(
            listOf(ScheduledCloud(9L, "tpl_a", file.absolutePath, true)),
            scheduled
        )
    }

    @Test
    fun shouldScheduleCloudEditWithoutLocalPreview_whenPresetOnlyCarriesTemplate() = runBlocking {
        val store = FakeEditStore(
            presets = mapOf("cloud" to preset("cloud", EditGraph(), cloudTemplateId = "tpl_only")),
            activePresetId = "cloud"
        )
        val committer = RecordingCommitter()
        var rendered = 0
        val scheduled = mutableListOf<ScheduledCloud>()
        val ingestor = ingestor(
            store,
            committer,
            renderPreview = { _, _, _, _ ->
                rendered++
                null
            },
            cloudScheduler = { photoId, templateId, sourcePath, isRaw ->
                scheduled += ScheduledCloud(photoId, templateId, sourcePath, isRaw)
            }
        )
        val file = sourceFile("DSC09002.JPG")

        val result = ingestor.onFileDownloaded(file, objectHandle = CAMERA_HANDLE, isRaw = false, isJpeg = true)

        val ingested = result as TetheredIngestResult.Ingested
        assertNull(ingested.presetId)
        assertTrue(!ingested.hasEdit)
        assertEquals(0, rendered)
        assertNull(committer.commits.single().graphJson)
        assertNull(committer.commits.single().stagedPreview)
        assertEquals(listOf(ScheduledCloud(7L, "tpl_only", file.absolutePath, false)), scheduled)
    }

    @Test
    fun shouldStillScheduleCloudEdit_whenLocalAiParametersAreDisabled() = runBlocking {
        val presetGraph = gradedGraph(contrast = 12)
        val store = FakeEditStore(
            presets = mapOf("p1" to preset("p1", presetGraph, cloudTemplateId = "tpl_a")),
            activePresetId = "p1"
        )
        val staged = File(temporaryFolder.root, "preview_local.jpg").apply { createNewFile() }
        val scheduled = mutableListOf<ScheduledCloud>()
        val ingestor = ingestor(
            store,
            RecordingCommitter(),
            renderPreview = { _, _, _, _ -> staged },
            livePresetApplyAi = { false },
            cloudScheduler = { photoId, templateId, sourcePath, isRaw ->
                scheduled += ScheduledCloud(photoId, templateId, sourcePath, isRaw)
            }
        )
        val file = sourceFile("DSC09003.ARW")

        ingestor.onFileDownloaded(file, objectHandle = CAMERA_HANDLE, isRaw = true, isJpeg = false)

        assertEquals(listOf(ScheduledCloud(7L, "tpl_a", file.absolutePath, true)), scheduled)
    }

    @Test
    fun shouldNotScheduleCloudEdit_whenPresetHasNoTemplate() = runBlocking {
        val store = FakeEditStore(
            presets = mapOf("p1" to preset("p1", gradedGraph(contrast = 4))),
            activePresetId = "p1"
        )
        var scheduled = 0
        val ingestor = ingestor(
            store,
            RecordingCommitter(),
            renderPreview = { _, _, _, _ -> File(temporaryFolder.root, "preview.jpg").apply { createNewFile() } },
            cloudScheduler = { _, _, _, _ -> scheduled++ }
        )

        ingestor.onFileDownloaded(sourceFile(), objectHandle = CAMERA_HANDLE, isRaw = true, isJpeg = false)

        assertEquals(0, scheduled)
    }

    @Test
    fun shouldNotScheduleCloudEdit_whenCommitIsADuplicate() = runBlocking {
        val store = FakeEditStore(
            presets = mapOf("p1" to preset("p1", gradedGraph(contrast = 4), cloudTemplateId = "tpl_a")),
            activePresetId = "p1"
        )
        val staged = File(temporaryFolder.root, "preview_dup_cloud.jpg").apply { createNewFile() }
        var scheduled = 0
        val ingestor = ingestor(
            store,
            RecordingCommitter(nextId = { -1L }),
            renderPreview = { _, _, _, _ -> staged },
            cloudScheduler = { _, _, _, _ -> scheduled++ }
        )

        val result = ingestor.onFileDownloaded(sourceFile(), objectHandle = CAMERA_HANDLE, isRaw = true, isJpeg = false)

        assertEquals(TetheredIngestResult.Duplicate, result)
        assertEquals(0, scheduled)
    }

    @Test
    fun shouldKeepTheInProgressPresetSnapshot_whenPresetSwitchesMidRender() = runBlocking {
        val graphA = gradedGraph(contrast = 10)
        val graphB = gradedGraph(contrast = 40)
        val store = FakeEditStore(
            presets = mapOf("a" to preset("a", graphA), "b" to preset("b", graphB)),
            activePresetId = "a"
        )
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val stagedA = File(temporaryFolder.root, "preview_snapshot_a.jpg").apply { createNewFile() }
        val stagedB = File(temporaryFolder.root, "preview_snapshot_b.jpg").apply { createNewFile() }
        val renderedGraphs = Collections.synchronizedList(mutableListOf<EditGraph>())
        var gated = true
        val committer = RecordingCommitter()
        val ingestor = ingestor(store, committer) { _, _, graph, _ ->
            renderedGraphs += graph
            if (gated) {
                gated = false
                entered.complete(Unit)
                release.await()
                stagedA
            } else {
                stagedB
            }
        }

        val first = async(Dispatchers.Default) {
            ingestor.onFileDownloaded(sourceFile("snapshot_first.ARW"), 1, isRaw = true, isJpeg = false)
        }
        entered.await()
        store.activePresetId = "b"
        release.complete(Unit)
        val firstResult = first.await() as TetheredIngestResult.Ingested

        assertEquals("a", firstResult.presetId)
        assertEquals(graphA, EditGraphJsonCodec.decode(committer.commits[0].graphJson ?: ""))

        val secondResult = ingestor.onFileDownloaded(
            sourceFile("snapshot_second.ARW"), 2, isRaw = true, isJpeg = false
        ) as TetheredIngestResult.Ingested

        assertEquals("b", secondResult.presetId)
        assertEquals(graphB, EditGraphJsonCodec.decode(committer.commits[1].graphJson ?: ""))
        assertEquals(listOf(graphA, graphB), renderedGraphs)
    }

    @Test
    fun shouldApplyTheSnapshotOnlyToItsPhoto_whenPresetIsClearedMidRender() = runBlocking {
        val graphA = gradedGraph(contrast = 10)
        val store = FakeEditStore(
            presets = mapOf("a" to preset("a", graphA)),
            activePresetId = "a"
        )
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val staged = File(temporaryFolder.root, "preview_cleared.jpg").apply { createNewFile() }
        var rendered = 0
        val committer = RecordingCommitter()
        val ingestor = ingestor(store, committer) { _, _, _, _ ->
            rendered++
            entered.complete(Unit)
            release.await()
            staged
        }

        val first = async(Dispatchers.Default) {
            ingestor.onFileDownloaded(sourceFile("clear_first.ARW"), 1, isRaw = true, isJpeg = false)
        }
        entered.await()
        store.activePresetId = null
        release.complete(Unit)
        val firstResult = first.await() as TetheredIngestResult.Ingested

        assertEquals("a", firstResult.presetId)
        assertTrue(firstResult.hasEdit)

        val secondResult = ingestor.onFileDownloaded(
            sourceFile("clear_second.ARW"), 2, isRaw = true, isJpeg = false
        ) as TetheredIngestResult.Ingested

        assertEquals(1, rendered)
        assertNull(secondResult.presetId)
        assertTrue(!secondResult.hasEdit)
        assertNull(committer.commits[1].graphJson)
        assertNull(committer.commits[1].stagedPreview)
    }

    @Test
    fun shouldTakeTheLatestPreset_whenAQueuedPhotoStartsAfterTheSwitch() = runBlocking {
        val graphA = gradedGraph(contrast = 10)
        val graphB = gradedGraph(contrast = 30)
        val store = FakeEditStore(
            presets = mapOf("a" to preset("a", graphA), "b" to preset("b", graphB)),
            activePresetId = "a"
        )
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val staged = File(temporaryFolder.root, "preview_queued.jpg").apply { createNewFile() }
        val renderedGraphs = Collections.synchronizedList(mutableListOf<EditGraph>())
        val committer = RecordingCommitter()
        val ingestor = ingestor(store, committer) { _, _, graph, _ ->
            renderedGraphs += graph
            if (renderedGraphs.size == 1) {
                entered.complete(Unit)
                release.await()
            }
            staged
        }

        val first = async(Dispatchers.Default) {
            ingestor.onFileDownloaded(sourceFile("queued_first.ARW"), 1, isRaw = true, isJpeg = false)
        }
        entered.await()
        val second = async(Dispatchers.Default) {
            ingestor.onFileDownloaded(sourceFile("queued_second.ARW"), 2, isRaw = true, isJpeg = false)
        }
        delay(100)

        assertEquals(
            "a queued photo must not snapshot its preset before the previous one finishes",
            1,
            store.livePresetReads
        )
        assertEquals(listOf(graphA), renderedGraphs)

        store.activePresetId = "b"
        release.complete(Unit)
        val firstResult = first.await() as TetheredIngestResult.Ingested
        val secondResult = second.await() as TetheredIngestResult.Ingested

        assertEquals("a", firstResult.presetId)
        assertEquals("b", secondResult.presetId)
        assertEquals(listOf(graphA, graphB), renderedGraphs)
        assertEquals(graphA, EditGraphJsonCodec.decode(committer.commits[0].graphJson ?: ""))
        assertEquals(graphB, EditGraphJsonCodec.decode(committer.commits[1].graphJson ?: ""))
    }

    @Test
    fun shouldKeepTheInProgressCloudTemplateSnapshot_whenPresetSwitchesMidRender() = runBlocking {
        val graphA = gradedGraph(contrast = 10)
        val graphB = gradedGraph(contrast = 20)
        val store = FakeEditStore(
            presets = mapOf(
                "a" to preset("a", graphA, cloudTemplateId = "tpl_a"),
                "b" to preset("b", graphB, cloudTemplateId = "tpl_b")
            ),
            activePresetId = "a"
        )
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val staged = File(temporaryFolder.root, "preview_cloud_snapshot.jpg").apply { createNewFile() }
        var gated = true
        val scheduled = Collections.synchronizedList(mutableListOf<ScheduledCloud>())
        val ingestor = ingestor(
            store,
            RecordingCommitter(),
            renderPreview = { _, _, _, _ ->
                if (gated) {
                    gated = false
                    entered.complete(Unit)
                    release.await()
                }
                staged
            },
            cloudScheduler = { photoId, templateId, sourcePath, isRaw ->
                scheduled += ScheduledCloud(photoId, templateId, sourcePath, isRaw)
            }
        )
        val firstFile = sourceFile("cloud_snapshot_first.ARW")
        val secondFile = sourceFile("cloud_snapshot_second.ARW")

        val first = async(Dispatchers.Default) {
            ingestor.onFileDownloaded(firstFile, 1, isRaw = true, isJpeg = false)
        }
        entered.await()
        store.activePresetId = "b"
        release.complete(Unit)
        first.await()
        ingestor.onFileDownloaded(secondFile, 2, isRaw = true, isJpeg = false)

        assertEquals(
            listOf(
                ScheduledCloud(7L, "tpl_a", firstFile.absolutePath, true),
                ScheduledCloud(7L, "tpl_b", secondFile.absolutePath, true)
            ),
            scheduled
        )
    }

    @Test
    fun shouldSnapshotThePresetBeforeAiPreparation_whenPresetSwitchesDuringPreparation() = runBlocking {
        val subjectGraph = EditGraph(
            tone = ToneOps(exposure = 0.5f, contrast = 8),
            subject = SubjectOps(bgMode = SubjectBackgroundMode.SOLID)
        )
        val graphB = gradedGraph(contrast = 25)
        val store = FakeEditStore(
            presets = mapOf("a" to preset("a", subjectGraph), "b" to preset("b", graphB)),
            activePresetId = "a"
        )
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val subjectStaged = File(temporaryFolder.root, "preview_subject_snapshot.jpg").apply { createNewFile() }
        val plainStaged = File(temporaryFolder.root, "preview_plain_snapshot.jpg").apply { createNewFile() }
        var prepared = 0
        val committer = RecordingCommitter()
        val ingestor = TetheredPhotoIngestor(
            editStore = store,
            committer = committer,
            stagingDir = temporaryFolder.root,
            renderPreview = { _, _, _, _ -> plainStaged },
            renderPreviewWithSubject = { _, _, _, _, _ -> subjectStaged },
            subjectPreparer = object : TetheredSubjectPresetPreparer {
                override suspend fun prepare(
                    sourcePath: String,
                    isRaw: Boolean,
                    graph: EditGraph
                ): TetheredSubjectPreparation {
                    prepared++
                    entered.complete(Unit)
                    release.await()
                    return TetheredSubjectPreparation(SubjectMask(1, 1, floatArrayOf(1f)), byteArrayOf(1))
                }
            }
        )

        val first = async(Dispatchers.Default) {
            ingestor.onFileDownloaded(sourceFile("prepare_first.ARW"), 1, isRaw = true, isJpeg = false)
        }
        entered.await()
        store.activePresetId = "b"
        release.complete(Unit)
        val firstResult = first.await() as TetheredIngestResult.Ingested

        assertEquals("a", firstResult.presetId)
        val firstGraph = checkNotNull(EditGraphJsonCodec.decode(committer.commits[0].graphJson ?: ""))
        assertEquals(SubjectBackgroundMode.SOLID, firstGraph.subject.bgMode)
        assertEquals(0.5f, firstGraph.tone.exposure, 1e-4f)

        val secondResult = ingestor.onFileDownloaded(
            sourceFile("prepare_second.ARW"), 2, isRaw = true, isJpeg = false
        ) as TetheredIngestResult.Ingested

        assertEquals(1, prepared)
        assertEquals("b", secondResult.presetId)
        val secondGraph = checkNotNull(EditGraphJsonCodec.decode(committer.commits[1].graphJson ?: ""))
        assertEquals(SubjectOps(), secondGraph.subject)
        assertEquals(25, secondGraph.tone.contrast)
    }

    @Test
    fun shouldPassTheNewIngestGraphAndRawFlagToThePreviewPipeline() = runBlocking {
        val rawGraph = EditGraph(tone = ToneOps(exposure = 0.7f, contrast = 11))
        val store = FakeEditStore(
            presets = mapOf("p1" to preset("p1", rawGraph)),
            activePresetId = "p1"
        )
        val staged = File(temporaryFolder.root, "preview_pipeline_raw.jpg").apply { createNewFile() }
        var renderCalls = 0
        var aiRenderCalls = 0
        var seenSource: String? = null
        var seenRaw: Boolean? = null
        var seenGraph: EditGraph? = null
        var seenOutDir: File? = null
        val committer = RecordingCommitter()
        val file = sourceFile("DSC07001.ARW")
        val ingestor = TetheredPhotoIngestor(
            editStore = store,
            committer = committer,
            stagingDir = temporaryFolder.root,
            renderPreview = { sourcePath, isRaw, graph, outDir ->
                renderCalls++
                seenSource = sourcePath
                seenRaw = isRaw
                seenGraph = graph
                seenOutDir = outDir
                staged
            },
            renderPreviewWithAi = { _, _, _, _, _, _ ->
                aiRenderCalls++
                staged
            }
        )

        val result = ingestor.onFileDownloaded(
            file, objectHandle = CAMERA_HANDLE, isRaw = true, isJpeg = false
        )

        assertEquals(1, renderCalls)
        assertEquals(0, aiRenderCalls)
        assertEquals(file.absolutePath, seenSource)
        assertEquals(true, seenRaw)
        assertEquals(rawGraph, seenGraph)
        assertEquals(rawGraph, EditGraphJsonCodec.decode(committer.commits.single().graphJson ?: ""))
        assertTrue(
            "the preview must be staged inside the ingest staging tree",
            seenOutDir?.path?.contains(TetheredPhotoIngestor.STAGING_DIR_NAME) == true
        )
        assertTrue((result as TetheredIngestResult.Ingested).hasEdit)
    }

    @Test
    fun shouldKeepThePortraitGraphIntact_whenIngestingAPortraitPreset() = runBlocking {
        val portraitGraph = EditGraph(
            tone = ToneOps(contrast = 6),
            portrait = PortraitOps(skin = SkinOps(smooth = 45))
        )
        val store = FakeEditStore(
            presets = mapOf("portrait" to preset("portrait", portraitGraph)),
            activePresetId = "portrait"
        )
        val staged = File(temporaryFolder.root, "preview_portrait_pipeline.jpg").apply { createNewFile() }
        var seenGraph: EditGraph? = null
        val committer = RecordingCommitter()
        val ingestor = ingestor(store, committer) { _, _, graph, _ ->
            seenGraph = graph
            staged
        }

        ingestor.onFileDownloaded(
            sourceFile("portrait.jpg"), CAMERA_HANDLE, isRaw = false, isJpeg = true
        )

        assertEquals(portraitGraph, seenGraph)
        assertEquals(
            portraitGraph,
            EditGraphJsonCodec.decode(committer.commits.single().graphJson ?: "")
        )
    }

    private data class ScheduledCloud(
        val photoId: Long,
        val templateId: String,
        val sourcePath: String,
        val isRaw: Boolean
    )
}
