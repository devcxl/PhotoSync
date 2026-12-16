package cn.devcxl.photosync.editor.ui

import android.app.Application

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditParameterKey
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.WarpDisplacementField
import cn.devcxl.photosync.editor.render.EditorSource
import cn.devcxl.photosync.editor.ui.gesture.CanvasTransform
import cn.devcxl.photosync.editor.ui.panels.AiInferenceBarController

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

    private fun controller(): EditorInpaintController {
        val created = EditorInpaintController(
            context = application,
            filesDir = temporaryFolder.newFolder(),
            photoId = 1L,
            sourcePath = "photo.jpg",
            isRaw = false,
            undoController = EditorUndoController(EditGraph()),
            inferenceBar = bar,
            scope = scope,
            sourceProvider = { null },
            warpFieldProvider = { null as WarpDisplacementField? },
            onCanvasTransform = { _: CanvasTransform -> },
            onGraphCommitted = { _: EditGraph, _: EditParameterKey -> },
            onPatchesApplied = {},
            onImportRequested = {},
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
