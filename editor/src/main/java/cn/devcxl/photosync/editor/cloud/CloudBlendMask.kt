package cn.devcxl.photosync.editor.cloud

import kotlin.math.abs
import kotlin.math.roundToInt

import android.graphics.Bitmap
import android.graphics.Color

import cn.devcxl.photosync.editor.domain.Mat3
import cn.devcxl.photosync.editor.vision.SubjectMask
import cn.devcxl.photosync.editor.vision.SubjectMaskCodec

/**
 * CPU mask preparation shared by the cloud request builder and the persisted blend mask.
 *
 * Two different masks leave the device for one local edit:
 * - the **provider mask**, whose transparent pixels are the editable region (see
 *   [CloudMaskPngEncoder]);
 * - the **blend mask**, whose value is the coverage of the cloud result over the original frame,
 *   persisted next to the layer and consumed by
 *   [cn.devcxl.photosync.editor.render.CloudLayerBlender].
 *
 * Coverage is stored as an 8-bit grayscale PNG so it is inspectable, compact and independent of the
 * provider contract. Blurring is a separable box blur applied twice; it approximates a Gaussian of
 * roughly [featherPx] pixels and keeps the mask cheap enough for a 2048 px upload.
 */
internal object CloudBlendMask {

    private const val PASSES = 2

    /** Feather radii above this are clamped; the layer schema already caps them at 128 px. */
    private const val MAX_RADIUS = 64

    /**
     * Coverage of a painted stroke overlay: white, opaque strokes become `1`, untouched pixels `0`.
     *
     * @return A new row-major coverage array, or `null` when the bitmap is unusable.
     */
    fun paintedCoverage(mask: Bitmap, width: Int, height: Int): FloatArray? {
        if (mask.isRecycled || width <= 0 || height <= 0) return null
        val scaled = if (mask.width == width && mask.height == height) {
            mask
        } else {
            Bitmap.createScaledBitmap(mask, width, height, true)
        }
        return try {
            val pixels = IntArray(width * height)
            scaled.getPixels(pixels, 0, width, 0, 0, width, height)
            FloatArray(pixels.size) { index ->
                val color = pixels[index]
                val luminance = (
                    Color.red(color) * LUMINANCE_RED +
                        Color.green(color) * LUMINANCE_GREEN +
                        Color.blue(color) * LUMINANCE_BLUE
                    ) / LUMINANCE_SCALE
                luminance * Color.alpha(color) / BYTE_MAX
            }
        } finally {
            if (scaled !== mask) scaled.recycle()
        }
    }

    /**
     * Largest relative aspect drift a uniformly downscaled mask can carry.
     *
     * The fixed mask is a downscale of the upright source whose two dimensions are rounded
     * independently, so the aspect it reports can differ from the source by at most half a pixel on
     * each axis. Anything larger cannot come from that downscale and means the mask belongs to a
     * different frame (for example the pre-EXIF-upright or the cropped shape).
     */
    fun maskAspectTolerance(maskWidth: Int, maskHeight: Int): Float =
        0.5f / maskWidth.coerceAtLeast(1) + 0.5f / maskHeight.coerceAtLeast(1)

    /**
     * True when [sourceAspect] is the upright pre-crop aspect [maskWidth] × [maskHeight] was drawn from.
     *
     * The upload and the local composition must share one aspect; using the mask's own aspect for the
     * upload and the source's for the composition silently warps the mask after a rotation. Callers
     * fail closed when this returns false rather than uploading a mask for a different framing.
     */
    fun isCompatibleSourceAspect(
        maskWidth: Int,
        maskHeight: Int,
        sourceAspect: Float?
    ): Boolean {
        if (maskWidth <= 0 || maskHeight <= 0) return false
        if (sourceAspect == null || !sourceAspect.isFinite() || sourceAspect <= 0.0f) return false
        val maskAspect = maskWidth.toFloat() / maskHeight.toFloat()
        val drift = abs(maskAspect - sourceAspect) / sourceAspect
        return drift <= maskAspectTolerance(maskWidth, maskHeight)
    }

