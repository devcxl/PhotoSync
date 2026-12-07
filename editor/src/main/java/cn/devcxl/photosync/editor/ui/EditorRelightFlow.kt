package cn.devcxl.photosync.editor.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.cloud.CloudBlendMask
import cn.devcxl.photosync.editor.cloud.CloudEditConfirmations
import cn.devcxl.photosync.editor.cloud.CloudEditError
import cn.devcxl.photosync.editor.cloud.CloudEditInputIssue
import cn.devcxl.photosync.editor.cloud.CloudGeometryDigest
import cn.devcxl.photosync.editor.cloud.CloudJobStage
import cn.devcxl.photosync.editor.cloud.CloudModelCapability
import cn.devcxl.photosync.editor.cloud.CloudModelPreflight
import cn.devcxl.photosync.editor.cloud.CloudModelTarget
import cn.devcxl.photosync.editor.cloud.CloudRelightCommand
import cn.devcxl.photosync.editor.cloud.CloudRelightExecutor
import cn.devcxl.photosync.editor.cloud.CloudRelightOutcome
import cn.devcxl.photosync.editor.domain.CloudEditLayerRef
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.GeometryOps
import cn.devcxl.photosync.editor.domain.LayerRole
import cn.devcxl.photosync.editor.domain.LayerTarget

/**
 * Optional relight preview that accompanies a background replacement.
 *
 * ## State machine
 * 1. A background request that opted into relight does **not** commit on success. Its layer becomes
 *    an uncommitted [Candidate] and the user picks: accept the background alone, preview a relight
 *    (extra, separately confirmed request) or discard.
 * 2. The relight request has its own confirmation (upload, request count, extra cost). Only the
 *    positive button spends a request.
 * 3. A relight answer is previewed together with the background candidate. Accepting commits both
 *    layers as **one** undo step; rejecting commits the background alone.
 * 4. A failed or cancelled relight commits nothing: the committed graph is untouched, the background
 *    candidate stays previewed and the decision sheet is offered again.
 *
 * The provider answer never becomes a pixel layer: [CloudRelightExecutor] returns a subject layer
 * recomposed locally from the original pixels through the fixed mask, so identity and texture are
 * preserved.
 */
