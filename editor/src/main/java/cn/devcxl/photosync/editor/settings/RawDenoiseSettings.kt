package cn.devcxl.photosync.editor.settings

/**
 * Whether the main-screen RAW export runs the TreeNet Light denoiser (spec §6.2).
 *
 * The decision itself belongs to `AutoHighIsoGate`; this key only states the user's intent. The
 * editor's own denoise switch lives in `EditGraph` and is not constrained by this key.
 */
enum class RawDenoiseExportMode {

    /** Never denoise; the 8-bit RAW export path runs unchanged and shows no hint. */
    OFF,

    /** Denoise only when `effectiveIso` reaches the configured [RawDenoiseIsoThreshold]. */
    AUTO_HIGH_ISO,

    /** Always denoise, whatever the ISO is. */
    ALWAYS
}

/**
 * ISO threshold of [RawDenoiseExportMode.AUTO_HIGH_ISO].
 *
 * An enum rather than a bare integer so intermediate values such as `1800` cannot be persisted.
 * The measured crossover is around ISO 2000–3200; the default 1600 is paired with the default
 * strength of 70 %, so a partially blended result is the worst case in that band.
 *
 * @property iso Threshold in camera ISO.
 */
enum class RawDenoiseIsoThreshold(val iso: Int) {

    /** ISO 1600, the documented default. */
    ISO_1600(1600),

    /** ISO 3200, the crossover measured on the synthetic noise bench. */
    ISO_3200(3200),

    /** ISO 6400, the conservative choice for visibly noisy sensors. */
    ISO_6400(6400)
}
