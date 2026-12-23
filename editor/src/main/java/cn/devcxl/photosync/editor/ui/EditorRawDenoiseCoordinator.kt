package cn.devcxl.photosync.editor.ui

import java.nio.ByteBuffer
import java.nio.ByteOrder

import kotlin.math.roundToInt

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.HalfFloatBits
import cn.devcxl.photosync.editor.render.EditorSource
import cn.devcxl.photosync.editor.vision.AiModelCatalog
import cn.devcxl.photosync.editor.settings.DeviceMemoryTier
import cn.devcxl.photosync.editor.vision.RawDenoiseConditioning
import cn.devcxl.photosync.editor.vision.RawDenoiseEngine
import cn.devcxl.photosync.editor.vision.RawDenoiseFailure
import cn.devcxl.photosync.editor.vision.RawDenoisePlanner
import cn.devcxl.photosync.editor.vision.RawDenoiseResult
import cn.devcxl.photosync.wrapper.LinearRawBuffer

/**
 * Process-memory cache of one guarded RAW-denoise frame (spec §8.5).
 *
 * The value is the `strength = 100` result — `w × model + (1 - w) × source`, independent of the
 * user's strength — so dragging the slider is one CPU lerp instead of a new 176-tile inference.
 * The key is `(sourcePath, modelId, condIso)`: `cond` is the only input besides the pixels that
 * changes the model output, hence only those three can make a cached frame stale.
 */
internal class RawDenoiseFrameCache {

    /** Identity of one guarded frame. */
    data class Key(val sourcePath: String, val modelId: String, val condIso: Int)

    private var key: Key? = null
    private var guarded: LinearRawBuffer? = null

    /** The guarded buffer of [key], or `null` when another frame is cached. */
    fun get(key: Key): LinearRawBuffer? =
        if (this.key == key) guarded else null

    /** Replaces the cached frame; the previous buffer becomes unreachable. */
    fun put(key: Key, buffer: LinearRawBuffer) {
        this.key = key
        guarded = buffer
    }

    /** Drops the cached frame, for example when the switch turns off or the source changes. */
    fun clear() {
        key = null
        guarded = null
    }
}

/**
 * CPU linear blend `lerp(source, guarded, strength / 100)` between the untouched decode and the
 * guarded denoise result.
 *
 * This is what makes the strength slider feel instant: the inference result is cached once, and
 * every tick only recombines two buffers. `0` returns [source] and `100` returns [guarded] without
 * a copy; an intermediate value allocates one private `RGBA16F` frame.
 */
internal object RawDenoiseStrengthMixer {

    /**
     * @return The blended buffer, or `null` when an intermediate copy cannot be allocated.
     */
    fun mix(
        source: LinearRawBuffer,
        guarded: LinearRawBuffer,
        strength: Int
    ): LinearRawBuffer? {
        require(source.width == guarded.width && source.height == guarded.height) {
            "Denoise blend needs two equally sized frames"
        }
        val fraction = strength.coerceIn(0, 100) / 100.0f
        if (fraction <= 0.0f) return source
        if (fraction >= 1.0f) return guarded
        val bytesPerPixel = LinearRawBuffer.BYTES_PER_PIXEL
        val output = try {
            ByteBuffer
                .allocateDirect(source.width * source.height * bytesPerPixel)
                .order(ByteOrder.nativeOrder())
        } catch (oom: OutOfMemoryError) {
            Timber.e(oom, "OOM while blending a RAW denoise strength")
            return null
        }
        val from = source.rgba16fBuffer.duplicate().order(ByteOrder.nativeOrder()).also { it.rewind() }
        val to = guarded.rgba16fBuffer.duplicate().order(ByteOrder.nativeOrder()).also { it.rewind() }
        val shortCount = source.width * source.height * (bytesPerPixel / 2)
        for (index in 0 until shortCount) {
            val a = HalfFloatBits.fromBits(from.getShort(index * 2))
            val b = HalfFloatBits.fromBits(to.getShort(index * 2))
            output.putShort(index * 2, HalfFloatBits.toBits(a + (b - a) * fraction))
        }
        output.rewind()
        return LinearRawBuffer(
            width = source.width,
            height = source.height,
            autoBrightGain = source.autoBrightGain,
            effectiveIso = source.effectiveIso,
            rgba16fBuffer = output
        )
    }
}

/**
 * Editor-side RAW-denoise orchestration for the interactive canvas (spec §8.5).
 *
 * The first frame is always the untouched decode: opening a photo must never wait for inference.
 * When the graph asks for denoise and the source is linear, the engine runs once in the background
 * at `strength = 100`, the guarded result is cached and the canvas is rebuilt from it. Afterwards
 * only [RawDenoiseStrengthMixer] runs on a strength change; changing the model id or the ISO, or
 * switching the tool off, invalidates the cache.
 *
 * The class owns no Android view: [Host] receives the staged source and the progress labels, which
 * keeps the cache/restart rules unit-testable on the JVM.
 */
