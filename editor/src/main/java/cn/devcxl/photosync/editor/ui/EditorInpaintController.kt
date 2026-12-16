package cn.devcxl.photosync.editor.ui

import java.io.File
import java.io.InputStream

import android.content.Context
import android.view.View

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.contract.EditorHostRegistry
import cn.devcxl.photosync.editor.domain.AiAssetStore
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditParameterKey
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.InpaintBatch
import cn.devcxl.photosync.editor.domain.InpaintBatchPlanner
import cn.devcxl.photosync.editor.domain.InpaintMaskBuffer
import cn.devcxl.photosync.editor.domain.InpaintPatchRef
import cn.devcxl.photosync.editor.domain.InpaintPixelRect
import cn.devcxl.photosync.editor.domain.InpaintStroke
import cn.devcxl.photosync.editor.domain.InpaintStrokeLayer
import cn.devcxl.photosync.editor.domain.InpaintTilePlan
import cn.devcxl.photosync.editor.domain.InpaintWorkRegion
import cn.devcxl.photosync.editor.domain.WarpDisplacementField
import cn.devcxl.photosync.editor.render.EditorSource
import cn.devcxl.photosync.editor.render.InpaintSourceReader
import cn.devcxl.photosync.editor.settings.EditorSettings
import cn.devcxl.photosync.editor.settings.InpaintQualityMode
import cn.devcxl.photosync.editor.ui.gesture.CanvasTransform
import cn.devcxl.photosync.editor.ui.panels.AiInferenceBarController
import cn.devcxl.photosync.editor.ui.panels.InpaintBatchCommit
import cn.devcxl.photosync.editor.ui.panels.InpaintBrushController
import cn.devcxl.photosync.editor.ui.panels.InpaintProgressiveOutcome
import cn.devcxl.photosync.editor.ui.panels.InpaintProgressiveRunner
import cn.devcxl.photosync.editor.ui.workspace.EditorModalRequest
import cn.devcxl.photosync.editor.ui.workspace.EditorModalRequester
import cn.devcxl.photosync.editor.vision.AiModelCatalog
import cn.devcxl.photosync.editor.vision.AiModelDownloadCancellation
import cn.devcxl.photosync.editor.vision.AiModelDownloadManager
import cn.devcxl.photosync.editor.vision.AiModelFailureUiCopy
import cn.devcxl.photosync.editor.vision.AiModelInstallException
import cn.devcxl.photosync.editor.vision.AiModelInstallUi
import cn.devcxl.photosync.editor.vision.DeviceMemoryTier
import cn.devcxl.photosync.editor.vision.InpaintVariant
import cn.devcxl.photosync.editor.vision.InpaintVariantDetector
import cn.devcxl.photosync.editor.vision.MiGanFailureReason
import cn.devcxl.photosync.editor.vision.MiGanInpaintException
import cn.devcxl.photosync.editor.vision.MiGanInpainter
import cn.devcxl.photosync.editor.vision.MiGanModelSelection
import cn.devcxl.photosync.editor.vision.MiGanTileOutcome
import cn.devcxl.photosync.editor.vision.OrtSessionManager

/**
 * Owns the `AI -> 消除` workflow from the brush confirmation to the committed `EditGraph`.
 *
 * ## Flow
 * 1. The brush controller collects the visible stroke capsules and asks [executor] to repair them.
 * 2. The strokes are projected through Pass A into pre-crop normalized space, the painted bbox is
 *    expanded by `InpaintWorkRegion.CONTEXT_MARGIN_PX` (512 px, enough for the planner's
 *    single-tile square), and only that window of the **original** file is read at 1:1 — never
 *    the 2048 px preview upscaled.
 * 3. Without the MI-GAN artifact the run fails with [MiGanFailureReason.MODEL_MISSING]; this
 *    controller then shows the shared download/SAF-import sheet and re-runs the same strokes once the
 *    model verified, so nothing the user painted is lost.
 * 4. The plan is cut into the device's `batchTiles` budget. Each batch appends its ordered patches
 *    as **one** undo transaction ([commitBatch]); the measured per-tile time is written back to
 *    [EditorSettings] so the next workload estimate uses the local baseline. Cancelling or failing
 *    a later batch keeps every committed batch, and the brush is told which cores remain so only
 *    the missing coverage has to be repainted (spec §7.3/§7.4).
 *
 * The inference bar is non-blocking and cancellable; every recoverable failure is a localized
 * toast, never a crash.
 */
