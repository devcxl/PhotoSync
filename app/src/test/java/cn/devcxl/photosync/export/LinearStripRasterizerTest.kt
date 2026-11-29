package cn.devcxl.photosync.export

import java.nio.ByteBuffer
import java.nio.ByteOrder

import kotlin.math.roundToInt

import org.junit.Assert.assertEquals
import org.junit.Test

import cn.devcxl.photosync.editor.domain.BaseLook
import cn.devcxl.photosync.editor.domain.CameraDefaultLookMath
import cn.devcxl.photosync.wrapper.LinearRawBuffer

/**
 * Seam under test: [LinearStripRasterizer] — the pixel bridge between the linear export buffer and
 * the camera-default look of the legacy browse pipeline.
 *
 * The oracle is [CameraDefaultLookMath.renderLinearToSrgb] itself, so a drift between the export
 * strip and the shared look math fails here instead of in a gallery JPEG. Samples are exact in
 * binary16, so the half-float round trip cannot move the expected bytes.
 */
class LinearStripRasterizerTest {

    @Test
    fun shouldRenderEachPixelThroughTheCameraDefaultLook() {
        val samples = floatArrayOf(
            0.25f, 0.5f, 0.75f, 1.0f,
            1.0f, 0.5f, 0.25f, 1.0f,
            0.0f, 0.0f, 0.0f, 1.0f,
            0.5f, 0.0f, 1.0f, 1.0f
        )
        val buffer = bufferOf(width = 2, height = 2, samples = samples)
        val strip = stripBuffer(width = 2, rows = 2)

        LinearStripRasterizer(buffer).rasterize(rowStart = 0, rows = 2, destination = strip)

        assertStripEquals(expectedBytes(samples, gain = 1.0f), strip)
    }

    @Test
    fun shouldRenderOnlyTheRequestedRowBand() {
        val samples = floatArrayOf(
            0.25f, 0.5f, 0.75f, 1.0f,
            1.0f, 0.5f, 0.25f, 1.0f,
            0.0f, 0.0f, 0.0f, 1.0f,
            0.5f, 0.0f, 1.0f, 1.0f,
            0.75f, 0.75f, 0.0f, 1.0f,
            0.125f, 0.25f, 0.5f, 1.0f
        )
        val buffer = bufferOf(width = 2, height = 3, samples = samples)
        val strip = stripBuffer(width = 2, rows = 1)

        LinearStripRasterizer(buffer).rasterize(rowStart = 1, rows = 1, destination = strip)

        val middleRow = samples.copyOfRange(2 * 4, 2 * 2 * 4)
        assertStripEquals(expectedBytes(middleRow, gain = 1.0f), strip)
    }

    @Test
    fun shouldApplyTheBufferAutoBrightGain() {
        val samples = floatArrayOf(0.25f, 0.25f, 0.25f, 1.0f, 0.5f, 0.5f, 0.5f, 1.0f)
        val buffer = bufferOf(width = 2, height = 1, samples = samples, gain = 1.5f)
        val strip = stripBuffer(width = 2, rows = 1)

        LinearStripRasterizer(buffer).rasterize(rowStart = 0, rows = 1, destination = strip)

        assertStripEquals(expectedBytes(samples, gain = 1.5f), strip)
    }

    private fun bufferOf(
        width: Int,
        height: Int,
        samples: FloatArray,
        gain: Float = 1.0f
    ): LinearRawBuffer = LinearRawBuffer.fromSamples(
        width = width,
        height = height,
        autoBrightGain = gain,
        effectiveIso = 1600.0f,
        rgbaSamples = samples
    )

    private fun stripBuffer(width: Int, rows: Int): ByteBuffer =
        ByteBuffer.allocateDirect(width * rows * BYTES_PER_PIXEL).order(ByteOrder.nativeOrder())

    /** Expected `RGBA8` bytes for [samples] (four floats per pixel), top row first. */
    private fun expectedBytes(samples: FloatArray, gain: Float): ByteArray {
        val bytes = ByteArray(samples.size)
        var pixel = 0
        while (pixel * 4 < samples.size) {
            val display = CameraDefaultLookMath.renderLinearToSrgb(
                linearRed = samples[pixel * 4],
                linearGreen = samples[pixel * 4 + 1],
                linearBlue = samples[pixel * 4 + 2],
                autoBrightGain = gain,
                exposureEv = 0.0f,
                baseLook = BaseLook.CAMERA_DEFAULT
            )
            bytes[pixel * 4] = encode(display[0])
            bytes[pixel * 4 + 1] = encode(display[1])
            bytes[pixel * 4 + 2] = encode(display[2])
            bytes[pixel * 4 + 3] = OPAQUE
            pixel++
        }
        return bytes
    }

    private fun encode(value: Float): Byte =
        (value.coerceIn(0.0f, 1.0f) * MAX_CHANNEL).roundToInt().toByte()

    private fun assertStripEquals(expected: ByteArray, strip: ByteBuffer) {
        val actual = ByteArray(expected.size)
        val view = strip.duplicate()
        view.rewind()
        view.get(actual, 0, actual.size)
        assertEquals(expected.size, actual.size)
        for (index in expected.indices) {
            assertEquals("strip byte $index differs", expected[index], actual[index])
        }
    }

    private companion object {

        /** Bytes of one `RGBA8` texel. */
        const val BYTES_PER_PIXEL = 4

        /** Largest 8-bit channel value. */
        const val MAX_CHANNEL = 255.0f

        /** Fully opaque alpha byte. */
        val OPAQUE: Byte = 0xFF.toByte()
    }
}
