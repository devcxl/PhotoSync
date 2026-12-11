package cn.devcxl.photosync.editor.cloud

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

import timber.log.Timber

/**
 * JSON codec of the model list stored inside one provider profile.
 *
 * Kept apart from [CloudProviderConfigStore] so the wire format of models and capabilities can be
 * tested without SharedPreferences or the Keystore. Unknown enum values and malformed capability
 * objects degrade to "capability unknown" instead of dropping the user's model entry.
 */
internal object CloudModelConfigCodec {

    /** Profile field holding the model list. */
    const val FIELD_MODELS = "models"

    /** Profile field holding the default model id. */
    const val FIELD_ACTIVE_MODEL = "activeModelId"

    private const val FIELD_MODEL_ID = "modelId"
    private const val FIELD_DISPLAY_NAME = "displayName"
    private const val FIELD_MODEL_NAME = "modelName"
    private const val FIELD_CAPABILITY = "capability"
    private const val FIELD_TASKS = "tasks"
    private const val FIELD_MASK_MODE = "maskMode"
    private const val FIELD_MAX_LONG_EDGE = "maxLongEdgePx"
    private const val FIELD_MAX_UPLOAD_BYTES = "maxUploadBytes"
    private const val FIELD_INPUT_FORMATS = "inputFormats"
    private const val FIELD_OUTPUT_FORMATS = "outputFormats"
    private const val FIELD_TRANSPARENT = "supportsTransparentOutput"
    private const val FIELD_SAFETY = "safetyRequirement"
    private const val FIELD_WORKFLOW = "workflowRequirement"
    private const val FIELD_MAX_LAYER_IMAGES = "maxLayerImages"

    /** Encodes [models] as the profile's `models` array. */
    fun encode(models: List<CloudModel>): JSONArray {
        val array = JSONArray()
        for (model in models) array.put(encodeModel(model))
        return array
    }

    /** Reads the `models` array of [profileJson]; an absent array yields an empty list. */
    fun decode(profileJson: JSONObject): List<CloudModel> {
        val array = profileJson.optJSONArray(FIELD_MODELS) ?: return emptyList()
        val models = ArrayList<CloudModel>(array.length())
        for (index in 0 until array.length()) {
            val json = array.optJSONObject(index) ?: continue
            decodeModel(json)?.let(models::add)
        }
        return models
    }

    private fun encodeModel(model: CloudModel): JSONObject = JSONObject()
        .put(FIELD_MODEL_ID, model.modelId)
        .put(FIELD_DISPLAY_NAME, model.displayName)
        .put(FIELD_MODEL_NAME, model.modelName)
        .apply { encodeCapability(model.capability)?.let { put(FIELD_CAPABILITY, it) } }

    private fun encodeCapability(capability: CloudModelCapability?): JSONObject? {
        if (capability == null) return null
        val tasks = JSONArray()
        for (task in capability.tasks) tasks.put(task.name)
        return JSONObject()
            .put(FIELD_TASKS, tasks)
            .put(FIELD_MASK_MODE, capability.maskMode.name)
            .put(FIELD_MAX_LONG_EDGE, capability.maxLongEdgePx ?: JSONObject.NULL)
            .put(FIELD_MAX_UPLOAD_BYTES, capability.maxUploadBytes ?: JSONObject.NULL)
            .put(FIELD_INPUT_FORMATS, JSONArray(capability.inputFormats.sorted()))
            .put(FIELD_OUTPUT_FORMATS, JSONArray(capability.outputFormats.sorted()))
            .put(FIELD_TRANSPARENT, capability.supportsTransparentOutput)
            .put(FIELD_SAFETY, capability.safetyRequirement)
            .put(FIELD_WORKFLOW, capability.workflowRequirement)
            .put(FIELD_MAX_LAYER_IMAGES, capability.maxLayerImages ?: JSONObject.NULL)
    }

    private fun decodeModel(json: JSONObject): CloudModel? {
        val modelId = json.optString(FIELD_MODEL_ID)
        val displayName = json.optString(FIELD_DISPLAY_NAME)
        if (modelId.isBlank() || displayName.isBlank()) {
            Timber.w("Skipping an incomplete BYOK model entry")
            return null
        }
        return CloudModel(
            modelId = modelId,
            displayName = displayName,
            modelName = json.optString(FIELD_MODEL_NAME),
            capability = decodeCapability(json.optJSONObject(FIELD_CAPABILITY))
        )
    }

    private fun decodeCapability(json: JSONObject?): CloudModelCapability? {
        if (json == null) return null
        return try {
            CloudModelCapability(
                tasks = decodeTasks(json.optJSONArray(FIELD_TASKS)),
                maskMode = CloudMaskMode.valueOf(json.optString(FIELD_MASK_MODE)),
                maxLongEdgePx = json.optInt(FIELD_MAX_LONG_EDGE, 0).takeIf { it > 0 },
                maxUploadBytes = json.optLong(FIELD_MAX_UPLOAD_BYTES, 0L).takeIf { it > 0L },
                inputFormats = decodeFormats(json.optJSONArray(FIELD_INPUT_FORMATS)),
                outputFormats = decodeFormats(json.optJSONArray(FIELD_OUTPUT_FORMATS)),
                supportsTransparentOutput = json.optBoolean(FIELD_TRANSPARENT, false),
                safetyRequirement = json.optString(FIELD_SAFETY),
                workflowRequirement = json.optString(FIELD_WORKFLOW),
                // Absent for every model stored before the field existed, which keeps the option
                // out of the request instead of inventing a cap.
                maxLayerImages = json.optInt(FIELD_MAX_LAYER_IMAGES, 0).takeIf { it > 0 }
            )
        } catch (e: IllegalArgumentException) {
            // A capability written by a newer build must not hide the user's model entry.
            Timber.w("Reading a BYOK model capability with an unknown value as unknown")
            null
        } catch (e: JSONException) {
            Timber.w("Reading an unreadable BYOK model capability as unknown")
            null
        }
    }

    private fun decodeTasks(array: JSONArray?): Set<CloudModelTask> {
        if (array == null) return emptySet()
        val tasks = mutableSetOf<CloudModelTask>()
        for (index in 0 until array.length()) {
            val name = array.optString(index)
            val task = CloudModelTask.entries.firstOrNull { it.name == name }
            if (task == null) {
                Timber.w("Ignoring an unknown BYOK model task")
            } else {
                tasks += task
            }
        }
        return tasks
    }

    private fun decodeFormats(array: JSONArray?): Set<String> {
        if (array == null) return DEFAULT_MODEL_FORMATS
        val formats = mutableSetOf<String>()
        for (index in 0 until array.length()) {
            val value = array.optString(index).trim()
            if (value.isNotEmpty()) formats += value
        }
        return formats.ifEmpty { DEFAULT_MODEL_FORMATS }
    }
}
