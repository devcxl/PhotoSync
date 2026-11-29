package cn.devcxl.photosync.editor.vision

import java.nio.ByteBuffer

import kotlin.coroutines.CoroutineContext

import ai.onnxruntime.OrtException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import timber.log.Timber

import cn.devcxl.photosync.wrapper.LinearRawBuffer

/**
 * Linear-domain RAW denoising with the pinned TreeNet Light graph (spec §6.3).
 *
 * ## Pipeline
 * ```
 * plan (globally anchored 16-aligned tiles)
 *   → per tile: RawDenoiseTileCodec.encode  (linear×gain → clamp(0,∞) → Rec.2020 → clamp(0,1) → fp16)
 *   → model (output clipped to [0,1] by the graph)
 *   → RawDenoiseTileCodec.blend             (→ sRGB → ÷gain → headroom guard → strength → weights)
 * ```
 * The guard is what keeps the linear headroom the graph cannot represent: every pixel whose
 * display-domain peak reaches `1.0` keeps its source bytes instead of being crushed to `1.0`.
 *
 * ## Execution contract
 * - **One session, serial tiles**: every tile runs inside a single
 *   [OrtSessionManager.withSession] block, so the graph is optimised once and at most one native
 *   session is resident process-wide. The block never nests another `withSession` call.
 * - **Signature before pixels**: the FP16 `input` + `cond` → `output` signature is verified once,
 *   before the first tile, and a mismatch returns [RawDenoiseFailure.BAD_SIGNATURE] without
 *   touching the graph.
 * - **Incremental accumulation, no float accumulator**: because the tile weights sum to exactly
 *   one, the destination starts as a copy of the source and each tile adds
 *   `w × (model - source)`; the running value is always a convex combination of the two, so an
 *   extra whole-frame float buffer (288 MB at 24 MP) is never allocated.
 * - **Cooperative cancellation**: `ensureActive()` runs before and after every tile, and progress
 *   is reported as `(completed, total)` so both the export overlay and the editor bar can show
 *   `n/N`.
 * - **Memory safety**: `OutOfMemoryError` and `OrtException` are caught by the session manager,
 *   which closes the session; a denoise is an enhancement, so an out-of-memory run is abandoned
 *   rather than retried.
 *
 * The caller owns the dispatcher (`Dispatchers.Default`) and the source buffer's lifetime.
 *
 * @param sessionManager Process-wide single-flight ORT owner.
 * @param models Download/import owner that resolves the installed artifact path.
 * @param modelSpec Catalog entry to run; production keeps [AiModelCatalog.RAW_DENOISE_TREENET_LIGHT].
 * @param runner Tile executor; tests inject a fake.
 * @param clock Millisecond clock for the reported elapsed time.
 */
