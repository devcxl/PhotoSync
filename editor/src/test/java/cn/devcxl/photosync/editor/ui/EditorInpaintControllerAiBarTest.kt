package cn.devcxl.photosync.editor.ui

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

import android.app.Application
import android.content.Context
import android.os.Looper

import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.ContextThemeWrapper

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditParameterKey
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.InpaintBBox
import cn.devcxl.photosync.editor.domain.InpaintPatchRef
import cn.devcxl.photosync.editor.domain.InpaintPixelRect
import cn.devcxl.photosync.editor.domain.InpaintWorkRegion
import cn.devcxl.photosync.editor.domain.WarpDisplacementField
import cn.devcxl.photosync.editor.render.EditorSource
import cn.devcxl.photosync.editor.ui.gesture.CanvasTransform
import cn.devcxl.photosync.editor.ui.panels.AiInferenceBarController
import cn.devcxl.photosync.editor.ui.panels.InpaintBatchCommit
import cn.devcxl.photosync.editor.vision.MiGanFailureReason
import cn.devcxl.photosync.editor.vision.MiGanInpaintException

/**
 * Seam under test: the real [EditorInpaintController] wired to a real
 * [AiInferenceBarController]. Verifies that cancellation filters only the cancelled run's late
 * callbacks while a fresh failure with no active run is still visible and closeable.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class EditorInpaintControllerAiBarTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var application: Application
    private lateinit var scope: CoroutineScope
    private lateinit var barHost: RecordingBarHost
    private lateinit var bar: AiInferenceBarController
    private var cancelCount = 0
    private var controller: EditorInpaintController? = null

    @Before
    fun setUp() {
        application = RuntimeEnvironment.getApplication()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        barHost = RecordingBarHost()
        bar = AiInferenceBarController(barHost) { cancelCount++ }
    }

    @After
    fun tearDown() {
        controller?.release()
        scope.cancel()
        ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.dismiss()
    }

    @Test
    fun shouldShowFreshFailureAfterCancel_andIgnoreCancelledRunLateCallbacks() {
        val inpaint = controller()
        val runId = inpaint.onInpaintInferenceStarted()
        assertEquals(runId, bar.activeRunId)
        assertTrue(bar.isVisible)

        bar.onActionClicked()

        assertEquals(1, cancelCount)
        assertFalse(bar.isVisible)
        inpaint.onInpaintInferenceProgress(runId, 80)
        inpaint.onInpaintInferenceFinished(runId)
        inpaint.onInpaintFailed(runId, IllegalStateException("cancelled run late failure"))
        assertFalse(bar.isVisible)
        assertFalse(bar.isFailed)
        assertEquals(barHost.progressValue, 0)

        inpaint.onInpaintFailed(null, IllegalStateException("source size not ready"))

        val expectedFailure = application.getString(R.string.editor_inpaint_failed)
        assertTrue(bar.isVisible)
        assertTrue(bar.isFailed)
        assertEquals(expectedFailure, barHost.labelText.toString())
        assertEquals(0, bar.progress)
        assertEquals(0, barHost.progressValue)
        assertTrue(barHost.failedState)

        inpaint.onInpaintFailed(runId, IllegalArgumentException("late old callback"))
        inpaint.onInpaintInferenceProgress(runId, 100)
        inpaint.onInpaintInferenceFinished(runId)

        assertTrue(bar.isVisible)
        assertTrue(bar.isFailed)
        assertEquals(expectedFailure, barHost.labelText.toString())
        assertEquals(0, barHost.progressValue)

        bar.onActionClicked()

        assertEquals(1, cancelCount)
        assertFalse(bar.isVisible)
        assertFalse(bar.isFailed)
        assertFalse(barHost.barVisible)
    }

    @Test
    fun shouldIsolateNewRunFromOldInpaintCallbacks_afterCancelThenNewRun() {
        val inpaint = controller()
        val runA = inpaint.onInpaintInferenceStarted()
        bar.onActionClicked()
        assertEquals(1, cancelCount)

        val runB = bar.show("MODNet subject", initialProgress = 20)
        inpaint.onInpaintInferenceProgress(runA, 90)
        inpaint.onInpaintInferenceFinished(runA)
        inpaint.onInpaintFailed(runA, IllegalStateException("late A failure"))

        assertTrue(bar.isVisible)
        assertTrue(bar.isRunning)
        assertFalse(bar.isFailed)
        assertEquals(runB, bar.activeRunId)
        assertEquals("MODNet subject", barHost.labelText.toString())
        assertEquals(20, bar.progress)
        assertEquals(20, barHost.progressValue)
        assertTrue(barHost.barVisible)

        bar.dismiss(runB)
        assertFalse(bar.isVisible)
        assertFalse(barHost.barVisible)
    }

    @Test
    fun shouldIgnoreStaleFailureWithoutToastOrPrompt_andKeepNewRun() {
        val inpaint = controller()
        val runA = inpaint.onInpaintInferenceStarted()
        bar.onActionClicked()
        val runB = bar.show("run B", initialProgress = 20)
        ShadowToast.reset()
        ShadowDialog.reset()

        inpaint.onInpaintFailed(runA, IllegalStateException("late failure"))
        assertNull(ShadowToast.getLatestToast())
        assertTrue(bar.isVisible)
        assertTrue(bar.isRunning)
        assertEquals(runB, bar.activeRunId)

        inpaint.onInpaintFailed(
            runA,
            MiGanInpaintException(MiGanFailureReason.MODEL_MISSING, "missing")
        )
        assertNull(ShadowToast.getLatestToast())
        assertNull(ShadowDialog.getLatestDialog())
        assertTrue(bar.isVisible)
        assertTrue(bar.isRunning)
        assertEquals(runB, bar.activeRunId)

        inpaint.onInpaintFailed(runB, IllegalStateException("current failure"))

        assertTrue(bar.isFailed)
        assertEquals(runB, bar.activeRunId)
        assertEquals(
            application.getString(R.string.editor_inpaint_failed),
            ShadowToast.getTextOfLatestToast()
        )
        assertNotNull(ShadowToast.getLatestToast())
    }

    @Test
    fun shouldNotCommitGraphWhenNewRunStartsInsideParameterGuard() {
        val undo = EditorUndoController(EditGraph())
        val committedGraphs = mutableListOf<EditGraph>()
        val patchesApplied = mutableListOf<Unit>()
        val inpaint = controller(
            undoController = undo,
            onGraphCommitted = { graph, _ -> committedGraphs += graph },
            onPatchesApplied = { patchesApplied += Unit }
        )
        val runA = inpaint.onInpaintInferenceStarted()
        val commit = batchCommit()
        val region = InpaintWorkRegion(0, 0, 100, 100, 100, 100)
        undo.parameterGuard = { _, _ ->
            bar.show("run B", initialProgress = 20)
            true
        }

        var caught: Throwable? = null
        try {
            inpaint.commitBatch(runA, commit, region)
        } catch (cancelled: CancellationException) {
            caught = cancelled
        }

        assertTrue(caught is CancellationException)
        assertTrue(undo.currentGraph.inpaint.isEmpty())
        assertEquals(0, undo.undoDepth)
        assertTrue(committedGraphs.isEmpty())
        assertTrue(patchesApplied.isEmpty())
        val runB = checkNotNull(bar.activeRunId)

        undo.parameterGuard = null
        inpaint.commitBatch(runB, commit, region)

        assertEquals(1, undo.currentGraph.inpaint.size)
        assertEquals(1, undo.undoDepth)
        assertEquals(1, committedGraphs.size)
        assertEquals(1, patchesApplied.size)
    }

    @Test
    fun shouldRollbackUndoSnapshotWhenNewRunStartsInsideStepPushed() {
        val undo = EditorUndoController(EditGraph())
        val committedGraphs = mutableListOf<EditGraph>()
        val patchesApplied = mutableListOf<Unit>()
        val inpaint = controller(
            undoController = undo,
            onGraphCommitted = { graph, _ -> committedGraphs += graph },
            onPatchesApplied = { patchesApplied += Unit }
        )
        val runA = inpaint.onInpaintInferenceStarted()
        val commit = batchCommit()
        val region = InpaintWorkRegion(0, 0, 100, 100, 100, 100)
        undo.onStepPushed = {
            undo.onStepPushed = null
            bar.show("run B", initialProgress = 20)
        }

        var caught: Throwable? = null
        try {
            inpaint.commitBatch(runA, commit, region)
        } catch (cancelled: CancellationException) {
            caught = cancelled
        }

        assertTrue(caught is CancellationException)
        assertTrue(undo.currentGraph.inpaint.isEmpty())
        assertEquals(0, undo.undoDepth)
        assertTrue(committedGraphs.isEmpty())
        assertTrue(patchesApplied.isEmpty())
        val runB = checkNotNull(bar.activeRunId)

        inpaint.commitBatch(runB, commit, region)

        assertEquals(1, undo.currentGraph.inpaint.size)
        assertEquals(1, undo.undoDepth)
        assertEquals(1, committedGraphs.size)
        assertEquals(1, patchesApplied.size)
    }

    @Test
    fun shouldIgnoreRemainingCoverageForStaleRunAndNotifyCurrentRun() {
        val inpaint = controller()
        val runA = inpaint.onInpaintInferenceStarted()
        bar.onActionClicked()
        val runB = bar.show("run B", initialProgress = 20)
        val notified = mutableListOf<List<InpaintPixelRect>>()
        val region = InpaintWorkRegion(0, 0, 100, 100, 100, 100)

        inpaint.notifyRemainingCoverage(runA, emptyList(), region) { notified += it }
        assertTrue(notified.isEmpty())

        inpaint.notifyRemainingCoverage(runB, emptyList(), region) { notified += it }
        assertEquals(1, notified.size)
    }

    @Test
    fun shouldNotCommitStaleBatchOrModifyGraph_andAllowCurrentRunToCommit() {
        val undo = EditorUndoController(EditGraph())
        val committedGraphs = mutableListOf<EditGraph>()
        val patchesApplied = mutableListOf<Unit>()
        val inpaint = controller(
            undoController = undo,
            onGraphCommitted = { graph, _ -> committedGraphs += graph },
            onPatchesApplied = { patchesApplied += Unit }
        )
        val runA = inpaint.onInpaintInferenceStarted()
        bar.onActionClicked()
        assertEquals(1, cancelCount)
        val runB = bar.show("run B", initialProgress = 20)
        val commit = batchCommit()
        val region = InpaintWorkRegion(0, 0, 100, 100, 100, 100)

        var caught: Throwable? = null
        try {
            inpaint.commitBatch(runA, commit, region)
        } catch (cancelled: CancellationException) {
            caught = cancelled
        }

        assertTrue(caught is CancellationException)
        assertTrue(undo.currentGraph.inpaint.isEmpty())
        assertTrue(committedGraphs.isEmpty())
        assertTrue(patchesApplied.isEmpty())

        inpaint.commitBatch(runB, commit, region)

        assertEquals(1, undo.currentGraph.inpaint.size)
        assertEquals(1, committedGraphs.size)
        assertEquals(1, patchesApplied.size)
    }

    @Test
    fun shouldKeepShowAndCancelNonBlocking_duringProbeRead_andDropStalePrompt() {
        val inpaint = controller()
        val runA = inpaint.onInpaintInferenceStarted()
        ShadowDialog.reset()
        val readEntered = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        inpaint.beforeInstallStateReadHook = {
            readEntered.countDown()
            releaseRead.await(5, TimeUnit.SECONDS)
        }
        val failureThread = Thread {
            inpaint.onInpaintFailed(
                runA,
                MiGanInpaintException(MiGanFailureReason.MODEL_MISSING, "missing")
            )
        }
        val runBRef = AtomicReference<Long?>()
        val showThread = Thread { runBRef.set(bar.show("run B", initialProgress = 20)) }
        val cancelThread = Thread { bar.cancel() }
        try {
            failureThread.start()
            assertTrue(readEntered.await(5, TimeUnit.SECONDS))

            val showStart = System.nanoTime()
            showThread.start()
            showThread.join(2_000)
            val showElapsedMs = (System.nanoTime() - showStart) / 1_000_000L
            assertFalse("show must not wait for probe read", showThread.isAlive)
            assertTrue("show took ${showElapsedMs}ms", showElapsedMs < 2_000L)
            val runB = checkNotNull(runBRef.get())
            assertEquals(runB, bar.activeRunId)

            val cancelStart = System.nanoTime()
            cancelThread.start()
            cancelThread.join(2_000)
            val cancelElapsedMs = (System.nanoTime() - cancelStart) / 1_000_000L
            assertFalse("cancel must not wait for probe read", cancelThread.isAlive)
            assertTrue("cancel took ${cancelElapsedMs}ms", cancelElapsedMs < 2_000L)
            assertFalse(bar.isVisible)
        } finally {
            releaseRead.countDown()
            failureThread.join(5_000)
            showThread.join(5_000)
            cancelThread.join(5_000)
        }
        assertFalse(failureThread.isAlive)
        assertNull(ShadowDialog.getLatestDialog())
    }

    @Test
    fun shouldKeepShowAndCancelNonBlocking_duringPromptHook_andDropStalePrompt() {
        val inpaint = controller()
        val runA = inpaint.onInpaintInferenceStarted()
        ShadowDialog.reset()
        val promptEntered = CountDownLatch(1)
        val releasePrompt = CountDownLatch(1)
        inpaint.beforeInstallPromptShowHook = {
            promptEntered.countDown()
            releasePrompt.await(5, TimeUnit.SECONDS)
        }
        val failureThread = Thread {
            inpaint.onInpaintFailed(
                runA,
                MiGanInpaintException(MiGanFailureReason.MODEL_MISSING, "missing")
            )
        }
        val runBRef = AtomicReference<Long?>()
        val showThread = Thread { runBRef.set(bar.show("run B", initialProgress = 20)) }
        val cancelThread = Thread { bar.cancel() }
        try {
            failureThread.start()
            assertTrue(promptEntered.await(5, TimeUnit.SECONDS))

            val showStart = System.nanoTime()
            showThread.start()
            showThread.join(2_000)
            val showElapsedMs = (System.nanoTime() - showStart) / 1_000_000L
            assertFalse("show must not wait for the prompt", showThread.isAlive)
            assertTrue("show took ${showElapsedMs}ms", showElapsedMs < 2_000L)

            val cancelStart = System.nanoTime()
            cancelThread.start()
            cancelThread.join(2_000)
            val cancelElapsedMs = (System.nanoTime() - cancelStart) / 1_000_000L
            assertFalse("cancel must not wait for the prompt", cancelThread.isAlive)
            assertTrue("cancel took ${cancelElapsedMs}ms", cancelElapsedMs < 2_000L)
            assertFalse(bar.isVisible)
        } finally {
            releasePrompt.countDown()
            failureThread.join(5_000)
            showThread.join(5_000)
            cancelThread.join(5_000)
        }
        assertFalse(failureThread.isAlive)
        assertNull(ShadowDialog.getLatestDialog())
    }

    @Test
    fun shouldShowInstallPrompt_andCommitFailure_whenCurrentRunIsMissingModel() {
        val themed = ContextThemeWrapper(application, androidx.appcompat.R.style.Theme_AppCompat)
        val inpaint = controller(context = themed)
        val runA = inpaint.onInpaintInferenceStarted()
        ShadowDialog.reset()

        inpaint.onInpaintFailed(
            runA,
            MiGanInpaintException(MiGanFailureReason.MODEL_MISSING, "missing")
        )

        assertTrue(bar.isVisible)
        assertTrue(bar.isFailed)
        assertEquals(runA, bar.activeRunId)
        assertEquals(application.getString(R.string.editor_inpaint_failed), barHost.labelText.toString())
        assertNotNull(ShadowDialog.getLatestDialog())
    }

    @Test
    fun shouldIgnoreOldInstallPromptDownloadCallback_whenNewRunStarts() {
        val themed = ContextThemeWrapper(application, androidx.appcompat.R.style.Theme_AppCompat)
        val inpaint = controller(context = themed)
        val runA = inpaint.onInpaintInferenceStarted()
        ShadowDialog.reset()
        inpaint.onInpaintFailed(
            runA,
            MiGanInpaintException(MiGanFailureReason.MODEL_MISSING, "missing")
        )
        val dialog = checkNotNull(ShadowDialog.getLatestDialog()) as AlertDialog
        val runB = bar.show("run B", initialProgress = 20)

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(bar.isVisible)
        assertTrue(bar.isRunning)
        assertFalse(bar.isFailed)
        assertEquals(runB, bar.activeRunId)
        assertEquals("run B", barHost.labelText.toString())
        assertEquals(20, bar.progress)
        assertEquals(20, barHost.progressValue)
    }

    @Test
    fun shouldIgnoreOldInstallPromptImportCallback_whenNewRunStarts() {
        val themed = ContextThemeWrapper(application, androidx.appcompat.R.style.Theme_AppCompat)
        val importRequests = AtomicInteger(0)
        val inpaint = controller(
            context = themed,
            onImportRequested = { _ -> importRequests.incrementAndGet() }
        )
        val runA = inpaint.onInpaintInferenceStarted()
        ShadowDialog.reset()
        inpaint.onInpaintFailed(
            runA,
            MiGanInpaintException(MiGanFailureReason.MODEL_MISSING, "missing")
        )
        val dialog = checkNotNull(ShadowDialog.getLatestDialog()) as AlertDialog
        val runB = bar.show("run B", initialProgress = 20)

        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(0, importRequests.get())
        assertTrue(bar.isVisible)
        assertTrue(bar.isRunning)
        assertFalse(bar.isFailed)
        assertEquals(runB, bar.activeRunId)
        assertEquals("run B", barHost.labelText.toString())
        assertEquals(20, bar.progress)
        assertEquals(20, barHost.progressValue)
    }

    @Test
    fun shouldIgnoreDelayedImportStreamFromOldPrompt_whenNewRunStarts() {
        val themed = ContextThemeWrapper(application, androidx.appcompat.R.style.Theme_AppCompat)
        val importRequests = AtomicInteger(0)
        val importCallback = AtomicReference<((InputStream) -> Unit)?>()
        val inpaint = controller(
            context = themed,
            onImportRequested = { onResult ->
                importRequests.incrementAndGet()
                importCallback.set(onResult)
            }
        )
        val runA = inpaint.onInpaintInferenceStarted()
        ShadowDialog.reset()
        inpaint.onInpaintFailed(
            runA,
            MiGanInpaintException(MiGanFailureReason.MODEL_MISSING, "missing")
        )
        val dialog = checkNotNull(ShadowDialog.getLatestDialog()) as AlertDialog
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, importRequests.get())

        val runB = bar.show("run B", initialProgress = 25)
        checkNotNull(importCallback.get()).invoke(ByteArrayInputStream(ByteArray(16)))

        assertTrue(bar.isVisible)
        assertTrue(bar.isRunning)
        assertFalse(bar.isFailed)
        assertEquals(runB, bar.activeRunId)
        assertEquals("run B", barHost.labelText.toString())
        assertEquals(25, bar.progress)
        assertEquals(25, barHost.progressValue)
    }

    private fun batchCommit(): InpaintBatchCommit = InpaintBatchCommit(
        batchIndex = 0,
        totalBatches = 1,
        tiles = emptyList(),
        patches = listOf(
            InpaintPatchRef(
                bbox = InpaintBBox(0.1f, 0.1f, 0.2f, 0.2f),
                patchRelPath = "edits/1/patch.png",
                maskRelPath = "edits/1/mask.png",
                sha256 = "deadbeef"
            )
        ),
        averageTileMs = 10L
    )

    private fun controller(
        undoController: EditorUndoController = EditorUndoController(EditGraph()),
        onGraphCommitted: (EditGraph, EditParameterKey) -> Unit = { _, _ -> },
        onPatchesApplied: () -> Unit = {},
        context: Context = application,
        onImportRequested: ((InputStream) -> Unit) -> Unit = { _ -> }
    ): EditorInpaintController {
        val created = EditorInpaintController(
            context = context,
            filesDir = temporaryFolder.newFolder(),
            photoId = 1L,
            sourcePath = "photo.jpg",
            isRaw = false,
            undoController = undoController,
            inferenceBar = bar,
            scope = scope,
            sourceProvider = { null },
            warpFieldProvider = { null as WarpDisplacementField? },
            onCanvasTransform = { _: CanvasTransform -> },
            onGraphCommitted = onGraphCommitted,
            onPatchesApplied = onPatchesApplied,
            onImportRequested = onImportRequested,
            onConfirmRequested = {}
        )
        controller = created
        return created
    }

    private class RecordingBarHost : AiInferenceBarController.Host {
        var barVisible = false
        var labelText: CharSequence = ""
        var progressValue = -1
        var failedState = false

        override fun setVisible(visible: Boolean) {
            barVisible = visible
        }

        override fun setLabel(label: CharSequence) {
            labelText = label
        }

        override fun setProgress(percent: Int) {
            progressValue = percent
        }

        override fun setFailed(failed: Boolean) {
            failedState = failed
        }
    }
}
