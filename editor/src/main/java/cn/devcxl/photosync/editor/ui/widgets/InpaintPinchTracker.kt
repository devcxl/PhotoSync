package cn.devcxl.photosync.editor.ui.widgets

import kotlin.math.hypot

import android.view.MotionEvent

import cn.devcxl.photosync.editor.render.CanvasRect
import cn.devcxl.photosync.editor.ui.gesture.CanvasTransform

/**
 * Tracks the two-finger zoom/pan gesture of the P2 brush overlay.
 *
 * The brush view deliberately does not use the shared gesture router: it must keep owning the
 * single-finger stroke so it can discard exactly that stroke when the second finger lands. This
 * small helper keeps the pinch arithmetic out of the view's touch switch.
 */
internal class InpaintPinchTracker {

    /** True while two fingers own the canvas. */
    var isActive: Boolean = false
        private set

    private var startTransform = CanvasTransform()
    private var startSpan = 1.0f
    private var startFocusX = 0.0f
    private var startFocusY = 0.0f

    /** Starts a pinch from the current canvas state using a zero-offset viewport. */
    fun begin(transform: CanvasTransform, event: MotionEvent, viewWidth: Int, viewHeight: Int) {
        begin(
            transform = transform,
            event = event,
            canvasRect = CanvasRect(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
        )
    }

    /** Starts a pinch from the current canvas state inside [canvasRect]. */
    fun begin(transform: CanvasTransform, event: MotionEvent, canvasRect: CanvasRect) {
        isActive = true
        startTransform = transform
        startSpan = spanOf(event).coerceAtLeast(1.0f)
        startFocusX = focusXOf(event, canvasRect)
        startFocusY = focusYOf(event, canvasRect)
    }

    /** Applies the current event relative to the gesture start using a zero-offset viewport. */
    fun update(event: MotionEvent, viewWidth: Int, viewHeight: Int): CanvasTransform =
        update(
            event = event,
            canvasRect = CanvasRect(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
        )

    /** Applies the current event relative to the gesture start inside [canvasRect]. */
    fun update(event: MotionEvent, canvasRect: CanvasRect): CanvasTransform {
        if (!isActive) return startTransform
        val span = spanOf(event).coerceAtLeast(1.0f)
        val focusX = focusXOf(event, canvasRect)
        val focusY = focusYOf(event, canvasRect)
        return startTransform
            .pinchAt(span / startSpan, focusX, focusY, canvasRect)
            .panByPixels(focusX - startFocusX, focusY - startFocusY, canvasRect)
    }

    /** Clears the gesture state and its pinch start without producing a transform. */
    fun reset() {
        isActive = false
        startTransform = CanvasTransform()
        startSpan = 1.0f
        startFocusX = 0.0f
        startFocusY = 0.0f
    }

    private fun spanOf(event: MotionEvent): Float {
        if (event.pointerCount < TWO_FINGERS) return 0.0f
        return hypot(event.getX(1) - event.getX(0), event.getY(1) - event.getY(0))
    }

    private fun focusXOf(event: MotionEvent, canvasRect: CanvasRect): Float {
        if (event.pointerCount < TWO_FINGERS) return canvasRect.x + canvasRect.width / 2.0f
        return ((event.getX(0) + event.getX(1)) / 2.0f) + canvasRect.x
    }

    private fun focusYOf(event: MotionEvent, canvasRect: CanvasRect): Float {
        if (event.pointerCount < TWO_FINGERS) return canvasRect.y + canvasRect.height / 2.0f
        return ((event.getY(0) + event.getY(1)) / 2.0f) + canvasRect.y
    }

    private companion object {
        const val TWO_FINGERS = 2
    }
}
