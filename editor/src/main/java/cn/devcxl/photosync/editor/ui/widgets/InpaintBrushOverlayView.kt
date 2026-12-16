package cn.devcxl.photosync.editor.ui.widgets

import kotlin.math.hypot

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

import cn.devcxl.photosync.editor.domain.InpaintStroke
import cn.devcxl.photosync.editor.domain.InpaintStrokeLayer
import cn.devcxl.photosync.editor.domain.InpaintStrokePoint
import cn.devcxl.photosync.editor.render.CanvasRect
import cn.devcxl.photosync.editor.ui.InpaintBrushCanvasHost
import cn.devcxl.photosync.editor.ui.InpaintBrushMode
import cn.devcxl.photosync.editor.ui.gesture.CanvasTransform

/**
 * Canvas layer of the P2 inpainting brush.
 *
 * Single finger paints a red translucent stroke (or erases with the eraser). A second finger
 * immediately **discards the in-flight stroke** and takes over zoom/pan, so "pinch, don't smear"
 * holds and an aborted stroke can never reach `EditGraph`. The view reports the visible stroke
 * capsules after every sample; the controller projects them onto the pre-crop source, where the
 * workload estimate and the progressive-commit stroke retention are evaluated in true source pixels.
 *
 * Only the inpainting tool installs this view; the committed strokes live in [strokeLayer] so the
 * controller and the inference run share one source of truth.
 */
class InpaintBrushOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), InpaintBrushCanvasHost {

    /**
     * Callbacks raised while the user paints or pinches.
     */
    interface Listener {
        /**
         * Visible strokes changed, including the in-flight one.
         *
         * Items are normalized to the rendered frame; the controller projects them onto the
         * pre-crop source and derives the true-pixel bbox there.
         */
        fun onInpaintStrokesChanged(strokes: List<InpaintStroke>) {}

        /** A second finger discarded the in-flight stroke and took over the canvas. */
        fun onInpaintTwoFingerPreempted() {}

        /** Two fingers changed the preview zoom/pan. */
        fun onInpaintCanvasTransformChanged(transform: CanvasTransform) {}
    }

    /** Stroke, bbox and gesture callbacks. */
    var listener: Listener? = null

