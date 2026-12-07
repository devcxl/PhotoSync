package cn.devcxl.photosync.activity

import android.content.Context
import android.view.LayoutInflater
import android.widget.LinearLayout
import android.widget.TextView

import androidx.core.view.isVisible

import cn.devcxl.photosync.R
import cn.devcxl.photosync.databinding.ItemCloudModelBinding
import cn.devcxl.photosync.editor.cloud.CloudMaskMode
import cn.devcxl.photosync.editor.cloud.CloudModel
import cn.devcxl.photosync.editor.cloud.CloudModelTask
import cn.devcxl.photosync.editor.cloud.CloudProviderProfile

/**
 * Renders the model list of the selected provider profile.
 *
 * One row per model, each carrying its **own** capability summary: the provider brand never stands in
 * for what a model can do. A model without a declared capability is still listed, marked as unknown,
 * and is never offered as an automatic candidate by the editor.
 *
 * The binder owns no state: the activity reloads the store and re-renders after every action.
 */
internal class CloudModelSettingsBinder(
    private val context: Context,
    val list: LinearLayout,
    val emptyText: TextView
) {

    /** True when a model can be added: a draft profile must be saved first. */
    var canAddModels: Boolean = false
        private set

    /**
     * Rebuilds the list.
     *
     * @param profile Profile that owns the models; `null` while a draft is being created.
     * @param models Models of [profile], normally [cn.devcxl.photosync.editor.cloud.CloudModelCatalog.modelsOf].
     * @param activeModelId Persisted default model id.
     * @param onActivate Makes a model the persisted default.
     * @param onEdit Opens the model dialog for an existing entry.
     * @param onDelete Removes one entry.
     */
    fun render(
        profile: CloudProviderProfile?,
        models: List<CloudModel>,
        activeModelId: String?,
        onActivate: (String) -> Unit,
        onEdit: (CloudModel) -> Unit,
        onDelete: (CloudModel) -> Unit
    ) {
        canAddModels = profile != null
        list.removeAllViews()
        emptyText.isVisible = models.isEmpty()
        if (profile == null) return
        val inflater = LayoutInflater.from(context)
        for (model in models) {
            val row = ItemCloudModelBinding.inflate(inflater, list, true)
            row.cloudModelName.text = model.displayName
            row.cloudModelCapabilitySummary.text = summaryOf(model)
            val isActive = model.modelId == activeModelId
            row.cloudModelActiveBadge.isVisible = isActive
            row.cloudModelDefaultButton.isVisible = !isActive
            row.cloudModelDefaultButton.setOnClickListener { onActivate(model.modelId) }
            row.cloudModelEditTarget.setOnClickListener { onEdit(model) }
            row.cloudModelDeleteButton.setOnClickListener { onDelete(model) }
            row.root.setOnClickListener { onEdit(model) }
        }
    }

    /** Localized capability lines of one model, or the explicit unknown marker. */
    fun summaryOf(model: CloudModel): String {
        val capability = model.capability
            ?: return context.getString(R.string.cloud_model_capability_unknown)
        val lines = mutableListOf(
            context.getString(
                R.string.cloud_model_capability_summary,
                taskLabels(capability.tasks),
                maskLabel(capability.maskMode),
                capability.maxLongEdgePx?.let {
                    context.getString(R.string.cloud_model_limit_edge, it)
                } ?: context.getString(R.string.cloud_model_limit_none)
            ),
            context.getString(
                R.string.cloud_model_capability_io,
                capability.inputFormats.sorted().joinToString(IO_JOIN),
                capability.outputFormats.sorted().joinToString(IO_JOIN),
                capability.maxUploadBytes?.let {
                    context.getString(R.string.cloud_model_limit_bytes, it)
                } ?: context.getString(R.string.cloud_model_limit_none)
            )
        )
        if (capability.supportsTransparentOutput) {
            lines += context.getString(R.string.cloud_model_capability_transparent)
        }
        if (capability.safetyRequirement.isNotBlank()) {
            lines += context.getString(
                R.string.cloud_model_capability_safety,
                capability.safetyRequirement
            )
        }
        if (capability.workflowRequirement.isNotBlank()) {
            lines += context.getString(
                R.string.cloud_model_capability_workflow,
                capability.workflowRequirement
            )
        }
        return lines.joinToString("\n")
    }

    private fun taskLabels(tasks: Set<CloudModelTask>): String {
        if (tasks.isEmpty()) return context.getString(R.string.cloud_model_task_none)
        return tasks.sortedBy { it.ordinal }.joinToString(context.getString(R.string.cloud_model_join)) {
            context.getString(
                when (it) {
                    CloudModelTask.WHOLE_IMAGE_EDIT -> R.string.cloud_model_task_whole
                    CloudModelTask.PAINTED_MASK_EDIT -> R.string.cloud_model_task_painted
                    CloudModelTask.BACKGROUND_REPLACE -> R.string.cloud_model_task_background
                    CloudModelTask.LAYER_DECOMPOSITION -> R.string.cloud_model_task_split
                }
            )
        }
    }

    private fun maskLabel(mode: CloudMaskMode): String = context.getString(
        when (mode) {
            CloudMaskMode.HARD -> R.string.cloud_model_mask_hard
            CloudMaskMode.SOFT -> R.string.cloud_model_mask_soft
            CloudMaskMode.NONE -> R.string.cloud_model_mask_none
        }
    )

    private companion object {
        /** Joins the MIME lists inside one line; MIME types contain no comma. */
        const val IO_JOIN = ", "
    }
}