internal class EditorInpaintController(
    private val context: Context,
    private val filesDir: File,
    private val photoId: Long,
    private val sourcePath: String,
    private val isRaw: Boolean,
    private val undoController: EditorUndoController,
    private val inferenceBar: AiInferenceBarController,
    private val scope: CoroutineScope,
    private val sourceProvider: () -> EditorSource?,
    private val warpFieldProvider: () -> WarpDisplacementField?,
    private val onCanvasTransform: (CanvasTransform) -> Unit,
    private val onGraphCommitted: (EditGraph, EditParameterKey) -> Unit,
    private val onPatchesApplied: () -> Unit,
    private val onImportRequested: ((InputStream) -> Unit) -> Unit,
    private val onConfirmRequested: () -> Unit,
    private val feedback: EditorFeedback = NoOpEditorFeedback,
    private val sourceReader: InpaintSourceReader = InpaintSourceReader(),
    private val modalRequester: EditorModalRequester? = null,
    private val modalTrigger: () -> View? = { null },
    private val downloads: AiModelDownloadManager = AiModelDownloadManager(
        modelsRootDir = File(filesDir, AiModelCatalog.MODELS_DIR_NAME),
        variantCompatibility = InpaintVariantDetector().compatibility()
    ),
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate
) : InpaintBrushController.Host {

    private val assets = AiAssetStore(filesDir)
    private val settings = EditorSettings(context)

    /**
     * The process-wide ORT owner, or a private fallback for hosts that did not inject one.
     *
     * A shared manager is never closed here: its own tiered idle release, memory-pressure hook and
     * single-flight model switch are what keep one native session alive across both AI tools.
     */
    private val sharedSessions = EditorHostRegistry.ortSessionManager
    private val sessions = sharedSessions ?: OrtSessionManager(
        tier = settings.resolveMemoryTier(context)
    )
    private val ownsSessions = sharedSessions == null

    private val installLock = Any()
    private var installJob: Job? = null
    private var installCancellation: AiModelDownloadCancellation? = null

    /** Per-run cancel hook set by [EditorInpaintToolHost] for the brush inference run. */
    internal var onInpaintInferenceCancel: ((Long) -> Unit)? = null

    /** Test seam observed before the synchronous install-state read; no state lock is held. */
    internal var beforeInstallStateReadHook: (() -> Unit)? = null

    /** Test seam observed after the run re-check and before showing the install prompt. */
    internal var beforeInstallPromptShowHook: (() -> Unit)? = null
    private var installGeneration: Long = 0L
    private var installBarToken: Long? = null
    private var inferenceBarToken: Long? = null
    @Volatile
    private var released: Boolean = false

    private data class InstallTaskStart(val generation: Long, val previousJob: Job?)

    /** The initial values `EditorInpaintToolHost` pushes into the brush panel. */
    val initialBrushDiameterPx: Int
        get() = settings.inpaintBrushPx

    /** Default quality mode read when the erase tool opens. */
    val initialQualityMode: InpaintQualityMode
        get() = settings.inpaintDefaultMode

    /** Effective memory tier after the user override; every run and the panel estimate share it. */
    fun memoryTier(): DeviceMemoryTier = settings.resolveMemoryTier(context)

    /**
     * Previous single-tile measurement of whichever MI-GAN variant may run, or `null`.
     *
     * The actual variant is only known after `resolveModel()`; the estimate therefore prefers the
     * pipeline pin and falls back to the legacy generator, matching the resolver's candidate order.
     */
    fun measuredTileMs(): Long? {
        val tier = memoryTier()
        return settings.getMeasuredInpaintTileMs(tier, InpaintVariant.PIPELINE_UINT8.name)
            ?: settings.getMeasuredInpaintTileMs(tier, InpaintVariant.GENERATOR_FIXED_512.name)
    }

    /** The executor the brush controller drives; adapts [MiGanInpainter]. */
    fun executor(): InpaintBrushController.InpaintExecutor =
        InpaintBrushController.InpaintExecutor { runId, strokes, mode, onProgress, onRemaining ->
            runInpaint(runId, strokes, mode, onProgress, onRemaining)
        }

    /**
     * Returns the upright full-resolution source size, or `null` when the file cannot be read.
     *
     * The editor probes this once the erase tool is opened so the brush diameter and the workload
     * estimate are evaluated on real source pixels instead of the 2048 px preview.
     */
    suspend fun probeSourceSize(): Pair<Int, Int>? =
        sourceReader.probeDimensions(sourcePath, isRaw)

    /** Stops a model download/import; an in-flight inference is owned by the brush controller. */
    fun cancel(runId: Long? = null) {
        if (runId != null) {
            synchronized(installLock) {
                if (installBarToken != runId) return
            }
        }
        val previousJob: Job?
        val previousCancellation: AiModelDownloadCancellation?
        val previousBarToken: Long?
        synchronized(installLock) {
            previousJob = installJob
            previousCancellation = installCancellation
            previousBarToken = installBarToken
            installJob = null
            installCancellation = null
            installBarToken = null
            installGeneration++
        }
        if (previousJob?.isActive == true || previousCancellation != null) {
            Timber.i("Inpaint model install cancelled (run=%s)", previousBarToken ?: runId)
        }
        previousCancellation?.cancel()
        previousJob?.cancel()
        previousBarToken?.let { inferenceBar.dismissIfCurrent(it) }
    }

    /**
     * Releases what this controller owns.
     *
     * The shared process manager stays alive; only a private test fallback is closed here.
     */
    fun release() {
        if (released) return
        cancel()
        released = true
        val activeRun = synchronized(installLock) {
            val token = inferenceBarToken
            inferenceBarToken = null
            token
        }
        activeRun?.let { inferenceBar.dismissIfCurrent(it) }
        if (ownsSessions) sessions.close()
    }

    /** Persists a user-selected `.onnx` file and continues the pending removal. */
    fun importModel(input: InputStream) {
        if (released) {
            closeStaleImportStream(input)
            return
        }
        importModel(input, guardRunId = null)
    }

    private fun importModel(input: InputStream, guardRunId: Long?) {
        if (released || (guardRunId != null && !inferenceBar.isRunCurrent(guardRunId))) {
            closeStaleImportStream(input)
            return
        }
        val start = beginInstallTask(newCancellation = null)
        val generation = start.generation
        val launched = try {
            EditorImportStreams.launchConsuming(scope, input) { stream ->
                var barToken: Long? = null
                try {
                    start.previousJob?.join()
                    if (!isInstallCurrent(generation)) return@launchConsuming
                    if (guardRunId != null && !inferenceBar.isRunCurrent(guardRunId)) {
                        return@launchConsuming
                    }
                    val shownToken = showInstallBar(
                        generation,
                        context.getString(R.string.editor_inpaint_model_importing)
                    ) ?: return@launchConsuming
                    barToken = shownToken
                    val current = {
                        isInstallCurrent(generation) && inferenceBar.isRunCurrent(shownToken)
                    }
                    val result = downloads.importLocalAnyWithRunState(
                        candidates = AiModelCatalog.importCandidates(AiModelCatalog.MI_GAN_PIPELINE),
                        input = stream,
                        isRunCurrent = current,
                        runStateLock = inferenceBar.runStateLock,
                        commitRunIfCurrent = {
                            isInstallCurrent(generation) &&
                                inferenceBar.commitRunIfCurrent(shownToken)
                        }
                    )
                    if (!current()) {
                        resetInstallIfCurrent(generation)
                        return@launchConsuming
                    }
                    dismissInstallBar(generation, barToken)
                    barToken = null
                    result.fold(
                        onSuccess = {
                            if (isInstallCurrent(generation)) confirmPendingRun()
                        },
                        onFailure = { error ->
                            if (isInstallCurrent(generation)) {
                                Timber.e(error, "The local MI-GAN model was rejected")
                                inferenceBar.fail(shownToken, showInstallFailure(error))
                                promptModelInstall(guardRunId)
                            }
                        }
                    )
                } catch (cancel: CancellationException) {
                    Timber.i(cancel, "Inpaint model import cancelled")
                    throw cancel
                } catch (error: Throwable) {
                    if (isInstallCurrent(generation)) {
                        dismissInstallBar(generation, barToken)
                        barToken = null
                        Timber.e(error, "The local MI-GAN model could not be imported")
                        showInstallFailure(error)
                        promptModelInstall(guardRunId)
                    }
                } finally {
                    barToken?.let { inferenceBar.dismissIfCurrent(it) }
                    clearInstallTaskIfCurrent(generation)
                }
            }
        } catch (error: Throwable) {
            resetInstallIfCurrent(generation)
            throw error
        }
        assignInstallJob(generation, launched)
    }

    private fun closeStaleImportStream(input: InputStream) {
        EditorImportStreams.closeQuietly(input)
    }

    override fun onInpaintCanvasTransformChanged(transform: CanvasTransform) =
        onCanvasTransform(transform)

    override fun onInpaintInferenceStarted(): Long {
        if (released) return 0L
        val runId = inferenceBar.show(context.getString(R.string.editor_inpaint_inference_running))
        synchronized(installLock) { inferenceBarToken = runId }
        val cancel = onInpaintInferenceCancel
        if (cancel != null) inferenceBar.setCancelHandler(runId) { cancel(runId) }
        return runId
    }

    override fun onInpaintInferenceProgress(runId: Long, percent: Int) {
        if (released || !inferenceBar.isRunCurrent(runId)) return
        val clamped = percent.coerceIn(0, 100)
        scope.launch(mainDispatcher) {
            inferenceBar.updateProgressIfCurrent(runId, clamped)
        }
    }

    @Suppress("unused")
    fun onInpaintInferenceProgress(percent: Int) {
        val token = synchronized(installLock) { inferenceBarToken } ?: return
        onInpaintInferenceProgress(token, percent)
    }

    /** Testable entry point for the batch-label path used by [runInpaint]. */
    internal fun postCurrentInferenceBatchLabel(label: CharSequence) {
        val token = synchronized(installLock) { inferenceBarToken } ?: return
        scope.launch(mainDispatcher) {
            inferenceBar.updateLabelIfCurrent(token, label)
        }
    }

    override fun onInpaintInferenceFinished(runId: Long) {
        synchronized(installLock) {
            if (inferenceBarToken == runId) inferenceBarToken = null
        }
        inferenceBar.dismiss(runId)
    }

    @Suppress("unused")
    fun onInpaintInferenceFinished() {
        val token = synchronized(installLock) {
            val current = inferenceBarToken
            inferenceBarToken = null
            current
        }
        if (token != null) inferenceBar.dismissIfCurrent(token)
    }

    override fun isInferenceRunCurrent(runId: Long): Boolean =
        inferenceBar.isRunCurrent(runId)

    override fun <T> withCurrentInferenceRun(runId: Long, block: () -> T): T? =
        inferenceBar.withRunStateLock {
            if (inferenceBar.isRunCurrent(runId)) block() else null
        }

    override fun onInpaintFailed(runId: Long?, cause: Throwable) {
        if (released) return
        val effect = inferenceBar.withRunStateLock {
            if (runId == null) {
                if (inferenceBar.hasActiveRun()) return@withRunStateLock null
            } else if (!inferenceBar.isRunCurrent(runId)) {
                return@withRunStateLock null
            }
            when (cause) {
                is InpaintUserMessageException -> {
                    val message = context.getString(cause.messageRes, *cause.messageArgs.toTypedArray())
                    failInference(runId, message)
                    FailureEffect.Feedback(cause.messageRes, cause.messageArgs.toList(), null)
                }
                is MiGanInpaintException -> when (cause.reason) {
                    MiGanFailureReason.MODEL_MISSING -> {
                        failInference(runId, context.getString(R.string.editor_inpaint_failed))
                        FailureEffect.PromptModelInstall
                    }
                    else -> {
                        failInference(runId, context.getString(R.string.editor_inpaint_failed))
                        FailureEffect.Feedback(R.string.editor_inpaint_failed, emptyList(), null)
                    }
                }
                else -> {
                    failInference(runId, context.getString(R.string.editor_inpaint_failed))
                    FailureEffect.Feedback(R.string.editor_inpaint_failed, emptyList(), cause)
                }
            }
        } ?: return
        val failedRunId = inferenceBar.activeRunId
        if (failedRunId != null && !inferenceBar.isRunCurrent(failedRunId)) return
        when (effect) {
            is FailureEffect.Feedback -> {
                effect.log?.let { Timber.e(it, "Inpainting failed") }
                showFeedback(effect.messageRes, *effect.args.toTypedArray())
            }
            FailureEffect.PromptModelInstall -> promptModelInstall(failedRunId)
        }
    }

    @Suppress("unused")
    fun onInpaintFailed(cause: Throwable) {
        onInpaintFailed(inferenceBar.activeRunId, cause)
    }

    private sealed interface FailureEffect {
        data class Feedback(
            val messageRes: Int,
            val args: List<Any> = emptyList(),
            val log: Throwable? = null
        ) : FailureEffect

        data object PromptModelInstall : FailureEffect
    }

    private fun failInference(runId: Long?, message: CharSequence) {
        if (runId != null) inferenceBar.fail(runId, message) else inferenceBar.fail(message)
    }

    override fun onInpaintNoStrokes() {
        showFeedback(R.string.editor_inpaint_no_strokes)
    }

    override fun onInpaintStrokesCleared() = Unit

    private suspend fun runInpaint(
        runId: Long,
        strokes: List<InpaintStroke>,
        mode: InpaintQualityMode,
        onProgress: (Int) -> Unit,
        onRemainingCoverageChanged: (List<InpaintPixelRect>) -> Unit
    ): Result<Unit> {
        if (sourceProvider() == null) return failure("The preview source is not ready")
        val dimensions = probeSourceSize() ?: return failure("The source dimensions are unavailable")
        val graph = undoController.currentGraph
        val projection = InpaintStrokeProjection.of(
            geometry = graph.geometry,
            srcAspect = dimensions.first.toFloat() / dimensions.second.toFloat().coerceAtLeast(1.0f),
            warpField = warpFieldProvider()
        )
        val projected = projection.projectStrokes(strokes)
        val bounds = InpaintWorkRegion.boundsOf(projected, dimensions.first, dimensions.second)
            ?: return failure("The painted strokes are empty")
        val region = InpaintWorkRegion.around(bounds, dimensions.first, dimensions.second)
            ?: return failure("The painted area could not be framed")
        currentCoroutineContext().ensureActive()
        val pixels = sourceReader.readRegion(
            sourcePath = sourcePath,
            isRaw = isRaw,
            region = region,
            patches = graph.inpaint,
            filesDir = filesDir
        ) ?: return failure("The original pixels could not be read")
        val mask = try {
            withContext(Dispatchers.Default) {
                rasterize(region.localize(projected), region)
            }
        } catch (oom: OutOfMemoryError) {
            Timber.e(oom, "OOM while rasterizing the inpaint mask")
            return failure("The painted area is too large for this device")
        }
        currentCoroutineContext().ensureActive()
        val tier = memoryTier()
        val inpainter = inpainterFor(tier, mode)
        val plan = withContext(Dispatchers.Default) { inpainter.plan(mask) }
        if (plan.isEmpty) return failure(MiGanFailureReason.NO_STROKES, "nothing painted")
        val selection = inpainter.resolveModel().getOrElse { return Result.failure(it) }
        val batches = InpaintBatchPlanner.plan(plan)
        val variantKey = selection.variant.name
        if (!inferenceBar.isRunCurrent(runId)) {
            throw CancellationException("Inpaint run is no longer current")
        }
        val runner = InpaintProgressiveRunner(
            batches = batches,
            executeBatch = { tiles, onTileProgress ->
                executeTiles(
                    inpainter = inpainter,
                    selection = selection,
                    pixels = pixels,
                    region = region,
                    mask = mask,
                    tiles = tiles,
                    onTileProgress = onTileProgress
                )
            },
            onBatchCommitted = { commit ->
                commitBatch(runId, commit, region)
            },
            onTileMeasured = { averageMs ->
                if (inferenceBar.isRunCurrent(runId)) {
                    settings.setMeasuredInpaintTileMs(tier, variantKey, averageMs)
                }
            },
            onMemoryPressure = {
                inferenceBar.withRunStateLock {
                    if (inferenceBar.isRunCurrent(runId)) sessions.onMemoryPressure()
                }
            },
            onBatchStarted = { batch, total ->
                if (inferenceBar.isRunCurrent(runId)) {
                    inferenceBar.updateLabel(
                        runId,
                        context.getString(
                            R.string.editor_inpaint_batch_progress,
                            batch.index + 1,
                            total
                        )
                    )
                }
            },
            onProgress = { percent ->
                inferenceBar.withRunStateLock {
                    if (inferenceBar.isRunCurrent(runId)) {
                        onProgress(percent.coerceIn(0, 100))
                    }
                }
            },
            isRunActive = { inferenceBar.isRunCurrent(runId) },
            runStateLock = inferenceBar.runStateLock
        )
        return try {
            when (val outcome = runner.run()) {
                is InpaintProgressiveOutcome.Completed -> Result.success(Unit)
                is InpaintProgressiveOutcome.Failed -> {
                    val remaining = batches.batches.drop(outcome.failedBatch - 1)
                    notifyRemainingCoverage(runId, remaining, region, onRemainingCoverageChanged)
                    Result.failure(partialFailure(outcome))
                }
            }
        } catch (cancelled: CancellationException) {
            Timber.i(cancelled, "Inpaint inference cancelled (run=%d)", runId)
            val committed = runner.committedBatches.lastOrNull()?.batchIndex ?: -1
            if (!released) {
                notifyRemainingCoverage(
                    runId,
                    batches.batches.drop(committed + 1),
                    region,
                    onRemainingCoverageChanged
                )
            }
            throw cancelled
        }
    }

    private suspend fun executeTiles(
        inpainter: MiGanInpainter,
        selection: MiGanModelSelection,
        pixels: IntArray,
        region: InpaintWorkRegion,
        mask: InpaintMaskBuffer,
        tiles: List<InpaintTilePlan>,
        onTileProgress: (Int) -> Unit
    ): Result<List<MiGanTileOutcome>> {
        var completed = 0
        return inpainter.inpaintTiles(
            photoId = photoId,
            sourceArgb = pixels,
            width = region.width,
            height = region.height,
            mask = mask,
            tiles = tiles,
            selection = selection,
            onTile = {
                completed++
                onTileProgress(completed)
            }
        ).map { outcome -> outcome.tiles }
    }

    internal fun commitBatch(
        runId: Long,
        commit: InpaintBatchCommit,
        region: InpaintWorkRegion
    ) {
        inferenceBar.withRunStateLock {
            if (!inferenceBar.isRunCurrent(runId)) {
                throw CancellationException("Inpaint run is no longer current")
            }
            if (commit.patches.isEmpty()) return@withRunStateLock
            val patches = commit.patches.map { patch ->
                patch.copy(bbox = region.toSourceBBox(patch.bbox))
            }
            commitPatches(runId, patches)
        }
    }

    private fun sourceCores(
        batches: List<InpaintBatch>,
        region: InpaintWorkRegion
    ): List<InpaintPixelRect> = batches.flatMap { batch ->
        batch.tiles.map { tile ->
            InpaintPixelRect(
                left = region.originX + tile.coreRect.left,
                top = region.originY + tile.coreRect.top,
                right = region.originX + tile.coreRect.right,
                bottom = region.originY + tile.coreRect.bottom
            )
        }
    }

    private fun partialFailure(outcome: InpaintProgressiveOutcome.Failed): Throwable {
        val cause = outcome.cause
        if (cause is MiGanInpaintException && cause.reason == MiGanFailureReason.MODEL_MISSING) {
            return cause
        }
        val reason = context.getString(reasonCopy(cause, outcome.outOfMemory))
        val messageRes = if (outcome.outOfMemory) {
            R.string.editor_inpaint_batch_failed
        } else {
            R.string.editor_inpaint_batch_failed_retry
        }
        val args = listOf<Any>(outcome.failedBatch, outcome.totalBatches, reason)
        return InpaintUserMessageException(messageRes, args, cause)
    }

    private fun reasonCopy(cause: Throwable, outOfMemory: Boolean): Int {
        if (outOfMemory) return R.string.editor_inpaint_reason_out_of_memory
        return when ((cause as? MiGanInpaintException)?.reason) {
            MiGanFailureReason.ENCODING_FAILED -> R.string.editor_inpaint_reason_encode
            MiGanFailureReason.INCOMPATIBLE -> R.string.editor_inpaint_reason_incompatible
            MiGanFailureReason.RUNTIME_ERROR -> R.string.editor_inpaint_reason_runtime
            else -> R.string.editor_inpaint_reason_unknown
        }
    }

    private fun inpainterFor(tier: DeviceMemoryTier, mode: InpaintQualityMode): MiGanInpainter =
        MiGanInpainter(
            sessionManager = sessions,
            downloadManager = downloads,
            assetStore = assets,
            memoryTier = tier,
            qualityMode = mode
        )

    private fun rasterize(strokes: List<InpaintStroke>, region: InpaintWorkRegion): InpaintMaskBuffer {
        val layer = InpaintStrokeLayer()
        strokes.forEach(layer::add)
        return layer.rasterize(region.width, region.height)
    }

    private fun commitPatches(runId: Long, patches: List<InpaintPatchRef>) {
        val graph = undoController.currentGraph
        // One undo step per batch, even if two batches land inside the coalescing window.
        undoController.onParameterRelease()
        val applied = undoController.onParameterDrag(
            newGraph = graph.copy(inpaint = graph.inpaint + patches),
            parameterKey = EditParameterKey.AI_INPAINT,
            canCommit = { inferenceBar.isRunCurrent(runId) }
        )
        if (!inferenceBar.isRunCurrent(runId)) {
            throw CancellationException("Inpaint run is no longer current")
        }
        undoController.onParameterRelease()
        if (inferenceBar.isRunCurrent(runId)) {
            onGraphCommitted(applied, EditParameterKey.AI_INPAINT)
        }
        if (inferenceBar.isRunCurrent(runId)) {
            onPatchesApplied()
        }
    }

    internal fun notifyRemainingCoverage(
        runId: Long,
        remainingBatches: List<InpaintBatch>,
        region: InpaintWorkRegion,
        onRemainingCoverageChanged: (List<InpaintPixelRect>) -> Unit
    ) {
        inferenceBar.withRunStateLock {
            if (!inferenceBar.isRunCurrent(runId)) return@withRunStateLock
            onRemainingCoverageChanged(sourceCores(remainingBatches, region))
        }
    }

    private fun promptModelInstall(runId: Long? = null) {
        if (runId != null && !inferenceBar.isRunCurrent(runId)) return
        beforeInstallStateReadHook?.invoke()
        val spec = AiModelCatalog.MI_GAN_PIPELINE
        val state = AiModelInstallUi.idle(
            spec = spec,
            installed = downloads.isInstalled(spec),
            partialBytes = downloads.partFile(spec).takeIf { it.isFile }?.length() ?: 0L,
            lastProbe = downloads.lastProbeResult(spec)
        )
        if (runId != null && !inferenceBar.isRunCurrent(runId)) return
        beforeInstallPromptShowHook?.invoke()
        if (runId != null && !inferenceBar.isRunCurrent(runId)) return
        val onDownload = { if (runId == null || inferenceBar.isRunCurrent(runId)) downloadModel(runId) }
        val onImport = {
            if (runId == null || inferenceBar.isRunCurrent(runId)) {
                onImportRequested { stream ->
                    if (runId != null && !inferenceBar.isRunCurrent(runId)) {
                        closeStaleImportStream(stream)
                        return@onImportRequested
                    }
                    importModel(stream, guardRunId = runId)
                }
            }
        }
        val requester = modalRequester
        if (requester != null) {
            requester.request(
                EditorModalRequest.AiModelInstall(
                    spec = spec,
                    onDownload = onDownload,
                    onImport = onImport,
                    state = state,
                    trigger = modalTrigger()
                )
            )
            return
        }
        AiModelPromptDialog.show(
            context = context,
            spec = spec,
            onDownload = onDownload,
            onImport = onImport,
            state = state
        )
    }

    private fun downloadModel(promptRunId: Long? = null) {
        if (released) return
        if (promptRunId != null && !inferenceBar.isRunCurrent(promptRunId)) return
        val token = AiModelDownloadCancellation()
        val start = beginInstallTask(token)
        val generation = start.generation
        val launched = scope.launch {
            var barToken: Long? = null
            try {
                start.previousJob?.join()
                if (!isInstallCurrent(generation)) return@launch
                if (promptRunId != null && !inferenceBar.isRunCurrent(promptRunId)) return@launch
                val spec = AiModelCatalog.MI_GAN_PIPELINE
                val shownToken = showInstallBar(
                    generation,
                    context.getString(R.string.editor_inpaint_model_downloading)
                ) ?: return@launch
                barToken = shownToken
                val current = {
                    isInstallCurrent(generation) && inferenceBar.isRunCurrent(shownToken)
                }
                val result = downloads.downloadWithRunState(
                    spec = spec,
                    onProgress = { progress ->
                        if (current()) {
                            val percent = (progress * PROGRESS_SCALE).toInt().coerceIn(0, 100)
                            postInstallProgress(generation, shownToken, percent)
                        }
                    },
                    cancellation = token,
                    isRunCurrent = current,
                    runStateLock = inferenceBar.runStateLock,
                    commitRunIfCurrent = { current() && !token.isCancelled }
                )
                if (!current()) {
                    resetInstallIfCurrent(generation)
                    return@launch
                }
                dismissInstallBar(generation, barToken)
                barToken = null
                result.fold(
                    onSuccess = {
                        if (isInstallCurrent(generation)) confirmPendingRun()
                    },
                    onFailure = { error ->
                        if (isInstallCurrent(generation)) {
                            Timber.e(error, "The MI-GAN model download failed")
                            inferenceBar.fail(shownToken, showInstallFailure(error))
                            promptModelInstall(promptRunId)
                        }
                    }
                )
            } catch (cancel: CancellationException) {
                Timber.i(cancel, "Inpaint model download cancelled")
                resetInstallIfCurrent(generation)
                throw cancel
            } catch (error: Throwable) {
                if (isInstallCurrent(generation)) {
                    dismissInstallBar(generation, barToken)
                    barToken = null
                    Timber.e(error, "The MI-GAN model download failed")
                    showInstallFailure(error)
                    promptModelInstall(promptRunId)
                }
            } finally {
                barToken?.let { inferenceBar.dismissIfCurrent(it) }
                clearInstallTaskIfCurrent(generation)
            }
        }
        assignInstallJob(generation, launched)
    }

    /** Starts the guarded run the brush controller keeps its strokes for. */
    private fun confirmPendingRun() {
        onConfirmRequested()
    }

    private fun beginInstallTask(newCancellation: AiModelDownloadCancellation?): InstallTaskStart {
        val previousJob: Job?
        val previousCancellation: AiModelDownloadCancellation?
        val previousBarToken: Long?
        val generation: Long
        synchronized(installLock) {
            previousJob = installJob
            previousCancellation = installCancellation
            previousBarToken = installBarToken
            installJob = null
            installCancellation = newCancellation
            installBarToken = null
            generation = ++installGeneration
        }
        previousCancellation?.cancel()
        previousJob?.cancel()
        previousBarToken?.let { inferenceBar.dismissIfCurrent(it) }
        return InstallTaskStart(generation, previousJob)
    }

    private fun postInstallProgress(generation: Long, barToken: Long, percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        scope.launch(mainDispatcher) {
            val ownsBar = synchronized(installLock) {
                generation == installGeneration && installBarToken == barToken
            }
            if (!ownsBar) return@launch
            inferenceBar.updateProgressIfCurrent(barToken, clamped)
        }
    }

    private fun assignInstallJob(generation: Long, launched: Job) {
        val shouldCancel = synchronized(installLock) {
            if (generation != installGeneration) {
                true
            } else {
                if (!launched.isCompleted) installJob = launched
                false
            }
        }
        if (shouldCancel) launched.cancel()
    }

    private fun isInstallCurrent(generation: Long): Boolean = synchronized(installLock) {
        generation == installGeneration
    }

    private fun showInstallBar(generation: Long, label: CharSequence): Long? {
        if (!isInstallCurrent(generation)) return null
        val token = inferenceBar.show(label)
        val accepted = synchronized(installLock) {
            if (generation == installGeneration) {
                installBarToken = token
                true
            } else {
                false
            }
        }
        if (!accepted) {
            inferenceBar.dismissIfCurrent(token)
            return null
        }
        inferenceBar.setCancelHandler(token) { cancel(token) }
        return token
    }

    private fun dismissInstallBar(generation: Long, token: Long?) {
        if (token == null) return
        inferenceBar.dismissIfCurrent(token)
        synchronized(installLock) {
            if (generation == installGeneration && installBarToken == token) {
                installBarToken = null
            }
        }
    }

    private fun resetInstallIfCurrent(generation: Long) {
        synchronized(installLock) {
            if (generation != installGeneration) return
            installJob = null
            installCancellation = null
            installBarToken = null
        }
    }

    private fun clearInstallTaskIfCurrent(generation: Long) {
        synchronized(installLock) {
            if (generation != installGeneration) return
            installJob = null
            installCancellation = null
            installBarToken = null
        }
    }

    private fun failure(message: String): Result<Unit> =
        Result.failure(MiGanInpaintException(MiGanFailureReason.INVALID_INPUT, message))

    private fun failure(reason: MiGanFailureReason, message: String): Result<Unit> =
        Result.failure(MiGanInpaintException(reason, message))

    private fun showInstallFailure(error: Throwable): CharSequence {
        val reason = (error as? AiModelInstallException)?.reason
        val messageRes = AiModelFailureUiCopy.of(reason).messageRes
        showFeedback(messageRes)
        return context.getString(messageRes)
    }

    private fun showFeedback(messageRes: Int, vararg args: Any) {
        feedback.show(context.getString(messageRes, *args))
    }

    private companion object {
        const val PROGRESS_SCALE = 100.0f
    }
}