    /**
     * While true, an in-flight stroke is discarded and touches fall through to the canvas browse
     * overlay underneath so zoom/pan and compare stay available.
     */
    var editLocked: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (value) cancelGestureState()
        }

    /** Width/height ratio of the image the GL preview renders. */
    var frameAspect: Float = 1.0f
        set(value) {
            field = if (value.isFinite() && value > 0.0f) value else 1.0f
            refreshProjection()
        }

    /** Current preview zoom/pan, shared with the GL canvas. */
    var canvasTransform: CanvasTransform = CanvasTransform()
        set(value) {
            field = value
            refreshProjection()
        }

    private var _canvasRect: CanvasRect = CanvasRect.Empty
    private var canvasRectAssigned: Boolean = false

    /** Canvas rectangle in parent/window pixels shared with the GL surface and sibling overlays. */
    var canvasRect: CanvasRect
        get() = _canvasRect
        set(value) {
            canvasRectAssigned = true
            updateCanvasRect(value)
        }

    override var brushMode: InpaintBrushMode = InpaintBrushMode.PAINT
        set(value) {
            field = value
            invalidate()
        }

    override var brushRadiusNorm: Float = DEFAULT_BRUSH_RADIUS
        set(value) {
            field = if (value.isFinite()) value.coerceIn(MIN_BRUSH_RADIUS, MAX_BRUSH_RADIUS)
            else DEFAULT_BRUSH_RADIUS
            invalidate()
        }

    override var sourceWidth: Int = 0
        set(value) {
            val next = value.coerceAtLeast(0)
            if (field == next) return
            field = next
            notifyStrokes()
        }

    override var sourceHeight: Int = 0
        set(value) {
            val next = value.coerceAtLeast(0)
            if (field == next) return
            field = next
            notifyStrokes()
        }

    override val strokeLayer: InpaintStrokeLayer = InpaintStrokeLayer()

    private val projection = OverlayProjection()
    private val painter = InpaintBrushPainter(context)
    private val pinchTracker = InpaintPinchTracker()

    private var activePoints: MutableList<InpaintStrokePoint>? = null
    private var activeStrokeView: InpaintStroke? = null
    private var committedStrokes: List<InpaintStroke> = emptyList()
    private var activeErase: Boolean = false
    private var brushCentre: InpaintStrokePoint? = null
    private var lastSampleX: Float = 0.0f
    private var lastSampleY: Float = 0.0f
    private var touchSequenceValid: Boolean = false

    init {
        setWillNotDraw(false)
        isFocusable = false
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (!canvasRectAssigned) {
            updateCanvasRect(CanvasRect(0f, 0f, w.toFloat(), h.toFloat()))
        } else {
            refreshProjection()
        }
    }

    /**
     * Applies a new canvas rectangle and discards any in-flight stroke/pinch while invalidating the
     * old touch sequence, so stale MOVE/UP events cannot commit or project into the new rectangle.
     */
    private fun updateCanvasRect(rect: CanvasRect) {
        if (_canvasRect == rect) return
        cancelGestureState()
        _canvasRect = rect
        refreshProjection()
    }

    /**
     * Discards the in-flight stroke/pinch sequence while keeping every committed stroke, brush mode,
     * radius and quality state. Old touch events are ignored until a fresh ACTION_DOWN.
     */
    fun cancelActiveGesture() {
        cancelGestureState()
    }

    /**
     * Applies a new canvas rectangle and transform together, cancelling any in-flight gesture when
     * the rectangle actually changed.
     *
     * @param canvasRect New canvas rectangle in parent/window pixels.
     * @param transform Canvas zoom/pan transform for the new rectangle.
     */
    fun applyCanvasGeometry(canvasRect: CanvasRect, transform: CanvasTransform) {
        canvasRectAssigned = true
        if (_canvasRect != canvasRect) {
            cancelGestureState()
            _canvasRect = canvasRect
        }
        canvasTransform = transform
        refreshProjection()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        painter.draw(
            canvas = canvas,
            viewWidth = width,
            viewHeight = height,
            canvasRect = canvasRect,
            projection = projection.imageRect,
            strokes = committedStrokes,
            activeStroke = activeStrokeView,
            mode = brushMode,
            brushCentre = brushCentre,
            brushRadiusNorm = brushRadiusNorm
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (editLocked) {
            if (touchSequenceValid || pinchTracker.isActive || activePoints != null) {
                cancelGestureState()
            }
            return false
        }
        if (canvasRect.isEmpty) {
            if (touchSequenceValid || pinchTracker.isActive || activePoints != null) {
                cancelGestureState()
            }
            return false
        }
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            val handled = onPointerDown(event)
            touchSequenceValid = handled
            return handled
        }
        if (!touchSequenceValid) return false
        return when (action) {
            MotionEvent.ACTION_POINTER_DOWN -> onExtraPointerDown(event)
            MotionEvent.ACTION_MOVE -> onPointerMove(event)
            MotionEvent.ACTION_POINTER_UP -> onPointerUp(event)
            MotionEvent.ACTION_UP -> {
                val handled = onPointerRelease(event)
                touchSequenceValid = false
                handled
            }
            MotionEvent.ACTION_CANCEL -> {
                val handled = onGestureCancelled()
                touchSequenceValid = false
                handled
            }
            else -> true
        }
    }

    override fun performClick(): Boolean = super.performClick()

    /** Discards the in-flight stroke; committed strokes are untouched. */
    override fun abortActiveStroke() {
        if (activePoints == null) return
        activePoints = null
        activeStrokeView = null
        brushCentre = null
        invalidate()
        notifyStrokes()
    }

    /** Drops every committed stroke and any in-flight one. */
    override fun clearStrokes() {
        strokeLayer.clear()
        committedStrokes = emptyList()
        activePoints = null
        activeStrokeView = null
        brushCentre = null
        invalidate()
        notifyStrokes()
    }

    /** Replaces the committed strokes after a partial commit kept only the uncommitted coverage. */
    override fun replaceStrokes(strokes: List<InpaintStroke>) {
        strokeLayer.clear()
        strokes.forEach(strokeLayer::add)
        committedStrokes = strokeLayer.snapshot()
        activePoints = null
        activeStrokeView = null
        brushCentre = null
        invalidate()
        notifyStrokes()
    }

    private fun onPointerDown(event: MotionEvent): Boolean {
        val x = canvasX(event)
        val y = canvasY(event)
        if (projection.imageRect.isEmpty || !projection.imageRect.contains(x, y)) {
            return false
        }
        val point = uvOf(event)
        val points = mutableListOf(point)
        activePoints = points
        activeStrokeView = InpaintStroke(
            erase = brushMode == InpaintBrushMode.ERASE,
            radiusNorm = brushRadiusNorm,
            points = points
        )
        activeErase = brushMode == InpaintBrushMode.ERASE
        brushCentre = point
        lastSampleX = x
        lastSampleY = y
        notifyStrokes()
        invalidate()
        return true
    }

    private fun onExtraPointerDown(event: MotionEvent): Boolean {
        val hadStroke = activePoints != null
        abortActiveStroke()
        if (hadStroke) listener?.onInpaintTwoFingerPreempted()
        pinchTracker.begin(canvasTransform, event, canvasRect)
        return true
    }

    private fun onPointerMove(event: MotionEvent): Boolean {
        if (pinchTracker.isActive && event.pointerCount >= TWO_FINGERS) {
            val transformed = pinchTracker.update(event, canvasRect)
            canvasTransform = transformed
            listener?.onInpaintCanvasTransformChanged(transformed)
            return true
        }
        val points = activePoints ?: return true
        val x = canvasX(event)
        val y = canvasY(event)
        if (hypot(x - lastSampleX, y - lastSampleY) < minSampleDistancePx()) return true
        lastSampleX = x
        lastSampleY = y
        val point = uvOf(event)
        points.add(point)
        brushCentre = point
        notifyStrokes()
        invalidate()
        return true
    }

    private fun onPointerUp(event: MotionEvent): Boolean {
        if (pinchTracker.isActive && event.pointerCount - 1 < TWO_FINGERS) {
            pinchTracker.reset()
            brushCentre = null
            invalidate()
        }
        return true
    }

    private fun onPointerRelease(event: MotionEvent): Boolean {
        commitActiveStroke()
        pinchTracker.reset()
        brushCentre = null
        performClick()
        invalidate()
        return true
    }

    private fun onGestureCancelled(): Boolean {
        cancelGestureState()
        return true
    }

    private fun cancelGestureState() {
        touchSequenceValid = false
        abortActiveStroke()
        pinchTracker.reset()
        brushCentre = null
        lastSampleX = 0.0f
        lastSampleY = 0.0f
        invalidate()
    }

    private fun commitActiveStroke() {
        val points = activePoints ?: return
        activePoints = null
        activeStrokeView = null
        if (points.isEmpty()) return
        strokeLayer.add(
            InpaintStroke(
                erase = activeErase,
                radiusNorm = brushRadiusNorm,
                points = points.toList()
            )
        )
        committedStrokes = strokeLayer.snapshot()
        notifyStrokes()
    }

    private fun notifyStrokes() {
        val active = activeStrokeView
        val strokes = if (active == null) committedStrokes else committedStrokes + active
        listener?.onInpaintStrokesChanged(strokes)
    }

    private fun uvOf(event: MotionEvent): InpaintStrokePoint =
        InpaintStrokePoint(projection.uOf(canvasX(event)), projection.vOf(canvasY(event)))

    private fun canvasX(event: MotionEvent): Float = event.x + canvasRect.x

    private fun canvasY(event: MotionEvent): Float = event.y + canvasRect.y

    private fun refreshProjection() {
        projection.update(canvasRect, frameAspect, canvasTransform)
        invalidate()
    }

    private fun minSampleDistancePx(): Float = MIN_SAMPLE_DISTANCE_DP * resources.displayMetrics.density

    companion object {
        /** Brush radius as a fraction of the source width: a 4% diameter default. */
        const val DEFAULT_BRUSH_RADIUS = 0.02f

        /**
         * Smallest radius the canvas accepts.
         *
         * The panel owns the user-facing `8..1200 px` range and converts it against the true source
         * width; this floor only guards an absurdly thin stroke on a huge source.
         */
        const val MIN_BRUSH_RADIUS = 1e-5f

        /** Largest radius: half the image width, i.e. a stroke as wide as the source itself. */
        const val MAX_BRUSH_RADIUS = 0.5f

        private const val TWO_FINGERS = 2
        private const val MIN_SAMPLE_DISTANCE_DP = 1.5f
    }
}
