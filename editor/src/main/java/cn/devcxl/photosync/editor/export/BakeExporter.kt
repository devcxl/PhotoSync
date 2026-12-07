package cn.devcxl.photosync.editor.export

import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException

import android.app.ActivityManager
import android.content.Context

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.editor.cloud.CloudGeometryDigest
import cn.devcxl.photosync.editor.contract.GallerySink
import cn.devcxl.photosync.editor.domain.ActivePhotoEditRegistry
import cn.devcxl.photosync.editor.domain.AiAssetStore
import cn.devcxl.photosync.editor.domain.ColumnBandTiling
import cn.devcxl.photosync.editor.domain.DeviceGlBudget
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditValidator
import cn.devcxl.photosync.editor.domain.LiquifyMesh
import cn.devcxl.photosync.editor.domain.LiquifyMeshStore
import cn.devcxl.photosync.editor.domain.Lut3dSamples
import cn.devcxl.photosync.editor.domain.SourceDimensions
import cn.devcxl.photosync.editor.domain.SourceResidencyPlan
import cn.devcxl.photosync.editor.domain.SourceResidencyPlanner
import cn.devcxl.photosync.editor.domain.WarpDisplacementField
import cn.devcxl.photosync.editor.lut.CubeLutStore
import cn.devcxl.photosync.editor.settings.EditorSettings
import cn.devcxl.photosync.editor.vision.DefaultRawDenoiseEngine
import cn.devcxl.photosync.editor.render.CloudLayerBlender
import cn.devcxl.photosync.editor.render.CloudLayerLoad
import cn.devcxl.photosync.editor.render.CloudLayerSetResolver
import cn.devcxl.photosync.editor.render.InpaintOverlay
import cn.devcxl.photosync.editor.render.SkyPreparer
import cn.devcxl.photosync.editor.render.SubjectCompositeLoader
import cn.devcxl.photosync.editor.render.SubjectRenderContract
import cn.devcxl.photosync.editor.render.SubjectRenderPlan

/**
 * Process-wide concurrency gate for the full-resolution bake pipeline.
 *
 * A RAW bake holds a decoded `RGB16` source plus band FBOs; two of them at once would double the
 * peak memory and can push a 50MP export past the 512MB budget. JPEG bakes are independent and are
 * not serialized.
 */
object BakeConcurrencyGate {
    /** Serializes RAW bakes; JPEG bakes never acquire it. */
    val rawBakeMutex = Mutex()
}

/**
 * Full-resolution non-destructive bake: 1024px Pre-pass, three-tier source residency, column-band
 * streaming render and either a `libjpeg-turbo` baseline encode or a lossless RGBA8 PNG encode
 * written straight into a [GallerySink].
 *
 * The GPU work runs on a headless [SurfacelessEglContext] so a bake never needs a visible window and
 * can run while the user keeps browsing. Peak memory stays inside 512MB because only one row strip
 * (`cropWidth x 512`) and one band FBO (`<= 2048 x 640`) exist at a time; the PNG path keeps the
 * encoder itself at `O(image width)`.
 */
