package cn.devcxl.photosync.editor.cloud

import java.io.IOException

import android.content.Context
import android.content.SharedPreferences

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

import timber.log.Timber

/**
 * One user-defined AI image-editing prompt template.
 *
 * A template carries only a stable [id], a display [name] and the static [prompt] text. It never
 * binds a provider, model or secret.
 */
data class PromptTemplate(
    val id: String,
    val name: String,
    val prompt: String
)

/** Result of validating a template's user-visible fields. */
enum class PromptTemplateFieldError {
    NAME_REQUIRED,
    NAME_TOO_LONG,
    PROMPT_REQUIRED,
    PROMPT_TOO_LONG
}

/**
 * Non-secret store of user-created prompt templates.
 *
 * Backed by its own `SharedPreferences` file (`photosync_cloud_prompt_templates`) holding one JSON
 * document `{"schemaVersion":1,"templates":[{"id","name","prompt"}]}`. Corrupt documents are ignored
 * with an empty list; corrupt entries are skipped individually; an unknown newer schema version is
 * treated as unreadable without overwriting the stored data.
 *
 * Every method performs SharedPreferences I/O and must be called off the main thread.
 */
class PromptTemplateStore internal constructor(
    private val preferences: SharedPreferences
) {

    /** Creates a store backed by the app's private preferences. */
    constructor(context: Context) : this(
        context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    )

    /** Returns readable templates in insertion order. */
    @Synchronized
    fun loadTemplates(): List<PromptTemplate> = when (val state = readCatalogue()) {
        is CatalogueState.Readable -> state.templates
        CatalogueState.Corrupt, is CatalogueState.Unsupported -> emptyList()
    }

    /** Validates and persists [template], replacing an existing entry with the same id. */
    @Synchronized
    fun saveTemplate(template: PromptTemplate): Result<Unit> {
        val name = template.name.trim()
        val prompt = template.prompt.trim()
        val error = validateFields(name, prompt)
        if (error != null) {
            return Result.failure(IllegalArgumentException(error.name))
        }
        if (template.id.isBlank()) {
            return Result.failure(IllegalArgumentException("Template id is empty"))
        }
        val templates = when (val state = readCatalogue()) {
            is CatalogueState.Readable -> state.templates.toMutableList()
            CatalogueState.Corrupt -> mutableListOf()
            is CatalogueState.Unsupported -> return Result.failure(
                IllegalStateException("Unsupported prompt template schema version ${state.version}")
            )
        }
        val clean = PromptTemplate(id = template.id, name = name, prompt = prompt)
        val index = templates.indexOfFirst { it.id == clean.id }
        if (index >= 0) templates[index] = clean else templates.add(clean)
        return persist(templates)
    }

    /** Deletes the template with [id]; missing ids succeed without changing the store. */
    @Synchronized
    fun deleteTemplate(id: String): Result<Unit> {
        val remaining = when (val state = readCatalogue()) {
            is CatalogueState.Readable -> state.templates.filterNot { it.id == id }
            CatalogueState.Corrupt -> emptyList()
            is CatalogueState.Unsupported -> return Result.failure(
                IllegalStateException("Unsupported prompt template schema version ${state.version}")
            )
        }
        return persist(remaining)
    }

    private fun readCatalogue(): CatalogueState {
        val raw = try {
            preferences.getString(KEY_TEMPLATES, null)
        } catch (e: ClassCastException) {
            Timber.w(e, "Ignoring a prompt template catalogue with the wrong value type")
            return CatalogueState.Corrupt
        } ?: return CatalogueState.Readable(emptyList())
        val root = try {
            JSONObject(raw)
        } catch (e: JSONException) {
            Timber.w(e, "Ignoring an unreadable prompt template catalogue")
            return CatalogueState.Corrupt
        }
        if (!root.has(FIELD_SCHEMA_VERSION)) {
            Timber.w("Ignoring prompt template catalogue without a schema version")
            return CatalogueState.Corrupt
        }
        val version = root.optInt(FIELD_SCHEMA_VERSION, -1)
        if (version != SCHEMA_VERSION) {
            Timber.w("Ignoring prompt template catalogue with unsupported schema version %s", version)
            return CatalogueState.Unsupported(version)
        }
        val array = root.optJSONArray(FIELD_TEMPLATES)
        if (array == null) {
            Timber.w("Ignoring prompt template catalogue without a template array")
            return CatalogueState.Corrupt
        }
        val templates = ArrayList<PromptTemplate>(array.length())
        for (index in 0 until array.length()) {
            val json = array.optJSONObject(index) ?: continue
            val id = json.optString(FIELD_ID).trim()
            val name = json.optString(FIELD_NAME).trim()
            val prompt = json.optString(FIELD_PROMPT).trim()
            if (id.isEmpty()) continue
            if (validateFields(name, prompt) != null) continue
            templates.add(PromptTemplate(id = id, name = name, prompt = prompt))
        }
        return CatalogueState.Readable(templates)
    }

    private fun persist(templates: List<PromptTemplate>): Result<Unit> {
        val array = JSONArray()
        for (template in templates) {
            array.put(
                JSONObject()
                    .put(FIELD_ID, template.id)
                    .put(FIELD_NAME, template.name)
                    .put(FIELD_PROMPT, template.prompt)
            )
        }
        val root = JSONObject()
            .put(FIELD_SCHEMA_VERSION, SCHEMA_VERSION)
            .put(FIELD_TEMPLATES, array)
        val committed = preferences.edit().putString(KEY_TEMPLATES, root.toString()).commit()
        return if (committed) {
            Result.success(Unit)
        } else {
            Result.failure(IOException("Could not persist the prompt template catalogue"))
        }
    }

    private sealed interface CatalogueState {
        data class Readable(val templates: List<PromptTemplate>) : CatalogueState
        data object Corrupt : CatalogueState
        data class Unsupported(val version: Int) : CatalogueState
    }

    companion object {
        /** SharedPreferences file holding prompt templates. */
        const val PREFERENCES_NAME = "photosync_cloud_prompt_templates"

        /** Maximum length of a template name. */
        const val MAX_NAME_LENGTH = 60

        /** Maximum length of a template prompt. */
        const val MAX_PROMPT_LENGTH = 8000

        internal const val SCHEMA_VERSION = 1

        private const val KEY_TEMPLATES = "templates_json"
        private const val FIELD_SCHEMA_VERSION = "schemaVersion"
        private const val FIELD_TEMPLATES = "templates"
        private const val FIELD_ID = "id"
        private const val FIELD_NAME = "name"
        private const val FIELD_PROMPT = "prompt"

        /** Validates the trimmed user-visible fields, or returns null when they are valid. */
        fun validateFields(trimmedName: String, trimmedPrompt: String): PromptTemplateFieldError? = when {
            trimmedName.isEmpty() -> PromptTemplateFieldError.NAME_REQUIRED
            trimmedName.length > MAX_NAME_LENGTH -> PromptTemplateFieldError.NAME_TOO_LONG
            trimmedPrompt.isEmpty() -> PromptTemplateFieldError.PROMPT_REQUIRED
            trimmedPrompt.length > MAX_PROMPT_LENGTH -> PromptTemplateFieldError.PROMPT_TOO_LONG
            else -> null
        }
    }
}
