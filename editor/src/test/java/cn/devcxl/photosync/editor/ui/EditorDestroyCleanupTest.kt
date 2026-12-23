package cn.devcxl.photosync.editor.ui

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.TimeUnit

import android.app.Application
import android.net.Uri
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View

import androidx.activity.ComponentActivity
import androidx.appcompat.view.ContextThemeWrapper

import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.contract.EditorHostRegistry
import cn.devcxl.photosync.editor.contract.ExifTagWriter
import cn.devcxl.photosync.editor.contract.GallerySink
import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.domain.BaseLook
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.storage.LiquifyMeshStore
import cn.devcxl.photosync.editor.domain.LiquifySession
import cn.devcxl.photosync.editor.export.BakeResult
import cn.devcxl.photosync.editor.ui.gesture.EditorGroup
import cn.devcxl.photosync.editor.ui.gesture.EditorTool
import cn.devcxl.photosync.editor.ui.workspace.EditorModalKind
import cn.devcxl.photosync.editor.ui.workspace.EditorModalRequest
import cn.devcxl.photosync.editor.ui.workspace.EditorStatusScheduledTask
import cn.devcxl.photosync.editor.ui.workspace.EditorStatusScheduler
import cn.devcxl.photosync.editor.ui.workspace.EditorStatusSlot
import cn.devcxl.photosync.editor.ui.workspace.EditorStatusSlotContent
import cn.devcxl.photosync.editor.ui.workspace.EditorWorkspaceController
import cn.devcxl.photosync.editor.ui.workspace.EditorWorkspaceHost
import cn.devcxl.photosync.editor.ui.workspace.EditorWorkspaceLayout

