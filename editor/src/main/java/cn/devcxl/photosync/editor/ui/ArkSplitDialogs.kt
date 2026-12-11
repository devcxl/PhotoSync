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
            .setPositiveButton(R.string.editor_cloud_confirm_send) { _, _ -> onConfirm() }
            .setNegativeButton(R.string.editor_cloud_confirm_cancel, null)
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

    /**
     * Builds the localized confirmation body; kept separate so it can be asserted on the JVM.
     *
     * The provider/endpoint/model/request lines come from [CloudDialogs.commonConfirmationLines] so
     * both sheets describe the same request identically; the upload line, the native layer cap, the
     * fixed-mask promise and the split's own cost notice stay this sheet's own, because a split
     * cannot be described with an ordinary edit's words.
     */
    internal fun confirmationMessage(
        context: Context,
        confirmation: ArkSplitConfirmation
    ): String = CloudDialogs.commonConfirmationLines(
        context = context,
        providerName = confirmation.profileName,
        endpoint = confirmation.endpoint,
        modelLineRes = R.string.editor_cloud_confirm_model,
        modelName = confirmation.modelName,
        inputLines = listOf(
            context.getString(
                R.string.editor_ark_split_confirm_upload,
                confirmation.uploadLongEdgePx,
                confirmation.uploadShortEdgePx
            ),
            context.getString(
                R.string.editor_ark_split_confirm_layers,
                confirmation.maxNativeLayers
            ),
            context.getString(R.string.editor_ark_split_confirm_mask)
        ),
        requestCount = confirmation.requestCount,
        costRes = R.string.editor_ark_split_confirm_cost.takeIf { confirmation.extraCostNotice }
    ).joinToString("\n")
}