    /**
     * Subject coverage in the **output frame**, sampled through [inverse] so a crop or rotation maps
     * the pre-crop mask exactly like Pass A maps the pixels.
     */
    fun subjectCoverage(
        subject: SubjectMask,
        width: Int,
        height: Int,
        inverse: Mat3
    ): FloatArray {
        require(width > 0 && height > 0) { "Mask dimensions must be positive" }
        val coverage = FloatArray(width * height)
        for (row in 0 until height) {
            val v = (row + 0.5f) / height
            for (column in 0 until width) {
                val u = (column + 0.5f) / width
                val source = inverse.map(u, v)
                coverage[row * width + column] = subject.sample(source.u, source.v)
            }
        }
        return coverage
    }

    /**
     * Coverage of the inverted [subject] in the output frame: the background (`alpha = 0`) is
     * editable, the subject is preserved.
     */
    fun backgroundCoverage(
        subject: SubjectMask,
        width: Int,
        height: Int,
        inverse: Mat3
    ): FloatArray {
        val subjectCoverage = subjectCoverage(subject, width, height, inverse)
        return FloatArray(subjectCoverage.size) { index ->
            (1.0f - subjectCoverage[index]).coerceIn(0.0f, 1.0f)
        }
    }

    /** Applies [featherPx] of edge softening; a non-positive radius returns [coverage] unchanged. */
    fun feather(coverage: FloatArray, width: Int, height: Int, featherPx: Float): FloatArray {
        require(width > 0 && height > 0) { "Mask dimensions must be positive" }
        require(coverage.size == width * height) { "Mask buffer does not match its dimensions" }
        if (!featherPx.isFinite() || featherPx <= 0.0f) return coverage
        val radius = (featherPx / 2.0f).roundToInt().coerceIn(1, MAX_RADIUS)
        val scratch = FloatArray(coverage.size)
        var current = coverage.copyOf()
        repeat(PASSES) {
            blurHorizontal(current, scratch, width, height, radius)
            blurVertical(scratch, current, width, height, radius)
        }
        return current
    }

    /**
     * Encodes [coverage] as the 8-bit grayscale PNG persisted under
     * [cn.devcxl.photosync.editor.domain.AiAssetKind.CLOUD_MASK].
     *
     * @return The PNG bytes, or `null` when the coverage cannot be encoded.
     */
    fun encode(coverage: FloatArray, width: Int, height: Int): ByteArray? {
        if (width <= 0 || height <= 0 || coverage.size != width * height) return null
        return SubjectMaskCodec.encode(SubjectMask(width, height, coverage))
    }

    private fun blurHorizontal(
        source: FloatArray,
        target: FloatArray,
        width: Int,
        height: Int,
        radius: Int
    ) {
        val window = 2 * radius + 1
        for (row in 0 until height) {
            val offset = row * width
            var sum = 0.0f
            for (step in -radius..radius) {
                sum += source[offset + step.coerceIn(0, width - 1)]
            }
            for (column in 0 until width) {
                target[offset + column] = sum / window
                val leaving = (column - radius).coerceIn(0, width - 1)
                val entering = (column + radius + 1).coerceIn(0, width - 1)
                sum += source[offset + entering] - source[offset + leaving]
            }
        }
    }

    private fun blurVertical(
        source: FloatArray,
        target: FloatArray,
        width: Int,
        height: Int,
        radius: Int
    ) {
        val window = 2 * radius + 1
        for (column in 0 until width) {
            var sum = 0.0f
            for (step in -radius..radius) {
                sum += source[step.coerceIn(0, height - 1) * width + column]
            }
            for (row in 0 until height) {
                target[row * width + column] = sum / window
                val leaving = (row - radius).coerceIn(0, height - 1)
                val entering = (row + radius + 1).coerceIn(0, height - 1)
                sum += source[entering * width + column] - source[leaving * width + column]
            }
        }
    }

    private const val BYTE_MAX = 255.0f
    private const val LUMINANCE_RED = 299.0f
    private const val LUMINANCE_GREEN = 587.0f
    private const val LUMINANCE_BLUE = 114.0f
    private const val LUMINANCE_SCALE = 1000.0f
}
