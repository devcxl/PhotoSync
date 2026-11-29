package cn.devcxl.photosync.editor.vision

import kotlin.math.abs
import kotlin.random.Random

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Seam under test: [HighlightHeadroomGuard] — the source-domain protection of the linear headroom.
 *
 * The pinned model clips its own output to `[0, 1]`, so without this guard every pixel brighter
 * than the display white point would be crushed to exactly `1.0` and every near-black pixel could
 * be "invented" back to a grey value.
 */
class HighlightHeadroomGuardTest {

    @Test
    fun shouldClampTheGain_whenTheBufferValueIsIllegal() {
        assertEquals(1.0f, HighlightHeadroomGuard.gain(0.0f), EXACT_TOLERANCE)
        assertEquals(1.0f, HighlightHeadroomGuard.gain(0.4f), EXACT_TOLERANCE)
        assertEquals(1.0f, HighlightHeadroomGuard.gain(-2.0f), EXACT_TOLERANCE)
        assertEquals(1.0f, HighlightHeadroomGuard.gain(Float.NaN), EXACT_TOLERANCE)
        assertEquals(1.0f, HighlightHeadroomGuard.gain(Float.NEGATIVE_INFINITY), EXACT_TOLERANCE)
        assertEquals(2.5f, HighlightHeadroomGuard.gain(2.5f), EXACT_TOLERANCE)
        assertEquals(4.0f, HighlightHeadroomGuard.gain(4.0f), EXACT_TOLERANCE)
        assertEquals(4.0f, HighlightHeadroomGuard.gain(9.0f), EXACT_TOLERANCE)
        assertEquals(4.0f, HighlightHeadroomGuard.gain(Float.POSITIVE_INFINITY), EXACT_TOLERANCE)
    }

    @Test
    fun shouldMaskTheModelFromTheHeadroomBand_whenTheDisplayPeakReachesTheWhitePoint() {
        for (peak in listOf(1.0f, 1.2f, 4.0f, 10.0f)) {
            assertEquals("peak $peak must be fully protected", 0.0f, guardWeight(peak), EXACT_TOLERANCE)
        }
        assertEquals(1.0f, guardWeight(0.9f), EXACT_TOLERANCE)
        assertEquals(1.0f, guardWeight(0.18f), EXACT_TOLERANCE)
    }

    @Test
    fun shouldKeepTheSourceBits_whenAProtectedPixelIsGuarded() {
        for (source in listOf(1.0f, 1.2f, 2.0f, 4.0f, 0.0f, -0.05f)) {
            val weight = guardWeight(source)
            assertEquals("weight of $source", 0.0f, weight, EXACT_TOLERANCE)
            assertEquals(
                "the guarded value of $source must equal the source exactly",
                source,
                HighlightHeadroomGuard.guarded(source, 0.5f, weight),
                0.0f
            )
            assertEquals(
                "a full-strength mix of a protected pixel must equal the source exactly",
                source,
                HighlightHeadroomGuard.mix(source, HighlightHeadroomGuard.guarded(source, 0.5f, weight), 1.0f),
                0.0f
            )
        }
    }

    @Test
    fun shouldMaskTheModelAtTheDeepShadowFloor_whenThePeakIsNearBlack() {
        assertEquals(0.0f, guardWeight(0.0f), EXACT_TOLERANCE)
        assertEquals(0.0f, guardWeight(0.002f), EXACT_TOLERANCE)
        assertEquals(0.0f, guardWeight(HighlightHeadroomGuard.FLOOR_RAMP_START), EXACT_TOLERANCE)
        assertEquals(0.0f, guardWeight(-0.05f), EXACT_TOLERANCE)
        assertEquals(1.0f, guardWeight(HighlightHeadroomGuard.FLOOR_RAMP_END), EXACT_TOLERANCE)
        assertEquals(1.0f, guardWeight(0.05f), EXACT_TOLERANCE)
    }

    @Test
    fun shouldScaleThePeakWithTheGain_whenTheSourceIsBrightened() {
        assertEquals(0.0f, HighlightHeadroomGuard.weight(0.5f, 0.5f, 0.5f, 2.5f), EXACT_TOLERANCE)
        assertEquals(1.0f, HighlightHeadroomGuard.weight(0.2f, 0.2f, 0.2f, 2.5f), EXACT_TOLERANCE)
        assertEquals(1.0f, HighlightHeadroomGuard.weight(0.2f, 0.2f, 0.2f, 0.5f), EXACT_TOLERANCE)
    }

