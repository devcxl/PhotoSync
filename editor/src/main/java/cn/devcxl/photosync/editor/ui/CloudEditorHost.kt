package cn.devcxl.photosync.editor.ui

import android.graphics.Bitmap

import cn.devcxl.photosync.editor.cloud.CloudEditConfirmation
import cn.devcxl.photosync.editor.cloud.CloudModelTarget
import cn.devcxl.photosync.editor.domain.CloudEditLayerRef
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.LayerRole
import cn.devcxl.photosync.editor.ui.widgets.CloudPanelListener
import cn.devcxl.photosync.editor.ui.widgets.CloudPanelState
import cn.devcxl.photosync.editor.vision.SubjectMask

/**
 * Editor integration seam of the `AI -> 云端` tool.
 *
 * The controller owns the state machine, undo transactions and geometry guard; the activity shell
 * implements this contract with its preview session, shared inference bar and dialog helpers. Keeping
 * the seam explicit is what lets [EditorCloudController] be tested without an Activity, a dialog or a
 * network stack.
 */
internal interface EditorCloudHost {

    /** Current Post-Pass A composite, or `null` while the preview is still loading. */
    fun currentPostPassABitmap(): Bitmap?

    /** Current painted stroke overlay, when the erase brush has uncommitted strokes. */
    fun paintedMaskBitmap(): Bitmap?

    /** Refined subject mask for the background-replacement mode. */
    fun subjectMask(): SubjectMask?

    /**
     * Width/height ratio of the upright **pre-crop** source, or `null` while it is unknown.
     *
     * This is the frame the fixed subject mask was drawn against, and the same aspect Pass A uses for
     * its source. It must come from the preview source, never from [currentPostPassABitmap]: that
     * frame is already cropped, so its aspect is the *output* shape and would warp a pre-crop mask
     * back through the crop.
     */
    fun sourceFrameAspect(): Float?

    /** Shows the shared non-blocking progress bar. */
    fun showProgress(labelRes: Int, initialPercent: Int)

    /** Moves the progress bar and label. */
    fun updateProgress(labelRes: Int, percent: Int)

    /** Hides the progress bar. */
    fun hideProgress()

    /** Shows a localized message. */
    fun showToast(messageRes: Int)

    /** Shows the one-time disclosure and continues only after acceptance. */
    fun showConsentDialog(onAccepted: () -> Unit)

    /**
     * Shows the pre-send confirmation sheet.
     *
     * No upload may be staged before the user confirms: implementations must call [onConfirm] only
     * from the positive button.
     *
     * @param confirmation Endpoint, model, upload inputs, request count and cost notice.
     * @param onConfirm Starts the request after explicit approval.
     */
    fun showCloudSendConfirmation(confirmation: CloudEditConfirmation, onConfirm: () -> Unit)

    /**
     * Shows the model picker.
     *
     * @param options Every stored model with its usability for the current request shape.
     * @param current The model the panel currently shows.
     * @param onPick Applies the pick to this one submission only.
     */
    fun showCloudModelPicker(
        options: List<CloudModelPickerOption>,
        current: CloudModelTarget?,
        onPick: (CloudModelTarget) -> Unit
    )

    /**
     * Shows the geometry conflict sheet.
     *
     * @param roles Layers whose geometry digest no longer matches; the sheet names them so the user
     *   sees exactly what would be removed instead of a generic warning.
     * @param onRemoveLayer The user accepted dropping those layers to keep the new framing.
     * @param onCancel The user kept the layers; the geometry change must be abandoned.
     */
    fun showGeometryConflictDialog(
        roles: List<LayerRole>,
        onRemoveLayer: () -> Unit,
        onCancel: () -> Unit = {}
    )

    /**
     * Shows the relight preview decision of a background candidate.
     *
     * @param onAcceptBackground Commits the background alone; the subject stays untouched.
     * @param onPreviewRelight Offers the extra relight request (separate confirmation, extra cost).
     * @param onDiscard Drops the uncommitted background candidate without an undo step.
     */
    fun showBackgroundCandidateDecision(
        onAcceptBackground: () -> Unit,
        onPreviewRelight: () -> Unit,
        onDiscard: () -> Unit
    )

    /**
     * Shows the extra relight request confirmation.
     *
     * It is a separate sheet from the main request: it names its own upload, its own request count
     * and the additional cost, and nothing is uploaded before [onConfirm].
     *
     * @param confirmation Endpoint, model, upload and cost of the extra request.
     * @param onConfirm Starts the relight request.
     * @param onDecline Keeps the background candidate and spends no request.
     */
    fun showRelightConfirmation(
        confirmation: CloudEditConfirmation,
        onConfirm: () -> Unit,
        onDecline: () -> Unit
    )

    /**
     * Shows the relight preview so the user can accept or reject it.
     *
     * @param onAccept Commits the background and the relight as **one** undo step.
     * @param onReject Commits only the background; the subject stays untouched.
     */
    fun showRelightPreviewDecision(onAccept: () -> Unit, onReject: () -> Unit)

    /**
     * Previews an uncommitted candidate graph, or restores the committed graph when `null`.
     *
     * Used while a background candidate and an optional relight are still undecided; unlike
     * [onGraphCommitted] this creates no undo step.
     */
    fun onCloudCandidatePreviewChanged(graph: EditGraph?)

    /** The graph changed and preview/cache/bake consumers must refresh. */
    fun onGraphCommitted(graph: EditGraph)

    /**
     * Restores panel and canvas to [graph] after a rejected transient geometry change.
     *
     * The geometry guard rejected the write, so no undo step exists; the host only has to repaint
     * whatever transient value the dial pushed before the sheet opened. Hosts without a canvas
     * keep the default no-op.
     */
    fun onGeometryChangeDiscarded(graph: EditGraph) = Unit

    /** Live layer preview that must not create an undo step yet. */
    fun onCloudLayerPreviewChanged(layer: CloudEditLayerRef?)
}

/**
 * One row of the model picker.
 *
 * @property target Model the row refers to.
 * @property enabled False when the model cannot run the current request shape or size; the row stays
 *   visible so the reason is visible instead of hidden.
 * @property statusRes Localized reason shown next to the model when it is not a plain candidate.
 * @property recommended True when the model is a task-and-capability candidate for this request.
 */
internal data class CloudModelPickerOption(
    val target: CloudModelTarget,
    val enabled: Boolean,
    val statusRes: Int? = null,
    val recommended: Boolean = false
)

/** View operations the cloud controller drives. */
internal interface CloudPanelPort {

    /** Shows or hides the whole tier-1 cloud panel. */
    fun setCloudPanelVisible(visible: Boolean)

    /** Repaints the panel from [state]. */
    fun renderCloudPanel(state: CloudPanelState)

    /** Routes the panel's user intents to [listener]. */
    fun bindListener(listener: CloudPanelListener)
}
