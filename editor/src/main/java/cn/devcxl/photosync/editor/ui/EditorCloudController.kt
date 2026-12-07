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
import cn.devcxl.photosync.editor.cloud.CloudConsentStore
import cn.devcxl.photosync.editor.cloud.CloudEditCommand
import cn.devcxl.photosync.editor.cloud.CloudEditConfirmations
import cn.devcxl.photosync.editor.cloud.CloudEditError
import cn.devcxl.photosync.editor.cloud.CloudEditExecutor
import cn.devcxl.photosync.editor.cloud.CloudEditInputIssue
import cn.devcxl.photosync.editor.cloud.CloudEditMode
import cn.devcxl.photosync.editor.cloud.CloudEditOutcome
import cn.devcxl.photosync.editor.cloud.CloudGeometryDigest
import cn.devcxl.photosync.editor.cloud.CloudJobStage
import cn.devcxl.photosync.editor.cloud.CloudMaskMode
import cn.devcxl.photosync.editor.cloud.CloudModelBlocker
import cn.devcxl.photosync.editor.cloud.CloudModelPreflight
import cn.devcxl.photosync.editor.cloud.CloudModelTarget
import cn.devcxl.photosync.editor.cloud.CloudProviderSource
import cn.devcxl.photosync.editor.cloud.CloudRelightExecutor
import cn.devcxl.photosync.editor.cloud.modelTask
import cn.devcxl.photosync.editor.domain.CloudEditLayerRef
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditParameterKey
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.GeometryOps
import cn.devcxl.photosync.editor.domain.LayerRole
import cn.devcxl.photosync.editor.domain.LayerTarget
import cn.devcxl.photosync.editor.settings.CloudLayerTargetStore
import cn.devcxl.photosync.editor.settings.InMemoryCloudLayerTargetStore
import cn.devcxl.photosync.editor.ui.widgets.CloudLayerProblem
import cn.devcxl.photosync.editor.ui.widgets.CloudPanelListener
import cn.devcxl.photosync.editor.ui.widgets.CloudPanelState
import cn.devcxl.photosync.editor.vision.SubjectMaskCodec

/**
 * Owns the `AI -> 云端` workflow from the panel tap to the committed `EditGraph`.
 *
 * ## Flow
 * 1. [refresh] hides the whole panel while the P4 switch is off.
 * 2. The first send asks for the one-time privacy/cost disclosure; only the explicit accept retries
 *    the same generation.
 * 3. The Post-Pass A frame plus the selected mask source become one [CloudEditCommand]; the
 *    executor stages, sends and persists it off the UI thread.
 * 4. A returned layer is committed as **one** undo transaction and the panel switches to opacity and
 *    removal controls.
 * 5. A Pass A geometry change with a mismatching digest opens the non-destructive conflict sheet:
 *    remove the layer and apply the new framing, or abandon the geometry change.
 * 6. Cancel/exit invalidates the generation serial first, so a consent or confirmation sheet (and a
 *    provider completion) that arrives afterwards can neither send nor commit; the Ark split entry is
 *    cancelled with this controller.
 *
 * The panel, progress bar and dialogs are abstracted behind [EditorCloudHost] and [CloudPanelPort], so the
 * state machine is unit-testable with no Activity, no network and no real dialog.
 */
