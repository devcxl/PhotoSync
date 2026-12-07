package cn.devcxl.photosync.activity

import android.content.Context
import android.content.DialogInterface
import android.view.LayoutInflater
import android.view.View
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView

import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible

import cn.devcxl.photosync.R
import cn.devcxl.photosync.editor.cloud.CloudMaskMode
import cn.devcxl.photosync.editor.cloud.CloudModel
import cn.devcxl.photosync.editor.cloud.CloudProviderKind

/**
 * Add/edit dialog of one model entry.
 *
 * The dialog only collects [CloudModelFormValues] and reports validation errors in place; it never
 * persists anything. The activity owns the store write so the settings page stays reloadable.
 */
internal class CloudModelEditorDialog(
    private val context: Context,
    private val kind: CloudProviderKind,
    private val onSave: (CloudModel) -> Unit
) {

    /**
     * Shows the dialog for [values].
     *
     * @param isNew True when the entry does not exist yet, so the title reads "add".
     */
    fun show(values: CloudModelFormValues, isNew: Boolean) {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_cloud_model, null)
        val fields = Fields(view)
        fields.bind(values)
        fields.bindCapabilityEnablement()
        val dialog = AlertDialog.Builder(context)
            .setTitle(
                if (isNew) {
                    R.string.cloud_model_dialog_add_title
                } else {
                    R.string.cloud_model_dialog_edit_title
                }
            )
            .setView(view)
            .setPositiveButton(R.string.cloud_model_save, null)
            .setNegativeButton(R.string.dialog_cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val submitted = fields.read()
                val error = CloudModelForm.validate(submitted, kind)
                if (error == null) {
                    onSave(CloudModelForm.toModel(submitted))
                    dialog.dismiss()
                } else {
                    fields.showError(error)
                }
            }
        }
        dialog.show()
    }

    /** Every widget of `dialog_cloud_model.xml`, read and written in one place. */
    private class Fields(private val root: View) {
        private val displayName: EditText = root.findViewById(R.id.cloudModelDisplayNameInput)
        private val modelName: EditText = root.findViewById(R.id.cloudModelNameInput)
        private val unknown: CheckBox = root.findViewById(R.id.cloudModelUnknownCheck)
        private val whole: CheckBox = root.findViewById(R.id.cloudModelTaskWholeCheck)
        private val painted: CheckBox = root.findViewById(R.id.cloudModelTaskPaintedCheck)
        private val background: CheckBox = root.findViewById(R.id.cloudModelTaskBackgroundCheck)
        private val split: CheckBox = root.findViewById(R.id.cloudModelTaskSplitCheck)
        private val maskSpinner: Spinner = root.findViewById(R.id.cloudModelMaskSpinner)
        private val maxEdge: EditText = root.findViewById(R.id.cloudModelMaxEdgeInput)
        private val maxBytes: EditText = root.findViewById(R.id.cloudModelMaxBytesInput)
        private val maxLayers: EditText = root.findViewById(R.id.cloudModelMaxLayersInput)
        private val inputFormats: EditText = root.findViewById(R.id.cloudModelInputFormatsInput)
        private val outputFormats: EditText = root.findViewById(R.id.cloudModelOutputFormatsInput)
        private val transparent: CheckBox = root.findViewById(R.id.cloudModelTransparentCheck)
        private val safety: EditText = root.findViewById(R.id.cloudModelSafetyInput)
        private val workflow: EditText = root.findViewById(R.id.cloudModelWorkflowInput)
        private val error: TextView = root.findViewById(R.id.cloudModelDialogError)
        private var modelId: String = ""

        fun bind(values: CloudModelFormValues) {
            modelId = values.modelId
            displayName.setText(values.displayName)
            modelName.setText(values.modelName)
            unknown.isChecked = values.capabilityUnknown
            whole.isChecked = values.supportsWholeImage
            painted.isChecked = values.supportsPaintedMask
            background.isChecked = values.supportsBackgroundReplace
            split.isChecked = values.supportsLayerSplit
            val adapter = ArrayAdapter.createFromResource(
                root.context,
                R.array.cloud_model_mask_modes,
                android.R.layout.simple_spinner_item
            )
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            maskSpinner.adapter = adapter
            maskSpinner.setSelection(values.maskMode.ordinal.coerceIn(0, CloudMaskMode.entries.size - 1))
            maxEdge.setText(values.maxLongEdgePx)
            maxBytes.setText(values.maxUploadBytes)
            maxLayers.setText(values.maxLayerImages)
            inputFormats.setText(values.inputFormats)
            outputFormats.setText(values.outputFormats)
            transparent.isChecked = values.supportsTransparentOutput
            safety.setText(values.safetyRequirement)
            workflow.setText(values.workflowRequirement)
            error.isVisible = false
        }

        /** An undeclared capability has no fields to fill, so they are visibly disabled. */
        fun bindCapabilityEnablement() {
            val editable = !unknown.isChecked
            listOf(whole, painted, background, split, maskSpinner, maxEdge, maxBytes, maxLayers, inputFormats,
                outputFormats, transparent, safety, workflow).forEach { view ->
                view.isEnabled = editable
                view.alpha = if (editable) 1.0f else 0.4f
            }
            // The layer cap only exists for a model that may decompose: showing it otherwise invites
            // the user to declare a number no split request would ever send.
            maxLayers.isVisible = editable && split.isChecked
            unknown.setOnCheckedChangeListener { _, _ -> bindCapabilityEnablement() }
            split.setOnCheckedChangeListener { _, _ -> bindCapabilityEnablement() }
        }

        fun read(): CloudModelFormValues = CloudModelFormValues(
            modelId = modelId,
            displayName = displayName.text.toString(),
            modelName = modelName.text.toString(),
            capabilityUnknown = unknown.isChecked,
            supportsWholeImage = whole.isChecked,
            supportsPaintedMask = painted.isChecked,
            supportsBackgroundReplace = background.isChecked,
            supportsLayerSplit = split.isChecked,
            maskMode = CloudMaskMode.entries[
                maskSpinner.selectedItemPosition.coerceIn(0, CloudMaskMode.entries.size - 1)
            ],
            maxLongEdgePx = maxEdge.text.toString(),
            maxUploadBytes = maxBytes.text.toString(),
            maxLayerImages = maxLayers.text.toString(),
            inputFormats = inputFormats.text.toString(),
            outputFormats = outputFormats.text.toString(),
            supportsTransparentOutput = transparent.isChecked,
            safetyRequirement = safety.text.toString(),
            workflowRequirement = workflow.text.toString()
        )

        fun showError(failure: CloudModelFormError) {
            error.text = root.context.getString(
                when (failure) {
                    CloudModelFormError.NAME_REQUIRED -> R.string.cloud_model_validation_name
                    CloudModelFormError.MODEL_ID_REQUIRED -> R.string.cloud_model_validation_model_id
                    CloudModelFormError.TASKS_REQUIRED -> R.string.cloud_model_validation_tasks
                    CloudModelFormError.LONG_EDGE_INVALID -> R.string.cloud_model_validation_max_edge
                    CloudModelFormError.UPLOAD_BYTES_INVALID ->
                        R.string.cloud_model_validation_max_bytes
                    CloudModelFormError.MAX_LAYERS_INVALID ->
                        R.string.cloud_model_validation_max_layers
                }
            )
            error.isVisible = true
        }
    }
}
