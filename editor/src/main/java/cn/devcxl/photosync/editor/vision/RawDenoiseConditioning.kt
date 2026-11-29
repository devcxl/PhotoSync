package cn.devcxl.photosync.editor.vision

import cn.devcxl.photosync.editor.domain.HalfFloatBits

/**
 * The ISO conditioning scalar of the pinned TreeNet Light graph (`cond`, spec §6.3).
 *
 * The upstream manifest defines `cond = min(iso, 65535) / 6400`; the measured graph consumes it
 * exactly once, as a squeeze-excitation FiLM injection, and behaves smoothly over `0..10`:
 * `cond = 100` collapses the output (24.6 dB PSNR), so the value is clamped to the formula's own
 * ceiling `65535 / 6400 = 10.2398`. Below `cond ≈ 0.015` the model has no "off" mode and still
 * rewrites a clean frame, which is why the caller must skip inference rather than pass a zero.
 *
 * `effectiveIso` (camera ISO × auto-bright gain) is what the engine sends: brightening the frame by
 * one stop doubles the effective noise, so using the raw camera ISO would understate it.
 */
object RawDenoiseConditioning {

    /** Lowest accepted ISO; a zero, a negative or a NaN field lands here. */
    const val MIN_ISO: Float = 50.0f

    /** Highest accepted ISO, the saturation point of the conditioning formula. */
    const val MAX_ISO: Float = 65_535.0f

    /** Divisor of the conditioning formula; `ISO 6400` maps to `cond = 1`. */
    const val ISO_DIVISOR: Float = 6400.0f

    /** Ceiling of the conditioning scalar, `65535 / 6400`. */
    const val MAX_COND: Float = 10.24f

    /**
     * Resolves the ISO actually fed into the graph.
     *
     * @param isoOverride Manual correction from the editor; `null` means "use [effectiveIso]".
     * @param effectiveIso Camera ISO times the auto-bright gain, read from the linear buffer.
     * @return A finite value in [MIN_ISO]..[MAX_ISO].
     */
    fun condIso(isoOverride: Int?, effectiveIso: Float): Float {
        val iso = isoOverride?.toFloat() ?: effectiveIso
        return when {
            iso.isNaN() -> MIN_ISO
            iso < MIN_ISO -> MIN_ISO
            iso > MAX_ISO -> MAX_ISO
            else -> iso
        }
    }

    /**
     * Encodes [condIso] as the half-float bits of the `cond` tensor value.
     *
     * @param condIso Output of [condIso]; any finite value is clamped again, so the encoding is
     *   idempotent and cannot produce a NaN.
     */
    fun encode(condIso: Float): Short {
        val sanitized = if (condIso.isNaN()) MIN_ISO else condIso
        val cond = (minOf(sanitized, MAX_ISO) / ISO_DIVISOR).coerceIn(0.0f, MAX_COND)
        return HalfFloatBits.toBits(cond)
    }
}
