package cn.devcxl.photosync.editor.ui

import android.content.Context
import android.graphics.Bitmap
import android.view.View

import kotlinx.coroutines.CoroutineScope

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.cloud.CloudConsentStore
import cn.devcxl.photosync.editor.cloud.CloudEditService
import cn.devcxl.photosync.editor.cloud.CloudProviderConfigStore
import cn.devcxl.photosync.editor.cloud.ConfigStoreCloudProviderSource
import cn.devcxl.photosync.editor.cloud.PromptTemplate
import cn.devcxl.photosync.editor.cloud.PromptTemplateStore
import cn.devcxl.photosync.editor.cloud.PromptTemplateStoreSource
import cn.devcxl.photosync.editor.cloud.TetherCloudFailureState
import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.domain.CloudEditLayerRef
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.ui.panels.AiInferenceBarController
import cn.devcxl.photosync.editor.ui.panels.EditorPanelController
import cn.devcxl.photosync.editor.ui.widgets.CloudPanelListener
import cn.devcxl.photosync.editor.ui.widgets.CloudPanelState
import cn.devcxl.photosync.editor.ui.widgets.CloudPanelView
import cn.devcxl.photosync.editor.ui.workspace.EditorModalFocusAnchors
import cn.devcxl.photosync.editor.ui.workspace.EditorModalRequest
import cn.devcxl.photosync.editor.ui.workspace.EditorModalRequester
import cn.devcxl.photosync.editor.vision.SubjectMask

/**
 * Binds the cloud controller to the concrete [CloudPanelView] of the editor layout.
 *
 * Visibility is not routed through this adapter: [EditorPanelController] derives it from the
 * active `AI -> 云端` sub-tool and the P4 switch, which is what makes
 * "switch off ⇒ no cloud entry anywhere" hold.
 */
internal class CloudPanelAdapter(
    private val view: CloudPanelView
) : CloudPanelPort {

    override fun renderCloudPanel(state: CloudPanelState) {
        view.renderCloudPanel(state)
    }

    override fun bindListener(listener: CloudPanelListener) {
        view.bindListener(listener)
    }

    override fun showTemplatePicker(templates: List<PromptTemplate>, selectedTemplateId: String?) {
        view.showTemplatePicker(templates, selectedTemplateId)
    }

    override fun dismissTemplatePicker() {
        view.dismissTemplatePicker()
    }
}

/**
 * Activity-side implementation of [EditorCloudHost].
 *
 * Every dependency is a lambda so the cloud controller stays testable and this bridge owns no state
 * beyond forwarding: frames, masks, the shared inference bar and the dialog helpers.
 */
