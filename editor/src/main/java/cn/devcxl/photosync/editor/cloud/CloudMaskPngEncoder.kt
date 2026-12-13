package cn.devcxl.photosync.editor.cloud

import java.io.File
import java.io.FileOutputStream

import android.graphics.Bitmap
import android.graphics.Color

import cn.devcxl.photosync.editor.domain.Mat3
import cn.devcxl.photosync.editor.vision.SubjectMask

/**
 * Editable-mask conversion used by [CloudUploadSanitizer]'s BYOK upload path.
 *
 * A painted overlay travels as an alpha mask: painted pixels become editable (transparent) and the
 * rest stays preserved (opaque). The PNG written here contains only the alpha channel produced from
 * pixels, so no source metadata or text chunk can travel with it.
 */
internal object CloudMaskPngEncoder {

    /**
     * Converts [mask] into an editable mask bitmap at [width] x [height].
     *
     * Painted white strokes (coverage 1) become fully transparent (`alpha = 0`, editable), while
     * untouched black or fully transparent pixels become opaque (`alpha = 255`, preserved). RGB is
     * black; only the alpha channel carries the mask. Anti-aliased strokes keep their soft edges
     * because the source alpha is folded into the coverage.
     *
     * @param mask Painted overlay in any resolution.
     * @param width Target width, normally the sanitized upload width.
     * @param height Target height, normally the sanitized upload height.
     * @return A new `ARGB_8888` bitmap owned by the caller.
     */
    fun createEditableMaskBitmap(mask: Bitmap, width: Int, height: Int): Bitmap {
        require(width > 0 && height > 0) { "Mask dimensions must be positive" }
        val scaled = if (mask.width == width && mask.height == height) {
            mask
        } else {
            Bitmap.createScaledBitmap(mask, width, height, true)
        }
        try {
            val pixels = IntArray(width * height)
            scaled.getPixels(pixels, 0, width, 0, 0, width, height)
            for (index in pixels.indices) {
                val color = pixels[index]
                val alpha = Color.alpha(color)
                val luminance = colorLuminance(color)
                val coverage = luminance * alpha / 255
                pixels[index] = Color.argb(255 - coverage, 0, 0, 0)
            }
            val editable = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            editable.setPixels(pixels, 0, width, 0, 0, width, height)
            return editable
        } finally {
            if (scaled !== mask) scaled.recycle()
        }
    }

    /**
     * Converts an inverted [subject] mask into an editable mask at [width] x [height].
     *
     * The background is the edit target, so background pixels become fully transparent
     * (`alpha = 0`, editable) while the subject stays opaque (`alpha = 255`, preserved). The subject
     * mask is sampled through [inverse], the same Pass A mapping the frame used, so the provider
     * region still lines up after a crop or rotation.
     *
     * @return A new `ARGB_8888` bitmap owned by the caller.
     */
    fun createBackgroundEditableMaskBitmap(
        subject: SubjectMask,
        width: Int,
        height: Int,
        inverse: Mat3
    ): Bitmap {
        require(width > 0 && height > 0) { "Mask dimensions must be positive" }
        val coverage = CloudBlendMask.subjectCoverage(subject, width, height, inverse)
        val pixels = pixelsFromCoverage(coverage) { alpha -> Color.argb(alpha, 0, 0, 0) }
        val editable = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        editable.setPixels(pixels, 0, width, 0, 0, width, height)
        return editable
    }

    /**
     * Converts a subject [mask] into a painted-overlay bitmap: white where the subject is, black
     * elsewhere, opaque.
     *
     * Passing this through [createEditableMaskBitmap] turns the **subject** region into the editable
     * provider mask (transparent) and preserves the background, which is the subject-role request
     * semantics. [CloudBlendMask.paintedCoverage] on the same bitmap yields the subject coverage, so
     * the provider mask and the persisted blend coverage describe the same region. The coverage is
     * sampled through [inverse] so the uploaded mask uses the same Pass A mapping as the frame.
     *
     * @return A new `ARGB_8888` bitmap owned by the caller.
     */
    fun createSubjectPaintedBitmap(
        subject: SubjectMask,
        width: Int,
        height: Int,
        inverse: Mat3
    ): Bitmap {
        require(width > 0 && height > 0) { "Mask dimensions must be positive" }
        val coverage = CloudBlendMask.subjectCoverage(subject, width, height, inverse)
        val pixels = pixelsFromCoverage(coverage) { level -> Color.argb(BYTE_MAX, level, level, level) }
        val painted = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        painted.setPixels(pixels, 0, width, 0, 0, width, height)
        return painted
    }

    /**
     * Writes [mask] as a PNG without reinterpreting its alpha channel.
     *
     * Used by the inverted-subject mask, whose alpha is already the provider convention
     * (`0` editable, `255` preserved) but also has transparent *background* pixels: running it
     * through [createEditableMaskBitmap] would treat every transparent pixel as "untouched" and make
     * it opaque.
     *
     * @return [outputFile] after a successful encode.
     */
    fun writePreservingAlphaPng(mask: Bitmap, outputFile: File): File {
        var written = false
        try {
            outputFile.parentFile?.mkdirs()
            FileOutputStream(outputFile).use { out ->
                if (!mask.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                    throw CloudSanitizationException("Mask encoding failed")
                }
            }
            written = true
            return outputFile
        } finally {
            if (!written) outputFile.delete()
        }
    }

    /**
     * Writes an editable PNG of [mask] at [width] x [height] to [outputFile].
     *
     * @return [outputFile] after a successful encode.
     * @throws CloudSanitizationException when the PNG cannot be encoded; the partial file is
     *   deleted before the exception escapes.
     */
    fun writePng(mask: Bitmap, width: Int, height: Int, outputFile: File): File {
        val editable = createEditableMaskBitmap(mask, width, height)
        var written = false
        try {
            outputFile.parentFile?.mkdirs()
            FileOutputStream(outputFile).use { out ->
                if (!editable.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                    throw CloudSanitizationException("Mask encoding failed")
                }
            }
            written = true
            return outputFile
        } finally {
            editable.recycle()
            if (!written) outputFile.delete()
        }
    }

    /** Quantizes [coverage] to 8-bit levels and maps each level to an ARGB pixel. */
    private fun pixelsFromCoverage(coverage: FloatArray, argbOf: (level: Int) -> Int): IntArray =
        IntArray(coverage.size) { index ->
            val level = (coverage[index].coerceIn(0.0f, 1.0f) * BYTE_MAX + 0.5f).toInt()
                .coerceIn(0, BYTE_MAX)
            argbOf(level)
        }

    private fun colorLuminance(color: Int): Int {
        val red = Color.red(color)
        val green = Color.green(color)
        val blue = Color.blue(color)
        return (red * 299 + green * 587 + blue * 114) / 1000
    }

    private const val BYTE_MAX = 255
}
