package cn.devcxl.photosync.editor.vision

import java.io.File

import cn.devcxl.photosync.editor.contract.EditorHostRegistry
import cn.devcxl.photosync.wrapper.LinearRawBuffer

/**
 * The single seam every editor-side RAW denoise path shares: preview, preview cache and bake.
 *
 * Production resolves the pinned TreeNet Light artifact through the process-wide
 * [OrtSessionManager] injected by `:app`; a JVM test injects a fake so the orchestration can be
 * exercised without ONNX Runtime or an Android context.
 */
internal interface RawDenoiseEngine {

    /** Tile geometry row the engine runs with. */
    val denoiseSpec: RawDenoiseSpec

    /** True when the pinned artifact is installed with its exact byte size. */
    fun isInstalled(): Boolean

    /**
     * Runs the engine over [source].
     *
     * @param strength Blend factor in `0..100`; `100` yields the fully guarded result the preview
     *   cache stores, lower values are for a direct run only.
     * @param isoOverride Manual ISO correction, or `null` for `source.effectiveIso`.
     * @param plan Slice-anchored plan for a Tier 2 band, or `null` for the whole frame.
     */
    suspend fun run(
        source: LinearRawBuffer,
        strength: Int,
        isoOverride: Int?,
        plan: RawDenoisePlan? = null,
        onProgress: (completedTiles: Int, tileCount: Int) -> Unit = { _, _ -> }
    ): RawDenoiseResult
}

/**
 * The production [RawDenoiseEngine], backed by [RawDenoiser].
 *
 * The session manager is looked up lazily on every run so an editor host that wires
 * [EditorHostRegistry.ortSessionManager] after the first paint still shares exactly one native
 * session. Without a host injection, a private manager owned by the engine is the fallback — the
 * same rule every other editor AI tool follows.
 */
internal class DefaultRawDenoiseEngine(
    private val filesDir: File,
    private val tier: DeviceMemoryTier
) : RawDenoiseEngine {

    override val denoiseSpec: RawDenoiseSpec = RawDenoiseSpec.of(tier)

    private val downloads = AiModelDownloadManager(File(filesDir, AiModelCatalog.MODELS_DIR_NAME))
    private val privateSessions by lazy { OrtSessionManager(tier = tier) }
    private val denoiser: RawDenoiser
        get() = RawDenoiser(
            sessionManager = EditorHostRegistry.ortSessionManager ?: privateSessions,
            models = downloads
        )

    override fun isInstalled(): Boolean = downloads.isInstalled(AiModelCatalog.RAW_DENOISE_TREENET_LIGHT)

    override suspend fun run(
        source: LinearRawBuffer,
        strength: Int,
        isoOverride: Int?,
        plan: RawDenoisePlan?,
        onProgress: (completedTiles: Int, tileCount: Int) -> Unit
    ): RawDenoiseResult = denoiser.run(
        source = source,
        strength = strength,
        denoiseSpec = denoiseSpec,
        isoOverride = isoOverride,
        plan = plan,
        onProgress = onProgress
    )
}
