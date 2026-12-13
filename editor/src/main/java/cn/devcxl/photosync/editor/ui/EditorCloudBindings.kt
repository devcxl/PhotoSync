package cn.devcxl.photosync.editor.ui

import android.content.Context
import android.graphics.Bitmap
import android.widget.Toast

import kotlinx.coroutines.CoroutineScope

import cn.devcxl.photosync.editor.cloud.CloudConsentStore
import cn.devcxl.photosync.editor.cloud.CloudEditConfirmation
import cn.devcxl.photosync.editor.cloud.CloudEditService
import cn.devcxl.photosync.editor.cloud.CloudModelTarget
import cn.devcxl.photosync.editor.cloud.CloudProviderConfigStore
import cn.devcxl.photosync.editor.cloud.CloudRelightService
import cn.devcxl.photosync.editor.cloud.ConfigStoreCloudProviderSource
import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.domain.AiAssetStore
import cn.devcxl.photosync.editor.domain.CloudEditLayerRef
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.LayerRole
import cn.devcxl.photosync.editor.render.CloudLayerSetInspection
import cn.devcxl.photosync.editor.render.CloudLayerSetResolver
import cn.devcxl.photosync.editor.render.CloudLayerSetStatus
import cn.devcxl.photosync.editor.settings.PreferencesCloudLayerTargetStore
import cn.devcxl.photosync.editor.settings.SettingsStorage
import cn.devcxl.photosync.editor.ui.panels.AiInferenceBarController
import cn.devcxl.photosync.editor.ui.panels.EditorPanelController
import cn.devcxl.photosync.editor.ui.widgets.CloudLayerProblem
import cn.devcxl.photosync.editor.ui.widgets.CloudPanelListener
import cn.devcxl.photosync.editor.ui.widgets.CloudPanelState
import cn.devcxl.photosync.editor.ui.widgets.CloudPanelView
import cn.devcxl.photosync.editor.vision.SubjectMask

/**
 * Routes the cloud panel's visibility through [EditorPanelController].
 *
 * The panel view itself can only show or hide itself; the controller also has to know whether the
 * `AI -> 云端` tool is the active sub-tool and whether the P4 switch is on. Keeping that decision in
 * one place is what makes "switch off ⇒ no cloud entry anywhere" hold.
 */
