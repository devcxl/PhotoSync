package cn.devcxl.photosync.editor.cloud

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect

/**
 * Pixels of one native split, resolved into the two product roles.
 *
 * Both buffers are `frameWidth x frameHeight`; the subject buffer keeps transparency outside the
 * native subject pixels, while the background buffer is an opaque candidate frame.
 */
class ArkSplitComposed(val subject: Bitmap, val background: Bitmap)

/**
 * Places native Ark layers onto the composition frame.
 *
 * Placement is derived from each layer's bounds in base coordinates, never from the array order, so
 * a shuffled response composes identically. The base is only ever used as the **background
 * candidate**; the subject buffer never receives base pixels, which is what guarantees that a
 * regenerated hole in the base cannot leak into the protected subject region.
 *
 * Final pixels are still decided downstream by
 * [cn.devcxl.photosync.editor.render.CloudLayerSetCompositor], which weights both buffers through
 * the local fixed mask.
 */
object ArkSplitComposer {

    /**
     * @param plan Role plan from [ArkSplitRoleMapper].
     * @param frameWidth Output width; the same size the renderer will resample the layers to.
     * @param frameHeight Output height.
     * @return The two buffers, or `null` when the plan cannot be drawn at this size.
     */
    fun compose(plan: ArkSplitPlan, frameWidth: Int, frameHeight: Int): ArkSplitComposed? {
        if (frameWidth <= 0 || frameHeight <= 0) return null
        val baseWidth = plan.base.sourceWidth
        val baseHeight = plan.base.sourceHeight
        if (baseWidth <= 0 || baseHeight <= 0) return null
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        val background = Bitmap.createBitmap(frameWidth, frameHeight, Bitmap.Config.ARGB_8888)
        val subject = Bitmap.createBitmap(frameWidth, frameHeight, Bitmap.Config.ARGB_8888)
        try {
            val backgroundCanvas = Canvas(background)
            drawScaled(backgroundCanvas, plan.base.bitmap, 0, 0, frameWidth, frameHeight, paint)
            for (layer in plan.backgroundLayers) {
                drawLayer(backgroundCanvas, plan.base, layer, frameWidth, frameHeight, paint)
            }
            val subjectCanvas = Canvas(subject)
            for (layer in plan.subjectLayers) {
                drawLayer(subjectCanvas, plan.base, layer, frameWidth, frameHeight, paint)
            }
            return ArkSplitComposed(subject = subject, background = background)
        } catch (error: RuntimeException) {
            background.recycle()
            subject.recycle()
            throw error
        } catch (error: OutOfMemoryError) {
            background.recycle()
            subject.recycle()
            throw error
        }
    }

    private fun drawLayer(
        canvas: Canvas,
        base: ArkSplitDecodedLayer,
        layer: ArkSplitDecodedLayer,
        frameWidth: Int,
        frameHeight: Int,
        paint: Paint
    ) {
        val bounds = layer.descriptor.bounds
        if (bounds == null) {
            drawScaled(canvas, layer.bitmap, 0, 0, frameWidth, frameHeight, paint)
            return
        }
        val scaleX = frameWidth.toFloat() / base.sourceWidth
        val scaleY = frameHeight.toFloat() / base.sourceHeight
        val left = (bounds.left * scaleX).toInt().coerceIn(0, frameWidth)
        val top = (bounds.top * scaleY).toInt().coerceIn(0, frameHeight)
        val right = (bounds.right * scaleX).toInt().coerceIn(left, frameWidth)
        val bottom = (bounds.bottom * scaleY).toInt().coerceIn(top, frameHeight)
        if (right <= left || bottom <= top) return
        drawScaled(canvas, layer.bitmap, left, top, right - left, bottom - top, paint)
    }

    private fun drawScaled(
        canvas: Canvas,
        bitmap: Bitmap,
        left: Int,
        top: Int,
        width: Int,
        height: Int,
        paint: Paint
    ) {
        if (width <= 0 || height <= 0) return
        canvas.drawBitmap(
            bitmap,
            null,
            Rect(left, top, left + width, top + height),
            paint
        )
    }
}
