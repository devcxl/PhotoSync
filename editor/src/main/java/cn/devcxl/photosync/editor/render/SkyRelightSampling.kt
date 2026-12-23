package cn.devcxl.photosync.editor.render

import cn.devcxl.photosync.editor.domain.ExposureShaderMath
import cn.devcxl.photosync.editor.vision.SkyMask
import cn.devcxl.photosync.editor.vision.SubjectImage

/**
 * CPU sampling helpers for the sky relight pre-pass.
 *
 * Kept in the render layer so `editor.domain` stays free of vision-package types.
 */
internal object SkyRelightSampling {

    private const val MASK_THRESHOLD = 0.5f
    private const val EIGHT_BIT = 255.0f
    private const val RED_SHIFT = 16
    private const val GREEN_SHIFT = 8

    /**
     * Scene-linear mean of the original pixels whose mask probability is at least `0.5`.
     *
     * @return The mean, or `null` when the mask selects no pixel.
     */
    fun originalSkyMean(image: SubjectImage, mask: SkyMask): FloatArray? {
        val sum = FloatArray(3)
        var count = 0
        for (row in 0 until image.height) {
            val v = (row + 0.5f) / image.height
            for (column in 0 until image.width) {
                val u = (column + 0.5f) / image.width
                if (mask.sample(u, v) < MASK_THRESHOLD) continue
                accumulateLinear(image.argb[row * image.width + column], sum)
                count++
            }
        }
        if (count == 0) return null
        sum[0] /= count
        sum[1] /= count
        sum[2] /= count
        return sum
    }

    /**
     * Scene-linear mean of an entire decoded image.
     *
     * Used for the replacement asset, whose mean must not depend on the frame's mask: a sky pack
     * image contributes the same hue whether it fills 10 % or 80 % of the frame.
     */
    fun imageMean(image: SubjectImage): FloatArray {
        val sum = FloatArray(3)
        for (pixel in image.argb) accumulateLinear(pixel, sum)
        val count = maxOf(image.argb.size, 1)
        return floatArrayOf(sum[0] / count, sum[1] / count, sum[2] / count)
    }

    private fun accumulateLinear(packed: Int, sum: FloatArray) {
        sum[0] += ExposureShaderMath.decodeSrgb(((packed ushr RED_SHIFT) and 0xFF) / EIGHT_BIT)
        sum[1] += ExposureShaderMath.decodeSrgb(((packed ushr GREEN_SHIFT) and 0xFF) / EIGHT_BIT)
        sum[2] += ExposureShaderMath.decodeSrgb((packed and 0xFF) / EIGHT_BIT)
    }
}