class RawDenoiser(
    private val sessionManager: OrtSessionManager,
    private val models: AiModelDownloadManager,
    private val modelSpec: AiModelSpec = AiModelCatalog.RAW_DENOISE_TREENET_LIGHT,
    private val runner: RawDenoiseRunner = OnnxRawDenoiseRunner(),
    private val clock: () -> Long = System::currentTimeMillis
) {

    /** True when the pinned artifact is installed with its exact byte size. */
    fun isInstalled(): Boolean = models.isInstalled(modelSpec)

    /**
     * Denoises [source] and returns a new linear buffer.
     *
     * @param source Full-resolution or downscaled linear RGBA16F buffer; never mutated.
     * @param strength Strength in `0..100`; `0` returns [source] unchanged without inference.
     * @param denoiseSpec Tile geometry row for the device tier.
     * @param isoOverride Manual ISO correction, or `null` to use `source.effectiveIso`.
     * @param plan Precomputed tile plan, used by a Tier 2 slice whose grid is anchored to the full
     *   frame; `null` plans the whole [source].
     * @param onProgress Called with `(completedTiles, tileCount)`; `(0, n)` before the first tile.
     * @return [RawDenoiseResult.Success] or [RawDenoiseResult.Failure].
     */
    suspend fun run(
        source: LinearRawBuffer,
        strength: Int,
        denoiseSpec: RawDenoiseSpec = RawDenoiseSpec.STANDARD,
        isoOverride: Int? = null,
        plan: RawDenoisePlan? = null,
        onProgress: (completedTiles: Int, tileCount: Int) -> Unit = { _, _ -> }
    ): RawDenoiseResult {
        val startedAt = clock()
        val clampedStrength = strength.coerceIn(0, MAX_STRENGTH)
        if (clampedStrength == 0) return RawDenoiseResult.Success(source, tiles = 0, elapsedMs = 0L)
        val modelFile = models.modelFile(modelSpec)
        if (!modelFile.isFile) return RawDenoiseResult.Failure(RawDenoiseFailure.MODEL_MISSING, null)
        val resolvedPlan = plan ?: RawDenoisePlanner.plan(source.width, source.height, denoiseSpec)
        require(
            resolvedPlan.sourceWidth == source.width && resolvedPlan.sourceHeight == source.height
        ) { "Denoise plan must describe the buffer it runs on" }
        val cond = RawDenoiseConditioning.encode(
            RawDenoiseConditioning.condIso(isoOverride, source.effectiveIso)
        )
        val destination = RawDenoiseTileCodec.copyOf(source)
        val context = currentCoroutineContext()
        onProgress(0, resolvedPlan.tileCount)
        val failedReason = try {
            sessionManager.withSession(modelFile) { handle ->
                runTiles(handle, source, destination, resolvedPlan, cond, clampedStrength, context, onProgress)
            }.getOrElse { return mapSessionFailure(it) }
        } catch (cancel: CancellationException) {
            Timber.i(cancel, "RAW denoise was cancelled")
            return RawDenoiseResult.Failure(RawDenoiseFailure.CANCELLED, cancel)
        } catch (error: OutOfMemoryError) {
            Timber.e(error, "RAW denoise ran out of memory before the session ran")
            return RawDenoiseResult.Failure(RawDenoiseFailure.OUT_OF_MEMORY, error)
        }
        if (failedReason != null) return RawDenoiseResult.Failure(failedReason, null)
        val elapsedMs = (clock() - startedAt).coerceAtLeast(0L)
        return RawDenoiseResult.Success(
            buffer = LinearRawBuffer(
                width = source.width,
                height = source.height,
                autoBrightGain = source.autoBrightGain,
                effectiveIso = source.effectiveIso,
                rgba16fBuffer = destination
            ),
            tiles = resolvedPlan.tileCount,
            elapsedMs = elapsedMs
        )
    }

    /**
     * Runs every tile of [plan] serially inside the loaded session.
     *
     * @return `null` when all tiles ran, otherwise the reason the run has to be abandoned.
     */
    private fun runTiles(
        handle: OrtSessionHandle,
        source: LinearRawBuffer,
        destination: ByteBuffer,
        plan: RawDenoisePlan,
        cond: Short,
        strength: Int,
        context: CoroutineContext,
        onProgress: (completedTiles: Int, tileCount: Int) -> Unit
    ): RawDenoiseFailure? {
        if (!runner.hasExpectedSignature(handle)) {
            Timber.w("RAW denoise model does not expose the pinned FP16 input/cond signature")
            return RawDenoiseFailure.BAD_SIGNATURE
        }
        val strengthFraction = strength.toFloat() / MAX_STRENGTH.toFloat()
        val gain = HighlightHeadroomGuard.gain(source.autoBrightGain)
        for (tile in plan.tiles) {
            context.ensureActive()
            denoiseTile(handle, source, destination, tile, cond, strengthFraction, gain)
            context.ensureActive()
            onProgress(tile.index + 1, plan.tileCount)
        }
        return null
    }

    /** Encodes, runs and validates one tile, then blends it into [destination]. */
    private fun denoiseTile(
        handle: OrtSessionHandle,
        source: LinearRawBuffer,
        destination: ByteBuffer,
        tile: RawDenoiseTile,
        cond: Short,
        strengthFraction: Float,
        gain: Float
    ) {
        val input = RawDenoiseTileCodec.encode(source, tile, gain)
        val output = runner.run(handle, input, cond, tile.extentWidth, tile.extentHeight)
        if (output.size != input.size) {
            throw OrtException(
                "RAW denoise tile returned ${output.size} values, expected ${input.size}"
            )
        }
        RawDenoiseTileCodec.blend(source, destination, tile, output, strengthFraction, gain)
    }

    private fun mapSessionFailure(error: Throwable): RawDenoiseResult {
        val reason = when ((error as? OrtSessionUnavailableException)?.reason) {
            OrtSessionFailureReason.MODEL_MISSING -> RawDenoiseFailure.MODEL_MISSING
            OrtSessionFailureReason.OUT_OF_MEMORY -> RawDenoiseFailure.OUT_OF_MEMORY
            OrtSessionFailureReason.RUNTIME_ERROR, null -> RawDenoiseFailure.SESSION_UNAVAILABLE
        }
        Timber.e(error, "RAW denoise session could not run the tiles")
        return RawDenoiseResult.Failure(reason, error)
    }

    private companion object {

        /** Upper bound of the persisted strength, mirrored by `EditorSettings`. */
        const val MAX_STRENGTH = 100
    }
}
