package cn.devcxl.photosync.editor.render

import java.util.concurrent.atomic.AtomicBoolean

import android.graphics.Bitmap

import kotlin.math.roundToInt

import timber.log.Timber

import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.LinearRawPreviewRenderer
import cn.devcxl.photosync.wrapper.LinearRawBuffer
import cn.devcxl.photosync.wrapper.RawWrapper

/**
 * Owns the throw-away 512px bitmap handed to one portrait analysis pass.
 *
 * The analysis cache stores only the graph-free inference snapshot, never this bitmap, so closing
 * the handle releases its pixels as soon as the pass finishes (or the prefetch is abandoned).
 */
internal class PortraitAnalysisBitmap(val bitmap: Bitmap?) : AutoCloseable {

    private val closed = AtomicBoolean(false)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        if (bitmap != null && !bitmap.isRecycled) {
            bitmap.recycle()
        }
    }
}

/**
 * Decodes the independent analysis input for a background preview portrait pass.
 *
 * The analysis never needs the full preview decode: a long edge of at most [MAX_EDGE_PX] is plenty
 * for the 256px segmentation models. JPEG inputs are sampled directly down to that cap instead of
 * loading the 2048px preview first. RAW inputs prefer the embedded thumbnail when it is usable and
 * large enough, falling back to a 512px linear decode so a missing or tiny thumbnail never leaves
 * the analysis without pixels.
 *
 * This input is decoded per pass and is deliberately **not** cached: the resident memory budget
 * remains the single source entry in [RecentEditorSourceCache] plus the four analysis snapshots in
 * [cn.devcxl.photosync.editor.vision.PortraitPreviewCache].
 */
internal class PortraitAnalysisInputDecoder(
    private val maxEdgePx: Int = MAX_EDGE_PX,
    private val decodeJpeg: (sourcePath: String, maxEdgePx: Int) -> Bitmap? = { path, cap ->
        EditorBitmapLoader.loadUprightPreviewBitmap(path, isRaw = false, maxEdgePx = cap)
    },
    private val decodeRawThumbnail: (sourcePath: String, maxEdgePx: Int) -> Bitmap? = { path, cap ->
        RawWrapper.decodeThumbnailBitmap(path, cap)
    },
    private val decodeRawLinear: (sourcePath: String, maxEdgePx: Int) -> LinearRawBuffer? = { path, cap ->
        RawWrapper.decodeToLinearRgba16F(path, cap)
    },
    private val renderRawLinear: (LinearRawBuffer, Int) -> Bitmap? = { linear, cap ->
        Bitmap.createBitmap(
            LinearRawPreviewRenderer.renderArgb(
                source = linear,
                graph = EditGraph(),
                fullResolutionShortEdge = cap
            ),
            linear.width,
            linear.height,
            Bitmap.Config.ARGB_8888
        )
    }
) {

    private val cap = maxEdgePx.coerceAtLeast(1)

    fun decode(sourcePath: String, isRaw: Boolean): Bitmap? {
        if (sourcePath.isBlank()) return null
        return try {
            if (isRaw) decodeRawInput(sourcePath) else decodeJpegInput(sourcePath)
        } catch (oom: OutOfMemoryError) {
            Timber.e(oom, "OOM while decoding the portrait analysis input")
            null
        } catch (error: LinkageError) {
            Timber.w(error, "Native portrait analysis input decode unavailable")
            null
        } catch (error: RuntimeException) {
            Timber.w(error, "Portrait analysis input decode failed")
            null
        }
    }

    private fun decodeJpegInput(sourcePath: String): Bitmap? {
        val decoded = decodeJpeg(sourcePath, cap) ?: return null
        return scaleDownToCap(decoded)
    }

    private fun decodeRawInput(sourcePath: String): Bitmap? {
        val thumbnail = try {
            decodeRawThumbnail(sourcePath, cap)
        } catch (error: LinkageError) {
            Timber.w(error, "Embedded RAW thumbnail decode unavailable")
            null
        } catch (error: RuntimeException) {
            Timber.w(error, "Embedded RAW thumbnail decode failed")
            null
        }
        if (thumbnail != null) {
            if (isUsableThumbnail(thumbnail)) {
                return scaleDownToCap(thumbnail)
            }
            if (!thumbnail.isRecycled) thumbnail.recycle()
        }
        val linear = decodeRawLinear(sourcePath, cap) ?: return null
        val rendered = renderRawLinear(linear, cap) ?: return null
        return scaleDownToCap(rendered)
    }

    /**
     * An embedded thumbnail smaller than the analysis cap would silently lower the mask/skin-gating
     * resolution, so the caller falls back to a linear decode at the full 512px cap instead.
     */
    private fun isUsableThumbnail(bitmap: Bitmap): Boolean {
        if (bitmap.isRecycled) return false
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return false
        return maxOf(width, height) >= cap
    }

    private fun scaleDownToCap(bitmap: Bitmap): Bitmap {
        if (bitmap.isRecycled) return bitmap
        val longEdge = maxOf(bitmap.width, bitmap.height)
        if (longEdge <= cap) return bitmap
        val scale = cap.toFloat() / longEdge.toFloat()
        val width = (bitmap.width * scale).roundToInt().coerceAtLeast(1)
        val height = (bitmap.height * scale).roundToInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(bitmap, width, height, true)
        if (scaled !== bitmap) bitmap.recycle()
        return scaled
    }

    companion object {
        const val MAX_EDGE_PX = 512
    }
}

/** Process-wide decoder used by the background preview portrait path. */
internal object PortraitAnalysisInput {

    const val MAX_EDGE_PX = PortraitAnalysisInputDecoder.MAX_EDGE_PX

    private val decoder = PortraitAnalysisInputDecoder()

    fun decode(sourcePath: String, isRaw: Boolean): Bitmap? = decoder.decode(sourcePath, isRaw)
}
