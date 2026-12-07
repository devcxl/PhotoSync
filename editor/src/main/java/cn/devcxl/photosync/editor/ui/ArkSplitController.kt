package cn.devcxl.photosync.editor.ui

import android.graphics.Bitmap

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.cloud.ArkSplitCommand
import cn.devcxl.photosync.editor.cloud.ArkSplitExecutor
import cn.devcxl.photosync.editor.cloud.ArkSplitInputIssue
import cn.devcxl.photosync.editor.cloud.ArkSplitLimits
import cn.devcxl.photosync.editor.cloud.ArkSplitOutcome
import cn.devcxl.photosync.editor.cloud.CloudConsentStore
import cn.devcxl.photosync.editor.cloud.CloudEditCommand
import cn.devcxl.photosync.editor.cloud.CloudEditConfirmations
import cn.devcxl.photosync.editor.cloud.CloudEditError
import cn.devcxl.photosync.editor.cloud.CloudEditExecutor
import cn.devcxl.photosync.editor.cloud.CloudEditMode
import cn.devcxl.photosync.editor.cloud.CloudEditOutcome
import cn.devcxl.photosync.editor.cloud.CloudEndpointDisplay
import cn.devcxl.photosync.editor.cloud.CloudGeometryDigest
import cn.devcxl.photosync.editor.cloud.CloudJobStage
import cn.devcxl.photosync.editor.cloud.CloudModelTarget
import cn.devcxl.photosync.editor.cloud.CloudModelTask
import cn.devcxl.photosync.editor.cloud.CloudProviderKind
import cn.devcxl.photosync.editor.cloud.CloudProviderSource
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditParameterKey
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.GeometryOps
import cn.devcxl.photosync.editor.domain.LayerRole
import cn.devcxl.photosync.editor.vision.SubjectMask

/**
 * What the user approves before an Ark layer decomposition leaves the device.
 *
 * @property profileName Provider display name.
 * @property endpoint Credential-free endpoint shown to the user.
 * @property modelName Provider-side model identifier.
 * @property uploadLongEdgePx Long edge of the sanitized upload.
 * @property uploadShortEdgePx Short edge of the sanitized upload.
 * @property maxNativeLayers Upper bound of native layers the request asks for; the result is mapped
 *   to exactly two product roles regardless of this number.
 * @property requestCount Requests this confirmation covers; always one.
 * @property extraCostNotice True because a decomposition is a separately billed generation request.
 */
internal data class ArkSplitConfirmation(
    val profileName: String,
    val endpoint: String,
    val modelName: String,
    val uploadLongEdgePx: Int,
    val uploadShortEdgePx: Int,
    val maxNativeLayers: Int,
    val requestCount: Int = 1,
    val extraCostNotice: Boolean = true
)

/** Editor-side seam of the Ark split entry; implemented with dialogs and the shared progress bar. */
internal interface ArkSplitHost {

    /** Current Post-Pass A composite, or `null` while the preview is loading. */
    fun currentFrame(): Bitmap?

    /** Refined fixed subject mask the split must be bound to. */
    fun subjectMask(): SubjectMask?

    /** Upright pre-crop source aspect the fixed mask belongs to. */
    fun sourceFrameAspect(): Float?

    fun showProgress(labelRes: Int, initialPercent: Int)

    fun updateProgress(labelRes: Int, percent: Int)

    fun hideProgress()

    fun showToast(messageRes: Int)

    fun showConsentDialog(onAccepted: () -> Unit)

    /**
     * Shows the split confirmation. [onConfirm] must only be invoked from the positive button.
     */
    fun showSplitConfirmation(confirmation: ArkSplitConfirmation, onConfirm: () -> Unit)

    /**
     * Shows the visible split failure.
     *
     * @param reasonRes Localized, coarse reason.
     * @param canFallback True when the model also declares an ordinary masked edit; the sheet then
     *   offers the **separately confirmed** fallback instead of performing one.
     * @param onFallback Invoked only from that separate confirmation button.
     */
    fun showSplitFailure(reasonRes: Int, canFallback: Boolean, onFallback: () -> Unit)

