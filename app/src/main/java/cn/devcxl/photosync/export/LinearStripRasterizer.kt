package cn.devcxl.photosync.export

import java.nio.ByteBuffer

import kotlin.math.roundToInt

import cn.devcxl.photosync.editor.domain.BaseLook
import cn.devcxl.photosync.editor.domain.CameraDefaultLookMath
import cn.devcxl.photosync.wrapper.JpegScanlineContract
import cn.devcxl.photosync.wrapper.LinearRawBuffer

/**
 * Converts linear RGBA16F rows into packed 8-bit sRGB RGBA scanlines.
 *
 * This is the Kotlin mirror of `raw_postprocess.cpp`'s browse-page look: each pixel goes through
 * [CameraDefaultLookMath.renderLinearToSrgb] with the buffer's own [LinearRawBuffer.autoBrightGain],
 * `exposureEv = 0` and [BaseLook.CAMERA_DEFAULT], which is the same white point and S-curve the
 * legacy eight-bit export applies. The rasterizer never holds a whole frame: callers feed it one
 * row strip at a time.
 *
 * @param source Linear buffer whose pixels are converted.
 * @param exposureEv Exposure adjustment in stops; the export path keeps `0`.
 * @param baseLook Display look inserted before the exposure adjustment.
 */
class LinearStripRasterizer(
    private val source: LinearRawBuffer,
    private val exposureEv: Float = 0.0f,
    private val baseLook: BaseLook = BaseLook.CAMERA_DEFAULT
) {

    /**
     * Rasterizes `rows` scanlines starting at [rowStart] into [destination].
     *
     * [destination] is rewound before it is filled, so the next consumer (the native encoder) always
     * sees the strip from offset zero. Its capacity must hold `width * rows * 4` bytes.
     *
     * @param rowStart First source row, zero-based and top-down.
     * @param rows Number of scanlines to convert.
     * @param destination Direct buffer that receives `RGBA8` texels.
     */
    fun rasterize(rowStart: Int, rows: Int, destination: ByteBuffer) {
        require(rowStart >= 0 && rows > 0) { "Strip must start at a row and contain at least one" }
        require(rowStart + rows <= source.height) { "Strip exceeds the source height" }
        require(destination.capacity() >= source.width * rows * BYTES_PER_PIXEL) {
            "Strip buffer cannot hold $rows rows of ${source.width} pixels"
        }
        destination.clear()
        val sample = FloatArray(CHANNELS)
        val firstPixel = rowStart * source.width
        var pixel = firstPixel
        val endPixel = firstPixel + source.width * rows
        while (pixel < endPixel) {
            source.readPixel(pixel, sample)
            val display = CameraDefaultLookMath.renderLinearToSrgb(
                linearRed = sample[0],
                linearGreen = sample[1],
                linearBlue = sample[2],
                autoBrightGain = source.autoBrightGain,
                exposureEv = exposureEv,
                baseLook = baseLook
            )
            destination.put(encodeChannel(display[0]))
            destination.put(encodeChannel(display[1]))
            destination.put(encodeChannel(display[2]))
            destination.put(ALPHA_OPAQUE)
            pixel++
        }
        destination.rewind()
    }

    private fun encodeChannel(value: Float): Byte =
        (value.coerceIn(0.0f, 1.0f) * MAX_CHANNEL_VALUE).roundToInt().toByte()

    private companion object {

        /** Four binary16 channels per linear pixel; alpha is ignored by the display look. */
        const val CHANNELS = 4

        /** Bytes of one 8-bit `RGBA` texel. */
        const val BYTES_PER_PIXEL = JpegScanlineContract.BYTES_PER_RGBA_PIXEL

        /** Largest 8-bit channel value. */
        const val MAX_CHANNEL_VALUE = 255.0f

        /** Fully opaque alpha byte of every exported texel. */
        const val ALPHA_OPAQUE = 0xFF.toByte()
    }
}
