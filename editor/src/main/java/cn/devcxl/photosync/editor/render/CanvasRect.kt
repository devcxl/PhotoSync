package cn.devcxl.photosync.editor.render

/**
 * Pixel rectangle of the editor canvas in its parent/window coordinate space.
 *
 * The canvas rectangle is the single geometry source for the GL surface, the four tool overlays and
 * every touch/letterbox projection. Its [x]/[y] origin is preserved so no component may assume the
 * canvas starts at the parent or screen origin; views that draw in local coordinates translate by
 * `(-x, -y)` and touches add `(x, y)` before projecting.
 *
 * @property x Left edge in pixels.
 * @property y Top edge in pixels.
 * @property width Width in pixels; `0` when the canvas is hidden (single-window drawer state).
 * @property height Height in pixels.
 */
data class CanvasRect(
    val x: Float = 0f,
    val y: Float = 0f,
    val width: Float = 0f,
    val height: Float = 0f
) {
    /** Right edge (`x + width`). */
    val right: Float get() = x + width

    /** Bottom edge (`y + height`). */
    val bottom: Float get() = y + height

    /** True when the rectangle has no positive area or carries a non-finite coordinate. */
    val isEmpty: Boolean
        get() = !(width > 0f && height > 0f && width.isFinite() && height.isFinite() &&
            x.isFinite() && y.isFinite())

    /** Width/height aspect, or `0` for an empty rectangle. */
    val aspect: Float
        get() = if (isEmpty) 0f else width / height

    /** True when the point lies inside the rectangle, inclusive of its edges. */
    fun contains(px: Float, py: Float): Boolean =
        !isEmpty && px >= x && px <= right && py >= y && py <= bottom

    companion object {
        /** Empty rectangle used before the first layout or while the canvas is hidden. */
        val Empty = CanvasRect()
    }
}