internal class EditorRawDenoiseCoordinator(
    private val sourcePath: String,
    private val scope: CoroutineScope,
    private val engine: RawDenoiseEngine,
    private val host: Host,
    private val cache: RawDenoiseFrameCache = RawDenoiseFrameCache(),
    private val proxyMaxEdgePx: Int = 1024,
    private val workDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val measuredTileMs: (DeviceMemoryTier, String) -> Long? = { _, _ -> null },
    private val recordTileMs: (DeviceMemoryTier, String, Long) -> Unit = { _, _, _ -> }
) {

    /** Everything the coordinator needs from the hosting editor. */
    interface Host {

        /** The staged linear source, or `null` for a JPEG / 8-bit fallback. */
        fun linearSource(): EditorSource.LinearRawSource?

        /** Stages [source] (or restores the untouched decode when `null`) and repaints. */
        fun applyDenoisedSource(source: EditorSource.LinearRawSource?, graph: EditGraph)

        /** Shows the shared inference bar and returns the run id of this attempt. */
        fun showProgress(label: CharSequence, percent: Int): Long

        /** Updates the shared inference bar of [runId]. */
        fun updateProgress(runId: Long, label: CharSequence, percent: Int)

        /** Hides the shared inference bar of [runId] without cancelling. */
        fun hideProgress(runId: Long)

        /** True when [runId] is still the active, non-cancelled inference run. */
        fun isProgressRunCurrent(runId: Long): Boolean

        /** Formats `RAW 降噪 n/N` plus the measured ETA when one exists. */
        fun progressLabel(completed: Int, total: Int, etaMillis: Long?): CharSequence

        /**
         * One-shot hint after a recoverable failure; cancellation is not reported here.
         *
         * [runId] is `null` for a failure before any inference bar run started.
         */
        fun onDenoiseFailed(runId: Long?, reason: RawDenoiseFailure)

        /** The graph currently in the undo controller; used to validate a late inference result. */
        fun currentGraph(): EditGraph
    }

    private val stateLock = Any()
    private var job: Job? = null
    private var jobOwnerToken: Int? = null
    private var generation: Int = 0
    private var progressRunId: Long? = null
    private var activeKey: RawDenoiseFrameCache.Key? = null
    private var stagedKey: RawDenoiseFrameCache.Key? = null
    private var stagedStrength: Int? = null
    @Volatile
    private var released: Boolean = false

    /** Test seam observed after capturing the job for cancellation, before cancelling it. */
    internal var beforeCancelJobHook: (() -> Unit)? = null

    /** Test seam observed at applyBlend entry before validating the token or touching job state. */
    internal var beforeApplyBlendHook: (() -> Unit)? = null

    /** Test seam observed after applyBlend validates the token and updates/detaches job state. */
    internal var afterApplyBlendStateHook: ((accepted: Boolean) -> Unit)? = null

    /** True while a guarded frame is the canvas base. */
    val hasDenoisedFrame: Boolean
        get() = synchronized(stateLock) { stagedKey != null }

    /**
     * Starts the session: the decode is already on screen, so this only schedules the background
     * run when the graph asks for one.
     */
    fun onSourceLoaded(graph: EditGraph) {
        if (released) return
        cache.clear()
        val previous = synchronized(stateLock) {
            stagedKey = null
            stagedStrength = null
            activeKey = null
            generation++
            val old = job
            job = null
            jobOwnerToken = null
            old
        }
        previous?.cancel()
        if (graph.rawDenoise.enabled) refresh(graph) else host.applyDenoisedSource(null, graph)
    }

    /**
     * Reconciles the canvas with [graph] after any edit.
     *
     * A strength change with a matching cached key only blends; a model/ISO change cancels the
     * running inference and starts a new key; turning the switch off restores the untouched decode.
     */
    fun refresh(graph: EditGraph) {
        if (released) return
        val source = host.linearSource()
        if (source == null) {
            restoreOriginal(graph)
            return
        }
        val ops = graph.rawDenoise
        if (!ops.enabled || ops.strength == 0) {
            cache.clear()
            restoreOriginal(graph)
            return
        }
        val key = keyOf(graph, source)
        var previousJob: Job? = null
        var guarded: LinearRawBuffer? = null
        var startKey: RawDenoiseFrameCache.Key? = null
        var token = 0
        synchronized(stateLock) {
            if (stagedKey == key && stagedStrength == ops.strength) return
            if (activeKey != key) {
                previousJob = job
                job = null
                jobOwnerToken = null
                activeKey = null
            }
            val cached = cache.get(key)
            if (cached != null) {
                generation++
                token = generation
                guarded = cached
            } else {
                if (job?.isActive == true && activeKey == key) return
                generation++
                token = generation
                startKey = key
            }
        }
        previousJob?.cancel()
        val cached = guarded
        if (cached != null) {
            applyBlend(source, cached, ops.strength, key, graph, token)
        } else {
            startInference(source, checkNotNull(startKey), graph, token)
        }
    }

    /** Cancels the running inference and hides the bar; the cached frame stays valid. */
    fun cancel(runId: Long? = null) {
        val cancellation = synchronized(stateLock) {
            if (runId != null && progressRunId != runId) return
            val activeRunId = progressRunId
            val capturedJob = job
            progressRunId = null
            generation++
            job = null
            jobOwnerToken = null
            activeKey = null
            capturedJob to activeRunId
        }
        if (cancellation.first != null) {
            Timber.i("RAW denoise cancelled (run=%s)", cancellation.second)
        }
        beforeCancelJobHook?.invoke()
        cancellation.first?.cancel()
        val activeRunId = cancellation.second
        if (activeRunId != null) host.hideProgress(activeRunId)
    }

    /** Drops the cache and cancels everything; the activity calls this from `onDestroy`. */
    fun release() {
        if (released) return
        released = true
        cancel()
        cache.clear()
        synchronized(stateLock) {
            stagedKey = null
            stagedStrength = null
        }
    }

    private fun startInference(
        source: EditorSource.LinearRawSource,
        key: RawDenoiseFrameCache.Key,
        graph: EditGraph,
        token: Int
    ) {
        val current = synchronized(stateLock) { token == generation }
        if (!current) return
        val eta = estimateEta(source)
        val runId = host.showProgress(host.progressLabel(0, estimatedTiles(source), eta), 0)
        val newJob = scope.launch(start = CoroutineStart.LAZY) {
            val result = withContext(workDispatcher) {
                try {
                    engine.run(
                        source = source.full,
                        strength = FULL_STRENGTH,
                        isoOverride = graph.rawDenoise.isoOverride,
                        onProgress = { completed, total ->
                            if (!released) publishProgress(runId, completed, total, eta)
                        }
                    )
                } catch (cancelled: CancellationException) {
                    Timber.i(cancelled, "RAW denoise inference cancelled (run=%d)", runId)
                    throw cancelled
                } catch (error: RuntimeException) {
                    Timber.e(error, "RAW denoise could not run")
                    RawDenoiseResult.Failure(RawDenoiseFailure.SESSION_UNAVAILABLE, error)
                }
            }
            onInferenceFinished(runId, key, graph, source, result, token)
        }
        val accepted = synchronized(stateLock) {
            if (token != generation) {
                false
            } else {
                activeKey = key
                progressRunId = runId
                job = newJob
                jobOwnerToken = token
                true
            }
        }
        if (!accepted) {
            newJob.cancel()
            host.hideProgress(runId)
            return
        }
        newJob.start()
    }

    private fun onInferenceFinished(
        runId: Long,
        key: RawDenoiseFrameCache.Key,
        graph: EditGraph,
        source: EditorSource.LinearRawSource,
        result: RawDenoiseResult,
        token: Int
    ) {
        if (!synchronized(stateLock) { token == generation }) return
        if (!host.isProgressRunCurrent(runId)) {
            synchronized(stateLock) {
                if (progressRunId == runId) progressRunId = null
            }
            return
        }
        val current = synchronized(stateLock) {
            if (token != generation) {
                false
            } else {
                if (progressRunId == runId) progressRunId = null
                if (jobOwnerToken == token) {
                    job = null
                    jobOwnerToken = null
                }
                true
            }
        }
        if (!current) return
        host.hideProgress(runId)
        when (result) {
            is RawDenoiseResult.Success -> {
                cache.put(key, result.buffer)
                recordMeasurement(result)
                val currentGraph = host.currentGraph()
                if (stagedGraphStillMatches(key, currentGraph)) {
                    applyBlend(
                        source,
                        result.buffer,
                        currentGraph.rawDenoise.strength,
                        key,
                        currentGraph,
                        token
                    )
                }
            }
            is RawDenoiseResult.Failure -> {
                synchronized(stateLock) {
                    if (token == generation) activeKey = null
                }
                if (result.reason == RawDenoiseFailure.CANCELLED) return
                if (result.reason == RawDenoiseFailure.MODEL_MISSING) {
                    // The degradation matrix keeps the switch but skips every path silently; the
                    // panel already shows "未安装", so a toast would duplicate it.
                    return
                }
                if (result.reason == RawDenoiseFailure.OUT_OF_MEMORY) {
                    Timber.e(result.cause, "RAW denoise preview abandoned after an OOM")
                }
                host.onDenoiseFailed(runId, result.reason)
            }
        }
    }

    private fun stagedGraphStillMatches(key: RawDenoiseFrameCache.Key, graph: EditGraph): Boolean {
        val source = host.linearSource() ?: return false
        return graph.rawDenoise.enabled && keyOf(graph, source) == key
    }

    private fun applyBlend(
        source: EditorSource.LinearRawSource,
        guarded: LinearRawBuffer,
        strength: Int,
        key: RawDenoiseFrameCache.Key,
        graph: EditGraph,
        token: Int
    ) {
        beforeApplyBlendHook?.invoke()
        val newJob = scope.launch(start = CoroutineStart.LAZY) {
            val blended = withContext(workDispatcher) {
                RawDenoiseStrengthMixer.mix(source.full, guarded, strength)
            }
            if (blended == null) {
                if (synchronized(stateLock) { token == generation }) {
                    host.onDenoiseFailed(null, RawDenoiseFailure.OUT_OF_MEMORY)
                }
                return@launch
            }
            val proxy = withContext(workDispatcher) { blended.downscaledTo(proxyMaxEdgePx) }
            withContext(mainDispatcher) {
                val stage = synchronized(stateLock) {
                    if (token != generation) {
                        false
                    } else {
                        stagedKey = key
                        stagedStrength = strength
                        true
                    }
                }
                if (!stage) return@withContext
                host.applyDenoisedSource(EditorSource.LinearRawSource(blended, proxy), graph)
            }
        }
        var previous: Job? = null
        val accepted = synchronized(stateLock) {
            if (token != generation) {
                false
            } else {
                val old = job
                val oldOwner = jobOwnerToken
                if (old != null && oldOwner != null && oldOwner > token) {
                    false
                } else {
                    previous = old
                    job = newJob
                    jobOwnerToken = token
                    true
                }
            }
        }
        afterApplyBlendStateHook?.invoke(accepted)
        if (!accepted) {
            newJob.cancel()
            return
        }
        previous?.cancel()
        newJob.start()
    }

    private fun restoreOriginal(graph: EditGraph) {
        val state = synchronized(stateLock) {
            val hadStagedFrame = stagedKey != null
            val runId = progressRunId
            val oldJob = job
            progressRunId = null
            generation++
            job = null
            jobOwnerToken = null
            activeKey = null
            stagedKey = null
            stagedStrength = null
            Triple(hadStagedFrame, runId, oldJob)
        }
        state.third?.cancel()
        state.second?.let { host.hideProgress(it) }
        if (state.first) host.applyDenoisedSource(null, graph)
    }

    private fun publishProgress(
        runId: Long,
        completed: Int,
        total: Int,
        etaMillis: Long?
    ) {
        if (released) return
        val percent = if (total <= 0) 0 else (completed * 100.0 / total).roundToInt()
        scope.launch(mainDispatcher) {
            if (released) return@launch
            host.updateProgress(
                runId,
                host.progressLabel(completed, total, etaMillis),
                percent
            )
        }
    }

    private fun estimateEta(source: EditorSource.LinearRawSource): Long? {
        val measured = measuredTileMs(engine.denoiseSpec.tier, engine.denoiseSpec.tier.name) ?: return null
        val tiles = estimatedTiles(source)
        return measured.takeIf { it > 0L }?.times(tiles.toLong())
    }

    private fun estimatedTiles(source: EditorSource.LinearRawSource): Int =
        RawDenoisePlanner.plan(source.full.width, source.full.height, engine.denoiseSpec).tileCount

    private fun recordMeasurement(result: RawDenoiseResult.Success) {
        if (result.tiles <= 0 || result.elapsedMs <= 0L) return
        recordTileMs(engine.denoiseSpec.tier, engine.denoiseSpec.tier.name, result.elapsedMs / result.tiles)
    }

    private fun keyOf(graph: EditGraph, source: EditorSource.LinearRawSource): RawDenoiseFrameCache.Key {
        val condIso = RawDenoiseConditioning.condIso(
            isoOverride = graph.rawDenoise.isoOverride,
            effectiveIso = source.full.effectiveIso
        ).roundToInt()
        val modelId = graph.rawDenoise.modelId.ifBlank {
            AiModelCatalog.RAW_DENOISE_TREENET_LIGHT.id
        }
        return RawDenoiseFrameCache.Key(sourcePath, modelId, condIso)
    }

    private companion object {

        /** Full strength of the cached guarded frame; the slider blends down from it. */
        const val FULL_STRENGTH = 100

    }
}