    /** The graph changed and preview/cache/bake consumers must refresh. */
    fun onGraphCommitted(graph: EditGraph)
}

/**
 * Owns the "Ark split" entry: capability gate, fixed-mask gate, per-request confirmation, one undo
 * step for both role layers, and an explicitly confirmed fallback when the split fails.
 *
 * ## Non-goals
 * - It never routes a failed split to another endpoint or model.
 * - It never retries the split.
 * - It never falls back to a whole-image edit on its own: a failed split only opens a sheet whose
 *   positive button names the second, separately billed request.
 *
 * @param executor Split executor (the Ark service).
 * @param fallbackExecutor Ordinary cloud edit executor, used only after the fallback confirmation.
 */
internal class ArkSplitController(
    private val scope: CoroutineScope,
    private val host: ArkSplitHost,
    private val undoController: EditorUndoController,
    private val providers: CloudProviderSource,
    private val executor: ArkSplitExecutor,
    private val fallbackExecutor: CloudEditExecutor,
    private val consent: CloudConsentStore,
    private val frameDispatcher: CoroutineDispatcher = Dispatchers.IO
) {

    private var job: Job? = null

    /**
     * Serial of the latest split request.
     *
     * Consent, confirmation and failure-sheet callbacks capture the ticket they were shown for and
     * are inert once it is no longer [activeTicket]. A sheet confirmed after [cancel] or after the
     * editor left must neither send a second request nor write a layer.
     */
    private var ticketSerial: Long = 0L
    private var activeTicket: Long? = null

    /** True when the entry can run right now: cloud on, Ark model with an explicit split task. */
    fun isAvailable(): Boolean {
        if (!providers.isCloudEnabled()) return false
        if (providers.activeProfile() == null) return false
        return usableTarget() != null
    }

    /** Entry point of the panel button. */
    fun requestSplit() {
        if (!providers.isCloudEnabled()) {
            host.showToast(R.string.editor_cloud_failed)
            return
        }
        val target = providers.selectedModelTarget()
        if (target == null) {
            host.showToast(R.string.editor_cloud_model_none)
            return
        }
        if (target.kind != CloudProviderKind.ARK) {
            host.showToast(R.string.editor_ark_split_requires_ark)
            return
        }
        if (usableTarget(target) == null) {
            host.showToast(R.string.editor_ark_split_model_unsupported)
            return
        }
        val graph = undoController.currentGraph
        if (graph.subject.maskRef.isBlank() || host.subjectMask() == null) {
            host.showToast(R.string.editor_cloud_subject_mask_missing)
            return
        }
        if (host.sourceFrameAspect() == null) {
            host.showToast(R.string.editor_cloud_mask_source_mismatch)
            return
        }
        val ticket = beginTicket()
        if (!consent.isAccepted()) {
            host.showConsentDialog { if (isTicketCurrent(ticket)) requestSplit() }
            return
        }
        confirm(ticket, target, graph)
    }

    /** Cancels an in-flight split or fallback; committed layers are never touched. */
    fun cancel() {
        // Invalidating first makes every split callback and completion that is already in flight
        // ineligible before the job is torn down.
        activeTicket = null
        job?.cancel()
        host.hideProgress()
        job = null
    }

    /** Cancels jobs owned by this controller. */
    fun release() = cancel()

    /** Starts a new split ticket; only the newest one may send or commit. */
    private fun beginTicket(): Long {
        job?.cancel()
        ticketSerial += 1
        activeTicket = ticketSerial
        return ticketSerial
    }

    private fun isTicketCurrent(ticket: Long): Boolean = activeTicket == ticket

    private fun confirm(ticket: Long, target: CloudModelTarget, graph: EditGraph) {
        if (!isTicketCurrent(ticket)) return
        val frame = host.currentFrame() ?: run {
            host.showToast(R.string.editor_cloud_source_unavailable)
            return
        }
        val (width, height) = CloudEditConfirmations.uploadSize(frame.width, frame.height)
        val confirmation = ArkSplitConfirmation(
            profileName = target.profileName,
            endpoint = CloudEndpointDisplay.of(target.baseUrl),
            modelName = target.modelName.ifBlank { target.displayName },
            uploadLongEdgePx = maxOf(width, height),
            uploadShortEdgePx = minOf(width, height),
            maxNativeLayers = ArkSplitLimits.MAX_LAYERS
        )
        val snapshot = Snapshot(
            geometry = graph.geometry,
            fixedMaskRef = graph.subject.maskRef.trim(),
            sourceAspect = host.sourceFrameAspect() ?: return,
            target = target
        )
        host.showSplitConfirmation(confirmation) {
            if (isTicketCurrent(ticket)) start(ticket, snapshot)
        }
    }

    private fun start(ticket: Long, snapshot: Snapshot) {
        if (!isTicketCurrent(ticket)) return
        val changed = canvasChangeRes(snapshot)
        if (changed != null) {
            host.showToast(changed)
            return
        }
        job = scope.launch {
            host.showProgress(R.string.editor_cloud_progress_preparing, 0)
            val frame = withContext(frameDispatcher) { host.currentFrame() }
            val mask = withContext(frameDispatcher) { host.subjectMask() }
            if (frame == null || mask == null) {
                host.hideProgress()
                host.showToast(R.string.editor_cloud_source_unavailable)
                return@launch
            }
            val command = ArkSplitCommand(
                prompt = "",
                geometry = snapshot.geometry,
                source = frame,
                subjectMask = mask,
                sourceAspect = snapshot.sourceAspect,
                fixedMaskRef = snapshot.fixedMaskRef,
                modelTarget = snapshot.target
            )
            val outcome = try {
                executor.execute(command) { stage ->
                    launch(Dispatchers.Main) {
                        host.updateProgress(labelFor(stage), percentFor(stage))
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                Timber.e(error, "Ark split failed")
                ArkSplitOutcome.Failed(CloudEditError.Unknown(error))
            } finally {
                host.hideProgress()
            }
            handle(ticket, outcome, snapshot)
        }
    }

    private fun handle(ticket: Long, outcome: ArkSplitOutcome, snapshot: Snapshot) {
        if (!isTicketCurrent(ticket)) {
            Timber.i("Ignoring an Ark split produced for a cancelled ticket")
            return
        }
        try {
            when (outcome) {
                is ArkSplitOutcome.Applied -> commitSplit(outcome, snapshot)
                is ArkSplitOutcome.Failed -> host.showSplitFailure(
                    reasonRes = reasonFor(outcome.error),
                    canFallback = supportsOrdinaryMaskedEdit(snapshot.target),
                    onFallback = { if (isTicketCurrent(ticket)) fallBack(ticket, snapshot) }
                )
                ArkSplitOutcome.ConsentRequired ->
                    host.showConsentDialog { if (isTicketCurrent(ticket)) requestSplit() }
                ArkSplitOutcome.ProviderUnavailable -> host.showToast(R.string.editor_cloud_failed)
                is ArkSplitOutcome.InvalidInput -> host.showToast(labelFor(outcome.issue))
            }
        } finally {
            providers.clearSessionModelSelection()
        }
    }

    private fun commitSplit(outcome: ArkSplitOutcome.Applied, snapshot: Snapshot) {
        val graph = undoController.currentGraph
        if (!CloudGeometryDigest.matches(outcome.subject, graph.geometry) ||
            graph.subject.maskRef.trim() != snapshot.fixedMaskRef
        ) {
            // The framing or the fixed mask changed while the request was in flight: the two layers
            // were generated for another canvas and must not be committed as if they belonged here.
            Timber.w("Discarding an Ark split produced for a different canvas")
            host.showToast(R.string.editor_cloud_failed)
            return
        }
        // Bind both roles to the generation-time fixed mask the user approved. The service already
        // does this; repeating it here keeps a fake or future executor from committing an unbound
        // layer that the renderer would then refuse.
        val updated = graph
            .withLayerReplacing(
                outcome.subject.copy(role = LayerRole.SUBJECT, fixedMaskRef = snapshot.fixedMaskRef)
            )
            .withLayerReplacing(
                outcome.background.copy(
                    role = LayerRole.BACKGROUND,
                    fixedMaskRef = snapshot.fixedMaskRef
                )
            )
        commit(updated)
        host.showToast(R.string.editor_ark_split_applied)
    }

    /**
     * Runs the ordinary masked background edit, only after the failure sheet was accepted.
     *
     * One request, same endpoint and model; a failure here changes no existing layer.
     */
    private fun fallBack(ticket: Long, snapshot: Snapshot) {
        if (!isTicketCurrent(ticket)) return
        val changed = canvasChangeRes(snapshot)
        if (changed != null) {
            host.showToast(changed)
            return
        }
        val frame = host.currentFrame() ?: run {
            host.showToast(R.string.editor_cloud_source_unavailable)
            return
        }
        val mask = host.subjectMask() ?: run {
            host.showToast(R.string.editor_cloud_subject_mask_missing)
            return
        }
        job = scope.launch {
            host.showProgress(R.string.editor_cloud_progress_preparing, 0)
            val command = CloudEditCommand(
                mode = CloudEditMode.SUBJECT_BACKGROUND,
                prompt = FALLBACK_PROMPT,
                geometry = snapshot.geometry,
                source = frame,
                subjectMask = mask,
                featherPx = 0.0f,
                modelTarget = snapshot.target,
                sourceAspect = snapshot.sourceAspect
            )
            val outcome = try {
                fallbackExecutor.execute(command) { stage ->
                    launch(Dispatchers.Main) {
                        host.updateProgress(labelFor(stage), percentFor(stage))
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                Timber.e(error, "Ark split fallback failed")
                CloudEditOutcome.Failed(CloudEditError.Unknown(error))
            } finally {
                host.hideProgress()
            }
            handleFallback(ticket, outcome, snapshot)
        }
    }

    private fun handleFallback(ticket: Long, outcome: CloudEditOutcome, snapshot: Snapshot) {
        if (!isTicketCurrent(ticket)) {
            Timber.i("Ignoring an Ark split fallback produced for a cancelled ticket")
            return
        }
        try {
            when (outcome) {
                is CloudEditOutcome.Applied -> {
                    val graph = undoController.currentGraph
                    val layer = outcome.layer.copy(
                        role = LayerRole.BACKGROUND,
                        fixedMaskRef = snapshot.fixedMaskRef
                    )
                    if (!CloudGeometryDigest.matches(layer, graph.geometry) ||
                        graph.subject.maskRef.trim() != snapshot.fixedMaskRef
                    ) {
                        host.showToast(R.string.editor_cloud_failed)
                        return
                    }
                    commit(graph.withLayerReplacing(layer))
                    host.showToast(R.string.editor_ark_split_fallback_applied)
                }
                is CloudEditOutcome.Failed -> host.showToast(
                    R.string.editor_ark_split_fallback_failed
                )
                CloudEditOutcome.ConsentRequired -> host.showConsentDialog(::requestSplit)
                CloudEditOutcome.ProviderUnavailable -> host.showToast(
                    R.string.editor_ark_split_fallback_failed
                )
                is CloudEditOutcome.InvalidInput -> host.showToast(
                    R.string.editor_ark_split_fallback_failed
                )
            }
        } finally {
            providers.clearSessionModelSelection()
        }
    }

    private fun commit(graph: EditGraph) {
        val applied = undoController.onParameterDrag(graph, EditParameterKey.AI_CLOUD)
        undoController.onParameterRelease()
        host.onGraphCommitted(applied)
    }

    /**
     * Localized reason the canvas snapshot no longer matches, or `null` when it still does.
     *
     * The confirmation was shown for one fixed mask and one framing; a change between the sheet and
     * the send (or between the failure and the fallback) must not bill a request whose result could
     * never be committed.
     */
    private fun canvasChangeRes(snapshot: Snapshot): Int? {
        val graph = undoController.currentGraph
        if (graph.subject.maskRef.trim() != snapshot.fixedMaskRef) {
            return R.string.editor_cloud_mask_changed
        }
        val current = CloudGeometryDigest.digest(graph.geometry)
        val approved = CloudGeometryDigest.digest(snapshot.geometry)
        return if (current == approved) null else R.string.editor_cloud_failed
    }

    private fun usableTarget(): CloudModelTarget? = providers.selectedModelTarget()?.let(::usableTarget)

    private fun usableTarget(target: CloudModelTarget): CloudModelTarget? {
        if (target.kind != CloudProviderKind.ARK) return null
        val capability = target.capability ?: return null
        return target.takeIf { capability.supports(CloudModelTask.LAYER_DECOMPOSITION) }
    }

    private fun supportsOrdinaryMaskedEdit(target: CloudModelTarget): Boolean =
        target.capability?.supports(CloudModelTask.BACKGROUND_REPLACE) ==
            true

    private fun reasonFor(error: CloudEditError): Int = when (error) {
        CloudEditError.Auth -> R.string.editor_ark_split_reason_auth
        is CloudEditError.Timeout -> R.string.editor_ark_split_reason_timeout
        is CloudEditError.RateLimited -> R.string.editor_ark_split_reason_rate_limited
        is CloudEditError.Server -> R.string.editor_ark_split_reason_server
        is CloudEditError.MalformedResponse -> R.string.editor_ark_split_reason_malformed
        is CloudEditError.Invalid -> R.string.editor_ark_split_reason_rejected
        is CloudEditError.EndpointRejected -> R.string.editor_ark_split_reason_rejected
        is CloudEditError.Network -> R.string.editor_ark_split_reason_network
        else -> R.string.editor_ark_split_reason_unknown
    }

    private fun labelFor(issue: ArkSplitInputIssue): Int = when (issue) {
        ArkSplitInputIssue.MISSING_SOURCE -> R.string.editor_cloud_source_unavailable
        ArkSplitInputIssue.MISSING_FIXED_MASK -> R.string.editor_cloud_subject_mask_missing
        ArkSplitInputIssue.FIXED_MASK_MISMATCH -> R.string.editor_cloud_mask_source_mismatch
        ArkSplitInputIssue.CAPABILITY_UNKNOWN -> R.string.editor_ark_split_model_unsupported
        ArkSplitInputIssue.SPLIT_NOT_DECLARED -> R.string.editor_ark_split_model_unsupported
        ArkSplitInputIssue.PROVIDER_NOT_ARK -> R.string.editor_ark_split_requires_ark
        ArkSplitInputIssue.PROVIDER_CONFIG_CHANGED -> R.string.editor_cloud_provider_config_changed
    }

    private fun labelFor(stage: CloudJobStage): Int = when (stage) {
        CloudJobStage.SUBMITTING ->
            R.string.editor_cloud_progress_submitting
        CloudJobStage.QUEUED,
        CloudJobStage.RUNNING ->
            R.string.editor_cloud_progress_generating
        CloudJobStage.DOWNLOADING ->
            R.string.editor_cloud_progress_downloading
    }

    private fun percentFor(stage: CloudJobStage): Int = when (stage) {
        CloudJobStage.SUBMITTING -> 15
        CloudJobStage.QUEUED -> 30
        CloudJobStage.RUNNING -> 55
        CloudJobStage.DOWNLOADING -> 85
    }

    private data class Snapshot(
        val geometry: GeometryOps,
        val fixedMaskRef: String,
        val sourceAspect: Float,
        val target: CloudModelTarget
    )

    private companion object {
        /** Ordinary masked edit used by the explicitly confirmed fallback. */
        const val FALLBACK_PROMPT = "把背景替换成新的场景，主体保持不变"
    }
}
