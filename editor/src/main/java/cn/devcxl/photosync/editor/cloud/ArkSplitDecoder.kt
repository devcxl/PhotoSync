package cn.devcxl.photosync.editor.cloud

import android.graphics.Bitmap
import android.graphics.BitmapFactory

import timber.log.Timber

/**
 * One decoded Ark split layer.
 *
 * @property sourceWidth Width before downsampling; bounds are expressed in this coordinate space.
 * @property sourceHeight Height before downsampling.
 */
class ArkSplitDecodedLayer(
    val descriptor: ArkSplitLayerDescriptor,
    val bitmap: Bitmap,
    val sourceWidth: Int,
    val sourceHeight: Int
)

/** Result of decoding one split layer payload. */
sealed interface ArkSplitDecode {

    /** The parsed and decoded split: base frame plus placed layers, all within the budget. */
    class Ok(val base: ArkSplitDecodedLayer, val layers: List<ArkSplitDecodedLayer>) : ArkSplitDecode

    /** The response cannot be turned into pixels. */
    class Failed(val defect: ArkSplitDefect, val message: String? = null) : ArkSplitDecode
}

/**
 * Decodes an [ArkSplitParse.Ok] under a hard memory budget.
 *
 * Decoding is the only step that allocates provider-controlled sizes, so it is also the step that
 * enforces them:
 * - every image is bounds-checked before its pixels are read;
 * - the long edge is sampled down to the output frame, because a split is only ever composed at
 *   that size;
 * - every admitted image spends from one cumulative budget, so many medium layers cannot add up to
 *   an out-of-memory kill;
 * - placed-layer bounds must lie inside the decoded base frame, and a layer whose own aspect
 *   disagrees with both the base and its bounds is rejected.
 *
 * Decoded bitmaps are owned by the caller and must be recycled.
 *
 * @param frameLongEdgePx Long edge of the composition target.
 * @param budgetPixels Cumulative decoded-pixel budget; defaults to
 *   [ArkSplitLimits.totalPixelBudget] of the target frame.
 */
internal class ArkSplitDecoder(
    frameLongEdgePx: Int,
    framePixels: Long,
    budgetPixels: Long = ArkSplitLimits.totalPixelBudget(framePixels)
) {

    private val sampleLongEdge = frameLongEdgePx.coerceAtLeast(1)
    private val budget = budgetPixels.coerceAtLeast(1L)
    private var spentPixels = 0L

    /** Decodes [parsed] completely, or fails on the first unusable entry after recycling. */
    fun decode(parsed: ArkSplitParse.Ok): ArkSplitDecode {
        val base = when (val decoded = decodeOne(parsed.base)) {
            is One.Failed -> return ArkSplitDecode.Failed(decoded.defect)
            is One.Ok -> decoded.layer
        }
        val layers = mutableListOf<ArkSplitDecodedLayer>()
        for (descriptor in parsed.layers) {
            val bounds = descriptor.bounds
            if (bounds == null) {
                recycle(base)
                layers.forEach { recycle(it) }
                return ArkSplitDecode.Failed(ArkSplitDefect.LAYER_WITHOUT_BOUNDS)
            }
            if (bounds.right > base.sourceWidth || bounds.bottom > base.sourceHeight) {
                recycle(base)
                layers.forEach { recycle(it) }
                return ArkSplitDecode.Failed(ArkSplitDefect.BOUNDS_OUT_OF_RANGE)
            }
            when (val decoded = decodeOne(descriptor)) {
                is One.Failed -> {
                    recycle(base)
                    layers.forEach { recycle(it) }
                    return ArkSplitDecode.Failed(decoded.defect)
                }
                is One.Ok -> {
                    if (!placementIsConsistent(decoded.layer, base)) {
                        recycle(decoded.layer)
                        recycle(base)
                        layers.forEach { recycle(it) }
                        return ArkSplitDecode.Failed(ArkSplitDefect.UNEXPECTED_LAYER_SIZE)
                    }
                    layers += decoded.layer
                }
            }
        }
        return ArkSplitDecode.Ok(base, layers)
    }

    private fun decodeOne(descriptor: ArkSplitLayerDescriptor): One {
        val bytes = when (val payload = descriptor.payload) {
            is ArkSplitPayload.Inline -> payload.bytes
            // Remote payloads are downloaded by the provider before decoding.
            is ArkSplitPayload.Remote -> return One.Failed(ArkSplitDefect.EMPTY_PAYLOAD)
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (!ArkSplitLimits.admitsImage(width, height)) {
            Timber.w("Ark split layer rejected: decoded extent is outside the accepted range")
            return One.Failed(ArkSplitDefect.NOT_AN_IMAGE)
        }
        val sample = sampleSizeFor(width, height)
        val scaledWidth = ((width + sample - 1) / sample).coerceAtLeast(1)
        val scaledHeight = ((height + sample - 1) / sample).coerceAtLeast(1)
        val pixels = scaledWidth.toLong() * scaledHeight
        if (spentPixels + pixels > budget) {
            Timber.w("Ark split layer rejected: cumulative pixel budget would be exceeded")
            return One.Failed(ArkSplitDefect.PIXEL_BUDGET_EXCEEDED)
        }
        val bitmap = BitmapFactory.decodeByteArray(
            bytes,
            0,
            bytes.size,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
        ) ?: return One.Failed(ArkSplitDefect.NOT_AN_IMAGE)
        if (bitmap.width <= 0 || bitmap.height <= 0) {
            bitmap.recycle()
            return One.Failed(ArkSplitDefect.NOT_AN_IMAGE)
        }
        spentPixels += bitmap.width.toLong() * bitmap.height
        return One.Ok(ArkSplitDecodedLayer(descriptor, bitmap, width, height))
    }

    /**
     * A placed layer is consistent when it is either a full base frame or a crop matching its bounds
     * aspect. Anything else means the provider and the bounds disagree about what the layer covers.
     */
    private fun placementIsConsistent(layer: ArkSplitDecodedLayer, base: ArkSplitDecodedLayer): Boolean {
        val bounds = layer.descriptor.bounds ?: return true
        if (layer.bitmap.width == base.bitmap.width && layer.bitmap.height == base.bitmap.height) {
            return true
        }
        val layerAspect = layer.bitmap.width.toFloat() / layer.bitmap.height
        val baseAspect = base.sourceWidth.toFloat() / base.sourceHeight
        val boundsAspect = bounds.width.toFloat() / bounds.height
        return drift(layerAspect, boundsAspect) <= MAX_LAYER_ASPECT_DRIFT ||
            drift(layerAspect, baseAspect) <= MAX_LAYER_ASPECT_DRIFT
    }

    private fun drift(actual: Float, expected: Float): Float {
        if (!actual.isFinite() || !expected.isFinite() || expected <= 0.0f) return Float.MAX_VALUE
        return kotlin.math.abs(actual - expected) / expected
    }

    private fun sampleSizeFor(width: Int, height: Int): Int {
        var sample = 1
        while (width / sample > sampleLongEdge || height / sample > sampleLongEdge) {
            sample *= 2
        }
        return sample
    }

    private fun recycle(layer: ArkSplitDecodedLayer) {
        if (!layer.bitmap.isRecycled) layer.bitmap.recycle()
    }

    private sealed interface One {
        class Ok(val layer: ArkSplitDecodedLayer) : One

        class Failed(val defect: ArkSplitDefect) : One
    }

    private companion object {
        /** Relative aspect drift between a layer image and its bounds. */
        const val MAX_LAYER_ASPECT_DRIFT = 0.02f
    }
}
