package cn.devcxl.photosync.editor.vision

import kotlin.math.max

/**
 * Per-pixel source-domain protection of the RAW denoise result (spec §6.3).
 *
 * The pinned model hard-clips its output to `[0, 1]`, so any linear value above the display white
 * point (`> 1.0` after the auto-bright gain) would be irreversibly crushed to exactly `1.0`; values
 * below `0` are clipped to `0`, and a small negative reading such as `-0.05` is even "invented"
 * back as `+0.011` instead of staying black. Two ramps therefore mask the model where the
 * measurement says it cannot be trusted:
 *
 * ```
 * w_hl = 1 - smoothstep(0.92, 1.0, peak)   // headroom: 0 from 1.0 up, 1 below 0.92
 * w_lo = smoothstep(0.004, 0.02, peak)     // deep-shadow floor: 0 near black
 * w    = w_hl × w_lo
 * ```
 *
 * The guard is purely geometric: the thresholds are anchored on the measured artefact magnitudes
 * (0.011 of invented shadow, 0.029 of local over-white, and the hard 1.0 clip), not on a measured
 * ISO crossover. Both ramps are C1-continuous (the smoothstep derivative is zero at both ends),
 * so no visible band can form at `0.92` or at `0.004`.
 *
 * The engine applies `w` as `out = src + strength × w × (denoised - src)`; the preview cache of the
 * editor stores the strength-independent half, `guarded = w × denoised + (1 - w) × src`.
 */
object HighlightHeadroomGuard {

    /** Lowest accepted auto-bright gain; the identity in display space. */
    const val MIN_GAIN: Float = 1.0f

    /** Highest accepted auto-bright gain, matching `LinearRawBuffer.autoBrightGain`. */
    const val MAX_GAIN: Float = 4.0f

    /** Display-domain peak where the headroom ramp starts to fade the model out. */
    const val PEAK_RAMP_START: Float = 0.92f

    /** Display-domain peak where the model is fully masked; `≥` this value keeps the source. */
    const val PEAK_RAMP_END: Float = 1.0f

    /** Display-domain peak below which the deep-shadow floor masks the model. */
    const val FLOOR_RAMP_START: Float = 0.004f

    /** Display-domain peak above which the deep-shadow floor is fully open. */
    const val FLOOR_RAMP_END: Float = 0.02f

    /**
     * Sanitises the auto-bright gain of the source buffer.
     *
     * @return [autoBrightGain] clamped to [MIN_GAIN]..[MAX_GAIN]; `0`, a negative value, NaN or
     *   infinity resolve to the nearest legal bound (NaN to [MIN_GAIN]).
     */
    fun gain(autoBrightGain: Float): Float = when {
        autoBrightGain.isNaN() -> MIN_GAIN
        autoBrightGain < MIN_GAIN -> MIN_GAIN
        autoBrightGain > MAX_GAIN -> MAX_GAIN
        else -> autoBrightGain
    }

    /**
     * Protection weight of one linear source pixel.
     *
     * @param red Linear source red, as stored in the buffer (before the auto-bright gain).
     * @param green Linear source green.
     * @param blue Linear source blue.
     * @param autoBrightGain Gain of `LinearRawBuffer.autoBrightGain`; sanitised by [gain] first.
     * @return `0` for the whole `peak ≥ 0.92`-to-`1.0` headroom band, `0` for `peak ≤ 0.004`,
     *   and a smooth `0..1` weight in between.
     */
    fun weight(red: Float, green: Float, blue: Float, autoBrightGain: Float): Float {
        val safeGain = gain(autoBrightGain)
        val peak = max(red, max(green, blue)) * safeGain
        return (1.0f - smoothstep(PEAK_RAMP_START, PEAK_RAMP_END, peak)) *
            smoothstep(FLOOR_RAMP_START, FLOOR_RAMP_END, peak)
    }

    /**
     * The strength-independent half of the result: `w × denoised + (1 - w) × src`.
     *
     * Endpoints are exact: `weight <= 0` returns [source] bit-for-bit and `weight >= 1` returns
     * [denoised] bit-for-bit, which is what makes the headroom band byte-identical to the source.
     *
     * @param source Linear value of the source pixel, already in the buffer domain.
     * @param denoised Model value of the same pixel and channel, converted back to the buffer domain
     *   by `Rec2020Matrix` and divided by the gain.
     * @param weight Result of [weight] for that pixel.
     */
    fun guarded(source: Float, denoised: Float, weight: Float): Float = when {
        weight <= 0.0f -> source
        weight >= 1.0f -> denoised
        else -> weight * denoised + (1.0f - weight) * source
    }

    /**
     * Linear strength mix `lerp(src, guarded, strength)`.
     *
     * @param strength Fraction in `0..1`, i.e. the user's `0..100` percent divided by 100.
     * @return [source] exactly at `strength <= 0` and [guarded] exactly at `strength >= 1`, so a
     *   zero strength is a whole-image identity and a full strength is the guarded model output.
     */
    fun mix(source: Float, guarded: Float, strength: Float): Float = when {
        strength <= 0.0f -> source
        strength >= 1.0f -> guarded
        else -> source + (guarded - source) * strength
    }

    /**
     * Standard C1 smoothstep.
     *
     * @param edge0 Left edge; the result is `0` at or below it.
     * @param edge1 Right edge; the result is `1` at or above it.
     * @throws IllegalArgumentException when the edges are not strictly increasing.
     */
    fun smoothstep(edge0: Float, edge1: Float, value: Float): Float {
        require(edge1 > edge0) { "Smoothstep edges must increase" }
        val t = ((value - edge0) / (edge1 - edge0)).coerceIn(0.0f, 1.0f)
        return t * t * (3.0f - 2.0f * t)
    }
}
