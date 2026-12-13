package cn.devcxl.photosync.editor.ui

import android.content.Context
import android.widget.ArrayAdapter

import androidx.appcompat.app.AlertDialog

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.cloud.CloudModelTarget

/**
 * Editor-side model picker.
 *
 * Kept in its own file so the cloud panel only forwards one intent. The list is driven by
 * [CloudModelPickerOption]: a model that cannot run the current request stays visible with its
 * reason, but is not selectable, so a task or limit mismatch is discovered before the confirmation
 * sheet instead of after a failed request.
 */
internal object CloudModelPickerDialog {

    /**
     * Shows the picker.
     *
     * @param options Every stored model with its usability for the current request.
     * @param current The model the panel currently shows, marked in the list.
     * @param onPick Applies the pick to this one submission only.
     */
    fun show(
        context: Context,
        options: List<CloudModelPickerOption>,
        current: CloudModelTarget?,
        onPick: (CloudModelTarget) -> Unit
    ) {
        if (options.isEmpty()) return
        val labels = options.map { label(context, it, current) }
        val adapter = object : ArrayAdapter<String>(
            context,
            android.R.layout.simple_list_item_1,
            labels
        ) {
            override fun areAllItemsEnabled(): Boolean = false

            /** A model that cannot run this request is listed but not selectable. */
            override fun isEnabled(position: Int): Boolean = options[position].enabled
        }
        AlertDialog.Builder(context)
            .setTitle(R.string.editor_cloud_model_pick_title)
            .setAdapter(adapter) { _, which ->
                options[which].takeIf { it.enabled }?.let { onPick(it.target) }
            }
            .setNegativeButton(R.string.editor_cloud_confirm_cancel, null)
            .show()
    }

    /**
     * One row label: provider, model, the current marker and the reason it is not usable.
     *
     * @param option Row state; [CloudModelPickerOption.statusRes] wins over the capability warning.
     */
    internal fun label(
        context: Context,
        option: CloudModelPickerOption,
        current: CloudModelTarget?
    ): String {
        val target = option.target
        var text = context.getString(
            R.string.editor_cloud_model_pick_item,
            target.profileName,
            target.modelName.ifBlank { target.displayName }
        )
        if (option.recommended) {
            text = context.getString(R.string.editor_cloud_model_pick_recommended, text)
        }
        option.statusRes?.let { status ->
            text = context.getString(
                R.string.editor_cloud_model_pick_status,
                text,
                context.getString(status)
            )
        }
        if (!option.target.capabilityKnown && option.statusRes == null) {
            text = context.getString(R.string.editor_cloud_model_pick_unknown, text)
        }
        val isCurrent = current != null &&
            current.profileId == target.profileId &&
            current.modelId == target.modelId
        return if (isCurrent) {
            context.getString(R.string.editor_cloud_model_pick_current, text)
        } else {
            text
        }
    }
}
