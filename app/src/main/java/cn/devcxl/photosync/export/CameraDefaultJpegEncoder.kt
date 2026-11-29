package cn.devcxl.photosync.export

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

import cn.devcxl.photosync.editor.domain.BaseLook
import cn.devcxl.photosync.wrapper.JpegScanlineContract
import cn.devcxl.photosync.wrapper.JpegStreamWriter
import cn.devcxl.photosync.wrapper.LinearRawBuffer

/**
 * Production [LinearJpegEncoder]: rasterizes 512-row strips and streams them to `libjpeg-turbo`.
 *
 * The encoder holds no whole-frame 8-bit buffer. Peak extra memory is one strip of
 * `width * stripRowsPx * 4` bytes (about 12 MB at 24 MP), which is what keeps the 183 MiB linear
 * frame of `TD-3` from being doubled again by an `ARGB_8888` bitmap.
 *
 * @param stripRowsPx Scanlines converted per callback; clamped to the image height.
 * @param exposureEv Exposure adjustment in stops; the export path keeps `0`.
 * @param baseLook Display look inserted before the exposure adjustment.
 */
class CameraDefaultJpegEncoder(
    private val stripRowsPx: Int = DEFAULT_STRIP_ROWS,
    private val exposureEv: Float = 0.0f,
    private val baseLook: BaseLook = BaseLook.CAMERA_DEFAULT
) : LinearJpegEncoder {

    /**
     * Encodes [source] into [output] and finishes the JPEG tail.
     *
     * @throws java.io.IOException when the native encoder rejects a strip or the image tail.
     */
    override fun encode(
        source: LinearRawBuffer,
        output: OutputStream,
        quality: Int,
        onRowsEncoded: (encodedRows: Int, totalRows: Int) -> Unit
    ) {
        require(stripRowsPx > 0) { "JPEG strip height must be positive" }
        val writer = JpegStreamWriter(output, source.width, source.height, quality)
        try {
            val rowsPerStrip = minOf(stripRowsPx, source.height)
            val strip = ByteBuffer
                .allocateDirect(source.width * rowsPerStrip * BYTES_PER_PIXEL)
                .order(ByteOrder.nativeOrder())
            val rasterizer = LinearStripRasterizer(source, exposureEv, baseLook)
            var row = 0
            while (row < source.height) {
                val rows = minOf(rowsPerStrip, source.height - row)
                rasterizer.rasterize(row, rows, strip)
                writer.writeStrip(strip, rows)
                row += rows
                onRowsEncoded(row, source.height)
            }
            writer.finish()
        } finally {
            writer.close()
        }
    }

    /** Default strip height; large enough to amortize JNI calls, small enough to stay near 12 MB. */
    companion object {

        /** Scanlines written per `writeStrip` call. */
        const val DEFAULT_STRIP_ROWS = 512

        /** Bytes of one `RGBA8` scanline pixel. */
        const val BYTES_PER_PIXEL = JpegScanlineContract.BYTES_PER_RGBA_PIXEL
    }
}
