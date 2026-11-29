package cn.devcxl.photosync.editor.domain

import kotlin.math.abs
import kotlin.random.Random

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Seam under test: [Rec2020Matrix] — the D65 linear sRGB ⇄ Rec.2020 conversion of the denoiser.
 *
 * The round trip is the numerically binding part: the model is fed linear Rec.2020 and its output
 * is converted back, so an error of the two matrices adds directly to the denoised pixels.
 */
class Rec2020MatrixTest {

    @Test
    fun shouldSumToItsRowToOne_whenTheTwoSpacesShareTheWhitePoint() {
        for (row in 0 until Rec2020Matrix.DIMENSION) {
            val toRec2020 = Rec2020Matrix.sRgbToRec2020Row(row)
            val toSrgb = Rec2020Matrix.rec2020ToSrgbRow(row)
            assertEquals("sRGB→Rec.2020 row $row must sum to one", 1.0f, toRec2020.sum(), ROW_SUM_TOLERANCE)
            assertEquals("Rec.2020→sRGB row $row must sum to one", 1.0f, toSrgb.sum(), ROW_SUM_TOLERANCE)
        }
    }

    @Test
    fun shouldMapNeutralGreyOntoItself_whenTheConversionHasNoCast() {
        val destination = FloatArray(Rec2020Matrix.DIMENSION)

        Rec2020Matrix.toRec2020(0.18f, 0.18f, 0.18f, destination)
        for (channel in 0 until Rec2020Matrix.DIMENSION) {
            assertEquals(0.18f, destination[channel], NEUTRAL_TOLERANCE)
        }

        Rec2020Matrix.toSrgb(destination[0], destination[1], destination[2], destination)
        for (channel in 0 until Rec2020Matrix.DIMENSION) {
            assertEquals(0.18f, destination[channel], NEUTRAL_TOLERANCE)
        }
    }

    @Test
    fun shouldRoundTripBelowTheTolerance_whenTwentyThousandSamplesAreConverted() {
        val random = Random(SPEC_SEED)
        val converted = FloatArray(Rec2020Matrix.DIMENSION)
        var maxError = 0.0f
        var maxErrorSample = ""
        repeat(ROUND_TRIP_SAMPLES) {
            val red = random.nextFloat()
            val green = random.nextFloat()
            val blue = random.nextFloat()
            Rec2020Matrix.toRec2020(red, green, blue, converted)
            Rec2020Matrix.toSrgb(converted[0], converted[1], converted[2], converted)
            for (channel in 0 until Rec2020Matrix.DIMENSION) {
                val original = channelValue(channel, red, green, blue)
                val error = abs(converted[channel] - original)
                if (error > maxError) {
                    maxError = error
                    maxErrorSample = "channel $channel of ($red, $green, $blue)"
                }
            }
        }
        assertTrue(
            "round-trip error $maxError at $maxErrorSample must stay below $ROUND_TRIP_TOLERANCE",
            maxError < ROUND_TRIP_TOLERANCE
        )
    }

    @Test
    fun shouldRejectAnIllShapedMatrixOrDestination_whenTransforming() {
        assertThrows(IllegalArgumentException::class.java) {
            Rec2020Matrix.transform(floatArrayOf(1.0f, 0.0f), 0.1f, 0.2f, 0.3f, FloatArray(3))
        }
        assertThrows(IllegalArgumentException::class.java) {
            Rec2020Matrix.sRgbToRec2020Row(3)
        }
        assertThrows(IllegalArgumentException::class.java) {
            Rec2020Matrix.rec2020ToSrgbRow(-1)
        }
    }

    private fun channelValue(channel: Int, red: Float, green: Float, blue: Float): Float =
        when (channel) {
            0 -> red
            1 -> green
            else -> blue
        }

    private companion object {
        const val SPEC_SEED = 20261129
        const val ROUND_TRIP_SAMPLES = 20_000
        const val ROW_SUM_TOLERANCE = 1e-6f
        const val NEUTRAL_TOLERANCE = 1e-6f
        const val ROUND_TRIP_TOLERANCE = 1e-5f
    }
}
