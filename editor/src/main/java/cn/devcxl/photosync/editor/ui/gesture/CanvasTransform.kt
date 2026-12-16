package cn.devcxl.photosync.editor.ui.gesture

import kotlin.math.abs

import cn.devcxl.photosync.editor.render.CanvasLetterbox
import cn.devcxl.photosync.editor.render.CanvasRect

/**
 * Immutable zoom/pan state of the preview canvas.
 *
 * Two fingers always own the canvas, so a photographer can zoom into a corner without the geometry
 * handles stealing the gesture. Scale is clamped to [MIN_SCALE]..[MAX_SCALE] and the offset is
 * clamped so the image can never be pushed completely off screen.
 */
data class CanvasTransform(
    val scale: Float = 1.0f,
    val offsetX: Float = 0.0f,
    val offsetY: Float = 0.0f
) {

    val isIdentity: Boolean
        get() = abs(scale - 1.0f) < 1e-4f && abs(offsetX) < 1e-4f && abs(offsetY) < 1e-4f

    /**
     * Applies a pinch gesture.
     *
     * @param scaleFactor Relative scale change of this gesture step.
     * @param focusX Focus point in normalized canvas coordinates, `0..1`.
     * @param focusY Focus point in normalized canvas coordinates, `0..1`.
     */
    fun pinch(scaleFactor: Float, focusX: Float, focusY: Float): CanvasTransform {
        if (!scaleFactor.isFinite() || scaleFactor <= 0.0f) return this
        val targetScale = (scale * scaleFactor).coerceIn(MIN_SCALE, MAX_SCALE)
        val appliedFactor = targetScale / scale
        // Keep the pinch focus anchored: the content point under the fingers must not slide.
        val newOffsetX = (offsetX + (focusX - 0.5f) * 2.0f) * appliedFactor -
            (focusX - 0.5f) * 2.0f
        val newOffsetY = (offsetY + (focusY - 0.5f) * 2.0f) * appliedFactor -
            (focusY - 0.5f) * 2.0f
        return CanvasTransform(targetScale, newOffsetX, newOffsetY).clamped()
    }

    /**
     * Applies a pinch gesture anchored at a pixel focus point inside [canvasRect].
     *
     * Gestures arrive in the coordinate space of the canvas rectangle (which may have a non-zero
     * window/parent origin), so the focus is normalized against that rectangle before applying the
     * pure [pinch] math.
     */
    fun pinchAt(
        scaleFactor: Float,
        focusX: Float,
        focusY: Float,
        canvasRect: CanvasRect
    ): CanvasTransform {
        if (canvasRect.isEmpty) return this
        val normalizedX = (focusX - canvasRect.x) / canvasRect.width
        val normalizedY = (focusY - canvasRect.y) / canvasRect.height
        if (!normalizedX.isFinite() || !normalizedY.isFinite()) return this
        return pinch(scaleFactor, normalizedX, normalizedY)
    }

    /**
     * Applies a two-finger pan in normalized canvas coordinates.
     */
    fun pan(deltaX: Float, deltaY: Float): CanvasTransform {
        if (!deltaX.isFinite() || !deltaY.isFinite()) return this
        return copy(offsetX = offsetX + deltaX * 2.0f, offsetY = offsetY + deltaY * 2.0f).clamped()
    }

    /**
     * Applies a pan expressed in canvas pixels, normalized by [canvasRect]'s width and height.
     *
     * The sign convention matches [pan]: callers pass normalized-equivalent pixel deltas
     * (`deltaX / width`, `deltaY / height`) so existing touch directions stay unchanged.
     */
    fun panByPixels(deltaX: Float, deltaY: Float, canvasRect: CanvasRect): CanvasTransform {
        if (canvasRect.isEmpty) return this
        val normalizedX = deltaX / canvasRect.width
        val normalizedY = deltaY / canvasRect.height
        if (!normalizedX.isFinite() || !normalizedY.isFinite()) return this
        return pan(normalizedX, normalizedY)
    }

    /**
     * Adapts this transform to a new canvas rectangle while preserving continuity.
     *
     * The preview scale is expressed relative to fit, so the relative zoom is preserved by keeping
     * [scale]. The viewport centre's normalized image-space point `(u, v)` is carried over and
     * mapped onto the new canvas centre, then offsets are clamped for the new rectangle. A
     * fit-scale transform (`scale == 1`) therefore simply re-centres, and an empty or invalid
     * rectangle never divides by zero or resets the stored zoom.
     *
     * @param oldCanvasRect Canvas rectangle the current transform was expressed in.
     * @param newCanvasRect Canvas rectangle to adapt to.
     * @param imageAspect Width/height ratio of the currently rendered frame.
     * @return Transform for [newCanvasRect].
     */
    fun resized(
        oldCanvasRect: CanvasRect,
        newCanvasRect: CanvasRect,
        imageAspect: Float
    ): CanvasTransform {
        val base = CanvasTransform(
            scale = scale.takeIf { it.isFinite() }?.coerceIn(MIN_SCALE, MAX_SCALE) ?: 1.0f,
            offsetX = offsetX.takeIf { it.isFinite() } ?: 0.0f,
            offsetY = offsetY.takeIf { it.isFinite() } ?: 0.0f
        ).clamped()
        if (oldCanvasRect.isEmpty || newCanvasRect.isEmpty) return base
        if (!imageAspect.isFinite() || imageAspect <= 0.0f) return base
        val oldImage = CanvasLetterbox.imageRect(
            canvasRect = oldCanvasRect,
            imageAspect = imageAspect,
            rawScale = base.scale,
            offsetX = base.offsetX,
            offsetY = base.offsetY
        )
        if (oldImage.isEmpty) return base
        val oldCenterX = oldCanvasRect.x + oldCanvasRect.width / 2.0f
        val oldCenterY = oldCanvasRect.y + oldCanvasRect.height / 2.0f
        val u = (oldCenterX - oldImage.x) / oldImage.width
        val v = (oldCenterY - oldImage.y) / oldImage.height
        if (!u.isFinite() || !v.isFinite()) return base
        val newViewAspect = newCanvasRect.width / newCanvasRect.height
        val (fitScaleX, fitScaleY) = CanvasLetterbox.scale(
            imageAspect = imageAspect,
            viewAspect = newViewAspect,
            rawZoom = 1.0f
        )
        val newOffsetX = (1.0f - 2.0f * u) * fitScaleX * base.scale
        val newOffsetY = (2.0f * v - 1.0f) * fitScaleY * base.scale
        if (!newOffsetX.isFinite() || !newOffsetY.isFinite()) return base
        return CanvasTransform(
            scale = base.scale,
            offsetX = newOffsetX,
            offsetY = newOffsetY
        ).clamped()
    }

    /**
     * Returns to the fit-to-screen transform.
     */
    fun reset(): CanvasTransform = CanvasTransform()

    /**
     * Clamps the offset so the scaled image always covers the viewport centre.
     */
    fun clamped(): CanvasTransform {
        val limit = ((scale - 1.0f) / 2.0f).coerceAtLeast(0.0f) * MAX_OFFSET_SHARE
        return copy(
            scale = scale.coerceIn(MIN_SCALE, MAX_SCALE),
            offsetX = offsetX.coerceIn(-limit, limit),
            offsetY = offsetY.coerceIn(-limit, limit)
        )
    }

    companion object {
        const val MIN_SCALE = 1.0f
        const val MAX_SCALE = 6.0f

        /**
         * Share of the overflow that the offset may consume, leaving a small margin of image
         * visible at every zoom level.
         */
        private const val MAX_OFFSET_SHARE = 1.0f
    }
}
