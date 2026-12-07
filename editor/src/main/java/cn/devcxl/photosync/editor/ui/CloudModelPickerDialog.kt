package cn.devcxl.photosync.editor.ui

import android.content.Context

import androidx.appcompat.app.AlertDialog

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.cloud.CloudModelTarget

/**
 * Editor-side model picker.
 *
 * Kept in its own file so the cloud panel only forwards one intent and the picker can list models
 * of every provider without knowing anything about the request pipeline. Unknown-capability models
 * appear with a warning label instead of being hidden: the user may still inspect what is configured.
 */
internal object CloudModelPickerDialog {

    /**
     * Shows the picker.
     *
     * @param options Every stored model, preferred provider first.
     * @param current The model the panel currently shows, marked in the list.
     * @param onPick Applies the pick to the current editor session only.
     */
    fun show(
        context: Context,
        options: List<CloudModelTarget>,
        current: CloudModelTarget?,
        onPick: (CloudModelTarget) -> Unit
    ) {
        if (options.isEmpty()) return
        val labels = options.map { label(context, it, current) }.toTypedArray()
        AlertDialog.Builder(context)
            .setTitle(R.string.editor_cloud_model_pick_title)
            .setItems(labels) { _, which -> onPick(options[which]) }
            .setNegativeButton(R.string.editor_cloud_confirm_cancel, null)
            .show()
    }

    /** One row label: provider, model, capability warning and the current marker. */
    internal fun label(
        context: Context,
        option: CloudModelTarget,
        current: CloudModelTarget?
    ): String {
        val base = context.getString(
            R.string.editor_cloud_model_pick_item,
            option.profileName,
            option.modelName.ifBlank { option.displayName }
        )
        val warned = if (option.capabilityKnown) {
            base
        } else {
            context.getString(R.string.editor_cloud_model_pick_unknown, base)
        }
        val isCurrent = current != null &&
            current.profileId == option.profileId &&
            current.modelId == option.modelId
        return if (isCurrent) {
            context.getString(R.string.editor_cloud_model_pick_current, warned)
        } else {
            warned
        }
    }
}
