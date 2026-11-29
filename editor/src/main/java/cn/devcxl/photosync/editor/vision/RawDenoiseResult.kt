package cn.devcxl.photosync.editor.vision

import cn.devcxl.photosync.wrapper.LinearRawBuffer

/** Why a RAW denoise run produced no buffer (spec §6.3). */
enum class RawDenoiseFailure {

    /** The pinned artifact is not installed; the caller must skip inference, not retry. */
    MODEL_MISSING,

    /** ONNX Runtime refused the model or the inference threw a recoverable error. */
    SESSION_UNAVAILABLE,

    /** The native allocation could not be satisfied; the session was released. */
    OUT_OF_MEMORY,

    /** The calling coroutine was cancelled, usually by the user leaving the export. */
    CANCELLED,

    /** The loaded graph is not the pinned FP16 `input` + `cond` → `output` contract. */
    BAD_SIGNATURE
}

/** Result of one RAW denoise run. */
sealed interface RawDenoiseResult {

    /**
     * A denoised linear buffer.
     *
     * @property buffer Source dimensions, gain and effective ISO are preserved; a zero strength
     *   returns the source instance itself, because the run is then a whole-image identity.
     * @property tiles Number of model inferences that ran.
     * @property elapsedMs Wall-clock time of the run, `0` when no tile ran.
     */
    data class Success(
        val buffer: LinearRawBuffer,
        val tiles: Int,
        val elapsedMs: Long
    ) : RawDenoiseResult

    /**
     * A run that stopped without producing a buffer.
     *
     * @property reason Machine-readable cause the UI maps to a hint or a silent fallback.
     * @property cause Underlying failure, or `null` when nothing was thrown (e.g. a bad signature).
     */
    data class Failure(
        val reason: RawDenoiseFailure,
        val cause: Throwable?
    ) : RawDenoiseResult
}
