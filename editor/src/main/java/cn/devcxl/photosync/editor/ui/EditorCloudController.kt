package cn.devcxl.photosync.editor.ui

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
import cn.devcxl.photosync.editor.cloud.CloudConsentStore
import cn.devcxl.photosync.editor.cloud.CloudEditError
import cn.devcxl.photosync.editor.cloud.CloudEditExecutor
import cn.devcxl.photosync.editor.cloud.CloudEditInputIssue
import cn.devcxl.photosync.editor.cloud.CloudEditOutcome
import cn.devcxl.photosync.editor.cloud.CloudGeometryDigest
import cn.devcxl.photosync.editor.cloud.CloudJobStage
import cn.devcxl.photosync.editor.cloud.CloudProviderSource
import cn.devcxl.photosync.editor.cloud.CloudTemplateSource
import cn.devcxl.photosync.editor.cloud.PromptTemplate
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditParameterKey
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.ui.widgets.CloudPanelListener
import cn.devcxl.photosync.editor.ui.widgets.CloudPanelState

/**
 * Owns the `AI -> AI 改图` workflow from the panel tap to the committed `EditGraph`.
 *
 * ## Flow
 * 1. [refresh] skips rendering and cancels running work while the P4 switch is off.
 * 2. The template picker loads the template catalogue off the UI thread; picking one copies its
 *    prompt into the input as a starting point without ever writing the template back.
 * 3. The first send asks for the one-time privacy/cost disclosure; only the explicit accept retries
 *    the same generation.
 * 4. The Post-Pass A frame and prompt become one whole-image request; the executor stages, sends
 *    and persists it off the UI thread.
 * 5. A returned layer is committed as **one** undo transaction and the panel switches to opacity
 *    and removal controls.
 * 6. A Pass A geometry change with a mismatching digest opens the non-destructive conflict sheet:
 *    remove the layer and apply the new framing, or abandon the geometry change.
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
    private val templateSource: CloudTemplateSource = CloudTemplateSource { emptyList() },
    /** Dispatcher that reads the prompt template catalogue; overridable in unit tests. */
    private val templateDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Dispatcher that renders the Post-Pass A upload frame; overridable in unit tests. */
    private val frameDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Called after a manual cloud edit commits, so the gallery can clear its failure marker. */
    private val onCloudEditApplied: () -> Unit = {}
) : CloudPanelListener {

    init {
        panel.bindListener(this)
    }

    private var prompt = ""
    private var selectedTemplate: PromptTemplate? = null
    private var pickerTemplates: List<PromptTemplate> = emptyList()
    private var pickerJob: Job? = null
    private var job: Job? = null
    private var progressRunId: Long? = null
    private var released: Boolean = false
    private val geometryGuard = CloudGeometryGuard(
        undoController = undoController,
        host = { host },
        commit = ::commit
    )
    private val commandFactory = CloudEditCommandFactory(
        host = host,
        graphProvider = { undoController.currentGraph }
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
        if (released) return
        if (!enabled) {
            pickerJob?.cancel()
            pickerJob = null
            panel.dismissTemplatePicker()
            cancel()
            return
        }
        panel.renderCloudPanel(currentState())
    }

    /** True when the P4 switch is on, so the drawer may offer the cloud sub-tool. */
    fun isEnabled(): Boolean = providers.isCloudEnabled()

    /**
     * Applies [template] as the current template selection and copies its current prompt into the
     * input as an editable starting point. Used by the picker and by preset application.
     */
    fun applyTemplate(template: PromptTemplate) {
        if (released) return
        selectedTemplate = template
        prompt = template.prompt
        refresh()
    }

    /** Removes the template marker while keeping the current prompt draft untouched. */
    fun clearTemplateSelection() {
        if (released) return
        selectedTemplate = null
        refresh()
    }

    /** Id of the currently applied template, or `null`; saved with a preset. */
    fun selectedTemplateId(): String? = selectedTemplate?.id

    /** Current prompt draft, including temporary edits that are not written back. */
    fun currentPrompt(): String = prompt

    /** Cancels a running generation; a committed layer is never touched. */
    fun cancel(runId: Long? = null) {
        if (runId != null && progressRunId != runId) return
        val activeRunId = progressRunId
        val activeJob = job
        val wasActive = activeJob?.isActive == true
        if (wasActive) {
            Timber.i("Cloud edit cancelled (run=%s)", activeRunId)
            activeJob?.cancel()
            if (activeRunId != null) host.hideProgress(activeRunId)
        }
        job = null
        progressRunId = null
        if (wasActive && runId != null && !released) {
            host.showFeedback(R.string.editor_cloud_cancelled)
        }
    }

    /** Cancels jobs owned by this controller and ignores any late callbacks. Idempotent. */
    fun release() {
        if (released) return
        released = true
        val activeRunId = progressRunId
        val activeJob = job
        val wasActive = activeJob?.isActive == true
        if (wasActive) Timber.i("Cloud edit cancelled because the editor was destroyed")
        activeJob?.cancel()
        activeRunId?.let { host.hideProgress(it) }
        pickerJob?.cancel()
        pickerJob = null
        panel.dismissTemplatePicker()
        job = null
        progressRunId = null
    }

    override fun onCloudTemplatePickerClicked() {
        if (released) return
        if (!providers.isCloudEnabled()) {
            refresh()
            return
        }
        pickerJob?.cancel()
        pickerJob = scope.launch {
            val templates = withContext(templateDispatcher) {
                runCatching { templateSource.loadTemplates() }.getOrDefault(emptyList())
            }
            if (released) return@launch
            pickerTemplates = templates
            panel.showTemplatePicker(templates, selectedTemplate?.id)
        }
    }

    override fun onCloudTemplateSelected(templateId: String) {
        if (released) return
        val template = pickerTemplates.firstOrNull { it.id == templateId } ?: return
        applyTemplate(template)
    }

    override fun onCloudTemplateCleared() {
        clearTemplateSelection()
    }

    override fun onCloudPromptChanged(text: String) {
        if (released) return
        prompt = text
        if (selectedTemplate != null) refresh()
    }

    override fun onCloudGenerateClicked() {
        if (released) return
        if (!providers.isCloudEnabled()) {
            refresh()
            return
        }
        if (prompt.isBlank()) {
            host.showFeedback(R.string.editor_cloud_prompt_required)
            return
        }
        if (!consent.isAccepted()) {
            host.showConsentDialog(::startGeneration)
            return
        }
        startGeneration()
    }

    override fun onCloudOpacityChanged(opacity: Int) {
        if (released) return
        val layer = undoController.currentGraph.cloudLayer ?: return
        host.onCloudLayerPreviewChanged(layer.copy(opacity = opacity.coerceIn(0, 100)))
    }

    override fun onCloudOpacityCommitted(opacity: Int) {
        if (released) return
        val graph = undoController.currentGraph
        val layer = graph.cloudLayer ?: return
        val updated = opacity.coerceIn(0, 100)
        if (layer.opacity == updated) return
        commit(graph.copy(cloudLayer = layer.copy(opacity = updated)), EditParameterKey.AI_CLOUD)
    }

    override fun onCloudRemoveLayerClicked() {
        if (released) return
        val graph = undoController.currentGraph
        if (graph.cloudLayer == null) return
        commit(graph.copy(cloudLayer = null), EditParameterKey.AI_CLOUD)
        host.showFeedback(R.string.editor_cloud_layer_removed)
    }

    private fun startGeneration() {
        if (released) return
        job?.cancel()
        job = scope.launch {
            val runId = host.showProgress(R.string.editor_cloud_progress_preparing, 0)
            progressRunId = runId
            host.setProgressCancelHandler(runId) { cancel(runId) }
            try {
                // The Post-Pass A frame is decoded and rasterized here, off the UI thread; building
                // the command must never block the drawer.
                val command = withContext(frameDispatcher) {
                    commandFactory.buildWholeImage(prompt)
                }
                currentCoroutineContext().ensureActive()
                if (!host.isProgressRunCurrent(runId)) return@launch
                if (command == null) {
                    host.hideProgress(runId)
                    host.showFailure(runId, R.string.editor_cloud_failed)
                    return@launch
                }
                val outcome = try {
                    executor.execute(command) { stage ->
                        // A provider may report from its own worker thread; the launch keeps the
                        // update on the main thread and cancels it together with this job.
                        launch(Dispatchers.Main) {
                            host.updateProgress(runId, labelFor(stage), percentFor(stage))
                        }
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    Timber.e(error, "Cloud edit failed")
                    CloudEditOutcome.Failed(CloudEditError.Unknown(error))
                } finally {
                    host.hideProgress(runId)
                }
                currentCoroutineContext().ensureActive()
                if (!host.isProgressRunCurrent(runId)) return@launch
                if (!released) handleOutcome(runId, outcome)
            } catch (cancelled: CancellationException) {
                Timber.i(cancelled, "Cloud edit job cancelled (run=%s)", runId)
                throw cancelled
            } finally {
                host.hideProgress(runId)
                if (progressRunId == runId) progressRunId = null
            }
        }
    }

    private fun handleOutcome(runId: Long, outcome: CloudEditOutcome) {
        when (outcome) {
            is CloudEditOutcome.Applied -> {
                val graph = undoController.currentGraph
                if (!CloudGeometryDigest.matches(outcome.layer, graph.geometry)) {
                    // The user changed framing while the request was in flight; the result no longer
                    // belongs to the current canvas and must not be committed as if it did.
                    Timber.w("Discarding a cloud result produced for a different geometry")
                    host.showFailure(runId, R.string.editor_cloud_failed)
                    host.showFeedback(R.string.editor_cloud_failed)
                    return
                }
                commit(graph.copy(cloudLayer = outcome.layer), EditParameterKey.AI_CLOUD)
                onCloudEditApplied()
                host.showFeedback(R.string.editor_cloud_applied)
            }
            is CloudEditOutcome.Failed -> {
                if (outcome.error is CloudEditError.Cancelled) {
                    host.showFeedback(R.string.editor_cloud_cancelled)
                } else {
                    host.showFailure(runId, R.string.editor_cloud_failed)
                    host.showFeedback(R.string.editor_cloud_failed)
                }
            }
            CloudEditOutcome.ConsentRequired -> host.showConsentDialog(::startGeneration)
            CloudEditOutcome.ProviderUnavailable -> {
                host.showFailure(runId, R.string.editor_cloud_failed)
                host.showFeedback(R.string.editor_cloud_failed)
            }
            is CloudEditOutcome.InvalidInput -> {
                host.showFailure(runId, labelFor(outcome.issue))
                host.showFeedback(labelFor(outcome.issue))
            }
        }
    }

    private fun commit(graph: EditGraph, parameterKey: EditParameterKey) {
        val applied = undoController.onParameterDrag(graph, parameterKey)
        undoController.onParameterRelease()
        host.onGraphCommitted(applied)
        refresh()
    }

    private fun currentState(): CloudPanelState {
        val layer = undoController.currentGraph.cloudLayer
        val template = selectedTemplate
        return CloudPanelState(
            prompt = prompt,
            templateName = template?.name,
            templateModified = template != null && prompt != template.prompt,
            hasLayer = layer != null,
            opacity = layer?.opacity ?: 100
        )
    }

    private fun labelFor(stage: CloudJobStage): Int = when (stage) {
        CloudJobStage.SUBMITTING -> R.string.editor_cloud_progress_submitting
        CloudJobStage.QUEUED, CloudJobStage.RUNNING -> R.string.editor_cloud_progress_generating
        CloudJobStage.DOWNLOADING -> R.string.editor_cloud_progress_downloading
    }

    private fun percentFor(stage: CloudJobStage): Int = when (stage) {
        CloudJobStage.SUBMITTING -> 15
        CloudJobStage.QUEUED -> 30
        CloudJobStage.RUNNING -> 55
        CloudJobStage.DOWNLOADING -> 85
    }

    private fun labelFor(issue: CloudEditInputIssue): Int = when (issue) {
        CloudEditInputIssue.MISSING_SOURCE -> R.string.editor_cloud_source_unavailable
        CloudEditInputIssue.MISSING_PAINTED_MASK -> R.string.editor_cloud_painted_mask_missing
        CloudEditInputIssue.MISSING_SUBJECT_MASK -> R.string.editor_cloud_subject_mask_missing
        CloudEditInputIssue.BLANK_PROMPT -> R.string.editor_cloud_prompt_required
        CloudEditInputIssue.MASK_NOT_SUPPORTED -> R.string.editor_cloud_mask_unsupported
    }

}
