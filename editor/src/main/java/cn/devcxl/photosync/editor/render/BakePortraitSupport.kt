package cn.devcxl.photosync.editor.render

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

import android.content.Context
import android.graphics.Bitmap

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.LinearRawPreviewRenderer
import cn.devcxl.photosync.editor.domain.LiquifyMesh
import cn.devcxl.photosync.editor.domain.PortraitAnalysis
import cn.devcxl.photosync.editor.domain.PortraitWarpComposer
import cn.devcxl.photosync.editor.domain.WarpDisplacementField
import cn.devcxl.photosync.editor.vision.MediaPipeDelegatePolicy
import cn.devcxl.photosync.editor.vision.MediaPipePortraitEngine
import cn.devcxl.photosync.editor.vision.ModelDownloadManager
import cn.devcxl.photosync.editor.vision.PortraitAnalysisEnvironment
import cn.devcxl.photosync.editor.vision.PortraitAnalysisKey
import cn.devcxl.photosync.editor.vision.PortraitAnalysisSnapshot
import cn.devcxl.photosync.editor.vision.PortraitAnalyzer
import cn.devcxl.photosync.editor.vision.PortraitModelIdentity
import cn.devcxl.photosync.editor.vision.PortraitPreviewCache
import cn.devcxl.photosync.wrapper.RawWrapper

/**
 * Resolves the unified Pass A warp (`face + body + liquify`) and the Pass C `skinMask` for a graph
 * that carries portrait adjustments.
 *
 * Two entry points share the same analysis maths but different caching policies:
 * - [resolve] is the full-resolution [BakeExporter] path and never touches shared state.
 * - [resolvePreview] serves the main-screen background preview and caches the graph-free
 *   [PortraitAnalysisSnapshot] per source file (see [PortraitPreviewCache]).
 *
 * Both return `(liquifyMesh, null)` immediately when `graph.portrait.isIdentity()`; neither caches a
 * warp, because the warp is a function of the graph and the liquify mesh.
 */
internal object BakePortraitSupport {

    private const val ANALYSIS_MAX_EDGE_PX = 512
    private const val MODEL_DIRECTORY = "models"

    /**
     * Fingerprint of the independent 512px analysis input decode plus segmentation pipeline. Bump
     * it when the analysis input path, resolution, the bundled assets or the mask post-processing
     * change, so entries computed by an older pipeline can never be reused.
     */
    internal const val PREVIEW_ANALYSIS_PROFILE = "portrait-preview-analysis-v2"

    data class ResolvedPortrait(
        val warpField: WarpDisplacementField?,
        val skinMask: FloatArray?
    )

    /** Guards the shared preview engine and the model identity it was built with. */
    private val engineLock = Any()
    private var cachedPreviewEngine: MediaPipePortraitEngine? = null
    private var cachedPreviewModel: PortraitModelIdentity? = null

    /** Process-wide guard: the idle engine warmup is attempted at most once. */
    private val warmupAttempted = AtomicBoolean(false)

    fun resolve(
        context: Context,
        filesDir: File,
        sourcePath: String,
        isRaw: Boolean,
        graph: EditGraph,
        liquifyMesh: LiquifyMesh?
    ): ResolvedPortrait {
        if (graph.portrait.isIdentity()) {
            return ResolvedPortrait(warpField = liquifyMesh, skinMask = null)
        }
        val bitmap = decodeAnalysisBitmap(sourcePath, isRaw)
            ?: return ResolvedPortrait(warpField = liquifyMesh, skinMask = null)
        val engine = MediaPipePortraitEngine(context, MediaPipeDelegatePolicy(context))
        try {
            val downloadedModel = modelFile(filesDir)
            if (downloadedModel.isFile) {
                engine.upgradeToMulticlass(downloadedModel)
            }
            val analysis = PortraitAnalyzer(engine).analyze(bitmap, graph.portrait.body)
                ?: return ResolvedPortrait(warpField = liquifyMesh, skinMask = null)
            return composeResolvedPortrait(analysis, graph, liquifyMesh)
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
            engine.release()
        }
    }

