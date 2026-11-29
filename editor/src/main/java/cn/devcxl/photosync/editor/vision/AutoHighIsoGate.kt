package cn.devcxl.photosync.editor.vision

import cn.devcxl.photosync.editor.settings.RawDenoiseExportMode
import cn.devcxl.photosync.editor.settings.RawDenoiseIsoThreshold

/** What the main-screen RAW export does with the AI denoiser (spec §7.2). */
enum class RawExportDenoiseDecision {

    /** Decode linear, run the denoiser, then encode the JPEG from the denoised buffer. */
    DENOISE,

    /** Keep the legacy 8-bit export and tell the user once that the model is not installed. */
    LEGACY_INSTALL_HINT,

    /** Keep the legacy 8-bit export without any hint. */
    LEGACY_SILENT
}

/**
 * The `AutoHighIsoGate` of the RAW export path (spec §7.2).
 *
 * The gate exists because the model has **no "off" mode**: `cond ≈ 0` still changes a clean image
 * by 0.0155 on average and drops a synthetic ISO 100 frame from 51.1 dB to 39.6 dB PSNR, while
 * from ISO ≈3200 on it is a net win. Below the threshold the only correct action is to skip
 * inference entirely, which is what [RawExportDenoiseDecision.LEGACY_SILENT] means.
 *
 * The three short circuits run before the ISO check, so a caller can decide *not* to decode a
 * full-resolution linear frame at all: `OFF`, `strength == 0` and "model missing" are answered
 * without ever touching ISO.
 */
object AutoHighIsoGate {

    /**
     * Applies the six rules of spec §7.2 in order.
     *
     * @param mode User intent; [RawDenoiseExportMode.OFF] means the legacy path, no hint.
     * @param strength User strength in `0..100`; `0` is an identity and also skips inference.
     * @param effectiveIso Camera ISO times the auto-bright gain, read from the linear buffer.
     * @param threshold Threshold of [RawDenoiseExportMode.AUTO_HIGH_ISO].
     * @param modelInstalled True when the pinned catalog artifact is installed and verified.
     * @return [RawExportDenoiseDecision.DENOISE], [RawExportDenoiseDecision.LEGACY_INSTALL_HINT]
     *   or [RawExportDenoiseDecision.LEGACY_SILENT].
     */
    fun decide(
        mode: RawDenoiseExportMode,
        strength: Int,
        effectiveIso: Float,
        threshold: RawDenoiseIsoThreshold,
        modelInstalled: Boolean
    ): RawExportDenoiseDecision = when {
        mode == RawDenoiseExportMode.OFF -> RawExportDenoiseDecision.LEGACY_SILENT
        strength <= 0 -> RawExportDenoiseDecision.LEGACY_SILENT
        !modelInstalled -> RawExportDenoiseDecision.LEGACY_INSTALL_HINT
        mode == RawDenoiseExportMode.ALWAYS -> RawExportDenoiseDecision.DENOISE
        effectiveIso >= threshold.iso.toFloat() -> RawExportDenoiseDecision.DENOISE
        else -> RawExportDenoiseDecision.LEGACY_SILENT
    }
}

/**
 * Convenience entry point with the same rules as [AutoHighIsoGate.decide].
 *
 * Kept as a top-level function because the export path reads it as a pure decision function, not as
 * an object member.
 */
fun decideRawExportDenoise(
    mode: RawDenoiseExportMode,
    strength: Int,
    effectiveIso: Float,
    threshold: RawDenoiseIsoThreshold,
    modelInstalled: Boolean
): RawExportDenoiseDecision = AutoHighIsoGate.decide(
    mode = mode,
    strength = strength,
    effectiveIso = effectiveIso,
    threshold = threshold,
    modelInstalled = modelInstalled
)
