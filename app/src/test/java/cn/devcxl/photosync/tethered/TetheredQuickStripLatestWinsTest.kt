package cn.devcxl.photosync.tethered

import java.io.File

import android.app.Application
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

import cn.devcxl.photosync.R
import cn.devcxl.photosync.adapter.PhotoPagerAdapter
import cn.devcxl.photosync.adapter.PhotoRenderState
import cn.devcxl.photosync.data.PhotoDao
import cn.devcxl.photosync.data.entity.PhotoEntity
import cn.devcxl.photosync.databinding.ActivityMainBinding
import cn.devcxl.photosync.editor.contract.EditStore
import cn.devcxl.photosync.editor.contract.EditorHostRegistry
import cn.devcxl.photosync.editor.contract.PhotoEditRecord
import cn.devcxl.photosync.editor.contract.UserPresetRecord
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditGraphJsonCodec
import cn.devcxl.photosync.editor.domain.SubjectBackgroundMode
import cn.devcxl.photosync.editor.domain.SubjectOps
import cn.devcxl.photosync.editor.domain.ToneOps
import cn.devcxl.photosync.editor.render.TetheredSubjectPreparation
import cn.devcxl.photosync.editor.render.TetheredSubjectPresetPreparer
import cn.devcxl.photosync.editor.vision.SubjectMask

