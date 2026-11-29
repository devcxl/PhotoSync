package cn.devcxl.photosync.editor.vision

import java.nio.ByteBuffer
import java.nio.ByteOrder

import cn.devcxl.photosync.editor.domain.HalfFloatBits
import cn.devcxl.photosync.editor.domain.Rec2020Matrix
import cn.devcxl.photosync.wrapper.LinearRawBuffer

/**
 * Half-float codec and blending of one TreeNet Light tile.
 *
 * The engine's scheduling stays in [RawDenoiser]; everything that touches the pixel format lives
 * here, so the two numeric contracts are in one place:
 *
 * 1. **Input**: `linear × gain` → `clamp(0, ∞)` → linear Rec.2020 → `clamp(0, 1)` → FP16 planar RGB.
 *    The graph's own normalisation (`mean = 0`, `std = 0.066650390625`) is deliberately not
 *    reproduced here: doing it twice would shift the whole frame.
 * 2. **Output**: FP16 planar RGB → linear sRGB → `÷ gain` → `w × model + (1 - w) × source` blended
 *    into the destination by `weight × (model - source)`, where `weight` is the product of the tile
 *    ramp, the [HighlightHeadroomGuard] weight and the strength.
 *
 * The destination starts as a copy of the source, so the running value is always a convex
 * combination of the source and the tiles that already ran; that is what lets the engine avoid a
 * whole-frame float accumulator (288 MB at 24 MP).
 */
internal object RawDenoiseTileCodec {

    /** Bytes of one `RGBA16F` texel. */
    private const val BYTES_PER_PIXEL = 8

    /** Bytes of one half-float channel. */
    private const val CHANNEL_BYTES = 2

    /** Planar channel count of the model tensors. */
    private const val PIXEL_CHANNELS = 3

    /**
     * Builds the `[1,3,H,W]` FP16 input of [tile] in planar R, G, B order.
     *
     * Pixels outside the image (only a single tile of a source smaller than the tile) replicate the
     * nearest edge pixel: zero padding would drag the global mean down and perturb the
     * squeeze-excitation statistics the graph derives from it.
     */
    fun encode(source: LinearRawBuffer, tile: RawDenoiseTile, gain: Float): ShortArray {
        val sourcePixels = source.rgba16fBuffer.duplicate().order(ByteOrder.nativeOrder())
        val sourceWidth = source.width
        val sourceHeight = source.height
        val extentWidth = tile.extentWidth
        val plane = tile.pixelCount
        val encoded = ShortArray(PIXEL_CHANNELS * plane)
        val converted = FloatArray(PIXEL_CHANNELS)
        for (y in 0 until tile.extentHeight) {
            val sourceY = (tile.originY + y).coerceIn(0, sourceHeight - 1)
            for (x in 0 until extentWidth) {
                val sourceX = (tile.originX + x).coerceIn(0, sourceWidth - 1)
                val offset = (sourceY * sourceWidth + sourceX) * BYTES_PER_PIXEL
                val index = y * extentWidth + x
                Rec2020Matrix.toRec2020(
                    displayLinear(sourcePixels.getShort(offset), gain),
                    displayLinear(sourcePixels.getShort(offset + CHANNEL_BYTES), gain),
                    displayLinear(sourcePixels.getShort(offset + 2 * CHANNEL_BYTES), gain),
                    converted
                )
                encoded[index] = HalfFloatBits.toBits(converted[0].coerceIn(0.0f, 1.0f))
                encoded[plane + index] = HalfFloatBits.toBits(converted[1].coerceIn(0.0f, 1.0f))
                encoded[2 * plane + index] = HalfFloatBits.toBits(converted[2].coerceIn(0.0f, 1.0f))
            }
        }
        return encoded
    }

    /**
     * Adds `weight × (model - source)` of [model] to [destination] over the tile's in-image area.
     *
     * @param strengthFraction User strength divided by 100.
     * @param gain Sanitised auto-bright gain the input was encoded with; the model output is
     *   divided by it to return to the buffer domain.
     */
    fun blend(
        source: LinearRawBuffer,
        destination: ByteBuffer,
        tile: RawDenoiseTile,
        model: ShortArray,
        strengthFraction: Float,
        gain: Float
    ) {
        val sourcePixels = source.rgba16fBuffer.duplicate().order(ByteOrder.nativeOrder())
        val destinationPixels = destination.duplicate().order(ByteOrder.nativeOrder())
        val plane = tile.pixelCount
        val sourceWidth = source.width
        val converted = FloatArray(PIXEL_CHANNELS)
        for (y in 0 until tile.validHeight) {
            for (x in 0 until tile.validWidth) {
                val sourceX = tile.originX + x
                val sourceY = tile.originY + y
                val offset = (sourceY * sourceWidth + sourceX) * BYTES_PER_PIXEL
                val sourceRed = HalfFloatBits.fromBits(sourcePixels.getShort(offset))
                val sourceGreen = HalfFloatBits.fromBits(sourcePixels.getShort(offset + CHANNEL_BYTES))
                val sourceBlue = HalfFloatBits.fromBits(sourcePixels.getShort(offset + 2 * CHANNEL_BYTES))
                val guardWeight = HighlightHeadroomGuard.weight(sourceRed, sourceGreen, sourceBlue, gain)
                val weight = RawDenoiseTileWeight.weightAt(tile, sourceX, sourceY) *
                    guardWeight * strengthFraction
                if (weight <= 0.0f) continue
                val index = y * tile.extentWidth + x
                Rec2020Matrix.toSrgb(
                    HalfFloatBits.fromBits(model[index]),
                    HalfFloatBits.fromBits(model[plane + index]),
                    HalfFloatBits.fromBits(model[2 * plane + index]),
                    converted
                )
                accumulate(destinationPixels, offset, sourceRed, converted[0] / gain, weight)
                accumulate(destinationPixels, offset + CHANNEL_BYTES, sourceGreen, converted[1] / gain, weight)
                accumulate(
                    destinationPixels,
                    offset + 2 * CHANNEL_BYTES,
                    sourceBlue,
                    converted[2] / gain,
                    weight
                )
            }
        }
    }

    /** Copies [source] into a fresh direct buffer so the caller's pixels stay untouched. */
    fun copyOf(source: LinearRawBuffer): ByteBuffer {
        val view = source.rgba16fBuffer.duplicate().order(ByteOrder.nativeOrder())
        view.rewind()
        val target = ByteBuffer.allocateDirect(view.limit()).order(ByteOrder.nativeOrder())
        target.put(view)
        target.rewind()
        return target
    }

    /** `destination += weight × (model - source)` for one half-float channel sample. */
    private fun accumulate(
        destination: ByteBuffer,
        offset: Int,
        source: Float,
        modelValue: Float,
        weight: Float
    ) {
        val current = HalfFloatBits.fromBits(destination.getShort(offset))
        destination.putShort(offset, HalfFloatBits.toBits(current + weight * (modelValue - source)))
    }

    /** Linear sample in the display domain: source × gain, clamped at zero. */
    private fun displayLinear(bits: Short, gain: Float): Float {
        val value = HalfFloatBits.fromBits(bits) * gain
        return if (value > 0.0f) value else 0.0f
    }
}
