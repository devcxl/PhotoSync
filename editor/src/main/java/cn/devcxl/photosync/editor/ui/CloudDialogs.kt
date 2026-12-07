package cn.devcxl.photosync.editor.ui

import android.content.Context

import androidx.appcompat.app.AlertDialog

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.cloud.CloudEditConfirmation
import cn.devcxl.photosync.editor.domain.LayerRole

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
     * The sheet names the layers it would drop: a generic "some layers" warning hides the cost of
     * the change. There is deliberately no "keep one layer" option — when two layers are stale the
     * remaining one is stale as well, so keeping it would only mislead.
     *
     * @param roles Layers whose digest no longer matches the pending framing.
     * @param onRemoveLayer The user chose to drop exactly those layers and continue.
     * @param onCancel The user chose to keep the layers; the geometry change must be abandoned.
     */
    fun showGeometryConflict(
        context: Context,
        roles: List<LayerRole>,
        onRemoveLayer: () -> Unit,
        onCancel: () -> Unit = {}
    ) {
        AlertDialog.Builder(context)
            .setTitle(R.string.editor_cloud_geometry_title)
            .setMessage(geometryConflictMessage(context, roles))
            .setPositiveButton(geometryConflictRemoveLabel(context, roles.size)) { _, _ -> onRemoveLayer() }
            .setNegativeButton(R.string.editor_cloud_geometry_cancel) { _, _ -> onCancel() }
            .setOnCancelListener { onCancel() }
            .show()
    }

    /** Builds the localized body naming [roles]; kept separate so it can be asserted on the JVM. */
    internal fun geometryConflictMessage(context: Context, roles: List<LayerRole>): String =
        context.getString(
            R.string.editor_cloud_geometry_message,
            roles.joinToString(context.getString(R.string.editor_cloud_layer_join)) {
                context.getString(layerLabelRes(it))
            }
        )

    /** Positive button of the conflict sheet, with the number of layers it removes. */
    internal fun geometryConflictRemoveLabel(context: Context, count: Int): String =
        context.resources.getQuantityString(
            R.plurals.editor_cloud_geometry_remove_count,
            count,
            count
        )

    private fun layerLabelRes(role: LayerRole): Int = when (role) {
        LayerRole.SUBJECT -> R.string.editor_cloud_target_subject
        LayerRole.BACKGROUND -> R.string.editor_cloud_target_background
        LayerRole.UNSPECIFIED -> R.string.editor_cloud_target_legacy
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

    /** Dialog copy of the relight request; separate title so the extra cost is explicit. */
    internal fun relightConfirmationMessage(
        context: Context,
        confirmation: CloudEditConfirmation
    ): String = context.getString(R.string.editor_cloud_relight_confirm_extra) + "\n\n" +
        sendConfirmationMessage(context, confirmation)

    /**
     * Shows the background-candidate decision after a successful background replacement.
     *
     * It is deliberately explicit: the user either accepts the background alone, asks for a
     * separately confirmed relight preview, or discards the candidate. Dismissing counts as
     * discarding, so no unapproved layer is ever committed.
     */
    fun showBackgroundCandidateDecision(
        context: Context,
        onAcceptBackground: () -> Unit,
        onPreviewRelight: () -> Unit,
        onDiscard: () -> Unit
    ) {
        AlertDialog.Builder(context)
            .setTitle(R.string.editor_cloud_relight_candidate_title)
            .setMessage(R.string.editor_cloud_relight_candidate_message)
            .setPositiveButton(R.string.editor_cloud_relight_accept_background) { _, _ ->
                onAcceptBackground()
            }
            .setNeutralButton(R.string.editor_cloud_relight_preview_action) { _, _ ->
                onPreviewRelight()
            }
            .setNegativeButton(R.string.editor_cloud_relight_discard) { _, _ -> onDiscard() }
            .setOnCancelListener { onDiscard() }
            .show()
    }

    /**
     * Shows the extra relight request confirmation.
     *
     * @param onConfirm Starts the extra request; only the positive button may upload.
     * @param onDecline Returns to the background candidate without spending a request.
     */
    fun showRelightConfirmation(
        context: Context,
        confirmation: CloudEditConfirmation,
        onConfirm: () -> Unit,
        onDecline: () -> Unit
    ) {
        AlertDialog.Builder(context)
            .setTitle(R.string.editor_cloud_relight_confirm_title)
            .setMessage(relightConfirmationMessage(context, confirmation))
            .setPositiveButton(R.string.editor_cloud_relight_confirm_send) { _, _ -> onConfirm() }
            .setNegativeButton(R.string.editor_cloud_relight_confirm_cancel) { _, _ -> onDecline() }
            .setOnCancelListener { onDecline() }
            .show()
    }

    /**
     * Shows the relight preview decision.
     *
     * @param onAccept Commits background + relight as one undo step.
     * @param onReject Keeps only the background.
     */
    fun showRelightPreviewDecision(
        context: Context,
        onAccept: () -> Unit,
        onReject: () -> Unit
    ) {
        AlertDialog.Builder(context)
            .setTitle(R.string.editor_cloud_relight_preview_title)
            .setMessage(R.string.editor_cloud_relight_preview_message)
            .setPositiveButton(R.string.editor_cloud_relight_preview_accept) { _, _ -> onAccept() }
            .setNegativeButton(R.string.editor_cloud_relight_preview_reject) { _, _ -> onReject() }
            .setOnCancelListener { onReject() }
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
