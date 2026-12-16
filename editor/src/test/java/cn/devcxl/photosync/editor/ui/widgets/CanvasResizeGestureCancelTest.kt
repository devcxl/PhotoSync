package cn.devcxl.photosync.editor.ui.widgets

import java.io.File
import java.util.concurrent.TimeUnit

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

import android.os.SystemClock
import android.view.LayoutInflater
import android.view.MotionEvent
import androidx.appcompat.view.ContextThemeWrapper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.domain.CropRect
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.LiquifyBrushSettings
import cn.devcxl.photosync.editor.domain.LiquifyMeshStore
import cn.devcxl.photosync.editor.domain.LiquifySession
import cn.devcxl.photosync.editor.render.CanvasLetterbox
import cn.devcxl.photosync.editor.render.CanvasRect
import cn.devcxl.photosync.editor.render.EditorGlRenderer
import cn.devcxl.photosync.editor.settings.InpaintQualityMode
import cn.devcxl.photosync.editor.ui.EditorCanvasRedrawGate
import cn.devcxl.photosync.editor.ui.EditorGestureFactory
import cn.devcxl.photosync.editor.ui.EditorGestureHost
import cn.devcxl.photosync.editor.ui.EditorHistoryCoordinator
import cn.devcxl.photosync.editor.ui.EditorPortraitHost
import cn.devcxl.photosync.editor.ui.LiquifyGestures
import cn.devcxl.photosync.editor.ui.LiquifyStrokeProjection
import cn.devcxl.photosync.editor.ui.gesture.CanvasTransform
import cn.devcxl.photosync.editor.ui.gesture.EditorGroup
import cn.devcxl.photosync.editor.ui.gesture.EditorTool
import cn.devcxl.photosync.editor.ui.workspace.EditorStatusSlot
import cn.devcxl.photosync.editor.ui.workspace.EditorStatusSlotContent
import cn.devcxl.photosync.editor.ui.panels.InpaintBrushController
import cn.devcxl.photosync.editor.vision.DeviceMemoryTier

