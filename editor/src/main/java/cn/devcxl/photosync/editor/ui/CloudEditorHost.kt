package cn.devcxl.photosync.editor.ui

import android.graphics.Bitmap

import cn.devcxl.photosync.editor.cloud.PromptTemplate
import cn.devcxl.photosync.editor.domain.CloudEditLayerRef
import cn.devcxl.photosync.editor.domain.EditGraph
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

    /** Shows the shared non-blocking progress bar and returns the run id of this attempt. */
    fun showProgress(labelRes: Int, initialPercent: Int): Long

    /** Moves the progress bar and label of [runId]. */
    fun updateProgress(runId: Long, labelRes: Int, percent: Int)

    /** Hides the progress bar of [runId]. */
    fun hideProgress(runId: Long)

    /** Shows the shared failure state of [runId] with a dismiss action. */
    fun showFailure(runId: Long, labelRes: Int)

    /** True when [runId] is still the active, non-cancelled inference run. */
    fun isProgressRunCurrent(runId: Long): Boolean

    /** Binds the cancellation action for [runId] to this cloud generation task. */
    fun setProgressCancelHandler(runId: Long, handler: () -> Unit)

    /** Shows a localized message in the inline status-slot feedback/surface. */
    fun showFeedback(messageRes: Int)

    /** Shows the one-time disclosure and continues only after acceptance. */
    fun showConsentDialog(onAccepted: () -> Unit)

    /**
     * Shows the geometry conflict sheet.
     *
     * @param onRemoveLayer The user accepted dropping the layer to keep the new framing.
     * @param onCancel The user kept the layer; the geometry change must be abandoned.
     */
    fun showGeometryConflictDialog(onRemoveLayer: () -> Unit, onCancel: () -> Unit = {})

    /**
     * Requests the geometry conflict sheet through the single modal arbiter.
     *
     * @return True when the sheet was opened, false when another modal owns the slot.
     */
    fun requestGeometryConflictDialog(
        onRemoveLayer: () -> Unit,
        onCancel: () -> Unit = {}
    ): Boolean {
        showGeometryConflictDialog(onRemoveLayer, onCancel)
        return true
    }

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

/** View operations the cloud controller drives. */
internal interface CloudPanelPort {

    /** Repaints the panel from [state]. */
    fun renderCloudPanel(state: CloudPanelState)

    /** Routes the panel's user intents to [listener]. */
    fun bindListener(listener: CloudPanelListener)

    /**
     * Opens the full-height template picker with [templates].
     *
     * @param selectedTemplateId Id highlighted as the current selection, or `null`.
     */
    fun showTemplatePicker(templates: List<PromptTemplate>, selectedTemplateId: String?)

    /** Closes the template picker when it is open. */
    fun dismissTemplatePicker() = Unit
}
