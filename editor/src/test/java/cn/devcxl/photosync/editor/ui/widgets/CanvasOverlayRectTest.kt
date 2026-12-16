package cn.devcxl.photosync.editor.ui.widgets

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

import cn.devcxl.photosync.editor.domain.CropRect
import cn.devcxl.photosync.editor.domain.Uv
import cn.devcxl.photosync.editor.render.CanvasRect
import cn.devcxl.photosync.editor.ui.gesture.CanvasTransform
import cn.devcxl.photosync.editor.ui.gesture.EditorGroup
import cn.devcxl.photosync.editor.ui.gesture.EditorTool

/**
 * Seam under test: the four tool overlays project touches and brush geometry against their shared
 * canvas rectangle, including a non-zero parent/window origin, and ignore touches when the canvas is
 * hidden (single-window drawer state).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi")
class CanvasOverlayRectTest {

    private val offsetCanvas = CanvasRect(32f, 68f, 476f, 276f)

    @Test
    fun shouldHitAndDragCropHandleInOffsetCanvasRect() {
        val overlay = CropOverlayView(RuntimeEnvironment.getApplication()).apply {
            canvasRect = offsetCanvas
            frameAspect = 1.5f
            group = EditorGroup.GEOMETRY
            tool = EditorTool.CROP
            cropRect = CropRect(0.2f, 0.2f, 0.8f, 0.8f)
            layout(0, 0, 476, 276)
        }
        val listener = RecordingCropListener()
        overlay.listener = listener

        // Image rect is (63, 68, 477, 344); local view coordinates subtract the canvas origin.
        val handleLocalX = 63f + 0.2f * 414f - offsetCanvas.x
        val handleLocalY = 68f + 0.2f * 276f - offsetCanvas.y
        overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, handleLocalX, handleLocalY))
        overlay.dispatchTouchEvent(
            event(MotionEvent.ACTION_MOVE, handleLocalX + 0.1f * 414f, handleLocalY)
        )
        overlay.dispatchTouchEvent(event(MotionEvent.ACTION_UP, handleLocalX + 0.1f * 414f, handleLocalY))

        val changed = checkNotNull(listener.lastCrop)
        assertEquals(0.3f, changed.left, 1e-3f)
        assertEquals(0.2f, changed.top, 1e-3f)
        assertEquals(1, listener.finished)
    }

    @Test
    fun shouldNormalizeStraightenStepByCanvasRectWidth() {
        val overlay = CropOverlayView(RuntimeEnvironment.getApplication()).apply {
            canvasRect = offsetCanvas
            frameAspect = 1.5f
            group = EditorGroup.GEOMETRY
            tool = EditorTool.STRAIGHTEN
            // Deliberately smaller than the canvas rect; the step must still use the canvas width.
            layout(0, 0, 300, 200)
        }
        val listener = RecordingCropListener()
        overlay.listener = listener

        overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, 100f, 100f))
        overlay.dispatchTouchEvent(
            event(MotionEvent.ACTION_MOVE, 100f + offsetCanvas.width / 4f, 100f)
        )
        overlay.dispatchTouchEvent(
            event(MotionEvent.ACTION_UP, 100f + offsetCanvas.width / 4f, 100f)
        )

        assertEquals(-22.5f, checkNotNull(listener.lastStraightenDelta), 1e-3f)
        assertEquals(1, listener.straightenFinished)
    }

    @Test
    fun shouldAnchorTwoFingerPinchFocusToOffsetCanvasRect() {
        val overlay = CropOverlayView(RuntimeEnvironment.getApplication()).apply {
            canvasRect = offsetCanvas
            frameAspect = 1.5f
            group = EditorGroup.TONE
            tool = EditorTool.EXPOSURE
            layout(0, 0, 476, 276)
        }
        val listener = RecordingCropListener()
        overlay.listener = listener

        overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, 100f, 100f))
        overlay.dispatchTouchEvent(
            twoPointerEvent(
                MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                100f, 100f, 200f, 100f
            )
        )
        overlay.dispatchTouchEvent(
            twoPointerEvent(MotionEvent.ACTION_MOVE, 0f, 100f, 300f, 100f)
        )

        val expected = CanvasTransform()
            .pinchAt(3.0f, 150f + offsetCanvas.x, 100f + offsetCanvas.y, offsetCanvas)
        val actual = checkNotNull(listener.lastTransform)
        assertEquals(expected.scale, actual.scale, 1e-4f)
        assertEquals(expected.offsetX, actual.offsetX, 1e-4f)
        assertEquals(expected.offsetY, actual.offsetY, 1e-4f)
    }

    @Test
    fun shouldIgnoreCropOverlayTouch_whenCanvasIsHidden() {
        val overlay = CropOverlayView(RuntimeEnvironment.getApplication()).apply {
            canvasRect = CanvasRect(32f, 68f, 0f, 276f)
            frameAspect = 1.5f
            tool = EditorTool.CROP
        }
        assertFalse(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, 20f, 20f)))
    }

    @Test
    fun shouldMapLiquifyBrushUvThroughOffsetCanvasRect() {
        val overlay = LiquifyBrushOverlayView(RuntimeEnvironment.getApplication()).apply {
            canvasRect = offsetCanvas
            frameAspect = 1.5f
            layout(0, 0, 476, 276)
        }
        val listener = RecordingLiquifyListener()
        overlay.listener = listener

        // Image centre in window pixels is (270, 206); local is (238, 138).
        overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, 238f, 138f))
        overlay.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, 258f, 138f))
        overlay.dispatchTouchEvent(event(MotionEvent.ACTION_UP, 258f, 138f))

        val move = checkNotNull(listener.lastMove)
        assertEquals(0.5f, move.first.u, 1e-3f)
        assertEquals(0.5f, move.first.v, 1e-3f)
        assertEquals((290f - 63f) / 414f, move.second.u, 1e-3f)
        assertEquals(0.5f, move.second.v, 1e-3f)
    }

    @Test
    fun shouldIgnoreLiquifyTouch_whenCanvasIsHidden() {
        val overlay = LiquifyBrushOverlayView(RuntimeEnvironment.getApplication()).apply {
            canvasRect = CanvasRect(32f, 68f, 0f, 276f)
            frameAspect = 1.5f
        }
        assertFalse(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, 20f, 20f)))
    }

    @Test
    fun shouldMapInpaintStrokeThroughOffsetCanvasRect() {
        val overlay = InpaintBrushOverlayView(RuntimeEnvironment.getApplication()).apply {
            canvasRect = offsetCanvas
            frameAspect = 1.5f
            sourceWidth = 1000
            sourceHeight = 1000
            layout(0, 0, 476, 276)
        }

        overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, 238f, 138f))
        overlay.dispatchTouchEvent(event(MotionEvent.ACTION_UP, 238f, 138f))

        assertEquals(1, overlay.strokeLayer.strokeCount)
        val point = overlay.strokeLayer.snapshot().first().points.first()
        assertEquals(0.5f, point.u, 1e-3f)
        assertEquals(0.5f, point.v, 1e-3f)
    }

    @Test
    fun shouldIgnoreInpaintTouch_whenCanvasIsHidden() {
        val overlay = InpaintBrushOverlayView(RuntimeEnvironment.getApplication()).apply {
            canvasRect = CanvasRect(32f, 68f, 0f, 276f)
            frameAspect = 1.5f
            sourceWidth = 1000
            sourceHeight = 1000
        }
        assertFalse(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, 100f, 100f)))
        assertTrue(overlay.strokeLayer.isEmpty)
    }

    @Test
    fun shouldHitAndDragBodyGuideInOffsetCanvasRect() {
        val overlay = BodyGuideOverlayView(RuntimeEnvironment.getApplication()).apply {
            canvasRect = offsetCanvas
            frameAspect = 1.5f
            waistY = 0.5f
            hipY = 0.8f
            layout(0, 0, 476, 276)
        }
        val listener = RecordingGuideListener()
        overlay.listener = listener

        // yOf(0.5) = 68 + 0.5 * 276 = 206; local = 138.
        overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, 100f, 138f))
        overlay.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, 100f, 138f + 0.1f * 276f))
        overlay.dispatchTouchEvent(event(MotionEvent.ACTION_UP, 100f, 138f + 0.1f * 276f))

        assertEquals(0.6f, listener.lastWaist, 1e-3f)
        assertEquals(1, listener.finished)
    }

    @Test
    fun shouldIgnoreBodyGuideTouch_whenCanvasIsHidden() {
        val overlay = BodyGuideOverlayView(RuntimeEnvironment.getApplication()).apply {
            canvasRect = CanvasRect(32f, 68f, 0f, 276f)
            frameAspect = 1.5f
        }
        assertFalse(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, 100f, 100f)))
    }

    private fun event(action: Int, x: Float, y: Float): MotionEvent {
        val now = SystemClock.uptimeMillis()
        return MotionEvent.obtain(now, now, action, x, y, 0)
    }

    private fun twoPointerEvent(
        action: Int,
        firstX: Float,
        firstY: Float,
        secondX: Float,
        secondY: Float
    ): MotionEvent {
        val now = SystemClock.uptimeMillis()
        val properties = arrayOf(
            MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_FINGER
            },
            MotionEvent.PointerProperties().apply {
                id = 1
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        )
        val coordinates = arrayOf(
            MotionEvent.PointerCoords().apply {
                x = firstX
                y = firstY
                pressure = 1.0f
                size = 1.0f
            },
            MotionEvent.PointerCoords().apply {
                x = secondX
                y = secondY
                pressure = 1.0f
                size = 1.0f
            }
        )
        return MotionEvent.obtain(
            now,
            now,
            action,
            2,
            properties,
            coordinates,
            0,
            0,
            1.0f,
            1.0f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0
        )
    }

    private class RecordingCropListener : CropOverlayView.Listener {
        var lastCrop: CropRect? = null
        var finished = 0
        var lastStraightenDelta: Float? = null
        var straightenFinished = 0
        var lastTransform: CanvasTransform? = null

        override fun onCanvasTransformChanged(transform: CanvasTransform) {
            lastTransform = transform
        }

        override fun onCropChanged(rect: CropRect) {
            lastCrop = rect
        }

        override fun onCropChangeFinished() {
            finished++
        }

        override fun onStraightenDrag(deltaDegrees: Float) {
            lastStraightenDelta = deltaDegrees
        }

        override fun onStraightenDragFinished() {
            straightenFinished++
        }
    }

    private class RecordingLiquifyListener : LiquifyBrushOverlayView.Listener {
        var lastMove: Pair<Uv, Uv>? = null

        override fun onLiquifyStrokeMove(prevUv: Uv, nextUv: Uv) {
            lastMove = prevUv to nextUv
        }
    }

    private class RecordingGuideListener : BodyGuideOverlayView.Listener {
        var lastWaist = 0f
        var finished = 0

        override fun onGuidesChanged(waistY: Float, hipY: Float) {
            lastWaist = waistY
        }

        override fun onGuidesChangeFinished() {
            finished++
        }
    }
}