class BakeExporter(
    private val context: Context,
    private val gallerySink: GallerySink,
    private val filesDir: File = context.filesDir
) {

    /**
     * Bakes [request] into the system gallery.
     *
     * Cancellation is observed once per column band (and once per PNG row); a cancelled bake aborts
     * the encoder and lets the sink delete its pending entry. RAW requests additionally wait for
     * [BakeConcurrencyGate.rawBakeMutex] so at most one RAW bake occupies memory at a time.
     *
     * When [BakeRequest.photoId] is set, the id stays registered in
     * [cn.devcxl.photosync.editor.domain.ActivePhotoEditRegistry] for the whole bake, so the offline
     * AI asset sweep skips the photo directory this bake is still reading.
     */
    suspend fun bake(
        request: BakeRequest,
        onProgress: (percent: Int) -> Unit = {}
    ): BakeResult {
        val photoId = request.photoId
        if (photoId != null) ActivePhotoEditRegistry.acquire(photoId)
        try {
            if (!request.isRaw) return runBake(request, onProgress)
            return BakeConcurrencyGate.rawBakeMutex.withLock { runBake(request, onProgress) }
        } finally {
            if (photoId != null) ActivePhotoEditRegistry.release(photoId)
        }
    }

    private suspend fun runBake(
        request: BakeRequest,
        onProgress: (percent: Int) -> Unit
    ): BakeResult = withContext(Dispatchers.Default) {
        val coroutine = currentCoroutineContext()
        try {
            bakeBlocking(request, coroutine, onProgress)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (oom: OutOfMemoryError) {
            Timber.e(oom, "Bake ran out of memory")
            BakeResult.Failure("out of memory", oom)
        } catch (io: IOException) {
            Timber.e(io, "Bake I/O failed")
            BakeResult.Failure("export failed", io)
        } catch (error: RuntimeException) {
            Timber.e(error, "Bake failed")
            BakeResult.Failure("export failed", error)
        }
    }

    private fun bakeBlocking(
        request: BakeRequest,
        coroutine: CoroutineContext,
        onProgress: (percent: Int) -> Unit
    ): BakeResult {
        if (!File(request.sourcePath).isFile) {
            return BakeResult.Failure("source file missing")
        }
        val dimensions = BakeSourceProbe.dimensions(request.sourcePath, request.isRaw)
            ?: return BakeResult.Failure("source could not be decoded")
        val egl = SurfacelessEglContext.create()
            ?: return BakeResult.Failure("no offscreen GL context")
        try {
            val budget = DeviceGlBudget(
                glMaxTextureSize = egl.glMaxTextureSize,
                totalRamBytes = totalRamBytes()
            )
            val plan = SourceResidencyPlanner.plan(
                SourceDimensions(dimensions.first, dimensions.second),
                budget
            )
            Timber.i("Bake residency=%s %dx%d maxTex=%d", plan.tier, dimensions.first,
                dimensions.second, egl.glMaxTextureSize)
            val chain = BakePassChain()
            if (!chain.init()) {
                return BakeResult.Failure("this GPU cannot render the full export chain")
            }
            try {
                val sourceLongEdge = maxOf(dimensions.first, dimensions.second)
                return renderAndPublish(request, chain, plan, sourceLongEdge, coroutine, onProgress)
            } finally {
                chain.close()
            }
        } finally {
            egl.close()
        }
    }

    private fun renderAndPublish(
        request: BakeRequest,
        chain: BakePassChain,
        plan: SourceResidencyPlan,
        sourceLongEdge: Int,
        coroutine: CoroutineContext,
        onProgress: (percent: Int) -> Unit
    ): BakeResult {
        val graph = EditValidator.sanitize(request.graph)
        val denoise = createRawDenoiseStage(graph, coroutine, onProgress)
        val source = BakeSourceTextures.open(
            sourcePath = request.sourcePath,
            isRaw = request.isRaw,
            plan = plan,
            sourceLongEdge = sourceLongEdge,
            inpaint = InpaintOverlay.of(filesDir, graph),
            denoise = denoise
        ) ?: return BakeResult.Failure("source textures could not be created")
        onProgress(DENOISE_PROGRESS_BUDGET)
        val prepass = BakePrepass(chain, source)
        try {
            val outSize = ColumnBandTiling.outputSize(source.width, source.height, graph.geometry)
            val portrait = BakePortraitSupport.resolve(
                context = context,
                filesDir = filesDir,
                sourcePath = request.sourcePath,
                isRaw = request.isRaw,
                graph = graph,
                liquifyMesh = loadLiquifyMesh(graph)
            )
            chain.stageGraph(
                warpField = portrait.warpField,
                skinMask = portrait.skinMask,
                graphCurve = graph.color.curve,
                lut = loadLut(graph)
            )
            stageCloudLayer(chain, graph, outSize, source)
            stageSkyLayer(chain, graph, request, outSize)
            val maxWarpUv = maxAbsWarpUv(portrait.warpField)
            val frame = BakeFrameFactory.create(graph, source, outSize.first, outSize.second, maxWarpUv)
            val subject = resolveSubject(request, graph, portrait.warpField, source)
                ?: return BakeResult.Failure("subject mask unavailable")
            chain.setSubject(subject.support, subject.plan)
            prepass.prepare(frame, outSize.first, outSize.second)
            return publish(request, graph, chain, source, frame, outSize, coroutine)
        } finally {
            prepass.close()
            source.close()
        }
    }

    private fun publish(
        request: BakeRequest,
        graph: EditGraph,
        chain: BakePassChain,
        source: BakeSourceTextures,
        frame: BakeFrame,
        outSize: Pair<Int, Int>,
        coroutine: CoroutineContext
    ): BakeResult {
        var encoded = false
        val (outWidth, outHeight) = outSize
        val isActive = { coroutine.isActive }
        val format = request.outputFormat
        val uri = gallerySink.save(
            displayName = request.displayName,
            mime = BakeOutputNaming.mimeType(format),
            write = { output ->
                BakeStripWriter.write(
                    output = output,
                    request = request,
                    graph = graph,
                    chain = chain,
                    source = source,
                    frame = frame,
                    outWidth = outWidth,
                    outHeight = outHeight,
                    isActive = isActive
                )
                encoded = true
            },
            writeExif = if (format == BakeOutputFormat.JPEG) {
                { writer ->
                    BakeExifWriter.apply(
                        sourcePath = request.sourcePath,
                        isRaw = request.isRaw,
                        width = outWidth,
                        height = outHeight,
                        target = writer
                    )
                }
            } else {
                // The PNG path embeds its eXIf chunk during the stream; rewriting the gallery
                // entry afterwards would copy the whole file through a FUSE descriptor.
                null
            }
        )
        if (!isActive()) {
            throw CancellationException("Bake cancelled before publishing")
        }
        if (!encoded) {
            return BakeResult.Failure("gallery write failed")
        }
        return BakeResult.Success(uri, outWidth, outHeight, request.displayName)
    }

    /**
     * Resolves the bake's subject support and Pass D plan.
     *
     * @return `null` only when the graph needs the subject mask (cut-out, bokeh or a
     *   foreground/background grade) but the mask cannot be loaded; a neutral subject returns a
     *   pair of `null`s so the normal bake proceeds unchanged.
     */
    private fun resolveSubject(
        request: BakeRequest,
        graph: EditGraph,
        warpField: WarpDisplacementField?,
        source: BakeSourceTextures
    ): ResolvedBakeSubject? {
        if (!graph.subject.requiresMaskProcessing()) {
            return ResolvedBakeSubject(null, null)
        }
        val mask = SubjectCompositeLoader.loadMask(filesDir, graph) ?: return null
        val plan = SubjectRenderContract.plan(graph, hasMask = true)
        val initial = if (plan != null) {
            SubjectCompositeLoader.resolveForFile(
                graph = graph,
                sourcePath = request.sourcePath,
                isRaw = request.isRaw,
                filesDir = filesDir,
                inpaint = InpaintOverlay.of(filesDir, graph)
            )
        } else {
            null
        }
        return ResolvedBakeSubject(
            support = BakeSubjectSupport(
                graph = graph,
                mask = mask,
                initial = initial,
                warpField = warpField,
                inverseMatrix = BakeFrameFactory.inverseMatrix(graph, source)
            ),
            plan = plan
        )
    }

    private data class ResolvedBakeSubject(
        val support: BakeSubjectSupport?,
        val plan: SubjectRenderPlan?
    )

    private fun maxAbsWarpUv(field: WarpDisplacementField?): Float {
        if (field == null || field.isZero()) return 0.0f
        var maxDisp = 0.0f
        val count = field.gridSize * field.gridSize * 2
        for (i in 0 until count) {
            val v = kotlin.math.abs(field.displacementRaw(i))
            if (v > maxDisp) maxDisp = v
        }
        return maxDisp
    }

    private fun loadLiquifyMesh(graph: EditGraph): LiquifyMesh? {
        val reference = graph.geometry.liquify ?: return null
        return LiquifyMeshStore(filesDir).read(reference)
    }

    /**
     * Decodes, digest-verifies and stages the Post-Pass A cloud layer for the whole bake.
     *
     * A layer that no longer matches the current framing, or whose asset fails its SHA-256 check,
     * is skipped instead of failing the export: the bake then equals what the preview shows, which
     * also refuses to blend a mismatched layer.
     *
     * The texture is capped at [CLOUD_TEXTURE_MAX_EDGE] px: a 50MP frame-sized RGBA texture would
     * cost 200MB of GL memory for pixels a cloud endpoint never returns at that resolution. The
     * band UV mapping is normalized, so the GL bilinear filter upscales without a seam.
     */
    private fun stageCloudLayer(
        chain: BakePassChain,
        graph: EditGraph,
        outSize: Pair<Int, Int>,
        source: BakeSourceTextures
    ) {
        val (width, height) = cloudTextureSize(outSize.first, outSize.second)
        val assets = AiAssetStore(filesDir)
        if (graph.hasRoleLayers()) {
            // Preview and export fuse the same two roles through the same fixed mask.
            val composite = CloudLayerSetResolver(assets).resolve(
                graph,
                width,
                height,
                sourceAspect = source.width.toFloat() / source.height.toFloat()
            )
            val pixels = composite.pixels
            if (pixels == null) {
                Timber.w("Bake skips the cloud layer set: %s", composite.status)
            } else {
                chain.setCloudLayer(pixels)
            }
            return
        }
        val layer = graph.cloudLayers.firstOrNull() ?: return
        if (!CloudGeometryDigest.matches(layer, graph.geometry)) {
            Timber.w("Bake skips the cloud layer: its geometry digest does not match the graph")
            return
        }
        val blender = CloudLayerBlender(assets)
        when (val loaded = blender.prepare(layer, graph.geometry, width, height)) {
            is CloudLayerLoad.Ready -> chain.setCloudLayer(loaded.pixels)
            is CloudLayerLoad.NotApplied ->
                Timber.w("Bake skips the cloud layer: %s", loaded.status)
        }
    }

    /**
     * Decodes and stages the P3 sky for the whole bake.
     *
     * A missing mask or an unverifiable asset degrades to the original sky, exactly like the preview
     * does; an export is never failed because a replacement image was deleted. The Pre-pass delta is
     * computed once here and shared by every column band.
     */
    private fun stageSkyLayer(
        chain: BakePassChain,
        graph: EditGraph,
        request: BakeRequest,
        outSize: Pair<Int, Int>
    ) {
        val layer = SkyPreparer.prepareFromPath(
            sourcePath = request.sourcePath,
            isRaw = request.isRaw,
            graph = graph,
            filesDir = filesDir,
            outputWidth = outSize.first,
            outputHeight = outSize.second
        ) ?: return
        chain.setSky(layer)
    }

    private fun cloudTextureSize(outWidth: Int, outHeight: Int): Pair<Int, Int> {
        val longEdge = maxOf(outWidth, outHeight)
        if (longEdge <= CLOUD_TEXTURE_MAX_EDGE) return outWidth to outHeight
        val scale = CLOUD_TEXTURE_MAX_EDGE.toFloat() / longEdge
        return (outWidth * scale).toInt().coerceAtLeast(1) to
            (outHeight * scale).toInt().coerceAtLeast(1)
    }

    private fun loadLut(graph: EditGraph): Lut3dSamples? {
        val reference = graph.color.lut ?: return null
        return CubeLutStore(filesDir).loadSamples(reference.id).getOrNull()
    }

    private companion object {

        /** Share of the 0–100 bake progress the RAW denoise stage may consume. */
        const val DENOISE_PROGRESS_BUDGET = 5

        /** Long edge of the cloud texture a bake samples; 2048 matches the BYOK upload budget. */
        const val CLOUD_TEXTURE_MAX_EDGE = 2048
    }

    /**
     * Builds the denoise stage of this bake, or `null` when the pass is off / the model is absent.
     *
     * The editor's switch lives in the graph and is not gated by the export mode, so a RAW bake
     * always honours it. The artifact check happens before any tile runs; a missing model is a
     * documented skip, never a failed export.
     */
    private fun createRawDenoiseStage(
        graph: EditGraph,
        coroutine: CoroutineContext,
        onProgress: (percent: Int) -> Unit
    ): RawDenoiseBakeStage? {
        val ops = graph.rawDenoise
        if (!ops.enabled || ops.strength <= 0) return null
        val settings = EditorSettings(context)
        val engine = DefaultRawDenoiseEngine(
            filesDir = filesDir,
            tier = settings.resolveMemoryTier(context)
        )
        if (!engine.isInstalled()) {
            Timber.w("RAW denoise is enabled but the model is not installed; baking without it")
            return null
        }
        return RawDenoiseBakeStage(
            engine = engine,
            strength = ops.strength,
            isoOverride = ops.isoOverride,
            coroutine = coroutine,
            onProgress = { completed, total ->
                if (total > 0) {
                    onProgress(
                        (completed * DENOISE_PROGRESS_BUDGET / total)
                            .coerceIn(0, DENOISE_PROGRESS_BUDGET)
                    )
                }
            }
        )
    }

    private fun totalRamBytes(): Long {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val info = ActivityManager.MemoryInfo()
        manager?.getMemoryInfo(info)
        return info.totalMem
    }
}
