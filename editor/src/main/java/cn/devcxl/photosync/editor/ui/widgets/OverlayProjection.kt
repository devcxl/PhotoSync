package cn.devcxl.photosync.editor.ui.widgets

import kotlin.math.hypot
import kotlin.math.min

import android.graphics.RectF

import cn.devcxl.photosync.editor.domain.CropRect
import cn.devcxl.photosync.editor.render.CanvasLetterbox
import cn.devcxl.photosync.editor.render.CanvasRect
import cn.devcxl.photosync.editor.ui.gesture.CanvasTransform
import cn.devcxl.photosync.editor.ui.gesture.CropHandle
import cn.devcxl.photosync.editor.ui.gesture.CropHandleMath

/**
 * Maps normalized UV coordinates onto the preview canvas of [CropOverlayView].
 *
 * The GL pass letterboxes the frame into the canvas rectangle and then applies the two-finger
 * zoom/pan, so the overlay has to reproduce that projection exactly: a handle drawn at UV `(u, v)`
 * must sit on the pixel the shader put there. All coordinates are expressed in the same space as
 * [canvasRect], including its non-zero parent/window origin.
 */
internal class OverlayProjection {

    /** Pixel rect the rendered frame currently occupies, in [canvasRect] coordinates. */
    val imageRect: RectF = RectF()

    /** Canvas rectangle last used for [update]; empty while the canvas is hidden. */
    var canvasRect: CanvasRect = CanvasRect.Empty
        private set

    /**
     * Recomputes [imageRect] for a canvas starting at the view origin.
     *
     * Kept for callers/tests that do not carry a window offset; delegates to the rect-aware
     * overload with `(0, 0, viewWidth, viewHeight)`.
     */
    fun update(
        viewWidth: Int,
        viewHeight: Int,
        frameAspect: Float,
        transform: CanvasTransform
    ): Boolean = update(
        canvasRect = CanvasRect(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat()),
        frameAspect = frameAspect,
        transform = transform
    )

    /**
     * Recomputes [imageRect] inside [canvasRect], preserving its origin offset.
     *
     * @return True when the rect is non-empty and hit testing is meaningful.
     */
    fun update(
        canvasRect: CanvasRect,
        frameAspect: Float,
        transform: CanvasTransform
    ): Boolean {
        this.canvasRect = canvasRect
        val image = CanvasLetterbox.imageRect(
            canvasRect = canvasRect,
            imageAspect = frameAspect,
            rawScale = transform.scale,
            offsetX = transform.offsetX,
            offsetY = transform.offsetY
        )
        if (image.isEmpty) {
            imageRect.setEmpty()
            return false
        }
        imageRect.set(image.x, image.y, image.right, image.bottom)
        return true
    }

    /**
     * Projects normalized UV back into canvas/window pixels.
     */
    fun xOf(u: Float): Float = imageRect.left + u * imageRect.width()

    /**
     * Projects normalized UV back into canvas/window pixels.
     */
    fun yOf(v: Float): Float = imageRect.top + v * imageRect.height()

    /**
     * Converts a crop rectangle into canvas/window pixels.
     */
    fun rectToPixels(rect: CropRect): RectF = RectF(
        xOf(rect.left),
        yOf(rect.top),
        xOf(rect.right),
        yOf(rect.bottom)
    )

    /**
     * Converts a horizontal touch coordinate in canvas/window pixels into normalized UV.
     */
    fun uOf(x: Float): Float = (x - imageRect.left) / imageRect.width()

    /**
     * Converts a vertical touch coordinate in canvas/window pixels into normalized UV.
     */
    fun vOf(y: Float): Float = (y - imageRect.top) / imageRect.height()

    /**
     * Pixel radius of a brush expressed as a fraction of the displayed frame width.
     */
    fun radiusPx(radiusNorm: Float): Float = radiusNorm * imageRect.width()

    /**
     * Converts a horizontal straighten drag into degrees, normalized by the canvas rectangle width.
     */
    fun straightenDeltaDegrees(stepX: Float, sweepDegrees: Float): Float {
        if (canvasRect.isEmpty || !stepX.isFinite() || !sweepDegrees.isFinite()) return 0f
        return -stepX / canvasRect.width * sweepDegrees
    }

    /**
     * Returns the crop handle under a touch, or `null` when the touch misses the crop frame.
     */
    fun hitTestCrop(cropRect: CropRect, x: Float, y: Float, radiusPx: Float): CropHandle? {
        if (imageRect.isEmpty) return null
        val radiusUv = radiusPx / min(imageRect.width(), imageRect.height())
        return CropHandleMath.hitTest(cropRect, uOf(x), vOf(y), radiusUv)
    }

    /**
     * Returns the index of the perspective pin under a touch, or `-1` when none is close enough.
     */
    fun hitTestPin(quad: FloatArray, x: Float, y: Float, radiusPx: Float): Int {
        if (imageRect.isEmpty) return -1
        var closest = -1
        var closestDistance = radiusPx
        for (corner in 0 until quad.size / 2) {
            val distance = hypot(x - xOf(quad[corner * 2]), y - yOf(quad[corner * 2 + 1]))
            if (distance <= closestDistance) {
                closestDistance = distance
                closest = corner
            }
        }
        return closest
    }

    /**
     * Applies a pixel-space drag to one crop handle.
     */
    fun dragCrop(
        cropRect: CropRect,
        handle: CropHandle,
        stepX: Float,
        stepY: Float,
        lockedAspect: Float?,
        frameAspect: Float
    ): CropRect? {
        if (imageRect.isEmpty) return null
        return CropHandleMath.drag(
            rect = cropRect,
            handle = handle,
            deltaU = stepX / imageRect.width(),
            deltaV = stepY / imageRect.height(),
            lockedAspect = lockedAspect,
            frameAspect = frameAspect
        )
    }

    /**
     * Applies a pixel-space drag to one perspective pin.
     */
    fun dragPin(quad: FloatArray, cornerIndex: Int, stepX: Float, stepY: Float): FloatArray? {
        if (imageRect.isEmpty) return null
        return CropHandleMath.dragPerspectiveCorner(
            perspective = quad,
            cornerIndex = cornerIndex,
            deltaU = stepX / imageRect.width(),
            deltaV = stepY / imageRect.height()
        )
    }
}