    /**
     * Resolves the same portrait artefacts as [resolve] for the main-screen background preview,
     * reusing the per-source-file analysis cache.
     *
     * Only the graph-free inference output (faces, `skinMask`, `personMask`, model flavour) is
     * cached; the face / body meshes and their composition with [liquifyMesh] are recomputed from
     * [graph] on every call, so a slider drag or a liquify stroke is never served from the cache.
     *
     * Entries are invalidated by the source file identity (path, size, mtime, RAW flag), the
     * downloaded-model identity and the analysis environment (delegate, analysis input size,
     * pipeline profile); a failed analysis is not stored, so the next preview retries, and a source
     * without a stable identity (missing or empty file) yields the liquify-only fallback without
     * decoding.
     * When the photo, the model or the environment changed *while* the pass ran, the cache raises
     * [cn.devcxl.photosync.editor.vision.PortraitIdentityDriftException] instead of returning that
     * pass: the caller abandons the render (keeping the previously published preview) and retries
     * against the new bytes, because publishing the stale mask would edit a different frame. The
     * exception carries only which part moved, never a path.
     *
     * The cache serializes callers, so at most one preview analysis is alive at a time; a caller
     * cancelled while waiting leaves immediately, and one cancelled during the pass does not publish
     * its result. The blocking decode and MediaPipe pass run on [Dispatchers.IO], which this function
     * switches to before entering the cache. See [PortraitPreviewCache] for the memory-pressure hook.
     *
     * The optional [analysisInput] is the independent 512px bitmap prefetched alongside the main
     * source decode. It is consumed by this call (recycled after the pass, on a cache hit, or when
     * the identity is unusable); a wrapper carrying `null` means the prefetch already failed and
     * must not be retried, while an omitted input decodes the same 512px input on demand.
     *
     * @throws cn.devcxl.photosync.editor.vision.PortraitIdentityDriftException when the source file,
     *   the downloaded model or the analysis environment changed during the pass; recoverable by
     *   retrying, and deliberately free of path or hash details.
     */
    suspend fun resolvePreview(
        context: Context,
        filesDir: File,
        sourcePath: String,
        isRaw: Boolean,
        graph: EditGraph,
        liquifyMesh: LiquifyMesh?,
        analysisInput: PortraitAnalysisBitmap? = null
    ): ResolvedPortrait {
        try {
            if (graph.portrait.isIdentity()) {
                return ResolvedPortrait(warpField = liquifyMesh, skinMask = null)
            }
            val modelFile = modelFile(filesDir)
            val snapshot = withContext(Dispatchers.IO) {
                PortraitPreviewCache.analysis(
                    // Derived under the analysis mutex right before the pass, and again right after
                    // it: a file replaced or a model that finished downloading in between makes the
                    // result unstable, and the cache must not keep it.
                    keyOf = { previewAnalysisKey(context, sourcePath, isRaw, modelFile(filesDir)) },
                    produce = {
                        analyzeForPreview(context, modelFile, sourcePath, isRaw, analysisInput)
                    }
                )
            } ?: return ResolvedPortrait(warpField = liquifyMesh, skinMask = null)
            return composeResolvedPortrait(
                snapshot.toAnalysis(graph.portrait.body),
                graph,
                liquifyMesh
            )
        } finally {
            analysisInput?.close()
        }
    }