/**
 * Seam under test: safe cancellation of every canvas gesture on resize, with second-finger
 * preemption equivalence. Handles stop at their last applied value, uncommitted liquify/inpaint
 * strokes roll back while committed results/grids/layers/settings survive without new undo steps,
 * compare restores After and old touch sequences are ignored until a fresh ACTION_DOWN.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi")
class CanvasResizeGestureCancelTest {

    private val initialRect = CanvasRect(32f, 68f, 476f, 276f)
    private val resizedRect = CanvasRect(40f, 72f, 360f, 240f)
    private val resizedTransform = CanvasTransform(scale = 2.0f, offsetX = 0.12f, offsetY = -0.08f)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun shouldStopCropHandleAtLastAppliedValueAndKeepUndo_whenCancelled() {
        val undoController = EditorUndoController()
        val overlay = CropOverlayView(RuntimeEnvironment.getApplication()).apply {
            canvasRect = initialRect
            frameAspect = 1.5f
            group = EditorGroup.GEOMETRY
            tool = EditorTool.CROP
            cropRect = CropRect(0.2f, 0.2f, 0.8f, 0.8f)
            layout(0, 0, 476, 276)
        }
        var drags = 0
        var finishes = 0
        overlay.listener = EditorGestureFactory.cropOverlay(
            undoController = undoController,
            onDragged = { drags++ },
            onFinished = { finishes++ },
            onCanvasTransformChanged = {},
            onCompareHold = {}
        )
        val image = CanvasLetterbox.imageRect(initialRect, 1.5f, 1f, 0f, 0f)
        val handleX = image.x + 0.2f * image.width - initialRect.x
        val handleY = image.y + 0.2f * image.height - initialRect.y
        assertTrue(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, handleX, handleY)))
        assertTrue(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, handleX + 0.1f * image.width, handleY)))
        val appliedGraph = undoController.currentGraph
        val appliedDepth = undoController.undoDepth
        assertEquals(1, appliedDepth)
        assertEquals(1, drags)
        assertEquals(0, finishes)

        overlay.cancelActiveGesture()

        assertEquals(1, finishes)
        assertEquals(appliedGraph, undoController.currentGraph)
        assertEquals(appliedDepth, undoController.undoDepth)
        assertEquals(0.3f, appliedGraph.geometry.crop.left, 1e-3f)
        assertFalse(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, handleX + 0.3f * image.width, handleY)))
        assertFalse(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_UP, handleX + 0.3f * image.width, handleY)))
        assertEquals(appliedGraph, undoController.currentGraph)
        assertEquals(appliedDepth, undoController.undoDepth)
        assertEquals(1, drags)
        assertEquals(1, finishes)

        overlay.applyCanvasGeometry(resizedRect, resizedTransform)
        val newImage = CanvasLetterbox.imageRect(resizedRect, 1.5f, resizedTransform.scale, resizedTransform.offsetX, resizedTransform.offsetY)
        val current = checkNotNull(undoController.currentGraph.geometry.crop)
        val newHandleX = resizedRect.x + (newImage.x - resizedRect.x) + current.left * newImage.width - resizedRect.x
        val newHandleY = resizedRect.y + (newImage.y - resizedRect.y) + current.top * newImage.height - resizedRect.y
        assertTrue(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, newHandleX, newHandleY)))
        assertTrue(
            overlay.dispatchTouchEvent(
                event(MotionEvent.ACTION_MOVE, newHandleX + 0.1f * newImage.width, newHandleY)
            )
        )
        assertTrue(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_UP, newHandleX + 0.1f * newImage.width, newHandleY)))
        assertTrue(undoController.currentGraph.geometry.crop.left > current.left)
        assertEquals(appliedDepth + 1, undoController.undoDepth)
        assertEquals(2, finishes)
    }

    @Test
    fun shouldCancelStraightenAndPerspectiveHandleDisplacement_whenCancelled() {
        val straighten = CropOverlayView(RuntimeEnvironment.getApplication()).apply {
            canvasRect = initialRect
            frameAspect = 1.5f
            group = EditorGroup.GEOMETRY
            tool = EditorTool.STRAIGHTEN
            layout(0, 0, 476, 276)
        }
        val straightenListener = RecordingGeometryListener()
        straighten.listener = straightenListener
        assertTrue(straighten.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, 100f, 100f)))
        assertTrue(straighten.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, 140f, 100f)))
        assertEquals(1, straightenListener.straightenDeltas.size)
        straighten.cancelActiveGesture()
        assertEquals(1, straightenListener.straightenFinished)
        assertFalse(straighten.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, 220f, 100f)))
        assertFalse(straighten.dispatchTouchEvent(event(MotionEvent.ACTION_UP, 220f, 100f)))
        assertEquals(1, straightenListener.straightenDeltas.size)
        assertEquals(1, straightenListener.straightenFinished)

        val perspective = CropOverlayView(RuntimeEnvironment.getApplication()).apply {
            canvasRect = initialRect
            frameAspect = 1.5f
            group = EditorGroup.GEOMETRY
            tool = EditorTool.PERSPECTIVE
            layout(0, 0, 476, 276)
        }
        val perspectiveListener = RecordingGeometryListener()
        perspective.listener = perspectiveListener
        val image = CanvasLetterbox.imageRect(initialRect, 1.5f, 1f, 0f, 0f)
        val pinX = image.x - initialRect.x
        val pinY = image.y - initialRect.y
        assertTrue(perspective.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, pinX, pinY)))
        assertTrue(perspective.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, pinX + 30f, pinY + 20f)))
        assertEquals(1, perspectiveListener.perspectiveChanges.size)
        perspective.cancelActiveGesture()
        assertEquals(1, perspectiveListener.perspectiveFinished)
        assertFalse(perspective.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, pinX + 70f, pinY + 50f)))
        assertEquals(1, perspectiveListener.perspectiveChanges.size)
        assertEquals(1, perspectiveListener.perspectiveFinished)
    }

    @Test
    fun shouldRollBackLiquifyUncommittedStrokeAndKeepCommittedGridSettingsAndUndo_whenCancelled() {
        val store = LiquifyMeshStore(File("build/liquify-resize-unused"))
        val session = LiquifySession(store)
        session.updateSettings { LiquifyBrushSettings(mode = LiquifyBrushSettings().mode, sizeNorm = 0.1f, strength = 0.7f) }
        val settingsBefore = session.settings
        val overlay = LiquifyBrushOverlayView(RuntimeEnvironment.getApplication()).apply {
            canvasRect = initialRect
            frameAspect = 1.5f
            layout(0, 0, 476, 276)
        }
        var meshChanges = 0
        var strokeFinishes = 0
        var resets = 0
        overlay.listener = LiquifyGestures(
            session = session,
            projection = { LiquifyStrokeProjection.of(EditGraph().geometry, 1.5f) },
            onMeshChanged = { meshChanges++ },
            onStrokeFinished = { strokeFinishes++ },
            onCanvasTransformChanged = {},
            onResetRequested = { resets++ }
        )
        val image = CanvasLetterbox.imageRect(initialRect, 1.5f, 1f, 0f, 0f)
        val localX = image.x + image.width / 2f - initialRect.x
        val localY = image.y + image.height / 2f - initialRect.y

        assertTrue(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, localX, localY)))
        assertTrue(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, localX + 30f, localY)))
        assertTrue(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_UP, localX + 30f, localY)))
        assertEquals(1, strokeFinishes)
        assertTrue(session.hasMesh)
        assertTrue(session.canUndo)
        val committed = session.mesh.copy()
        val revisionAfterCommit = session.revision

        assertTrue(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, localX, localY)))
        assertTrue(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, localX + 30f, localY)))
        assertFalse("the second in-flight stroke must have changed the live mesh", session.mesh.contentEquals(committed))
        assertTrue(session.revision > revisionAfterCommit)
        val movesBeforeCancel = meshChanges

        overlay.applyCanvasGeometry(resizedRect, resizedTransform)

        assertEquals("an uncommitted stroke must not push an undo step", 1, strokeFinishes)
        assertTrue("committed grid must survive resize", session.mesh.contentEquals(committed))
        assertEquals(settingsBefore, session.settings)
        assertTrue(resets == 0)
        assertTrue(meshChanges >= movesBeforeCancel)
        assertFalse(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, localX + 60f, localY)))
        assertFalse(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_UP, localX + 60f, localY)))
        assertEquals(1, strokeFinishes)
        assertTrue(session.mesh.contentEquals(committed))

        assertTrue("the single committed stroke must be the only undo step", session.undo())
        assertTrue("undo must clear the committed grid, proving rollback added no step", session.mesh.isZero())

        val newImage = CanvasLetterbox.imageRect(
            resizedRect,
            1.5f,
            resizedTransform.scale,
            resizedTransform.offsetX,
            resizedTransform.offsetY
        )
        val newX = newImage.x + newImage.width / 2f - resizedRect.x
        val newY = newImage.y + newImage.height / 2f - resizedRect.y
        assertTrue(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, newX, newY)))
        assertTrue(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, newX + 20f, newY)))
        assertTrue(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_UP, newX + 20f, newY)))
        assertEquals(2, strokeFinishes)
        assertTrue(session.hasMesh)
    }

    @Test
    fun shouldDiscardInpaintInFlightStrokeAndPreserveCommittedLayerAndSettings_whenCancelled() {
        val overlay = InpaintBrushOverlayView(RuntimeEnvironment.getApplication()).apply {
            canvasRect = initialRect
            frameAspect = 1.5f
            sourceWidth = 1000
            sourceHeight = 1000
            layout(0, 0, 476, 276)
        }
        val panelView = InpaintPanelView(RuntimeEnvironment.getApplication())
        val host = FakeInpaintHost()
        val controller = InpaintBrushController(
            host = host,
            canvas = overlay,
            panel = panelView,
            scope = scope,
            executor = InpaintBrushController.InpaintExecutor { _, _, _, _, _ -> Result.success(Unit) },
            memoryTier = DeviceMemoryTier.STANDARD
        )
        controller.attach(overlay, panelView)
        controller.setBrushMode(cn.devcxl.photosync.editor.ui.InpaintBrushMode.ERASE)
        controller.setBrushDiameterPx(160)
        controller.setQualityMode(InpaintQualityMode.FAST)
        val radiusBefore = overlay.brushRadiusNorm

        val image = CanvasLetterbox.imageRect(initialRect, 1.5f, 1f, 0f, 0f)
        val localX = image.x + image.width / 2f - initialRect.x
        val localY = image.y + image.height / 2f - initialRect.y
        assertTrue(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, localX, localY)))
        assertTrue(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_UP, localX, localY)))
        assertEquals(1, overlay.strokeLayer.strokeCount)
        val committed = overlay.strokeLayer.snapshot()

        assertTrue(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, localX + 20f, localY)))
        assertTrue(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, localX + 40f, localY)))

        overlay.applyCanvasGeometry(resizedRect, resizedTransform)

        assertEquals("only the committed stroke may remain", 1, overlay.strokeLayer.strokeCount)
        assertEquals(committed, overlay.strokeLayer.snapshot())
        assertEquals(160, controller.brushDiameterPx)
        assertEquals(InpaintQualityMode.FAST, controller.qualityMode)
        assertEquals(cn.devcxl.photosync.editor.ui.InpaintBrushMode.ERASE, overlay.brushMode)
        assertEquals(radiusBefore, overlay.brushRadiusNorm, 0f)
        assertEquals(1000, overlay.sourceWidth)
        assertEquals(1000, overlay.sourceHeight)
        assertEquals(0, host.inferenceStarted)
        assertEquals(0, host.strokesCleared)
        assertFalse(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, localX + 80f, localY)))
        assertFalse(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_UP, localX + 80f, localY)))
        assertEquals(1, overlay.strokeLayer.strokeCount)

        val newImage = CanvasLetterbox.imageRect(
            resizedRect,
            1.5f,
            resizedTransform.scale,
            resizedTransform.offsetX,
            resizedTransform.offsetY
        )
        val newX = newImage.x + newImage.width / 2f - resizedRect.x
        val newY = newImage.y + newImage.height / 2f - resizedRect.y
        assertTrue(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, newX, newY)))
        assertTrue(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_UP, newX, newY)))
        assertEquals(2, overlay.strokeLayer.strokeCount)
        val added = overlay.strokeLayer.snapshot().last().points.first()
        assertEquals(0.5f, added.u, 1e-2f)
        assertEquals(0.5f, added.v, 1e-2f)
    }

    @Test
    fun shouldStopBodyGuideAtLastAppliedValueAndIgnoreStaleSequence_whenCancelled() {
        val overlay = BodyGuideOverlayView(RuntimeEnvironment.getApplication()).apply {
            canvasRect = initialRect
            frameAspect = 1.5f
            waistY = 0.5f
            hipY = 0.8f
            layout(0, 0, 476, 276)
        }
        val listener = RecordingGuideListener()
        overlay.listener = listener
        val image = CanvasLetterbox.imageRect(initialRect, 1.5f, 1f, 0f, 0f)
        val localX = image.x + image.width / 2f - initialRect.x
        val waistY = image.y + 0.5f * image.height - initialRect.y
        assertTrue(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, localX, waistY)))
        assertTrue(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, localX, waistY + 0.1f * image.height)))
        assertEquals(1, listener.changes)
        val appliedWaist = listener.lastWaist

        overlay.cancelActiveGesture()

        assertEquals(1, listener.finished)
        assertEquals(appliedWaist, listener.lastWaist, 1e-4f)
        assertFalse(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, localX, waistY + 0.2f * image.height)))
        assertFalse(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_UP, localX, waistY + 0.2f * image.height)))
        assertEquals(1, listener.changes)
        assertEquals(1, listener.finished)
        assertEquals(appliedWaist, listener.lastWaist, 1e-4f)
    }

    @Test
    fun shouldCancelCompareHoldTimerAndRestoreAfter_whenCanvasResized() {
        val application = RuntimeEnvironment.getApplication()
        val context = ContextThemeWrapper(
            application,
            androidx.appcompat.R.style.Theme_AppCompat_NoActionBar
        )
        val binding = ActivityEditorBinding.inflate(LayoutInflater.from(context))
        val undoController = EditorUndoController()
        val session = LiquifySession(LiquifyMeshStore(File("build/liquify-compare-unused")))
        val history = EditorHistoryCoordinator(
            photoId = 1L,
            undoController = undoController,
            liquifySession = session,
            onMeshPublished = {},
            onStateChanged = {}
        )
        val renderer = EditorGlRenderer()
        val statusSlot = EditorStatusSlot(binding)
        val portraitHost = EditorPortraitHost(
            context = application,
            filesDir = File("build/portrait-compare-unused"),
            undoController = undoController,
            renderer = renderer,
            scope = scope,
            panelProvider = { error("unused") },
            sourceProvider = { null },
            onWarpsPublished = {},
            onPreviewStatus = {},
            onGraphEdited = {},
            onGraphCommitted = {}
        )
        var redraws = 0
        val gestureHost = EditorGestureHost(
            binding = binding,
            renderer = renderer,
            historyCoordinator = history,
            portraitHost = portraitHost,
            renderCoordinatorProvider = { error("unused") },
            cancelSettle = {},
            redraw = EditorCanvasRedrawGate { redraws++ }
        )
        val onCompareHold: (Boolean) -> Unit = { comparing ->
            gestureHost.onCompareChanged(comparing)
            statusSlot.setComparing(comparing)
        }
        val overlay = binding.cropOverlayView.apply {
            canvasRect = initialRect
            frameAspect = 1.5f
            group = EditorGroup.TONE
            tool = EditorTool.EXPOSURE
            layout(0, 0, 476, 276)
            listener = EditorGestureFactory.cropOverlay(
                undoController = undoController,
                onDragged = {},
                onFinished = {},
                onCanvasTransformChanged = {},
                onCompareHold = onCompareHold
            )
        }
        val image = CanvasLetterbox.imageRect(initialRect, 1.5f, 1f, 0f, 0f)
        val localX = image.x + image.width / 2f - initialRect.x
        val localY = image.y + image.height / 2f - initialRect.y

        // Pending long-press timer is cancelled and never fires after resize.
        assertTrue(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, localX, localY)))
        overlay.applyCanvasGeometry(resizedRect, resizedTransform)
        ShadowLooper.idleMainLooper(COMPARE_HOLD_DELAY_MS + 100L, TimeUnit.MILLISECONDS)
        assertFalse(renderer.compareOriginal)
        assertEquals(EditorStatusSlotContent.NONE, statusSlot.content)
        assertEquals(android.view.View.GONE, binding.editorStatusSlotText.visibility)
        assertFalse(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, localX + 10f, localY)))
        assertFalse(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_UP, localX + 10f, localY)))

        // Fresh sequence after the resize can start compare again.
        val newImage = CanvasLetterbox.imageRect(
            resizedRect,
            1.5f,
            resizedTransform.scale,
            resizedTransform.offsetX,
            resizedTransform.offsetY
        )
        val newX = newImage.x + newImage.width / 2f - resizedRect.x
        val newY = newImage.y + newImage.height / 2f - resizedRect.y
        assertTrue(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, newX, newY)))
        ShadowLooper.idleMainLooper(COMPARE_HOLD_DELAY_MS + 100L, TimeUnit.MILLISECONDS)
        assertTrue(renderer.compareOriginal)
        assertEquals(EditorStatusSlotContent.COMPARE, statusSlot.content)
        assertEquals(
            binding.root.context.getString(cn.devcxl.photosync.editor.R.string.editor_comparing_original),
            statusSlot.displayedText.toString()
        )
        assertEquals(android.view.View.VISIBLE, binding.editorStatusSlotText.visibility)

        // Active compare is restored to After and the status slot when the canvas changes again.
        overlay.applyCanvasGeometry(CanvasRect(8f, 52f, 300f, 220f), CanvasTransform())
        assertFalse(renderer.compareOriginal)
        assertEquals(EditorStatusSlotContent.NONE, statusSlot.content)
        assertEquals(android.view.View.GONE, binding.editorStatusSlotText.visibility)
        assertFalse(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_UP, newX, newY)))
        assertTrue(redraws > 0)
    }

    private fun event(action: Int, x: Float, y: Float): MotionEvent {
        val now = SystemClock.uptimeMillis()
        return MotionEvent.obtain(now, now, action, x, y, 0)
    }

    private class RecordingGeometryListener : CropOverlayView.Listener {
        val straightenDeltas = mutableListOf<Float>()
        var straightenFinished = 0
        val perspectiveChanges = mutableListOf<FloatArray>()
        var perspectiveFinished = 0

        override fun onStraightenDrag(deltaDegrees: Float) {
            straightenDeltas += deltaDegrees
        }

        override fun onStraightenDragFinished() {
            straightenFinished++
        }

        override fun onPerspectiveChanged(quad: FloatArray) {
            perspectiveChanges += quad
        }

        override fun onPerspectiveChangeFinished() {
            perspectiveFinished++
        }
    }

    private class RecordingGuideListener : BodyGuideOverlayView.Listener {
        var lastWaist = 0f
        var changes = 0
        var finished = 0

        override fun onGuidesChanged(waistY: Float, hipY: Float) {
            lastWaist = waistY
            changes++
        }

        override fun onGuidesChangeFinished() {
            finished++
        }
    }

    private class FakeInpaintHost : InpaintBrushController.Host {
        var inferenceStarted = 0
        var inferenceFinished = 0
        var strokesCleared = 0

        override fun onInpaintCanvasTransformChanged(transform: CanvasTransform) = Unit
        override fun onInpaintInferenceStarted(): Long {
            inferenceStarted++
            return 1L
        }

        override fun onInpaintInferenceProgress(runId: Long, percent: Int) = Unit
        override fun onInpaintInferenceFinished(runId: Long) {
            inferenceFinished++
        }

        override fun isInferenceRunCurrent(runId: Long): Boolean = true
        override fun <T> withCurrentInferenceRun(runId: Long, block: () -> T): T? = block()
        override fun onInpaintFailed(runId: Long?, cause: Throwable) = Unit
        override fun onInpaintNoStrokes() = Unit
        override fun onInpaintStrokesCleared() {
            strokesCleared++
        }
    }

    private companion object {
        const val COMPARE_HOLD_DELAY_MS = 420L
    }
}