/**
 * Seam under test: [TetheredQuickStripController] + [TetheredDarkroomHost] — latest-wins apply
 * jobs, immediate chip feedback, atomic graph+preview save, rollback on failure/cancel and
 * unpublished artifact cleanup.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TetheredQuickStripLatestWinsTest {

    private lateinit var application: Application
    private lateinit var context: ContextThemeWrapper
    private lateinit var binding: ActivityMainBinding
    private lateinit var store: FakeEditStore
    private lateinit var owner: TestLifecycleOwner
    private lateinit var adapter: PhotoPagerAdapter
    private lateinit var dao: FakePhotoDao
    private lateinit var quickStrip: TetheredQuickStripController
    private lateinit var darkroom: TetheredDarkroomHost
    private lateinit var scope: CoroutineScope
    private lateinit var sourceFile: File
    private lateinit var photo: PhotoEntity

    private val ioDispatcher = ManualDispatcher()
    private val feedbacks = mutableListOf<String>()
    private val persisted = mutableListOf<Long>()
    private val renderCalls = mutableListOf<EditGraph>()
    private var renderHandler: suspend (Long, String, Boolean, EditGraph) -> String? =
        { _, _, _, _ -> null }
    private var subjectPreparation: TetheredSubjectPreparation? = null
    private var currentIndex = 0

    private val noPresetLabel: String
        get() = context.getString(R.string.quick_strip_no_preset)

    @Before
    fun setUp() {
        application = RuntimeEnvironment.getApplication()
        context = ContextThemeWrapper(application, R.style.Theme_PhotoSync)
        File(application.filesDir, "edits").deleteRecursively()
        binding = ActivityMainBinding.inflate(LayoutInflater.from(context))
        store = FakeEditStore()
        store.presetsFlow.value = listOf(
            preset(PRESET_A, graphA()),
            preset(PRESET_B, graphB())
        )
        EditorHostRegistry.editStore = store
        owner = TestLifecycleOwner()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        sourceFile = File(application.filesDir, "source_126.jpg").apply { writeText("original") }
        photo = PhotoEntity(id = PHOTO_ID, path = sourceFile.absolutePath, name = sourceFile.name)
        dao = FakePhotoDao(photo)
        adapter = PhotoPagerAdapter(
            renderStateProvider = { PhotoRenderState(thumbnail = null, full = null) },
            onBindRequest = { _, _ -> },
            jpegSourceInfoProvider = { null },
            isCurrentPageProvider = { false },
            isJpegProvider = { false },
            onPhotoScaleChanged = { _, _, _, _ -> },
            onPhotoTap = {}
        )
        adapter.updateItems(listOf(photo))
        val subjectPreparer = object : TetheredSubjectPresetPreparer {
            override suspend fun prepare(
                sourcePath: String,
                isRaw: Boolean,
                graph: EditGraph
            ): TetheredSubjectPreparation? = subjectPreparation
        }
        val stripHost = object : TetheredQuickStripController.Host {
            override fun onPresetSelected(
                photoId: Long?,
                graph: EditGraph?,
                presetId: String?,
                presetName: String?
            ) = darkroom.selectPreset(photoId, graph, presetId, presetName)

            override fun onCompareChanged(comparing: Boolean) = Unit

            override fun currentGraph(): EditGraph = darkroom.currentGraph()

            override fun currentPhotoId(): Long? = darkroom.currentPhotoId()

            override fun canCompareCurrent(): Boolean = darkroom.canCompareCurrent()
        }
        quickStrip = TetheredQuickStripController(context, binding, owner, stripHost)
        darkroom = TetheredDarkroomHost(
            context = context,
            scope = scope,
            dao = dao,
            adapter = adapter,
            quickStrip = quickStrip,
            currentIndex = { currentIndex },
            editedMap = { store.records },
            onGraphPersisted = { id ->
                persisted += id
                quickStrip.refresh(darkroom.currentGraph())
            },
            onFeedback = { feedbacks += it },
            subjectPresetPreparer = subjectPreparer,
            ioDispatcher = ioDispatcher,
            renderPreview = { photoId, sourcePath, isRaw, graph ->
                renderCalls += graph
                renderHandler(photoId, sourcePath, isRaw, graph)
            }
        )
        owner.start()
        idleMain()
    }

    @After
    fun tearDown() {
        owner.destroy()
        scope.cancel()
        EditorHostRegistry.editStore = null
        File(application.filesDir, "edits").deleteRecursively()
        idleMain()
    }

    @Test
    fun shouldOnlyToggleVisibility_whenPresetStripExpandedAndCollapsed() {
        assertEquals(View.GONE, binding.quickPresetChipScroll.visibility)
        val sourceModified = sourceFile.lastModified()

        quickStrip.setCollapsed(false, animate = false)
        assertEquals(View.VISIBLE, binding.quickPresetChipScroll.visibility)
        drainIo()
        idleMain()

        quickStrip.setCollapsed(true, animate = false)
        assertEquals(View.GONE, binding.quickPresetChipScroll.visibility)
        drainIo()
        idleMain()

        assertTrue("expanding must not render or analyse the current photo", renderCalls.isEmpty())
        assertTrue("expanding must not touch the source file", store.saves.isEmpty())
        assertEquals(sourceModified, sourceFile.lastModified())
    }

    @Test
    fun shouldSelectChipImmediatelyAndEnableOthers_whenPresetTapped() {
        val oldPreview = savedPreviewFile("old")
        seedSaved(graphA(), oldPreview.absolutePath)
        quickStrip.refresh(darkroom.currentGraph())
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<String?>()
        renderHandler = { _, _, _, _ ->
            entered.complete(Unit)
            release.await()
        }

        tapChip(PRESET_B)

        assertEquals("B", store.getLiveTetherPresetId())
        assertTrue("the latest chip must show progress", chip(PRESET_B).loading)
        assertTrue("the tapped chip must highlight immediately", chip(PRESET_B).highlighted)
        assertFalse("the previously saved chip must stop highlighting", chip(PRESET_A).highlighted)
        assertTrue("every chip must stay clickable", allChipsEnabled())
        assertTrue("nothing may be saved before render succeeds", store.saves.isEmpty())

        drainIo()
        assertTrue("render must start once IO work finishes", entered.isCompleted)
        assertEquals(listOf(graphB()), renderCalls)
        val newPreview = newPreviewFile("new")
        release.complete(newPreview.absolutePath)
        drainIo()

        assertEquals(1, store.saves.size)
        val saved = store.saves.single()
        assertEquals(PHOTO_ID, saved.photoId)
        assertEquals(graphB(), saved.graph)
        assertEquals(newPreview.absolutePath, saved.previewPath)
        assertEquals(listOf(PHOTO_ID), persisted)
        assertEquals(listOf(appliedMessage(PRESET_B)), feedbacks)
        assertTrue(chip(PRESET_B).selected)
        assertFalse(chip(PRESET_B).loading)
        assertFalse(chip(PRESET_A).highlighted)
        assertTrue(allChipsEnabled())
    }

    @Test
    fun shouldCancelPreviousApplySilentlyAndSaveOnlyLatest_whenTappingRapidly() {
        val firstRender = CompletableDeferred<Unit>()
        val firstRelease = CompletableDeferred<String?>()
        val secondPreview = newPreviewFile("second")
        renderHandler = { _, _, _, graph ->
            if (graph == graphA()) {
                firstRender.complete(Unit)
                firstRelease.await()
            } else {
                secondPreview.absolutePath
            }
        }

        tapChip(PRESET_A)
        drainIo()
        assertTrue(firstRender.isCompleted)
        assertTrue(chip(PRESET_A).loading)

        tapChip(PRESET_B)
        assertEquals("B", store.getLiveTetherPresetId())
        assertTrue(chip(PRESET_B).loading)
        assertTrue(allChipsEnabled())
        drainIo()

        assertEquals(listOf(graphA(), graphB()), renderCalls)
        assertEquals(1, store.saves.size)
        assertEquals(graphB(), store.saves.single().graph)
        assertEquals(secondPreview.absolutePath, store.saves.single().previewPath)
        assertEquals(listOf(appliedMessage(PRESET_B)), feedbacks)
        assertTrue(chip(PRESET_B).selected)
        assertFalse(chip(PRESET_A).highlighted)
        firstRelease.complete(null)
    }

    @Test
    fun shouldRollbackSelectionAndKeepSavedEdit_whenLatestApplyFails() {
        val oldPreview = savedPreviewFile("old")
        seedSaved(graphA(), oldPreview.absolutePath)
        quickStrip.refresh(darkroom.currentGraph())
        renderHandler = { _, _, _, _ -> null }

        tapChip(PRESET_B)
        assertEquals("B", store.getLiveTetherPresetId())
        drainIo()

        assertEquals(listOf(context.getString(R.string.quick_strip_apply_failed)), feedbacks)
        assertTrue("a failed render must not write the database", store.saves.isEmpty())
        assertEquals(graphA(), decodeRecordGraph(PHOTO_ID))
        assertEquals(oldPreview.absolutePath, store.records[PHOTO_ID]?.previewCachePath)
        assertTrue("the previous preview file must remain intact", oldPreview.exists())
        assertEquals("B", store.getLiveTetherPresetId())
        assertTrue(chip(PRESET_A).selected)
        assertFalse(chip(PRESET_B).highlighted)
        assertFalse(chip(PRESET_A).loading)
    }

    @Test
    fun shouldCleanUnpublishedPreviewAndSilentlyRollback_whenApplyCancelled() {
        val oldPreview = savedPreviewFile("old")
        seedSaved(graphA(), oldPreview.absolutePath)
        quickStrip.refresh(darkroom.currentGraph())
        val newPreview = newPreviewFile("new")
        renderHandler = { _, _, _, _ -> newPreview.absolutePath }
        val saveEntered = CompletableDeferred<Unit>()
        val saveGate = CompletableDeferred<Unit>()
        store.saveEntered = saveEntered
        store.saveGate = saveGate

        tapChip(PRESET_B)
        drainIo()
        assertTrue(saveEntered.isCompleted)
        assertTrue(newPreview.exists())

        darkroom.cancelPendingApply()
        drainIo()

        assertFalse("the unpublished preview must be deleted", newPreview.exists())
        assertTrue("the saved preview must stay", oldPreview.exists())
        assertTrue("cancellation must not save", store.saves.isEmpty())
        assertEquals(graphA(), decodeRecordGraph(PHOTO_ID))
        assertEquals(oldPreview.absolutePath, store.records[PHOTO_ID]?.previewCachePath)
        assertTrue("cancellation must not show an error", feedbacks.isEmpty())
        assertEquals("B", store.getLiveTetherPresetId())
        assertTrue(chip(PRESET_A).selected)
        assertFalse(chip(PRESET_A).loading)
    }

    @Test
    fun shouldDiscardLateRenderResult_whenPhotoChangesAndApplyCancelled() {
        val oldPreview = savedPreviewFile("old")
        seedSaved(graphA(), oldPreview.absolutePath)
        quickStrip.refresh(darkroom.currentGraph())
        val latePreview = newPreviewFile("late")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        renderHandler = { _, _, _, _ ->
            entered.complete(Unit)
            withContext(NonCancellable) { release.await() }
            latePreview.absolutePath
        }

        tapChip(PRESET_B)
        drainIo()
        assertTrue(entered.isCompleted)

        // Simulate swiping to another photo: the old job is cancelled and its late result is stale.
        val second = PhotoEntity(id = 8L, path = sourceFile.absolutePath, name = "second")
        adapter.updateItems(listOf(second))
        darkroom.cancelPendingApply()
        quickStrip.refresh(darkroom.currentGraph())
        release.complete(Unit)
        drainIo()

        assertFalse("a stale render result must be cleaned up", latePreview.exists())
        assertTrue("a stale result must never save", store.saves.isEmpty())
        assertTrue("cancellation must not report an error", feedbacks.isEmpty())
        assertEquals("B", store.getLiveTetherPresetId())
        assertTrue(chip(noPresetLabel).selected)
        assertFalse(chip(PRESET_B).loading)
    }

    @Test
    fun shouldSwitchLiveTetherPresetWithoutRender_whenNoPhotoSelected() {
        adapter.updateItems(emptyList())
        quickStrip.refresh(EditGraph())

        tapChip(PRESET_B)

        assertEquals("B", store.getLiveTetherPresetId())
        assertEquals(listOf(tetherOnlyMessage(PRESET_B)), feedbacks)
        assertTrue(store.saves.isEmpty())
        assertTrue(renderCalls.isEmpty())
        assertFalse(chip(PRESET_B).loading)

        tapChip(noPresetLabel)

        assertNull(store.getLiveTetherPresetId())
        assertEquals(
            listOf(
                tetherOnlyMessage(PRESET_B),
                context.getString(R.string.quick_strip_preset_cleared)
            ),
            feedbacks
        )
    }

    @Test
    fun shouldCleanPreparedMaskAndLeaveDbUnchanged_whenRenderFails() {
        val subjectGraph = graphB().copy(
            subject = SubjectOps(bgMode = SubjectBackgroundMode.SOLID)
        )
        store.presetsFlow.value = listOf(
            preset(PRESET_A, graphA()),
            preset(PRESET_B, subjectGraph)
        )
        idleMain()
        subjectPreparation = subjectPreparation()
        renderHandler = { _, _, _, _ -> null }

        tapChip(PRESET_B)
        drainIo()

        assertTrue(store.saves.isEmpty())
        assertEquals(listOf(context.getString(R.string.quick_strip_apply_failed)), feedbacks)
        val assetDir = File(application.filesDir, "edits/$PHOTO_ID")
        val leftovers = assetDir.listFiles()?.filter { it.name.startsWith("subject_mask_") }.orEmpty()
        assertTrue("an unpublished mask must be deleted", leftovers.isEmpty())
    }

    @Test
    fun shouldSavePreparedMaskAndPreviewTogether_whenLatestRenderSucceeds() {
        val subjectGraph = graphB().copy(
            subject = SubjectOps(bgMode = SubjectBackgroundMode.SOLID)
        )
        store.presetsFlow.value = listOf(
            preset(PRESET_A, graphA()),
            preset(PRESET_B, subjectGraph)
        )
        idleMain()
        subjectPreparation = subjectPreparation()
        val newPreview = newPreviewFile("subject")
        renderHandler = { _, _, _, _ -> newPreview.absolutePath }

        tapChip(PRESET_B)
        drainIo()

        assertEquals(1, store.saves.size)
        val savedGraph = store.saves.single().graph
        assertTrue(savedGraph.subject.maskRef.isNotBlank())
        assertEquals(newPreview.absolutePath, store.saves.single().previewPath)
        val maskFile = File(application.filesDir, savedGraph.subject.maskRef)
        assertTrue("the prepared mask must be kept", maskFile.exists())
        assertEquals(listOf(appliedMessage(PRESET_B)), feedbacks)
    }

    private fun subjectPreparation() = TetheredSubjectPreparation(
        mask = SubjectMask(width = 1, height = 1, alpha = floatArrayOf(1f)),
        payload = byteArrayOf(1, 2, 3)
    )

    private fun graphA(): EditGraph = EditGraph(tone = ToneOps(contrast = 10))

    private fun graphB(): EditGraph = EditGraph(tone = ToneOps(contrast = 30))

    private fun preset(id: String, graph: EditGraph): UserPresetRecord = UserPresetRecord(
        id = id,
        name = id,
        graphSubsetJson = EditGraphJsonCodec.encode(graph),
        isBuiltin = true
    )

    private fun seedSaved(graph: EditGraph, previewPath: String?) {
        store.records[PHOTO_ID] = PhotoEditRecord(
            photoId = PHOTO_ID,
            schemaVersion = EditGraph.CURRENT_SCHEMA_VERSION,
            graphJson = EditGraphJsonCodec.encode(graph),
            previewCachePath = previewPath,
            updatedAt = 1L
        )
    }

    private fun decodeRecordGraph(photoId: Long): EditGraph? {
        val json = store.records[photoId]?.graphJson ?: return null
        return EditGraphJsonCodec.decode(json)
    }

    private fun savedPreviewFile(prefix: String): File {
        val dir = File(application.cacheDir, "edits/$PHOTO_ID").apply { mkdirs() }
        return File(dir, "${prefix}.jpg").apply { writeText("cached") }
    }

    private fun newPreviewFile(prefix: String): File {
        val dir = File(application.cacheDir, "edits/$PHOTO_ID").apply { mkdirs() }
        return File(dir, "${prefix}_${System.nanoTime()}.jpg").apply { writeText("rendered") }
    }

    private fun appliedMessage(presetName: String): String =
        context.getString(R.string.quick_strip_preset_applied_named, presetName)

    private fun tetherOnlyMessage(presetName: String): String =
        context.getString(R.string.quick_strip_preset_selected_tether_only, presetName)

    private fun tapChip(label: String) {
        chip(label).root.performClick()
        idleMain()
    }

    private fun chip(label: String): ChipUi {
        val container = binding.quickPresetChipContainer
        for (index in 0 until container.childCount) {
            val root = container.getChildAt(index) as LinearLayout
            val text = (0 until root.childCount)
                .map { root.getChildAt(it) }
                .filterIsInstance<TextView>()
                .firstOrNull()
                ?.text
                ?.toString()
            if (text == label) {
                val spinner = (0 until root.childCount)
                    .map { root.getChildAt(it) }
                    .filterIsInstance<ProgressBar>()
                    .first()
                return ChipUi(root, spinner)
            }
        }
        error("chip '$label' was not found")
    }

    private data class ChipUi(val root: View, val spinner: ProgressBar) {
        val loading: Boolean get() = spinner.visibility == View.VISIBLE
        val highlighted: Boolean get() = root.alpha > 0.95f
        val selected: Boolean get() = highlighted && !loading
    }

    private fun allChipsEnabled(): Boolean {
        val container = binding.quickPresetChipContainer
        return (0 until container.childCount).all { container.getChildAt(it).isEnabled }
    }

    private fun idleMain() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun drainIo() {
        while (!ioDispatcher.isEmpty) {
            ioDispatcher.runAll()
        }
    }

    private class TestLifecycleOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry

        fun start() {
            registry.currentState = Lifecycle.State.STARTED
        }

        fun destroy() {
            registry.currentState = Lifecycle.State.DESTROYED
        }
    }

    private class FakePhotoDao(private val photo: PhotoEntity) : PhotoDao {
        override fun getAllFlow(): Flow<List<PhotoEntity>> = flowOf(listOf(photo))

        override suspend fun insert(entity: PhotoEntity): Long = entity.id

        override suspend fun getById(id: Long): PhotoEntity? =
            photo.takeIf { it.id == id }

        override suspend fun getByPath(path: String): PhotoEntity? =
            photo.takeIf { it.path == path }

        override suspend fun getByIds(ids: List<Long>): List<PhotoEntity> =
            listOf(photo).filter { it.id in ids }

        override suspend fun updateUriString(id: Long, uriString: String) = Unit

        override suspend fun delete(entity: PhotoEntity) = Unit
    }

    private class FakeEditStore : EditStore {
        val presetsFlow = MutableStateFlow<List<UserPresetRecord>>(emptyList())
        val liveTetherFlow = MutableStateFlow<String?>(null)
        val records = mutableMapOf<Long, PhotoEditRecord>()
        val saves = mutableListOf<SavedEdit>()
        var activePresetId: String? = null
        var saveEntered: CompletableDeferred<Unit>? = null
        var saveGate: CompletableDeferred<Unit>? = null

        override suspend fun getEditForPhoto(photoId: Long): PhotoEditRecord? = records[photoId]

        override suspend fun saveEditForPhoto(
            photoId: Long,
            graph: EditGraph,
            previewCachePath: String?
        ) {
            saveEntered?.complete(Unit)
            saveGate?.await()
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

        override fun observeEditedPhotoMap(): Flow<Map<Long, PhotoEditRecord>> = flowOf(records.toMap())

        override fun observePresets(): Flow<List<UserPresetRecord>> = presetsFlow

        override suspend fun listPresets(): List<UserPresetRecord> = presetsFlow.value

        override suspend fun getPreset(id: String): UserPresetRecord? =
            presetsFlow.value.firstOrNull { it.id == id }

        override suspend fun savePreset(preset: UserPresetRecord) = Unit

        override suspend fun renamePreset(id: String, newName: String) = Unit

        override suspend fun deletePreset(id: String) = Unit

        override fun getLiveTetherPresetId(): String? = activePresetId

        override fun setLiveTetherPresetId(presetId: String?) {
            activePresetId = presetId
            liveTetherFlow.value = presetId
        }

        override fun observeLiveTetherPresetId(): Flow<String?> = liveTetherFlow
    }

    private data class SavedEdit(
        val photoId: Long,
        val graph: EditGraph,
        val previewPath: String?
    )

    /** Queues dispatched continuations so tests advance IO work explicitly. */
    private class ManualDispatcher : CoroutineDispatcher() {
        private val queued = ArrayDeque<Runnable>()

        val isEmpty: Boolean get() = queued.isEmpty()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queued.addLast(block)
        }

        fun runAll() {
            while (queued.isNotEmpty()) queued.removeFirst().run()
        }
    }

    private companion object {
        const val PHOTO_ID = 7L
        const val PRESET_A = "A"
        const val PRESET_B = "B"
    }
}
