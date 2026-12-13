package cn.devcxl.photosync.editor.cloud

import java.io.File
import java.util.UUID

import android.graphics.Bitmap

import kotlin.math.abs

/** One upload-mask staging folder under `cacheDir`, shared by the edit and relight paths. */
internal const val MASK_DIR_NAME = "cloud_masks"

/** A freshly generated layer is fully applied; the user may lower it with the slider. */
internal const val DEFAULT_OPACITY = 100

/** Relative aspect drift tolerated between a request frame and the returned image. */
internal const val ASPECT_DRIFT_TOLERANCE = 0.02f

/**
 * Relative difference between [actual] and the reference aspect [expected].
 *
 * @return [Float.MAX_VALUE] when either value is unusable, so a caller's `<= tolerance` check fails
 *   closed instead of accepting a degenerate answer.
 */
internal fun relativeAspectDrift(actual: Float, expected: Float): Float {
    if (!actual.isFinite() || !expected.isFinite() || expected <= 0.0f) return Float.MAX_VALUE
    return abs(actual - expected) / expected
}

/** True when the returned frame keeps the request frame's aspect within [ASPECT_DRIFT_TOLERANCE]. */
internal fun matchesAspect(source: Bitmap, result: Bitmap): Boolean {
    val sourceAspect = source.width.toFloat() / source.height.toFloat()
    val resultAspect = result.width.toFloat() / result.height.toFloat()
    return relativeAspectDrift(resultAspect, sourceAspect) <= ASPECT_DRIFT_TOLERANCE
}

/**
 * Writes [mask] as the editable provider PNG of one staged request.
 *
 * The file name is unique per request, so a cancelled request can never overwrite the mask of one
 * that is still in flight.
 *
 * @return The staged handle owned by the caller.
 */
internal fun writeEditableMask(
    mask: Bitmap,
    width: Int,
    height: Int,
    directory: File
): CloudUploadHandle {
    val file = File(directory, "cloud_mask_${UUID.randomUUID()}.png")
    CloudMaskPngEncoder.writePng(mask, width, height, file)
    return CloudUploadHandle(file, width, height)
}
