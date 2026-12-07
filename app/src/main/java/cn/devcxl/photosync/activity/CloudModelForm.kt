package cn.devcxl.photosync.activity

import cn.devcxl.photosync.editor.cloud.CloudMaskMode
import cn.devcxl.photosync.editor.cloud.CloudModel
import cn.devcxl.photosync.editor.cloud.CloudModelCapability
import cn.devcxl.photosync.editor.cloud.CloudModelTask
import cn.devcxl.photosync.editor.cloud.CloudProviderKind
import cn.devcxl.photosync.editor.cloud.DEFAULT_MODEL_FORMATS

/**
 * Raw values of the model editor dialog.
 *
 * Numeric limits stay strings until validation: a half-typed `2k` must produce a field error, not an
 * exception. A blank limit means "not declared", which is different from `0`.
 */
internal data class CloudModelFormValues(
    val modelId: String,
    val displayName: String,
    val modelName: String,
    val capabilityUnknown: Boolean,
    val supportsWholeImage: Boolean,
    val supportsPaintedMask: Boolean,
    val supportsBackgroundReplace: Boolean,
    val supportsLayerSplit: Boolean,
    val maskMode: CloudMaskMode,
    val maxLongEdgePx: String,
    val maxUploadBytes: String,
    val maxLayerImages: String,
    val inputFormats: String,
    val outputFormats: String,
    val supportsTransparentOutput: Boolean,
    val safetyRequirement: String,
    val workflowRequirement: String
)

/** Why the model dialog cannot be submitted. The activity maps these to localized text. */
internal enum class CloudModelFormError {
    NAME_REQUIRED,
    MODEL_ID_REQUIRED,
    TASKS_REQUIRED,
    LONG_EDGE_INVALID,
    UPLOAD_BYTES_INVALID,
    MAX_LAYERS_INVALID
}

/**
 * Mapping between one [CloudModel] and the dialog values.
 *
 * Pure so the capability contract of a model can be tested without inflating a dialog: the sheet is
 * only a view over these values.
 */
internal object CloudModelForm {

    /** Values of an empty dialog, or of [model] when editing. */
    fun valuesOf(
        model: CloudModel?,
        kind: CloudProviderKind? = null
    ): CloudModelFormValues = CloudModelFormValues(
        modelId = model?.modelId.orEmpty(),
        displayName = model?.displayName.orEmpty(),
        modelName = model?.modelName.orEmpty(),
        capabilityUnknown = model?.let { !it.capabilityKnown } ?: false,
        supportsWholeImage = model?.capability?.supports(CloudModelTask.WHOLE_IMAGE_EDIT) ?: true,
        supportsPaintedMask = model?.capability?.supports(CloudModelTask.PAINTED_MASK_EDIT) ?: true,
        supportsBackgroundReplace =
        model?.capability?.supports(CloudModelTask.BACKGROUND_REPLACE) ?: true,
        supportsLayerSplit =
        model?.capability?.supports(CloudModelTask.LAYER_DECOMPOSITION) ?: false,
        maskMode = model?.capability?.maskMode ?: defaultMaskMode(kind),
        maxLongEdgePx = model?.capability?.maxLongEdgePx?.toString().orEmpty(),
        maxUploadBytes = model?.capability?.maxUploadBytes?.toString().orEmpty(),
        maxLayerImages = model?.capability?.maxLayerImages?.toString().orEmpty(),
        inputFormats = model?.capability?.inputFormats.orEmpty().sorted().joinToString(", "),
        outputFormats = model?.capability?.outputFormats.orEmpty().sorted().joinToString(", "),
        supportsTransparentOutput = model?.capability?.supportsTransparentOutput ?: false,
        safetyRequirement = model?.capability?.safetyRequirement.orEmpty(),
        workflowRequirement = model?.capability?.workflowRequirement.orEmpty()
    )

    /** Mask semantics a brand-new entry of [kind] may honestly claim. */
    private fun defaultMaskMode(kind: CloudProviderKind?): CloudMaskMode =
        if (kind == CloudProviderKind.ARK) CloudMaskMode.SOFT else CloudMaskMode.HARD

    /** Builds the persistable model; [CloudModelFormValues.capabilityUnknown] keeps it undeclared. */
    fun toModel(values: CloudModelFormValues): CloudModel = CloudModel(
        modelId = values.modelId,
        displayName = values.displayName.trim(),
        modelName = values.modelName.trim(),
        capability = if (values.capabilityUnknown) {
            null
        } else {
            CloudModelCapability(
                tasks = declaredTasks(values),
                maskMode = values.maskMode,
                maxLongEdgePx = values.maxLongEdgePx.trim().toIntOrNull(),
                maxUploadBytes = values.maxUploadBytes.trim().toLongOrNull(),
                // A layer cap only describes the native decomposition request; without that task it
                // would be a number no request ever reads.
                maxLayerImages = values.maxLayerImages
                    .takeIf { values.supportsLayerSplit }
                    ?.trim()
                    ?.toIntOrNull(),
                inputFormats = formatsOf(values.inputFormats),
                outputFormats = formatsOf(values.outputFormats),
                supportsTransparentOutput = values.supportsTransparentOutput,
                safetyRequirement = values.safetyRequirement.trim(),
                workflowRequirement = values.workflowRequirement.trim()
            )
        }
    )

    /**
     * Returns the first blocking problem, or `null` when the dialog can be submitted.
     *
     * @param kind Provider family; workflow-only providers carry no model identifier.
     */
    fun validate(values: CloudModelFormValues, kind: CloudProviderKind): CloudModelFormError? =
        when {
            values.displayName.isBlank() -> CloudModelFormError.NAME_REQUIRED
            values.modelName.isBlank() && kind != CloudProviderKind.COMFY_UI ->
                CloudModelFormError.MODEL_ID_REQUIRED
            !values.capabilityUnknown && declaredTasks(values).isEmpty() ->
                CloudModelFormError.TASKS_REQUIRED
            values.maxLongEdgePx.isNotBlank() && values.maxLongEdgePx.trim().toIntOrNull() == null ->
                CloudModelFormError.LONG_EDGE_INVALID
            values.maxUploadBytes.isNotBlank() &&
                values.maxUploadBytes.trim().toLongOrNull() == null ->
                CloudModelFormError.UPLOAD_BYTES_INVALID
            // Only a declared split request reads this field, so a leftover value on a model without
            // the split task is dropped instead of blocking the save.
            !values.capabilityUnknown && values.supportsLayerSplit &&
                values.maxLayerImages.isNotBlank() &&
                (values.maxLayerImages.trim().toIntOrNull() ?: 0) <= 0 ->
                CloudModelFormError.MAX_LAYERS_INVALID
            else -> null
        }

    private fun declaredTasks(values: CloudModelFormValues): Set<CloudModelTask> {
        val tasks = mutableSetOf<CloudModelTask>()
        if (values.supportsWholeImage) tasks += CloudModelTask.WHOLE_IMAGE_EDIT
        if (values.supportsPaintedMask) tasks += CloudModelTask.PAINTED_MASK_EDIT
        if (values.supportsBackgroundReplace) tasks += CloudModelTask.BACKGROUND_REPLACE
        if (values.supportsLayerSplit) tasks += CloudModelTask.LAYER_DECOMPOSITION
        return tasks
    }

    private fun formatsOf(raw: String): Set<String> {
        val formats = raw.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        return formats.ifEmpty { DEFAULT_MODEL_FORMATS }
    }
}