    @Test
    fun shouldDecreaseMonotonically_whenWalkingTheHeadroomRamp() {
        var previous = HighlightHeadroomGuard.PEAK_RAMP_START
        var previousWeight = guardWeight(previous)
        assertEquals(1.0f, previousWeight, EXACT_TOLERANCE)
        for (step in 1..40) {
            val peak = previous + (HighlightHeadroomGuard.PEAK_RAMP_END - previous) * step / 40.0f
            val weight = guardWeight(peak)
            assertTrue("headroom weight must not increase at $peak", weight <= previousWeight)
            previous = peak
            previousWeight = weight
        }
        assertEquals(0.0f, guardWeight(HighlightHeadroomGuard.PEAK_RAMP_END), EXACT_TOLERANCE)
        assertEquals(0.0f, guardWeight(1.5f), EXACT_TOLERANCE)
    }

    @Test
    fun shouldIncreaseMonotonically_whenWalkingTheFloorRamp() {
        var previous = HighlightHeadroomGuard.FLOOR_RAMP_START
        var previousWeight = guardWeight(previous)
        assertEquals(0.0f, previousWeight, EXACT_TOLERANCE)
        for (step in 1..20) {
            val peak = previous + (HighlightHeadroomGuard.FLOOR_RAMP_END - previous) * step / 20.0f
            val weight = guardWeight(peak)
            assertTrue("floor weight must not decrease at $peak", weight >= previousWeight)
            previous = peak
            previousWeight = weight
        }
    }

    @Test
    fun shouldJoinTheFlatRegionsContinuously_whenTheRampsStartAndEnd() {
        for (edge in listOf(
            HighlightHeadroomGuard.PEAK_RAMP_START,
            HighlightHeadroomGuard.FLOOR_RAMP_START,
            HighlightHeadroomGuard.FLOOR_RAMP_END,
            HighlightHeadroomGuard.PEAK_RAMP_END
        )) {
            val slope = centralSlope(edge)
            assertTrue(
                "the weight must have no kink at $edge, slope was $slope",
                abs(slope) < KINK_TOLERANCE
            )
        }
        assertTrue("the floor ramp must actually move", centralSlope(0.008f) > 1.0f)
        assertTrue("the headroom ramp must actually move", centralSlope(0.96f) < -1.0f)
    }

    @Test
    fun shouldBeAWholeImageIdentity_whenTheStrengthIsZero() {
        val random = Random(IDENTITY_SEED)
        for (sample in 0 until IDENTITY_SAMPLES) {
            val source = random.nextFloat()
            val denoised = random.nextFloat() * 4.0f - 1.0f
            val gain = HighlightHeadroomGuard.gain(1.0f + random.nextFloat() * 3.0f)
            val weight = HighlightHeadroomGuard.weight(source, source, source, gain)
            val guarded = HighlightHeadroomGuard.guarded(source, denoised, weight)
            assertEquals(
                "strength 0 must keep sample $sample",
                source,
                HighlightHeadroomGuard.mix(source, guarded, 0.0f),
                0.0f
            )
        }
    }

    @Test
    fun shouldReturnTheGuardedValue_whenTheStrengthIsFull() {
        val random = Random(IDENTITY_SEED)
        repeat(IDENTITY_SAMPLES) {
            val source = random.nextFloat()
            val denoised = random.nextFloat()
            val weight = random.nextFloat()
            val guarded = HighlightHeadroomGuard.guarded(source, denoised, weight)
            assertEquals(
                guarded,
                HighlightHeadroomGuard.mix(source, guarded, 1.0f),
                0.0f
            )
        }
    }

    @Test
    fun shouldRejectAnInvertedSmoothstep_whenTheEdgesAreEqual() {
        val error = runCatching { HighlightHeadroomGuard.smoothstep(0.5f, 0.5f, 0.6f) }.exceptionOrNull()
        assertTrue("smoothstep edges must increase", error is IllegalArgumentException)
    }

    /** Weight of a neutral pixel whose display peak equals [peak] at gain 1. */
    private fun guardWeight(peak: Float): Float = HighlightHeadroomGuard.weight(peak, peak, peak, 1.0f)

    /** Slope of [guardWeight] around [peak]; a kink shows up as a slope of `O(jump)`. */
    private fun centralSlope(peak: Float): Float =
        (guardWeight(peak + DERIVATIVE_STEP) - guardWeight(peak - DERIVATIVE_STEP)) / (2.0f * DERIVATIVE_STEP)

    private companion object {
        const val EXACT_TOLERANCE = 1e-6f
        const val KINK_TOLERANCE = 1e-2f
        const val DERIVATIVE_STEP = 5e-7f
        const val IDENTITY_SEED = 20261129
        const val IDENTITY_SAMPLES = 512
    }
}
