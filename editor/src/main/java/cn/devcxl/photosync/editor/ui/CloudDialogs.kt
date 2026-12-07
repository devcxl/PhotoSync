package cn.devcxl.photosync.editor.ui

import android.content.Context

import androidx.appcompat.app.AlertDialog

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.cloud.CloudEditConfirmation

/**
 * Blocking disclosure sheets of the P4 cloud workflow.
 *
 * Both sheets are deliberately explicit: the first is not cancellable (the user must pick either
 * accept or cancel) and the second names the exact trade-off, so a geometry change can never quietly
 * discard a paid-for cloud result.
 */
internal object CloudDialogs {

    /**
     * Shows the one-time privacy and cost disclosure.
     *
     * @param onAccept Invoked only after the user taps the positive button.
     */
    fun showConsent(context: Context, onAccept: () -> Unit) {
        AlertDialog.Builder(context)
            .setTitle(R.string.editor_cloud_consent_title)
            .setMessage(R.string.editor_cloud_consent_message)
            .setPositiveButton(R.string.editor_cloud_consent_accept) { _, _ -> onAccept() }
            .setNegativeButton(R.string.editor_cloud_consent_cancel, null)
            .setCancelable(false)
            .show()
    }

    /**
     * Shows the non-destructive geometry guard when the layer digest no longer matches.
     *
     * @param onRemoveLayer The user chose to clear the cloud layer and continue.
     * @param onCancel The user chose to keep the layer; the geometry change must be abandoned.
     */
    fun showGeometryConflict(
        context: Context,
        onRemoveLayer: () -> Unit,
        onCancel: () -> Unit = {}
    ) {
        AlertDialog.Builder(context)
            .setTitle(R.string.editor_cloud_geometry_title)
            .setMessage(R.string.editor_cloud_geometry_message)
            .setPositiveButton(R.string.editor_cloud_geometry_remove) { _, _ -> onRemoveLayer() }
            .setNegativeButton(R.string.editor_cloud_geometry_cancel) { _, _ -> onCancel() }
            .setOnCancelListener { onCancel() }
            .show()
    }

    /**
     * Shows the per-request confirmation: endpoint, model, uploads, request count and cost notice.
     *
     * Not cancellable by tapping outside, because dismissing it must never be mistaken for consent.
     *
     * @param onConfirm Invoked only from the positive button; it starts the request.
     */
    fun showSendConfirmation(
        context: Context,
        confirmation: CloudEditConfirmation,
        onConfirm: () -> Unit
    ) {
        AlertDialog.Builder(context)
            .setTitle(R.string.editor_cloud_confirm_title)
            .setMessage(sendConfirmationMessage(context, confirmation))
            .setPositiveButton(R.string.editor_cloud_confirm_send) { _, _ -> onConfirm() }
            .setNegativeButton(R.string.editor_cloud_confirm_cancel, null)
            .setCancelable(false)
            .show()
    }

    /** Builds the localized confirmation body; kept separate so it can be asserted on the JVM. */
    internal fun sendConfirmationMessage(
        context: Context,
        confirmation: CloudEditConfirmation
    ): String {
        val lines = mutableListOf<String>()
        if (confirmation.providerName.isNotBlank()) {
            lines += context.getString(
                R.string.editor_cloud_confirm_provider,
                confirmation.providerName
            )
        }
        if (confirmation.endpoint.isNotBlank()) {
            lines += context.getString(R.string.editor_cloud_confirm_endpoint, confirmation.endpoint)
        }
        lines += if (confirmation.capabilityKnown) {
            context.getString(R.string.editor_cloud_confirm_model, confirmation.modelName)
        } else {
            context.getString(
                R.string.editor_cloud_confirm_model_unknown,
                confirmation.modelName
            )
        }
        lines += context.getString(
            R.string.editor_cloud_confirm_upload,
            confirmation.uploadLongEdgePx,
            confirmation.uploadShortEdgePx
        )
        val maskWidth = confirmation.maskWidthPx
        val maskHeight = confirmation.maskHeightPx
        if (maskWidth != null && maskHeight != null) {
            lines += context.getString(
                R.string.editor_cloud_confirm_mask,
                maskWidth,
                maskHeight
            )
        }
        lines += context.getString(
            R.string.editor_cloud_confirm_requests,
            confirmation.requestCount
        )
        if (confirmation.extraCostNotice) {
            lines += context.getString(R.string.editor_cloud_confirm_cost)
        }
        return lines.joinToString("\n")
    }
}
