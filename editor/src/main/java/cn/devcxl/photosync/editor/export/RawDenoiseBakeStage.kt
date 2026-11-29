package cn.devcxl.photosync.editor.export

import kotlin.coroutines.CoroutineContext

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.editor.vision.RawDenoiseEngine
import cn.devcxl.photosync.editor.vision.RawDenoiseFailure
import cn.devcxl.photosync.editor.vision.RawDenoisePlan
import cn.devcxl.photosync.editor.vision.RawDenoisePlanner
import cn.devcxl.photosync.editor.vision.RawDenoiseResult
import cn.devcxl.photosync.wrapper.LinearRawBuffer

/**
 * Blocking RAW-denoise adapter of the bake pipeline.
 *
 * `BakeExporter` runs on a `Dispatchers.Default` worker and its source staging is deliberately
 * synchronous (native decode, GL upload, band loop), so the suspend engine is bridged with
 * [runBlocking] on the bake's own [coroutine]. Cancellation therefore propagates into the tile loop,
 * and a cancelled bake aborts instead of producing a half-denoised gallery entry.
 *
 * A missing/broken model is a **skip**, not a failure: the degradation matrix says every path
 * silently keeps the original pixels when the artifact is absent. An out-of-memory result is
 * propagated as [OutOfMemoryError] so `BakeExporter` fails exactly like a decode OOM.
 */
internal class RawDenoiseBakeStage(
    private val engine: RawDenoiseEngine,
    private val strength: Int,
    private val isoOverride: Int?,
    private val coroutine: CoroutineContext,
    private val onProgress: (completedTiles: Int, tileCount: Int) -> Unit = { _, _ -> }
) {

    /** The tile geometry row this stage runs with. */
    val denoiseSpec get() = engine.denoiseSpec

    /** Denoises a whole frame (Tier 1, Tier 3 and the Tier 2 reduced fallback). */
    fun denoiseWhole(buffer: LinearRawBuffer): LinearRawBuffer =
        denoise(buffer, plan = null)

    /**
     * Denoises one Tier 2 slice with the global grid anchored to the full source.
     *
     * @param originX Left edge of [buffer] inside the upright source.
     * @param originY Top edge of [buffer] inside the upright source.
     * @param sourceWidth Full upright source width the grid is anchored to.
     * @param sourceHeight Full upright source height.
     */
    fun denoiseSlice(
        buffer: LinearRawBuffer,
        originX: Int,
        originY: Int,
        sourceWidth: Int,
        sourceHeight: Int
    ): LinearRawBuffer = denoise(
        buffer = buffer,
        plan = RawDenoisePlanner.planRegion(
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight,
            regionLeft = originX,
            regionTop = originY,
            regionWidth = buffer.width,
            regionHeight = buffer.height,
            spec = denoiseSpec
        )
    )

    private fun denoise(buffer: LinearRawBuffer, plan: RawDenoisePlan?): LinearRawBuffer {
        if (strength <= 0) return buffer
        val result = runBlocking {
            withContext(coroutine) {
                engine.run(
                    source = buffer,
                    strength = strength,
                    isoOverride = isoOverride,
                    plan = plan,
                    onProgress = onProgress
                )
            }
        }
        return when (result) {
            is RawDenoiseResult.Success -> result.buffer
            is RawDenoiseResult.Failure -> when (result.reason) {
                RawDenoiseFailure.OUT_OF_MEMORY -> throw OutOfMemoryError("RAW denoise OOM")
                    .also { it.initCause(result.cause) }
                RawDenoiseFailure.CANCELLED -> throw CancellationException("RAW denoise cancelled")
                RawDenoiseFailure.MODEL_MISSING,
                RawDenoiseFailure.SESSION_UNAVAILABLE,
                RawDenoiseFailure.BAD_SIGNATURE -> {
                    Timber.w("RAW denoise skipped in the bake (%s)", result.reason)
                    buffer
                }
            }
        }
    }
}