internal class EditorRelightFlow(
    private val scope: CoroutineScope,
    private val host: EditorCloudHost,
    private val executor: CloudRelightExecutor?,
    private val graphProvider: () -> EditGraph,
    private val commit: (EditGraph) -> Unit,
    private val preview: (EditGraph?) -> Unit,
    /** Dispatcher that snapshots the frame and mask for the relight command; overridable in tests. */
    private val frameDispatcher: CoroutineDispatcher = Dispatchers.IO
) {

    /**
     * A successful background result that is previewed but not committed yet.
     *
     * The fixed-mask binding is read from the layer's own [CloudEditLayerRef.fixedMaskRef] field, the
     * same field the resolver validates; `maskRelPath` stays the provider blend mask.
     */
    private class Candidate(
        val background: CloudEditLayerRef,
        val geometry: GeometryOps,
        /** Model the main request used; the relight must not silently switch models. */
        val modelTarget: CloudModelTarget?
    ) {
        val fixedMaskRef: String = background.fixedMaskRef?.trim().orEmpty()
    }

    private var requested = false
    private var candidate: Candidate? = null
    private var relightLayer: CloudEditLayerRef? = null
    private var job: Job? = null

    /** True when this editor session can offer a relight at all. */
    fun isAvailable(): Boolean = executor != null

    /**
     * True when a relight entry may be shown for [target] with the declared [capability].
     *
     * Fail closed: an undeclared or whole-image-only model cannot produce a subject-local light
     * answer, so the entry stays closed instead of spending an upload after the user opted in.
     */
    fun isAvailableFor(target: LayerTarget?, capability: CloudModelCapability?): Boolean =
        executor != null &&
            target == LayerTarget.BACKGROUND &&
            CloudModelPreflight.relightIssueFor(capability) == null

    /** Whether the next background request should hold its result for the relight decision. */
    fun isRequested(): Boolean = requested

    /**
     * Records the opt-in. Turning it off never changes a candidate that already exists: an
     * in-flight flow keeps its decision sheet instead of silently committing or dropping pixels.
     */
    fun setRequested(enabled: Boolean) {
        requested = enabled
    }

    /**
     * Holds a successful background result for the relight decision instead of committing it.
     *
     * @param background The background layer the main request produced.
     * @param geometry Framing the request was generated for.
     * @return True when the candidate is held for a decision; false when this layer/configuration
     *   cannot carry a relight, so the caller falls back to the normal immediate commit.
     */
    fun beginBackgroundCandidate(
        background: CloudEditLayerRef,
        geometry: GeometryOps,
        modelTarget: CloudModelTarget?
    ): Boolean {
        if (executor == null) return false
        val current = Candidate(background, geometry, modelTarget)
        if (current.fixedMaskRef.isEmpty()) return false
        if (CloudModelPreflight.relightIssueFor(current.modelTarget?.capability) != null) return false
        if (!stillValid(current, null)) return false
        job?.cancel()
        job = null
        candidate = current
        relightLayer = null
        preview(candidateGraph(current))
        showCandidateDecision()
        return true
    }

    /** Cancels the in-flight extra request and drops an uncommitted candidate. */
    fun cancel() {
        val hadCandidate = candidate != null
        clear()
        if (hadCandidate) preview(null)
    }

    /** Releases everything this flow owns without touching the canvas again. */
    fun release() {
        clear()
    }

    private fun candidateGraph(current: Candidate): EditGraph =
        graphProvider().withLayerReplacing(current.background)

    private fun candidateGraph(current: Candidate, relit: CloudEditLayerRef?): EditGraph {
        val backgrounded = candidateGraph(current)
        return if (relit == null) backgrounded else backgrounded.withLayerReplacing(relit)
    }

    private fun showCandidateDecision() {
        host.showBackgroundCandidateDecision(
            onAcceptBackground = ::acceptBackgroundOnly,
            onPreviewRelight = ::requestRelight,
            onDiscard = ::discardCandidate
        )
    }

    private fun acceptBackgroundOnly() {
        val current = candidate ?: return
        if (!stillValid(current, null)) {
            discardCandidate()
            report(R.string.editor_cloud_failed)
            return
        }
        clear()
        commit(candidateGraph(current))
        report(R.string.editor_cloud_applied)
    }

    private fun requestRelight() {
        val current = candidate ?: return
        val flowExecutor = executor ?: run {
            report(R.string.editor_cloud_relight_unavailable)
            showCandidateDecision()
            return
        }
        job?.cancel()
        job = scope.launch {
            if (!stillValid(current, null)) {
                discardCandidate()
                report(R.string.editor_cloud_failed)
                return@launch
            }
            // The Post-Pass A frame may still need a render pass, so every host read that can touch
            // pixels stays off the main thread.
            val source = withContext(frameDispatcher) {
                host.currentPostPassABitmap()?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
            }
            if (source == null) {
                report(R.string.editor_cloud_source_unavailable)
                showCandidateDecision()
                return@launch
            }
            val subjectMask = withContext(frameDispatcher) { host.subjectMask() }
            if (subjectMask == null) {
                report(R.string.editor_cloud_subject_mask_missing)
                showCandidateDecision()
                return@launch
            }
            val sourceAspect = withContext(frameDispatcher) { host.sourceFrameAspect() }
            if (!CloudBlendMask.isCompatibleSourceAspect(
                    subjectMask.width,
                    subjectMask.height,
                    sourceAspect
                )
            ) {
                // The mask belongs to another framing; uploading or sampling it would shift the
                // silhouette. The same rule the main request applies.
                report(R.string.editor_cloud_mask_source_mismatch)
                showCandidateDecision()
                return@launch
            }
            val aspect = sourceAspect ?: run {
                report(R.string.editor_cloud_mask_source_mismatch)
                showCandidateDecision()
                return@launch
            }
            // Reuse the model that produced the background candidate; a manual pick was already
            // cleared by the main request, so re-reading it could silently switch models.
            val target = current.modelTarget
            CloudModelPreflight.relightIssueFor(target?.capability)?.let { issue ->
                report(cloudInputIssueLabel(issue))
                showCandidateDecision()
                return@launch
            }
            val command = withContext(frameDispatcher) {
                CloudRelightCommand(
                    geometry = current.geometry,
                    source = source,
                    subjectMask = subjectMask,
                    fixedMaskRef = current.fixedMaskRef,
                    backgroundLayer = current.background,
                    sourceAspect = aspect,
                    subjectLayer = graphProvider().layerForRole(LayerRole.SUBJECT),
                    modelTarget = target
                )
            }
            host.showRelightConfirmation(
                confirmation = CloudEditConfirmations.ofRelight(command, command.modelTarget),
                onConfirm = { executeRelight(flowExecutor, command, current) },
                onDecline = { showCandidateDecision() }
            )
        }
    }

    private fun executeRelight(
        flowExecutor: CloudRelightExecutor,
        command: CloudRelightCommand,
        current: Candidate
    ) {
        job?.cancel()
        job = scope.launch {
            host.showProgress(R.string.editor_cloud_progress_preparing, 0)
            val outcome = try {
                flowExecutor.executeRelight(command) { stage ->
                    // A provider may report from its own worker thread; keep the update on the main
                    // thread and cancel it together with this job.
                    launch(Dispatchers.Main) {
                        host.updateProgress(cloudStageLabel(stage), cloudStagePercent(stage))
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                Timber.e(error, "Cloud relight failed")
                CloudRelightOutcome.Failed(CloudEditError.Unknown(error))
            } finally {
                host.hideProgress()
            }
            handleRelightOutcome(outcome, current)
        }
    }

    private fun handleRelightOutcome(outcome: CloudRelightOutcome, current: Candidate) {
        if (candidate !== current) return
        when (outcome) {
            is CloudRelightOutcome.Preview -> {
                if (!stillValid(current, outcome.layer)) {
                    discardCandidate()
                    report(R.string.editor_cloud_mask_changed)
                    return
                }
                relightLayer = outcome.layer
                preview(candidateGraph(current, outcome.layer))
                host.showRelightPreviewDecision(::acceptRelight, ::rejectRelight)
            }
            is CloudRelightOutcome.Failed -> {
                // Nothing was committed and no relight layer exists: the committed graph, including
                // its subject, is untouched. Offer the background candidate again.
                report(
                    if (outcome.error is CloudEditError.Cancelled) {
                        R.string.editor_cloud_cancelled
                    } else {
                        R.string.editor_cloud_relight_failed
                    }
                )
                restoreBackgroundPreview(current)
                showCandidateDecision()
            }
            CloudRelightOutcome.ConsentRequired -> host.showConsentDialog(::requestRelight)
            CloudRelightOutcome.ProviderUnavailable -> {
                report(R.string.editor_cloud_failed)
                restoreBackgroundPreview(current)
                showCandidateDecision()
            }
            is CloudRelightOutcome.InvalidInput -> {
                report(cloudInputIssueLabel(outcome.issue))
                restoreBackgroundPreview(current)
                showCandidateDecision()
            }
        }
    }

    private fun acceptRelight() {
        val current = candidate ?: return
        val relit = relightLayer
        if (relit == null) {
            rejectRelight()
            return
        }
        if (!stillValid(current, relit)) {
            discardCandidate()
            report(R.string.editor_cloud_failed)
            return
        }
        val combined = candidateGraph(current, relit)
        clear()
        // Background + relight land in one snapshot, so a single undo returns to the pre-confirmation
        // graph and no half-applied light can survive.
        commit(combined)
        report(R.string.editor_cloud_relight_applied)
    }

    private fun rejectRelight() {
        val current = candidate ?: return
        if (!stillValid(current, null)) {
            discardCandidate()
            report(R.string.editor_cloud_failed)
            return
        }
        val backgroundOnly = candidateGraph(current)
        clear()
        commit(backgroundOnly)
        report(R.string.editor_cloud_relight_rejected)
    }

    private fun discardCandidate() {
        clear()
        preview(null)
        report(R.string.editor_cloud_relight_discarded)
    }

    private fun restoreBackgroundPreview(current: Candidate) {
        relightLayer = null
        preview(candidateGraph(current))
    }

    /**
     * True while the framing and the fixed mask still match what the candidate and the relight layer
     * were generated for, and every bound layer still matches the live geometry digest.
     */
    private fun stillValid(current: Candidate, relit: CloudEditLayerRef?): Boolean {
        val graph = graphProvider()
        if (graph.geometry != current.geometry) return false
        if (graph.subject.maskRef.trim() != current.fixedMaskRef) return false
        return listOfNotNull(current.background, relit).all { layer ->
            layer.fixedMaskRef?.trim() == current.fixedMaskRef &&
                CloudGeometryDigest.matches(layer, graph.geometry)
        }
    }

    private fun clear() {
        job?.cancel()
        job = null
        candidate = null
        relightLayer = null
    }

    private fun report(messageRes: Int) = host.showToast(messageRes)
}

/** Localized progress label of one provider stage, shared by both cloud request paths. */
internal fun cloudStageLabel(stage: CloudJobStage): Int = when (stage) {
    CloudJobStage.SUBMITTING -> R.string.editor_cloud_progress_submitting
    CloudJobStage.QUEUED, CloudJobStage.RUNNING -> R.string.editor_cloud_progress_generating
    CloudJobStage.DOWNLOADING -> R.string.editor_cloud_progress_downloading
}

/** Progress percent of one provider stage, shared by both cloud request paths. */
internal fun cloudStagePercent(stage: CloudJobStage): Int = when (stage) {
    CloudJobStage.SUBMITTING -> 15
    CloudJobStage.QUEUED -> 30
    CloudJobStage.RUNNING -> 55
    CloudJobStage.DOWNLOADING -> 85
}

/** Localized reason a local cloud task was refused before upload. */
internal fun cloudInputIssueLabel(issue: CloudEditInputIssue): Int = when (issue) {
    CloudEditInputIssue.MISSING_SOURCE -> R.string.editor_cloud_source_unavailable
    CloudEditInputIssue.MISSING_PAINTED_MASK -> R.string.editor_cloud_painted_mask_missing
    CloudEditInputIssue.MISSING_SUBJECT_MASK -> R.string.editor_cloud_subject_mask_missing
    CloudEditInputIssue.BLANK_PROMPT -> R.string.editor_cloud_prompt_required
    CloudEditInputIssue.MASK_NOT_SUPPORTED -> R.string.editor_cloud_mask_unsupported
    CloudEditInputIssue.UNKNOWN_MODEL_CAPABILITY -> R.string.editor_cloud_model_capability_unknown
    CloudEditInputIssue.MODEL_TASK_NOT_SUPPORTED -> R.string.editor_cloud_model_task_unsupported
    CloudEditInputIssue.UPLOAD_LIMIT_EXCEEDED -> R.string.editor_cloud_model_limit_exceeded
    CloudEditInputIssue.MODEL_FORMAT_UNSUPPORTED -> R.string.editor_cloud_model_format_unsupported
    CloudEditInputIssue.PROVIDER_CONFIG_CHANGED -> R.string.editor_cloud_provider_config_changed
    CloudEditInputIssue.MASK_SOURCE_MISMATCH -> R.string.editor_cloud_mask_source_mismatch
}
