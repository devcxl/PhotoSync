package cn.devcxl.photosync.settings

import java.util.UUID

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher

import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import cn.devcxl.photosync.R
import cn.devcxl.photosync.databinding.ActivityPromptTemplateEditorBinding
import cn.devcxl.photosync.editor.cloud.PromptTemplate
import cn.devcxl.photosync.editor.cloud.PromptTemplateFieldError
import cn.devcxl.photosync.editor.cloud.PromptTemplateStore

/**
 * Full-screen prompt template editor for both new and existing templates. Only the name and prompt
 * body are editable; validation rejects empty or over-long input without truncating it.
 */
class PromptTemplateEditorActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPromptTemplateEditorBinding
    private lateinit var store: PromptTemplateStore
    private var templateId: String? = null
    private var loadJob: Job? = null
    private var saveJob: Job? = null
    private var deleteJob: Job? = null
    private var blockedDialog: AlertDialog? = null
    private var rendering = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPromptTemplateEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)
        store = PromptTemplateStore(this)
        templateId = intent.getStringExtra(EXTRA_TEMPLATE_ID)?.takeIf { it.isNotBlank() }
        binding.promptTemplateEditorBackButton.setOnClickListener { finish() }
        binding.promptTemplateEditorTitle.setText(
            if (templateId == null) {
                R.string.cloud_prompt_template_editor_title_new
            } else {
                R.string.cloud_prompt_template_editor_title_edit
            }
        )
        binding.promptTemplateEditorDeleteButton.isVisible = templateId != null
        bindCounters()
        binding.promptTemplateEditorSaveButton.setOnClickListener { save() }
        binding.promptTemplateEditorDeleteButton.setOnClickListener { deleteExisting() }
        if (templateId != null) loadExisting() else updateCounters()
    }

    override fun onDestroy() {
        loadJob?.cancel()
        saveJob?.cancel()
        deleteJob?.cancel()
        blockedDialog?.dismiss()
        blockedDialog = null
        super.onDestroy()
    }

    private fun bindCounters() {
        binding.promptTemplateNameInput.addTextChangedListener(object : SimpleTextWatcher() {
            override fun afterTextChanged(text: Editable?) {
                if (!rendering) updateCounters()
            }
        })
        binding.promptTemplatePromptInput.addTextChangedListener(object : SimpleTextWatcher() {
            override fun afterTextChanged(text: Editable?) {
                if (!rendering) updateCounters()
            }
        })
    }

    private fun loadExisting() {
        val id = templateId ?: return
        loadJob = lifecycleScope.launch {
            val template = withContext(Dispatchers.IO) {
                store.loadTemplates().firstOrNull { it.id == id }
            }
            if (template == null) {
                showError(getString(R.string.cloud_prompt_template_load_failed))
                return@launch
            }
            rendering = true
            binding.promptTemplateNameInput.setText(template.name)
            binding.promptTemplatePromptInput.setText(template.prompt)
            rendering = false
            updateCounters()
        }
    }

    private fun updateCounters() {
        binding.promptTemplateNameCount.text = getString(
            R.string.cloud_prompt_template_counter,
            binding.promptTemplateNameInput.text.toString().length,
            PromptTemplateStore.MAX_NAME_LENGTH
        )
        binding.promptTemplatePromptCount.text = getString(
            R.string.cloud_prompt_template_counter,
            binding.promptTemplatePromptInput.text.toString().length,
            PromptTemplateStore.MAX_PROMPT_LENGTH
        )
    }

    private fun save() {
        val name = binding.promptTemplateNameInput.text.toString().trim()
        val prompt = binding.promptTemplatePromptInput.text.toString().trim()
        val error = PromptTemplateStore.validateFields(name, prompt)
        if (error != null) {
            showError(getString(errorMessage(error)))
            return
        }
        clearError()
        val id = templateId ?: "tpl_${UUID.randomUUID()}"
        saveJob?.cancel()
        saveJob = lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) {
                store.saveTemplate(PromptTemplate(id = id, name = name, prompt = prompt))
            }
            if (saved.isFailure) {
                showError(getString(R.string.cloud_prompt_template_save_failed))
                return@launch
            }
            finish()
        }
    }

    private fun deleteExisting() {
        val id = templateId ?: return
        deleteJob?.cancel()
        deleteJob = lifecycleScope.launch {
            val references = withContext(Dispatchers.IO) {
                PromptTemplateReferences.lookup.presetsReferencing(id)
            }
            if (references.isNotEmpty()) {
                val name = binding.promptTemplateNameInput.text.toString().trim()
                showBlockedDialog(name, references)
                return@launch
            }
            val deleted = withContext(Dispatchers.IO) { store.deleteTemplate(id) }
            if (deleted.isFailure) {
                showError(getString(R.string.cloud_prompt_templates_delete_failed))
                return@launch
            }
            finish()
        }
    }

    private fun showBlockedDialog(name: String, references: List<String>) {
        blockedDialog?.dismiss()
        blockedDialog = AlertDialog.Builder(this)
            .setTitle(R.string.cloud_prompt_template_delete_blocked_title)
            .setMessage(
                getString(
                    R.string.cloud_prompt_template_delete_blocked_message,
                    name,
                    references.size,
                    references.joinToString("、")
                )
            )
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun errorMessage(error: PromptTemplateFieldError): Int = when (error) {
        PromptTemplateFieldError.NAME_REQUIRED -> R.string.cloud_prompt_template_error_name_required
        PromptTemplateFieldError.NAME_TOO_LONG -> R.string.cloud_prompt_template_error_name_too_long
        PromptTemplateFieldError.PROMPT_REQUIRED -> R.string.cloud_prompt_template_error_prompt_required
        PromptTemplateFieldError.PROMPT_TOO_LONG -> R.string.cloud_prompt_template_error_prompt_too_long
    }

    private fun showError(message: String) {
        binding.promptTemplateEditorError.text = message
        binding.promptTemplateEditorError.isVisible = true
    }

    private fun clearError() {
        binding.promptTemplateEditorError.text = ""
        binding.promptTemplateEditorError.isVisible = false
    }

    private abstract class SimpleTextWatcher : TextWatcher {
        override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = Unit
    }

    companion object {
        internal const val EXTRA_TEMPLATE_ID = "cn.devcxl.photosync.extra.PROMPT_TEMPLATE_ID"

        internal fun intentFor(context: Context, templateId: String?): Intent =
            Intent(context, PromptTemplateEditorActivity::class.java).apply {
                if (templateId != null) putExtra(EXTRA_TEMPLATE_ID, templateId)
            }
    }
}