internal class CloudPanelAdapter(
    private val view: CloudPanelView,
    private val panelProvider: () -> EditorPanelController
) : CloudPanelPort {

    override fun setCloudPanelVisible(visible: Boolean) {
        panelProvider().setCloudPanelVisible(visible)
    }

    override fun renderCloudPanel(state: CloudPanelState) {
        view.renderCloudPanel(state)
    }

    override fun bindListener(listener: CloudPanelListener) {
        view.bindListener(listener)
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
    /** Upright pre-crop source aspect, from the preview session rather than the cropped frame. */
    private val sourceAspectProvider: () -> Float?,
    private val onConsentAccepted: () -> Unit,
    private val onGraphChanged: (EditGraph) -> Unit,
    private val onCloudLayerPreview: (CloudEditLayerRef?) -> Unit,
    private val onCandidatePreview: (EditGraph?) -> Unit
) : EditorCloudHost {

    override fun currentPostPassABitmap(): Bitmap? = postPassAProvider()

    override fun paintedMaskBitmap(): Bitmap? = paintedMaskProvider()

    override fun subjectMask(): SubjectMask? = subjectMaskProvider()

    override fun sourceFrameAspect(): Float? = sourceAspectProvider()

    override fun showProgress(labelRes: Int, initialPercent: Int) {
        inferenceBar.show(context.getString(labelRes), initialPercent)
    }

    override fun updateProgress(labelRes: Int, percent: Int) {
        inferenceBar.updateLabel(context.getString(labelRes))
        inferenceBar.updateProgress(percent)
    }

    override fun hideProgress() = inferenceBar.dismiss()

    override fun showToast(messageRes: Int) {
        Toast.makeText(context, messageRes, Toast.LENGTH_SHORT).show()
    }

    override fun showConsentDialog(onAccepted: () -> Unit) {
        CloudDialogs.showConsent(context) {
            onConsentAccepted()
            onAccepted()
        }
    }

    override fun showCloudSendConfirmation(
        confirmation: CloudEditConfirmation,
        onConfirm: () -> Unit
    ) {
        CloudDialogs.showSendConfirmation(context, confirmation, onConfirm)
    }

    override fun showCloudModelPicker(
        options: List<CloudModelPickerOption>,
        current: CloudModelTarget?,
        onPick: (CloudModelTarget) -> Unit
    ) {
        CloudModelPickerDialog.show(context, options, current, onPick)
    }

    override fun showGeometryConflictDialog(
        roles: List<LayerRole>,
        onRemoveLayer: () -> Unit,
        onCancel: () -> Unit
    ) {
        CloudDialogs.showGeometryConflict(
            context,
            roles = roles,
            onRemoveLayer = onRemoveLayer,
            onCancel = onCancel
        )
    }

    override fun showBackgroundCandidateDecision(
        onAcceptBackground: () -> Unit,
        onPreviewRelight: () -> Unit,
        onDiscard: () -> Unit
    ) {
        CloudDialogs.showBackgroundCandidateDecision(
            context,
            onAcceptBackground = onAcceptBackground,
            onPreviewRelight = onPreviewRelight,
            onDiscard = onDiscard
        )
    }

    override fun showRelightConfirmation(
        confirmation: CloudEditConfirmation,
        onConfirm: () -> Unit,
        onDecline: () -> Unit
    ) {
        CloudDialogs.showRelightConfirmation(
            context,
            confirmation = confirmation,
            onConfirm = onConfirm,
            onDecline = onDecline
        )
    }

    override fun showRelightPreviewDecision(onAccept: () -> Unit, onReject: () -> Unit) {
        CloudDialogs.showRelightPreviewDecision(context, onAccept = onAccept, onReject = onReject)
    }

    override fun onCloudCandidatePreviewChanged(graph: EditGraph?) = onCandidatePreview(graph)

    override fun onGraphCommitted(graph: EditGraph) = onGraphChanged(graph)

    override fun onGeometryChangeDiscarded(graph: EditGraph) = onGraphChanged(graph)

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
        sourceAspectProvider: () -> Float?,
        onGraphCommitted: (EditGraph) -> Unit,
        onCloudLayerPreview: (CloudEditLayerRef?) -> Unit,
        onCloudCandidatePreview: (EditGraph?) -> Unit
    ): EditorCloudController {
        val store = CloudProviderConfigStore(context)
        val providers = ConfigStoreCloudProviderSource(store)
        val consent = CloudConsentStore(context)
        val splitController = ArkSplitBindings.create(
            context = context,
            photoId = photoId,
            store = store,
            providers = providers,
            consent = consent,
            undoController = undoController,
            scope = scope,
            inferenceBar = inferenceBar,
            frameProvider = postPassAProvider,
            subjectMaskProvider = subjectMaskProvider,
            sourceAspectProvider = sourceAspectProvider,
            onGraphCommitted = onGraphCommitted
        )
        return EditorCloudController(
            scope = scope,
            host = EditorCloudHostBridge(
                context = context,
                inferenceBar = inferenceBar,
                postPassAProvider = postPassAProvider,
                paintedMaskProvider = paintedMaskProvider,
                subjectMaskProvider = subjectMaskProvider,
                sourceAspectProvider = sourceAspectProvider,
                onConsentAccepted = consent::accept,
                onGraphChanged = onGraphCommitted,
                onCloudLayerPreview = onCloudLayerPreview,
                onCandidatePreview = onCloudCandidatePreview
            ),
            panel = CloudPanelAdapter(binding.cloudPanelView, panelProvider),
            undoController = undoController,
            providers = providers,
            executor = CloudEditService(context, photoId, providers),
            consent = consent,
            relightExecutor = CloudRelightService(context, photoId, providers),
            problemInspector = { graph ->
                cloudLayerProblem(
                    CloudLayerSetResolver(AiAssetStore(context.filesDir))
                        .inspectDetailed(graph, sourceAspectProvider())
                )
            },
            layerTargetStore = PreferencesCloudLayerTargetStore(SettingsStorage.open(context), photoId),
            splitController = splitController
        )
    }
}

/**
 * Maps a per-layer inspection to the panel hint without hiding a damaged role behind a healthy one.
 *
 * Shared problems (a changed or missing fixed mask) affect every role and win; otherwise exactly one
 * damaged layer is named so the remaining healthy layers keep rendering with an explicit notice.
 */
internal fun cloudLayerProblem(inspection: CloudLayerSetInspection): CloudLayerProblem? {
    when (inspection.status) {
        CloudLayerSetStatus.MASK_CHANGED -> return if (inspection.baseRetained) {
            // Saying only "the mask changed" would read as "your edit is gone"; the base is not.
            CloudLayerProblem.BASE_KEPT_MASK_CHANGED
        } else {
            CloudLayerProblem.MASK_CHANGED
        }
        CloudLayerSetStatus.NO_FIXED_MASK -> return if (inspection.baseRetained) {
            CloudLayerProblem.BASE_KEPT_FIXED_MASK_MISSING
        } else {
            CloudLayerProblem.FIXED_MASK_MISSING
        }
        CloudLayerSetStatus.SOURCE_ASPECT_MISSING -> return if (inspection.baseRetained) {
            CloudLayerProblem.BASE_KEPT_SOURCE_ASPECT_MISSING
        } else {
            CloudLayerProblem.SOURCE_ASPECT_MISSING
        }
        CloudLayerSetStatus.OPACITY_ZERO -> return CloudLayerProblem.OPACITY_ZERO
        else -> Unit
    }
    val problems = inspection.problems
    if (problems.isEmpty()) return null
    if (problems.size == 1) {
        return when (problems.keys.first()) {
            LayerRole.SUBJECT -> CloudLayerProblem.SUBJECT_DEGRADED
            LayerRole.BACKGROUND -> CloudLayerProblem.BACKGROUND_DEGRADED
            LayerRole.UNSPECIFIED -> CloudLayerProblem.BASE_DEGRADED
        }
    }
    return if (problems.values.all { it == CloudLayerSetStatus.GEOMETRY_MISMATCH }) {
        CloudLayerProblem.GEOMETRY_MISMATCH
    } else {
        CloudLayerProblem.ASSET_MISSING
    }
}