    /**
     * Builds the cache key from everything that can change the inference output, or `null` when the
     * source has no stable identity (missing file) and therefore must not be cached.
     */
    internal fun previewAnalysisKey(
        context: Context,
        sourcePath: String,
        isRaw: Boolean,
        modelFile: File
    ): PortraitAnalysisKey? {
        if (sourcePath.isBlank()) return null
        val source = File(sourcePath)
        if (!source.isFile) return null
        val size = source.length()
        if (size <= 0L) return null
        return PortraitAnalysisKey(
            sourcePath = sourcePath,
            sourceSizeBytes = size,
            sourceLastModifiedMillis = source.lastModified(),
            isRaw = isRaw,
            model = PortraitModelIdentity.of(modelFile),
            environment = PortraitAnalysisEnvironment(
                analysisMaxEdgePx = ANALYSIS_MAX_EDGE_PX,
                delegate = MediaPipeDelegatePolicy(context).preferredDelegate().name,
                pipelineProfile = PREVIEW_ANALYSIS_PROFILE
            )
        )
    }

    /**
     * Creates the process-wide preview engine and its tasks without analysing any photo.
     *
     * Runs under [PortraitPreviewCache.runExclusive] so it cannot interleave with a real analysis
     * pass or swap models underneath one. The attempt happens once per process; a failure is logged
     * and the next portrait render still creates/initializes the engine lazily through
     * [acquirePreviewEngine]. When the downloaded multiclass model is on disk it is loaded during
     * the same warmup.
     *
     * @return True when the engine's tasks are ready after this warmup.
     */
    suspend fun warmPreviewEngine(context: Context, filesDir: File): Boolean {
        if (!warmupAttempted.compareAndSet(false, true)) return false
        return withContext(Dispatchers.IO) {
            try {
                PortraitPreviewCache.runExclusive {
                    val modelFile = modelFile(filesDir)
                    val engine = acquirePreviewEngine(context, modelFile)
                    val ready = engine.ensureInitialized()
                    if (ready && modelFile.isFile) {
                        engine.upgradeToMulticlass(modelFile)
                    }
                    if (engine.isReady) {
                        Timber.i(
                            "Portrait preview engine warmed (multiclass=%b)",
                            engine.isMulticlassReady
                        )
                    }
                    engine.isReady
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (oom: OutOfMemoryError) {
                Timber.e(oom, "Portrait engine warmup ran out of memory; deferring to lazy init")
                false
            } catch (error: RuntimeException) {
                Timber.w(error, "Portrait engine warmup failed; deferring to lazy init")
                false
            }
        }
    }

    /**
     * Runs the expensive pass for a cache miss.
     *
     * [modelFile] is re-checked here on purpose: a download that finishes between the key snapshot
     * and this pass is used immediately, and the identity check the cache runs right after the pass
     * then sees the new model and refuses to store the result — never a wrong entry.
     *
     * The analysis uses the independent 512px input prefetched by the caller when present. An
     * omitted input decodes the same independent 512px input on demand; the decode never reuses the
     * main preview decode, so the analysis cannot serialize behind it.
     */
    private fun analyzeForPreview(
        context: Context,
        modelFile: File,
        sourcePath: String,
        isRaw: Boolean,
        analysisInput: PortraitAnalysisBitmap?
    ): PortraitAnalysisSnapshot? {
        val bitmap = if (analysisInput != null) {
            analysisInput.bitmap
        } else {
            PortraitAnalysisInput.decode(sourcePath, isRaw)
        }
        if (bitmap == null || bitmap.isRecycled) return null
        val engine = acquirePreviewEngine(context, modelFile)
        try {
            if (modelFile.isFile) {
                engine.upgradeToMulticlass(modelFile)
            }
            // Guides are re-derived per call from the cached masks, so the cached pass itself only
            // needs the neutral body values.
            val analysis = PortraitAnalyzer(engine).analyze(bitmap) ?: return null
            return PortraitAnalysisSnapshot.from(analysis)
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    /**
     * Returns the process-wide preview engine, creating it — and loading both models — only when the
     * downloaded-model identity changed.
     *
     * The caller already runs under the analysis mutex, so task creation, the model swap and the
     * analysis never interleave. Rebuilding the engine on a model change keeps the old retry-free
     * `release()` semantics while paying the model load once per process instead of once per preview.
     */
    private fun acquirePreviewEngine(
        context: Context,
        modelFile: File
    ): MediaPipePortraitEngine {
        val identity = PortraitModelIdentity.of(modelFile)
        synchronized(engineLock) {
            val cached = cachedPreviewEngine
            if (cached != null && cachedPreviewModel == identity) return cached
            cached?.release()
            val engine = MediaPipePortraitEngine(context, MediaPipeDelegatePolicy(context))
            cachedPreviewEngine = engine
            cachedPreviewModel = identity
            return engine
        }
    }

    /** Releases the shared preview engine; the next preview re-creates it lazily. */
    fun releasePreviewEngine() {
        synchronized(engineLock) {
            cachedPreviewEngine?.release()
            cachedPreviewEngine = null
            cachedPreviewModel = null
        }
    }

    /** Resolves the optional downloaded model path without triggering a download. */
    private fun modelFile(filesDir: File): File =
        ModelDownloadManager(File(filesDir, MODEL_DIRECTORY)).modelFile()

    /**
     * Turns one graph-free [analysis] into the artefacts [graph] asks for.
     *
     * Every warp is rebuilt here on purpose: face meshes, body meshes and the liquify composition
     * are pure functions of the graph, and caching them would serve stale geometry. Internal rather
     * than private so the preview-resolution unit test exercises this exact composition.
     */
    internal fun composeResolvedPortrait(
        analysis: PortraitAnalysis,
        graph: EditGraph,
        liquifyMesh: LiquifyMesh?
    ): ResolvedPortrait {
        val faceWarp = if (graph.portrait.reshape.isIdentity()) {
            null
        } else {
            analysis.faceWarp(graph.portrait.reshape)
        }
        val bodyWarp = if (graph.portrait.body.isIdentity()) {
            null
        } else {
            analysis.bodyWarp(graph.portrait.body)
        }
        val composedWarp = PortraitWarpComposer.compose(faceWarp, bodyWarp, liquifyMesh)
        val skinMask = if (
            graph.portrait.skin.smooth != 0 ||
            graph.portrait.skin.evenTone != 0 ||
            graph.detail.sharpen.amount != 0
        ) {
            analysis.skinMask
        } else {
            null
        }
        return ResolvedPortrait(warpField = composedWarp, skinMask = skinMask)
    }

    private fun decodeAnalysisBitmap(sourcePath: String, isRaw: Boolean): Bitmap? {
        if (isRaw) {
            val linear = RawWrapper.decodeToLinearRgba16F(sourcePath, ANALYSIS_MAX_EDGE_PX)
            if (linear != null) {
                return Bitmap.createBitmap(
                    LinearRawPreviewRenderer.renderArgb(
                        source = linear,
                        graph = EditGraph(),
                        fullResolutionShortEdge = ANALYSIS_MAX_EDGE_PX
                    ),
                    linear.width,
                    linear.height,
                    Bitmap.Config.ARGB_8888
                )
            }
            return RawWrapper.decodeThumbnailBitmap(sourcePath, ANALYSIS_MAX_EDGE_PX)
        }
        val loaded = EditorBitmapLoader.loadUprightPreviewBitmap(sourcePath, isRaw = false)
            ?: return null
        val shortEdge = minOf(loaded.width, loaded.height).coerceAtLeast(1)
        val scale = (ANALYSIS_MAX_EDGE_PX.toFloat() / shortEdge).coerceAtMost(1.0f)
        val w = (loaded.width * scale).toInt().coerceAtLeast(1)
        val h = (loaded.height * scale).toInt().coerceAtLeast(1)
        if (w == loaded.width && h == loaded.height) return loaded
        val scaled = Bitmap.createScaledBitmap(loaded, w, h, true)
        if (scaled !== loaded) loaded.recycle()
        return scaled
    }
}