/**
 * Seam under test: real editor layout + [EditorWorkspaceController] + [EditorStatusSlot] +
 * [EditorExportCoordinator] + [EditorSaveCoordinator] + [EditorModelImportLauncher] with fake
 * hosts, schedulers, sinks and temporary files. No GL renderer, MediaPipe/ONNX session or database
 * is started.
 *
 * Covers ticket #80: real destruction cancels async work, resets buttons/spinners/locks, cancels
 * delayed handlers, cleans unpublished export/save outputs, ignores late callbacks, is idempotent,
 * while declared configuration/window changes keep in-flight work and UI state untouched.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi")
class EditorDestroyCleanupTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var application: Application
    private lateinit var binding: ActivityEditorBinding
    private lateinit var editLock: EditorEditLock
    private lateinit var scheduler: FakeScheduler
    private lateinit var statusSlot: EditorStatusSlot
    private lateinit var host: RecordingHost
    private lateinit var controller: EditorWorkspaceController

    @Before
    fun setUp() {
        application = RuntimeEnvironment.getApplication()
        val context = ContextThemeWrapper(
            application,
            androidx.appcompat.R.style.Theme_AppCompat_NoActionBar
        )
        binding = ActivityEditorBinding.inflate(LayoutInflater.from(context))
        editLock = EditorEditLock()
        scheduler = FakeScheduler()
        statusSlot = EditorStatusSlot(binding, scheduler)
        host = RecordingHost()
        controller = EditorWorkspaceController(
            binding = binding,
            host = host,
            statusSlot = statusSlot,
            editLock = editLock,
            modalPresenter = RecordingModalPresenter()
        )
    }

    @After
    fun tearDown() {
        ShadowLooper.idleMainLooper()
    }

    @Test
    fun shouldCancelTimersResetLockSpinnerAndIgnoreLateCallbacks_whenWorkspaceReleased() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)
        controller.recordSyncedPhoto()
        controller.showFeedback(R.string.editor_export_done)
        controller.setExporting(true)
        assertTrue(scheduler.tasks.isNotEmpty())

        assertTrue(controller.isExporting)
        assertTrue(editLock.isLocked)
        assertEquals(View.VISIBLE, binding.btnExportSpinner.visibility)
        assertFalse(binding.btnExport.isEnabled)
        assertEquals(EditorStatusSlotContent.PROGRESS, statusSlot.content)
        assertTrue(binding.cropOverlayView.editLocked)

        controller.release()
        controller.release()

        assertTrue(controller.isReleased)
        assertTrue(statusSlot.isReleased)
        assertEquals(1, host.editorDestroyedCount)
        assertFalse(controller.isExporting)
        assertFalse(editLock.isLocked)
        assertEquals(View.GONE, binding.btnExportSpinner.visibility)
        assertTrue(binding.btnExport.isEnabled)
        assertNotNull(binding.btnExport.drawable)
        assertEquals(View.GONE, binding.btnDoneSpinner.visibility)
        assertTrue(binding.btnDone.isEnabled)
        assertFalse(binding.cropOverlayView.editLocked)
        assertEquals(EditorStatusSlotContent.NONE, statusSlot.content)
        assertNull(statusSlot.displayedText)
        assertEquals(View.GONE, binding.editorStatusSlotText.visibility)
        assertTrue("pending feedback timeout must be cancelled", scheduler.tasks.all { it.cancelled })

        val scheduled = scheduler.tasks.toList()
        scheduled.forEach { it.action() }
        ShadowLooper.idleMainLooper()

        // Every late callback after destruction is ignored and cannot rewrite UI or state.
        controller.setExporting(true)
        controller.showFeedback("late")
        controller.recordSyncedPhoto()
        controller.setComparing(true)
        controller.selectCategory(EditorGroup.COLOR)
        controller.selectTool(EditorTool.HSL)
        controller.updateCategoryModifiedStates(mapOf(EditorGroup.AI to true))
        controller.toggleDrawer()
        controller.requestModal(EditorModalRequest.CloudConsent(onAccept = {}))
        controller.onCanvasTransformChanged(
            cn.devcxl.photosync.editor.ui.gesture.CanvasTransform()
        )
        binding.btnExport.performClick()
        binding.btnUndo.performClick()
        val compareEvent = MotionEvent.obtain(
            SystemClock.uptimeMillis(),
            SystemClock.uptimeMillis(),
            MotionEvent.ACTION_DOWN,
            10f,
            10f,
            0
        )
        try {
            binding.btnCompare.dispatchTouchEvent(compareEvent)
        } finally {
            compareEvent.recycle()
        }

        assertFalse(controller.isExporting)
        assertFalse(editLock.isLocked)
        assertEquals(EditorStatusSlotContent.NONE, statusSlot.content)
        assertEquals(0, statusSlot.syncedPhotoCount)
        assertEquals(0, host.exportRequests)
        assertEquals(0, host.undoRequests)
        assertEquals(EditorGroup.TONE, controller.selectedGroup)
        assertEquals(EditorTool.EXPOSURE, controller.selectedTool)
        assertFalse(controller.isDrawerExpanded)
        assertFalse(controller.isModalActive)
        assertEquals(View.GONE, binding.btnExportSpinner.visibility)
        assertEquals(View.GONE, binding.editorStatusSlotText.visibility)
    }

    @Test
    fun shouldKeepTasksTimersAndChrome_whenConfigurationOrWindowChanges() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)
        val bar = controller.createAiInferenceBar { }
        controller.showFeedback(R.string.editor_export_done)
        controller.setExporting(true)
        controller.recordSyncedPhoto()
        val barRun = bar.show("MODNet", initialProgress = 25)
        assertTrue(controller.requestModal(EditorModalRequest.CloudConsent(onAccept = {})))
        val activeTimer = scheduler.tasks.singleOrNull()
        assertNotNull("feedback/chip timer should be scheduled before change", activeTimer)
        assertFalse(activeTimer!!.cancelled)

        controller.updateWindowMetrics(1024f, 640f)
        controller.onConfigurationChanged()
        ShadowLooper.idleMainLooper()

        assertFalse(controller.isReleased)
        assertTrue(controller.isExporting)
        assertTrue(editLock.isLocked)
        assertEquals(View.VISIBLE, binding.btnExportSpinner.visibility)
        assertFalse(binding.btnExport.isEnabled)
        assertEquals(EditorStatusSlotContent.PROGRESS, statusSlot.content)
        assertEquals(1, statusSlot.syncedPhotoCount)
        assertTrue(bar.isVisible)
        assertEquals(barRun, bar.activeRunId)
        assertEquals(25, bar.progress)
        assertTrue(controller.isModalActive)
        assertEquals(EditorModalKind.CLOUD_CONSENT, controller.activeModalKind)
        assertEquals(View.VISIBLE, binding.editorModalScrim.visibility)
        assertFalse("configuration change must not cancel timers", activeTimer.cancelled)
        assertEquals(0, host.editorDestroyedCount)
        assertTrue(host.exportRequests == 0)

        controller.release()
        assertTrue(controller.isReleased)
        assertEquals(1, host.editorDestroyedCount)
    }

    @Test
    fun shouldCancelExportJobResetLockAndCleanPendingOutput_whenReleased_andIgnoreLateBake() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)
        val originalSink = EditorHostRegistry.gallerySink
        val sink = PendingTrackingSink()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var continuation: Continuation<BakeResult>? = null
        val changed = mutableListOf<Boolean>()
        val finished = mutableListOf<Boolean>()
        val coordinator = EditorExportCoordinator(
            context = binding.root.context,
            scope = scope,
            filesDir = temporaryFolder.newFolder("export-destroy"),
            onExportingChanged = { exporting ->
                changed += exporting
                controller.setExporting(exporting)
            },
            onFinished = { finished += it },
            feedback = statusSlot,
            bake = { _, _ ->
                suspendCoroutine<BakeResult> { continuation = it }
            }
        )
        try {
            EditorHostRegistry.gallerySink = sink
            sink.pending = true
            coordinator.export("source.jpg", 1L, isRaw = false, graph = EditGraph())
            assertTrue(coordinator.isExporting)
            assertTrue(controller.isExporting)
            assertTrue(editLock.isLocked)
            assertTrue(sink.pending)
            assertNotNull(continuation)

            coordinator.release()
            coordinator.release()

            assertTrue(coordinator.isReleased)
            assertFalse(coordinator.isExporting)
            assertFalse(controller.isExporting)
            assertFalse(editLock.isLocked)
            assertEquals(View.GONE, binding.btnExportSpinner.visibility)
            assertTrue(binding.btnExport.isEnabled)
            assertEquals(listOf(true, false), changed)
            assertTrue(finished.isEmpty())
            assertEquals("pending export output must be cleaned exactly once", 1, sink.cleanupCalls)
            assertFalse(sink.pending)
            assertEquals(EditorStatusSlotContent.NONE, statusSlot.content)
            assertNull(statusSlot.displayedText)

            // A bake that cannot be interrupted finishes late: no UI, state or feedback changes.
            continuation!!.resume(BakeResult.Success(null, 10, 10, "late.jpg"))

            assertFalse(coordinator.isExporting)
            assertFalse(controller.isExporting)
            assertEquals(listOf(true, false), changed)
            assertTrue(finished.isEmpty())
            assertEquals(1, sink.cleanupCalls)
            assertEquals(EditorStatusSlotContent.NONE, statusSlot.content)
        } finally {
            EditorHostRegistry.gallerySink = originalSink
            scope.cancel()
        }
    }

    @Test
    fun shouldDeleteUnpublishedPreviewAndSkipCommit_whenSaveReleasedBeforeOrDuringPersist() {
        val root = Files.createTempDirectory("editor-save-destroy").toFile()
        try {
            val meshStore = LiquifyMeshStore(root)
            val store = RecordingEditStore()
            var renderCount = 0
            lateinit var coordinator: EditorSaveCoordinator
            val oldPreview = File(root, "preview_old.jpg").apply { writeText("old") }
            coordinator = EditorSaveCoordinator(
                photoId = SAVE_TEST_PHOTO_ID,
                meshStore = meshStore,
                previewRenderer = store.previewRenderer { _, _, _ ->
                    renderCount++
                    oldPreview.writeText("new")
                    oldPreview.absolutePath
                },
                editStore = { store }
            )
            val snapshot = coordinator.captureSnapshot(
                graph = toneGraph(),
                liquify = LiquifySession(meshStore::read),
                portrait = null,
                hasSource = true
            )

            coordinator.release()
            coordinator.release()

            var cancelled = false
            try {
                runBlocking { coordinator.persist(snapshot) }
            } catch (error: CancellationException) {
                cancelled = true
            }
            assertTrue("persist after release must cancel", cancelled)
            assertEquals(0, renderCount)
            assertTrue("nothing may be committed after destroy", store.commits.isEmpty())
            assertTrue("no preview may be written after destroy", oldPreview.isFile)

            // Destruction that lands while the preview is being rendered removes the orphan.
            val duringRenderStore = RecordingEditStore()
            val previewFile = File(root, "preview_during_render.jpg")
            val duringScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            lateinit var duringCoordinator: EditorSaveCoordinator
            val renderStarted = CompletableDeferred<Unit>()
            val releaseRender = CompletableDeferred<Unit>()
            duringCoordinator = EditorSaveCoordinator(
                photoId = SAVE_TEST_PHOTO_ID,
                meshStore = LiquifyMeshStore(root),
                previewRenderer = duringRenderStore.previewRenderer { _, _, _ ->
                    previewFile.writeText("jpeg")
                    renderStarted.complete(Unit)
                    runBlocking { withTimeout(5_000) { releaseRender.await() } }
                    previewFile.absolutePath
                },
                editStore = { duringRenderStore }
            )
            val duringSnapshot = duringCoordinator.captureSnapshot(
                graph = toneGraph(),
                liquify = LiquifySession(LiquifyMeshStore(root)::read),
                portrait = null,
                hasSource = true
            )
            val job = duringScope.launchPersist(duringCoordinator, duringSnapshot)
            runBlocking { withTimeout(5_000) { renderStarted.await() } }
            duringCoordinator.release()
            releaseRender.complete(Unit)
            runBlocking {
                withTimeout(5_000) {
                    while (job.isActive) {
                        delay(5)
                    }
                    job.join()
                }
            }

            assertTrue("cancelled save job must finish", job.isCompleted)
            assertFalse("unpublished preview must be deleted", previewFile.exists())
            assertTrue("cancelled save must not commit", duringRenderStore.commits.isEmpty())
            duringScope.cancel()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun shouldCancelPendingImportAndIgnoreLaterPickerResult_whenLauncherReleased() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).create().get()
        val launcher = EditorModelImportLauncher(activity) { error("stream must not open") }
        var cancelled = 0
        var imported = 0
        launcher.launch(
            importer = { imported++ },
            onCancelled = { cancelled++ }
        )

        launcher.release()
        launcher.release()

        assertEquals(1, cancelled)
        launcher.launch(
            importer = { imported++ },
            onCancelled = { cancelled++ }
        )
        assertEquals(2, cancelled)
        assertEquals(0, imported)
    }

    private fun CoroutineScope.launchPersist(
        coordinator: EditorSaveCoordinator,
        snapshot: EditorSaveSnapshot
    ): Job = launch {
        try {
            coordinator.persist(snapshot)
        } catch (_: CancellationException) {
            // Expected teardown cancellation.
        }
    }

    private class FakeScheduler : EditorStatusScheduler {
        class Task(
            val delayMs: Long,
            val action: () -> Unit
        ) : EditorStatusScheduledTask {
            var cancelled: Boolean = false
                private set

            override fun cancel() {
                cancelled = true
            }
        }

        val tasks = mutableListOf<Task>()

        override fun schedule(delayMs: Long, action: () -> Unit): EditorStatusScheduledTask =
            Task(delayMs, action).also { tasks += it }
    }

    private class RecordingHost : EditorWorkspaceHost {
        var editorDestroyedCount = 0
        var exportRequests = 0
        var undoRequests = 0
        val categorySelections = mutableListOf<Pair<EditorGroup, EditorTool>>()
        val toolSelections = mutableListOf<EditorTool>()

        override fun applyWorkspaceLayout(layout: EditorWorkspaceLayout) = Unit

        override fun onCategorySelected(group: EditorGroup, tool: EditorTool) {
            categorySelections += group to tool
        }

        override fun onToolSelected(tool: EditorTool) {
            toolSelections += tool
        }

        override fun onDrawerExpandedChanged(expanded: Boolean) = Unit

        override fun onUndoRequested() {
            undoRequests++
        }

        override fun onRedoRequested() = Unit

        override fun onCompareChanged(comparing: Boolean) = Unit

        override fun onBaseLookSelected(baseLook: BaseLook) = Unit

        override fun onSaveAndFinishRequested() = Unit

        override fun onExportRequested() {
            exportRequests++
        }

        override fun launchModelImport(importer: (InputStream) -> Unit) = Unit

        override fun onEditorDestroyed() {
            editorDestroyedCount++
        }
    }

    private class RecordingModalPresenter : cn.devcxl.photosync.editor.ui.workspace.EditorModalPresenter {
        override fun show(
            request: EditorModalRequest,
            onDismissed: () -> Unit
        ): cn.devcxl.photosync.editor.ui.workspace.EditorModalHandle =
            object : cn.devcxl.photosync.editor.ui.workspace.EditorModalHandle {
                override fun dismiss() = onDismissed()
            }
    }

    private class PendingTrackingSink : GallerySink {
        var pending = false
        var cleanupCalls = 0

        override fun save(
            displayName: String,
            mime: String,
            write: (OutputStream) -> Unit,
            writeExif: ((ExifTagWriter) -> Unit)?
        ): Uri? {
            pending = true
            return null
        }

        override fun cleanupPendingWrites() {
            cleanupCalls++
            pending = false
        }
    }
}
