package cn.devcxl.photosync.editor.ui

import android.content.Context

import androidx.appcompat.app.AlertDialog

import cn.devcxl.photosync.editor.R

/**
 * Blocking disclosure sheets of the Ark split entry.
 *
 * Both sheets are explicit about cost: the confirmation names endpoint, model, upload and the
 * request count, and the failure sheet offers the ordinary edit only as a **second** confirmed
 * request — never as an automatic action.
 */
internal object ArkSplitDialogs {

    /** Shows the per-request split confirmation. Not dismissible outside the buttons. */
    fun showConfirmation(
        context: Context,
        confirmation: ArkSplitConfirmation,
        onConfirm: () -> Unit
    ) {
        AlertDialog.Builder(context)
            .setTitle(R.string.editor_ark_split_confirm_title)
            .setMessage(confirmationMessage(context, confirmation))
            .setPositiveButton(R.string.editor_ark_split_confirm_send) { _, _ -> onConfirm() }
            .setNegativeButton(R.string.editor_ark_split_confirm_cancel, null)
            .setCancelable(false)
            .show()
    }

    /**
     * Shows the visible failure.
     *
     * @param canFallback False hides the fallback button: a model that cannot perform an ordinary
     *   masked edit must not suggest one.
     */
    fun showFailure(
        context: Context,
        reasonRes: Int,
        canFallback: Boolean,
        onFallback: () -> Unit
    ) {
        val builder = AlertDialog.Builder(context)
            .setTitle(R.string.editor_ark_split_failure_title)
            .setMessage(
                context.getString(
                    R.string.editor_ark_split_failure_message,
                    context.getString(reasonRes)
                )
            )
        if (canFallback) {
            builder.setPositiveButton(R.string.editor_ark_split_failure_fallback) { _, _ ->
                onFallback()
            }
            builder.setNegativeButton(R.string.editor_ark_split_failure_dismiss, null)
        } else {
            builder.setPositiveButton(R.string.editor_ark_split_failure_dismiss, null)
        }
        builder.setCancelable(true).show()
    }

    /** Builds the localized confirmation body; kept separate so it can be asserted on the JVM. */
    internal fun confirmationMessage(
        context: Context,
        confirmation: ArkSplitConfirmation
    ): String {
        val lines = mutableListOf<String>()
        if (confirmation.profileName.isNotBlank()) {
            lines += context.getString(
                R.string.editor_ark_split_confirm_provider,
                confirmation.profileName
            )
        }
        if (confirmation.endpoint.isNotBlank()) {
            lines += context.getString(
                R.string.editor_ark_split_confirm_endpoint,
                confirmation.endpoint
            )
        }
        lines += context.getString(
            R.string.editor_ark_split_confirm_model,
            confirmation.modelName
        )
        lines += context.getString(
            R.string.editor_ark_split_confirm_upload,
            confirmation.uploadLongEdgePx,
            confirmation.uploadShortEdgePx
        )
        lines += context.getString(
            R.string.editor_ark_split_confirm_layers,
            confirmation.maxNativeLayers
        )
        lines += context.getString(R.string.editor_ark_split_confirm_mask)
        lines += context.getString(
            R.string.editor_ark_split_confirm_requests,
            confirmation.requestCount
        )
        if (confirmation.extraCostNotice) {
            lines += context.getString(R.string.editor_ark_split_confirm_cost)
        }
        return lines.joinToString("\n")
    }
}