internal class EditorCloudHostBridge(
    private val context: Context,
    private val inferenceBar: AiInferenceBarController,
    private val postPassAProvider: () -> Bitmap?,
    private val paintedMaskProvider: () -> Bitmap?,
    private val subjectMaskProvider: () -> SubjectMask?,
    private val onConsentAccepted: () -> Unit,
    private val onGraphChanged: (EditGraph) -> Unit,
    private val onCloudLayerPreview: (CloudEditLayerRef?) -> Unit,
    private val feedback: EditorFeedback = NoOpEditorFeedback,
    private val modalRequester: EditorModalRequester? = null,
    private val modalTrigger: () -> View? = { null },
    private val geometryTrigger: () -> View? = { null },
    private val onGeometryChangeDiscarded: () -> Unit = {}
) : EditorCloudHost {

    override fun currentPostPassABitmap(): Bitmap? = postPassAProvider()

    override fun paintedMaskBitmap(): Bitmap? = paintedMaskProvider()

    override fun subjectMask(): SubjectMask? = subjectMaskProvider()

    override fun showProgress(labelRes: Int, initialPercent: Int): Long =
        inferenceBar.show(context.getString(labelRes), initialPercent)

    override fun updateProgress(runId: Long, labelRes: Int, percent: Int) {
        inferenceBar.updateLabel(runId, context.getString(labelRes))
        inferenceBar.updateProgress(runId, percent)
    }

    override fun hideProgress(runId: Long) = inferenceBar.dismiss(runId)

    override fun showFailure(runId: Long, labelRes: Int) =
        inferenceBar.fail(runId, context.getString(labelRes))

    override fun isProgressRunCurrent(runId: Long): Boolean =
        inferenceBar.isRunCurrent(runId)

    override fun setProgressCancelHandler(runId: Long, handler: () -> Unit) =
        inferenceBar.setCancelHandler(runId, handler)

    override fun showFeedback(messageRes: Int) {
        feedback.show(messageRes)
    }

    override fun showConsentDialog(onAccepted: () -> Unit) {
        val request = EditorModalRequest.CloudConsent(
            onAccept = {
                onConsentAccepted()
                onAccepted()
            },
            trigger = EditorModalFocusAnchors.firstUsable(modalTrigger())
        )
        val requester = modalRequester
        if (requester != null) {
            requester.request(request)
        } else {
            CloudDialogs.showConsent(context, onAccept = request.onAccept)
        }
    }

    override fun showGeometryConflictDialog(onRemoveLayer: () -> Unit, onCancel: () -> Unit) {
        val request = EditorModalRequest.CloudGeometryConflict(
            onRemoveLayer = onRemoveLayer,
            onCancel = onCancel,
            trigger = geometryAnchor()
        )
        val requester = modalRequester
        if (requester != null) {
            requester.request(request)
        } else {
            CloudDialogs.showGeometryConflict(context, onRemoveLayer = onRemoveLayer, onCancel = onCancel)
        }
    }

    override fun requestGeometryConflictDialog(
        onRemoveLayer: () -> Unit,
        onCancel: () -> Unit
    ): Boolean {
        val requester = modalRequester
        if (requester == null) {
            showGeometryConflictDialog(onRemoveLayer, onCancel)
            return true
        }
        return requester.request(
            EditorModalRequest.CloudGeometryConflict(
                onRemoveLayer = onRemoveLayer,
                onCancel = onCancel,
                trigger = geometryAnchor()
            )
        )
    }

    private fun geometryAnchor(): View? =
        EditorModalFocusAnchors.firstUsable(geometryTrigger(), modalTrigger())

    override fun onGraphCommitted(graph: EditGraph) = onGraphChanged(graph)

    override fun onGeometryChangeDiscarded(graph: EditGraph) {
        onGeometryChangeDiscarded()
        onGraphChanged(graph)
    }

    override fun onCloudLayerPreviewChanged(layer: CloudEditLayerRef?) = onCloudLayerPreview(layer)
}

/** Builds the wired [EditorCloudController] of one editor session. */
internal object EditorCloudBindings {

    /**
     * Creates the cloud controller for [photoId].
     *
     * @param panelProvider The drawer controller that owns the panel's visibility.
     * @param binding Editor view binding that holds the cloud panel.
     */
    fun create(
        context: Context,
        photoId: Long,
        panelProvider: () -> EditorPanelController,
        binding: ActivityEditorBinding,
        inferenceBar: AiInferenceBarController,
        undoController: EditorUndoController,
        scope: CoroutineScope,
        postPassAProvider: () -> Bitmap?,
        paintedMaskProvider: () -> Bitmap?,
        subjectMaskProvider: () -> SubjectMask?,
        onGraphCommitted: (EditGraph) -> Unit,
        onCloudLayerPreview: (CloudEditLayerRef?) -> Unit,
        feedback: EditorFeedback = NoOpEditorFeedback,
        modalRequester: EditorModalRequester? = null,
        onGeometryChangeDiscarded: () -> Unit = {}
    ): EditorCloudController {
        val providers = ConfigStoreCloudProviderSource(CloudProviderConfigStore(context))
        val consent = CloudConsentStore(context)
        return EditorCloudController(
            scope = scope,
            host = EditorCloudHostBridge(
                context = context,
                inferenceBar = inferenceBar,
                postPassAProvider = postPassAProvider,
                paintedMaskProvider = paintedMaskProvider,
                subjectMaskProvider = subjectMaskProvider,
                onConsentAccepted = consent::accept,
                onGraphChanged = onGraphCommitted,
                onCloudLayerPreview = onCloudLayerPreview,
                feedback = feedback,
                modalRequester = modalRequester,
                modalTrigger = {
                    EditorModalFocusAnchors.firstUsable(
                        binding.cloudPanelView.findViewById(R.id.cloudGenerateButton)
                    ) ?: EditorModalFocusAnchors.preferred(binding)
                },
                geometryTrigger = {
                    EditorModalFocusAnchors.firstUsable(panelProvider().geometryModalAnchor())
                        ?: EditorModalFocusAnchors.preferred(binding)
                },
                onGeometryChangeDiscarded = onGeometryChangeDiscarded
            ),
            panel = CloudPanelAdapter(binding.cloudPanelView),
            undoController = undoController,
            providers = providers,
            executor = CloudEditService(context, photoId, providers),
            consent = consent,
            templateSource = PromptTemplateStoreSource(PromptTemplateStore(context)),
            onCloudEditApplied = { TetherCloudFailureState.clear(photoId) }
        )
    }
}