internal class EditorCloudController(
    private val scope: CoroutineScope,
    private val host: EditorCloudHost,
    private val panel: CloudPanelPort,
    private val undoController: EditorUndoController,
    private val providers: CloudProviderSource,
    private val executor: CloudEditExecutor,
    private val consent: CloudConsentStore,
    /** Extra relight executor of this session; `null` keeps the relight entry closed. */
    private val relightExecutor: CloudRelightExecutor? = null,
    /** Dispatcher that renders the Post-Pass A upload frame; overridable in unit tests. */
    private val frameDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Non-destructive inspection of the role set for the visible degradation hint. */
    private val problemInspector: (EditGraph) -> CloudLayerProblem? = { null },
    /** Persists the last selected layer target across editor sessions. */
    private val layerTargetStore: CloudLayerTargetStore = InMemoryCloudLayerTargetStore(),
    /**
     * Ark native decomposition entry, or `null` when the host did not wire one.
     *
     * Kept as a separate collaborator so the two-layer split flow (and its fallback confirmation)
     * does not grow this controller's already shared state machine.
     */
    private val splitController: ArkSplitController? = null
) : CloudPanelListener {

    init {
        panel.bindListener(this)
    }

    private var mode = CloudEditMode.WHOLE_IMAGE
    private var prompt = ""
    private var featherPx = CloudEditCommand.DEFAULT_FEATHER_PX.toInt()

    /**
     * Current subject/background target.
     *
     * `null` keeps the legacy single-layer behaviour: [CloudEditMode.WHOLE_IMAGE] and
     * [CloudEditMode.PAINTED_MASK] send and commit exactly as before, with
     * [LayerRole.UNSPECIFIED]. Non-null marks an **explicit layered task**: the fixed subject mask is
     * required before sending and the result is bound to that generation-time mask.
     *
     * A persisted target is only restored while the experimental gate is on: a role selection saved
     * by an opted-in build must not turn a later, gate-closed install into a layered editor.
     */
    private var layerTarget: LayerTarget? =
        if (providers.isLayeredEditingEnabled()) layerTargetStore.read() else null
    private var job: Job? = null
    private var problemJob: Job? = null
    private var lastProblem: CloudLayerProblem? = null

    /**
     * Serial of the latest user-initiated send.
     *
     * Dialog callbacks (consent, pre-send confirmation) and provider completions capture the value
     * they were created for and are ignored once it is no longer [activeGeneration]. Without this a
     * sheet that completes after the user cancelled or left the editor could still start a request or
     * write a layer, which is exactly what "cancel means nothing was sent" must exclude.
     */
    private var generationSerial: Long = 0L
    private var activeGeneration: Long? = null
    private val geometryGuard = CloudGeometryGuard(
        undoController = undoController,
        host = { host },
        commit = ::commit
    )
    private val commandFactory = CloudEditCommandFactory(
        host = host,
        graphProvider = { undoController.currentGraph },
        providers = providers
    )
    private val relightFlow = EditorRelightFlow(
        scope = scope,
        host = host,
        executor = relightExecutor,
        graphProvider = { undoController.currentGraph },
        commit = { graph -> commit(graph, EditParameterKey.AI_CLOUD) },
        preview = host::onCloudCandidatePreviewChanged,
        frameDispatcher = frameDispatcher
    )

    /** Installs the non-destructive Pass A geometry guard on [controller]. */
    fun installGeometryGuard(controller: EditorUndoController) = geometryGuard.install(controller)

    /**
     * Repaints visibility and state; call after the editor loaded or the cloud switch changed.
     *
     * @param enabled Known switch value, so a caller that already read the persisted flag off the
     *   main thread does not read it again here.
     */
    fun refresh(enabled: Boolean = providers.isCloudEnabled()) {
        if (!enabled || providers.activeProfile() == null) {
            cancel()
            lastProblem = null
            panel.setCloudPanelVisible(false)
            return
        }
        panel.setCloudPanelVisible(true)
        panel.renderCloudPanel(currentState())
        refreshProblem()
    }

    /** True when the P4 switch is on, so the drawer may offer the cloud sub-tool. */
    fun isEnabled(): Boolean = providers.isCloudEnabled()

    /**
     * True when the experimental layered entries may be offered.
     *
     * Read live from the source on every use rather than cached, so turning the setting off closes
     * every entry (target chips, split, relight) without a controller rebuild.
     */
    private fun layeredEditingEnabled(): Boolean = providers.isLayeredEditingEnabled()

    /** Cancels a running generation; a committed layer is never touched. */
    fun cancel() {
        // Invalidating first makes every dialog callback and completion that is already in flight
        // ineligible before the jobs below are torn down.
        invalidateGeneration()
        if (job?.isActive == true) {
            job?.cancel()
            host.hideProgress()
        }
        job = null
        // A manual model pick lasts exactly one request: cancelling it returns to the stored default.
        providers.clearSessionModelSelection()
        relightFlow.cancel()
        splitController?.cancel()
    }

    /** Cancels jobs owned by this controller. */
    fun release() {
        cancel()
        problemJob?.cancel()
        problemJob = null
        relightFlow.release()
        splitController?.release()
    }

    /** Starts a new generation serial; only the newest one may send or commit. */
    private fun beginGeneration(): Long {
        job?.cancel()
        generationSerial += 1
        activeGeneration = generationSerial
        return generationSerial
    }

    /** Makes any pending consent/confirmation/completion ineligible. */
    private fun invalidateGeneration() {
        activeGeneration = null
    }

    private fun isGenerationCurrent(token: Long): Boolean = activeGeneration == token

    override fun onCloudModeSelected(mode: CloudEditMode) {
        if (!providers.isCloudEnabled()) {
            refresh()
            return
        }
        if (mode != CloudEditMode.WHOLE_IMAGE && commandFactory.maskMode() == CloudMaskMode.NONE) {
            host.showToast(R.string.editor_cloud_mask_unsupported)
            return
        }
        this.mode = mode
        refresh()
    }

    override fun onCloudTargetSelected(target: LayerTarget?) {
        if (target != null && !layeredEditingEnabled()) {
            // The chips are hidden behind the gate; a stray intent must not create a layered task.
            refresh()
            return
        }
        layerTarget = target
        layerTargetStore.write(target)
        refresh()
    }

    /**
     * Records the relight opt-in for the **next** background request.
     *
     * It never touches an existing candidate: a flow that already started keeps its own decision
     * sheet, so toggling mid-flight can neither commit nor drop pixels silently.
     */
    override fun onCloudRelightRequestedChanged(enabled: Boolean) {
        relightFlow.setRequested(
            enabled && layeredEditingEnabled() && relightFlow.isAvailable()
        )
        refresh()
    }

    override fun onCloudPromptChanged(text: String) {
        prompt = text
    }

    override fun onCloudFeatherChanged(featherPx: Int) {
        this.featherPx = featherPx.coerceIn(0, MAX_FEATHER_PX)
        refresh()
    }

    override fun onCloudGenerateClicked() {
        if (!providers.isCloudEnabled()) {
            refresh()
            return
        }
        if (prompt.isBlank()) {
            host.showToast(R.string.editor_cloud_prompt_required)
            return
        }
        val target = commandFactory.modelTarget()
        val issue = CloudModelPreflight.issueFor(modelBlockers(target))
        if (issue != null) {
            // A stored model may not run this request: unknown capability, another task only, or an
            // upload above its declared limits. Nothing is staged and no confirmation is shown.
            host.showToast(labelFor(issue))
            return
        }
        val token = beginGeneration()
        if (!consent.isAccepted()) {
            host.showConsentDialog { if (isGenerationCurrent(token)) startGeneration(token) }
            return
        }
        startGeneration(token)
    }

    override fun onCloudSplitRequested() {
        // Native decomposition creates two role layers, so it is an experimental entry too: no
        // confirmation sheet is shown while the gate is closed.
        if (!layeredEditingEnabled()) {
            refresh()
            return
        }
        splitController?.requestSplit()
    }

    override fun onCloudModelPickerRequested() {
        if (!providers.isCloudEnabled()) {
            refresh()
            return
        }
        val targets = providers.allModelTargets()
        if (targets.isEmpty()) {
            host.showToast(R.string.editor_cloud_model_none)
            return
        }
        val recommended = providers.modelCandidates(effectiveMode().modelTask())
            .map(::keyOf)
            .toSet()
        val options = targets.map { candidate ->
            pickerOption(candidate, recommended)
        }
        host.showCloudModelPicker(options, commandFactory.modelTarget()) { picked ->
            providers.selectModelForSession(picked.profileId, picked.modelId)
            refresh()
        }
    }

    override fun onCloudOpacityChanged(opacity: Int) {
        val layer = selectedLayer(undoController.currentGraph) ?: return
        host.onCloudLayerPreviewChanged(layer.copy(opacity = opacity.coerceIn(0, 100)))
    }

    override fun onCloudOpacityCommitted(opacity: Int) {
        val graph = undoController.currentGraph
        val layer = selectedLayer(graph) ?: return
        val updated = opacity.coerceIn(0, 100)
        if (layer.opacity == updated) return
        commit(graph.withLayerReplacing(layer.copy(opacity = updated)), EditParameterKey.AI_CLOUD)
    }

    override fun onCloudRemoveLayerClicked() {
        val graph = undoController.currentGraph
        val layer = selectedLayer(graph) ?: return
        val cleared = graph.withoutRole(layer.role)
        commit(cleared, EditParameterKey.AI_CLOUD)
        host.showToast(R.string.editor_cloud_layer_removed)
    }

    /**
     * The layer the controls act on: the selected role, the legacy single layer, or a saved role layer.
     *
     * The last fallback matters for a gate-closed install that reopened a photo edited while opted
     * in: creating a layered result stays closed, but the opacity slider and the remove button must
     * still reach the layer it already has, or the user would be stuck with an uneditable state.
     */
    private fun selectedLayer(graph: EditGraph): CloudEditLayerRef? {
        val target = layerTarget
        if (target != null) return graph.layerForRole(target.role)
        graph.layerForRole(LayerRole.UNSPECIFIED)?.let { return it }
        return graph.cloudLayers.firstOrNull()
    }

    /**
     * Immutable inputs of one in-flight request.
     *
     * Snapshotting here is what keeps a panel change mid-request from writing the result into the
     * wrong role or through a different fixed mask than the one the request was built for.
     */
    private data class GenerationSnapshot(
        val mode: CloudEditMode,
        val target: LayerTarget?,
        val prompt: String,
        val featherPx: Int,
        val geometry: GeometryOps,
        val fixedMaskRef: String,
        /** Model the main request was built for, reused by the relight of that candidate. */
        val modelTarget: CloudModelTarget? = null,
        /** Whether this background request should hold its result for the relight decision. */
        val relightRequested: Boolean = false
    )

    /**
     * Validates a layered task before any bytes leave the device and returns its request snapshot.
     *
     * @return The snapshot, or `null` after showing why it cannot be sent.
     */
    private fun prepareGeneration(): GenerationSnapshot? {
        val graph = undoController.currentGraph
        val target = layerTarget
        if (target != null && !layeredEditingEnabled()) {
            // Defence in depth: even if a role target survived in memory, a gate-closed session must
            // never send or commit a layered request.
            host.showToast(R.string.editor_cloud_layer_target_required)
            return null
        }
        val fixedMaskRef = graph.subject.maskRef.trim()
        if (target == null) {
            // Legacy whole-image / painted mode stays available only while no explicit split layer
            // exists; otherwise the single-layer slot is ambiguous and must not be written blindly.
            if (graph.hasRoleLayers()) {
                host.showToast(R.string.editor_cloud_layer_target_required)
                return null
            }
            return GenerationSnapshot(
                mode = mode,
                target = null,
                prompt = prompt,
                featherPx = featherPx,
                geometry = graph.geometry,
                fixedMaskRef = "",
                modelTarget = commandFactory.modelTarget()
            )
        }
        if (fixedMaskRef.isEmpty() || SubjectMaskCodec.digestFromRef(fixedMaskRef) == null) {
            host.showToast(R.string.editor_cloud_subject_mask_missing)
            return null
        }
        if (commandFactory.maskMode() == CloudMaskMode.NONE) {
            host.showToast(R.string.editor_cloud_mask_unsupported)
            return null
        }
        // The request shape must match the selected role: background sends the background-editable
        // mask, subject sends the subject-editable mask (through the painted-mask provider shape).
        val requestMode = effectiveMode()
        return GenerationSnapshot(
            mode = requestMode,
            target = target,
            prompt = prompt,
            featherPx = featherPx,
            geometry = graph.geometry,
            fixedMaskRef = fixedMaskRef,
            modelTarget = commandFactory.modelTarget(),
            relightRequested = target == LayerTarget.BACKGROUND &&
                relightFlow.isAvailable() &&
                relightFlow.isRequested()
        )
    }

    /**
     * The request shape the next send would actually use.
     *
     * A selected layer target overrides the mode chips: a background request is a masked
     * background-replace task and a subject request is a masked painted task, whatever chip is lit.
     * Every consumer that reasons about "the task" — model pre-flight, picker candidates, the
     * generate-button hint, the confirmation sheet and the built command — must use this and not
     * [mode], or the UI could accept a whole-image model and then send a masked request.
     */
    private fun effectiveMode(): CloudEditMode = when (layerTarget) {
        null -> mode
        LayerTarget.BACKGROUND -> CloudEditMode.SUBJECT_BACKGROUND
        LayerTarget.SUBJECT -> CloudEditMode.PAINTED_MASK
    }

    private fun startGeneration(token: Long) {
        if (!isGenerationCurrent(token)) return
        val snapshot = prepareGeneration() ?: run {
            invalidateGeneration()
            return
        }
        job = scope.launch {
            host.showProgress(R.string.editor_cloud_progress_preparing, 0)
            // The Post-Pass A frame is decoded and rasterized here, off the UI thread; building the
            // command must never block the drawer and stages no upload yet.
            val command = withContext(frameDispatcher) {
                commandFactory.build(
                    mode = snapshot.mode,
                    prompt = snapshot.prompt,
                    featherPx = snapshot.featherPx.toFloat(),
                    subjectMaskAsPainted = snapshot.target == LayerTarget.SUBJECT,
                    geometryOverride = snapshot.geometry
                )
            }
            host.hideProgress()
            if (command == null || !isGenerationCurrent(token)) {
                return@launch
            }
            // Nothing leaves the device before this sheet is confirmed: it names the endpoint, the
            // model, the sanitized inputs and the request count of exactly this request. A sheet that
            // is confirmed after the session was cancelled stays inert.
            host.showCloudSendConfirmation(
                CloudEditConfirmations.of(command, command.modelTarget)
            ) {
                if (isGenerationCurrent(token)) execute(command, snapshot, token)
            }
        }
    }

    private fun execute(command: CloudEditCommand, snapshot: GenerationSnapshot, token: Long) {
        if (!isGenerationCurrent(token)) return
        job = scope.launch {
            host.showProgress(R.string.editor_cloud_progress_preparing, 0)
            val outcome = try {
                executor.execute(command) { stage ->
                    // A provider may report from its own worker thread; the launch keeps the update
                    // on the main thread and cancels it together with this job.
                    launch(Dispatchers.Main) { host.updateProgress(labelFor(stage), percentFor(stage)) }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                Timber.e(error, "Cloud edit failed")
                CloudEditOutcome.Failed(CloudEditError.Unknown(error))
            } finally {
                host.hideProgress()
            }
            handleOutcome(outcome, snapshot, token)
        }
    }

    private fun handleOutcome(outcome: CloudEditOutcome, snapshot: GenerationSnapshot, token: Long) {
        if (!isGenerationCurrent(token)) {
            // The session was cancelled or left while the provider was still finishing; the result
            // must not be written into the graph (the staged asset stays unreferenced and collectable).
            Timber.i("Ignoring a cloud result produced for a cancelled generation")
            return
        }
        try {
            when (outcome) {
                is CloudEditOutcome.Applied -> {
                    val graph = undoController.currentGraph
                    val target = snapshot.target
                    val committed = if (target == null) {
                        // Legacy path: never infer a role from a whole-image or painted request.
                        outcome.layer
                    } else {
                        // Bind the layer to the generation-time fixed SubjectMask; the provider blend
                        // mask stays in maskRelPath so the two references never get confused.
                        outcome.layer.copy(role = target.role, fixedMaskRef = snapshot.fixedMaskRef)
                    }
                    if (!CloudGeometryDigest.matches(committed, graph.geometry)) {
                        // The user changed framing while the request was in flight; the result no
                        // longer belongs to the current canvas and must not be committed as if it did.
                        Timber.w("Discarding a cloud result produced for a different geometry")
                        host.showToast(R.string.editor_cloud_failed)
                        return
                    }
                    if (target != null && graph.subject.maskRef.trim() != snapshot.fixedMaskRef) {
                        // The fixed mask changed mid-flight; the result was generated for the old mask.
                        Timber.w("Discarding a cloud result produced for a different fixed mask")
                        host.showToast(R.string.editor_cloud_mask_changed)
                        return
                    }
                    if (snapshot.relightRequested &&
                        relightFlow.beginBackgroundCandidate(
                            committed,
                            graph.geometry,
                            snapshot.modelTarget
                        )
                    ) {
                        // The main request stays uncommitted while the optional relight is decided,
                        // so accepting the relight can commit both layers as a single undo step and
                        // a rejected or failed relight can still keep the background alone.
                        return
                    }
                    commit(graph.withLayerReplacing(committed), EditParameterKey.AI_CLOUD)
                    host.showToast(R.string.editor_cloud_applied)
                }
                is CloudEditOutcome.Failed -> host.showToast(
                    if (outcome.error is CloudEditError.Cancelled) {
                        R.string.editor_cloud_cancelled
                    } else {
                        R.string.editor_cloud_failed
                    }
                )
                CloudEditOutcome.ConsentRequired ->
                    host.showConsentDialog { if (isGenerationCurrent(token)) startGeneration(token) }
                CloudEditOutcome.ProviderUnavailable -> host.showToast(R.string.editor_cloud_failed)
                is CloudEditOutcome.InvalidInput -> host.showToast(labelFor(outcome.issue))
            }
        } finally {
            // A cross-provider pick is scoped to one submission, not to the whole editor session.
            providers.clearSessionModelSelection()
            refresh()
        }
    }

    private fun commit(graph: EditGraph, parameterKey: EditParameterKey) {
        val applied = undoController.onParameterDrag(graph, parameterKey)
        undoController.onParameterRelease()
        host.onGraphCommitted(applied)
        refresh()
    }

    /**
     * Recomputes the visible degradation hint off the main thread.
     *
     * Inspection only reads and verifies assets; it never deletes a layer or regenerates one. The
     * result is applied only while the graph is still the one that was inspected.
     */
    private fun refreshProblem() {
        val graph = undoController.currentGraph
        problemJob?.cancel()
        problemJob = scope.launch {
            val problem = withContext(frameDispatcher) { problemInspector(graph) }
            if (undoController.currentGraph == graph) {
                lastProblem = problem
                panel.renderCloudPanel(currentState())
            }
        }
    }

    private fun currentState(): CloudPanelState {
        val layer = selectedLayer(undoController.currentGraph)
        val modelTarget = commandFactory.modelTarget()
        val activeMode = effectiveMode()
        val blockedIssue = modelTarget?.let { CloudModelPreflight.issueFor(modelBlockers(it)) }
        return CloudPanelState(
            mode = mode,
            prompt = prompt,
            target = layerTarget,
            hasLayer = layer != null,
            opacity = layer?.opacity ?: 100,
            featherPx = featherPx,
            supportsMask = activeMode != CloudEditMode.WHOLE_IMAGE &&
                commandFactory.maskMode() != CloudMaskMode.NONE,
            softMaskWarning = activeMode != CloudEditMode.WHOLE_IMAGE &&
                commandFactory.maskMode() == CloudMaskMode.SOFT,
            modelLabel = modelTarget?.let { it.modelName.ifBlank { it.displayName } },
            modelCapabilityUnknown = modelTarget != null && !modelTarget.capabilityKnown,
            modelPickerAvailable = providers.allModelTargets().size > 1,
            modelBlockedHintRes = blockedIssue?.let(::shortLabelFor),
            problem = lastProblem,
            layeredEntriesVisible = layeredEditingEnabled(),
            relightAvailable = layeredEditingEnabled() && relightFlow.isAvailableFor(
                layerTarget,
                modelTarget?.capability
            ),
            relightRequested = relightFlow.isRequested(),
            splitAvailable = layeredEditingEnabled() && splitController?.isAvailable() == true
        )
    }

    /**
     * Why [target] cannot run the current request, or an empty list when it can.
     *
     * Uses the effective task, so a model that only declares whole-image work is reported as blocked
     * while a layer target is selected — the same task the built command would carry.
     *
     * The upload size comes from [CloudUploadGeometry]; reading the Post-Pass A bitmap here would
     * rasterize a frame on the main thread for every panel refresh and every picker row. The size is
     * a hint only: `CloudEditService` still measures the staged upload before sending.
     */
    private fun modelBlockers(target: CloudModelTarget?): List<CloudModelBlocker> {
        if (target == null) return emptyList()
        return CloudModelPreflight.blockersOf(
            capability = target.capability,
            mode = effectiveMode(),
            uploadLongEdgePx = CloudUploadGeometry.expectedUploadLongEdgePx()
        )
    }

    /**
     * One picker row: unusable models are listed but disabled, so the user sees why instead of
     * discovering it after a failed confirmation.
     */
    private fun pickerOption(
        candidate: CloudModelTarget,
        recommended: Set<String>
    ): CloudModelPickerOption {
        val blockers = modelBlockers(candidate)
        val hard = blockers.filterNot { it == CloudModelBlocker.CAPABILITY_UNKNOWN }
        if (hard.isNotEmpty()) {
            val issue = CloudModelPreflight.issueFor(hard)
            return CloudModelPickerOption(
                target = candidate,
                enabled = false,
                statusRes = issue?.let(::shortLabelFor)
            )
        }
        if (blockers.isNotEmpty()) {
            // An undeclared model stays pickable ("try this endpoint"), but can never be sent.
            return CloudModelPickerOption(
                target = candidate,
                enabled = true,
                statusRes = R.string.editor_cloud_model_unknown_hint
            )
        }
        return CloudModelPickerOption(
            target = candidate,
            enabled = true,
            recommended = keyOf(candidate) in recommended
        )
    }

    private fun keyOf(target: CloudModelTarget): String = "${target.profileId}/${target.modelId}"


    private fun labelFor(stage: CloudJobStage): Int = cloudStageLabel(stage)

    private fun percentFor(stage: CloudJobStage): Int = cloudStagePercent(stage)

    private fun labelFor(issue: CloudEditInputIssue): Int = when (issue) {
        CloudEditInputIssue.MISSING_SOURCE -> R.string.editor_cloud_source_unavailable
        CloudEditInputIssue.MISSING_PAINTED_MASK -> R.string.editor_cloud_painted_mask_missing
        CloudEditInputIssue.MISSING_SUBJECT_MASK -> R.string.editor_cloud_subject_mask_missing
        CloudEditInputIssue.BLANK_PROMPT -> R.string.editor_cloud_prompt_required
        CloudEditInputIssue.MASK_NOT_SUPPORTED -> R.string.editor_cloud_mask_unsupported
        CloudEditInputIssue.UNKNOWN_MODEL_CAPABILITY ->
            R.string.editor_cloud_model_capability_unknown
        CloudEditInputIssue.MODEL_TASK_NOT_SUPPORTED ->
            R.string.editor_cloud_model_task_unsupported
        CloudEditInputIssue.UPLOAD_LIMIT_EXCEEDED -> R.string.editor_cloud_model_limit_exceeded
        CloudEditInputIssue.MODEL_FORMAT_UNSUPPORTED ->
            R.string.editor_cloud_model_format_unsupported
        CloudEditInputIssue.PROVIDER_CONFIG_CHANGED ->
            R.string.editor_cloud_provider_config_changed
        CloudEditInputIssue.MASK_SOURCE_MISMATCH -> R.string.editor_cloud_mask_source_mismatch
    }

    /** Short form of the same reason, for the panel hint line next to the disabled button. */
    private fun shortLabelFor(issue: CloudEditInputIssue): Int = when (issue) {
        CloudEditInputIssue.UNKNOWN_MODEL_CAPABILITY ->
            R.string.editor_cloud_model_unknown_hint
        CloudEditInputIssue.MODEL_TASK_NOT_SUPPORTED ->
            R.string.editor_cloud_model_task_unsupported_hint
        CloudEditInputIssue.UPLOAD_LIMIT_EXCEEDED -> R.string.editor_cloud_model_limit_exceeded_hint
        CloudEditInputIssue.MODEL_FORMAT_UNSUPPORTED ->
            R.string.editor_cloud_model_format_unsupported_hint
        else -> labelFor(issue)
    }

    private companion object {
        /** UI bound of the local blend-mask feather, in upload pixels. */
        const val MAX_FEATHER_PX = 32
    }
}
