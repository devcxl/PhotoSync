package cn.devcxl.photosync.settings

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.widget.Toast

import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import cn.devcxl.photosync.R
import cn.devcxl.photosync.databinding.ActivityPromptTemplateLibraryBinding
import cn.devcxl.photosync.databinding.ItemPromptTemplateBinding
import cn.devcxl.photosync.editor.cloud.PromptTemplate
import cn.devcxl.photosync.editor.cloud.PromptTemplateStore

/**
 * Full-screen prompt template library: lists user templates, opens the editor, and blocks deleting
 * a template that is still referenced by a preset.
 */
class PromptTemplateLibraryActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPromptTemplateLibraryBinding
    private lateinit var store: PromptTemplateStore
    private var loadJob: Job? = null
    private var deleteJob: Job? = null
    private var blockedDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPromptTemplateLibraryBinding.inflate(layoutInflater)
        setContentView(binding.root)
        store = PromptTemplateStore(this)
        binding.promptTemplateBackButton.setOnClickListener { finish() }
        binding.promptTemplateNewButton.setOnClickListener {
            startActivity(PromptTemplateEditorActivity.intentFor(this, null))
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onDestroy() {
        loadJob?.cancel()
        deleteJob?.cancel()
        blockedDialog?.dismiss()
        blockedDialog = null
        super.onDestroy()
    }

    private fun refresh() {
        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            val entries = withContext(Dispatchers.IO) {
                store.loadTemplates().map { template ->
                    TemplateEntry(template, PromptTemplateReferences.lookup.presetsReferencing(template.id))
                }
            }
            render(entries)
        }
    }

    private fun render(entries: List<TemplateEntry>) {
        binding.promptTemplateEmptyState.isVisible = entries.isEmpty()
        binding.promptTemplateList.removeAllViews()
        val inflater = LayoutInflater.from(this)
        for (entry in entries) {
            val row = ItemPromptTemplateBinding.inflate(inflater, binding.promptTemplateList, true)
            val template = entry.template
            row.promptTemplateName.text = template.name
            row.promptTemplatePrompt.text = template.prompt
            row.promptTemplateReferencedBadge.isVisible = entry.referencingPresets.isNotEmpty()
            row.root.setOnClickListener {
                startActivity(PromptTemplateEditorActivity.intentFor(this, template.id))
            }
            row.promptTemplateDeleteButton.setOnClickListener {
                requestDelete(template, entry.referencingPresets)
            }
        }
    }

    private fun requestDelete(template: PromptTemplate, knownReferences: List<String>) {
        deleteJob?.cancel()
        deleteJob = lifecycleScope.launch {
            val references = if (knownReferences.isNotEmpty()) {
                knownReferences
            } else {
                withContext(Dispatchers.IO) {
                    PromptTemplateReferences.lookup.presetsReferencing(template.id)
                }
            }
            if (references.isNotEmpty()) {
                showBlockedDialog(template, references)
                return@launch
            }
            val deleted = withContext(Dispatchers.IO) { store.deleteTemplate(template.id) }
            if (deleted.isFailure) {
                Toast.makeText(
                    this@PromptTemplateLibraryActivity,
                    R.string.cloud_prompt_templates_delete_failed,
                    Toast.LENGTH_SHORT
                ).show()
            }
            refresh()
        }
    }

    private fun showBlockedDialog(template: PromptTemplate, references: List<String>) {
        blockedDialog?.dismiss()
        blockedDialog = AlertDialog.Builder(this)
            .setTitle(R.string.cloud_prompt_template_delete_blocked_title)
            .setMessage(
                getString(
                    R.string.cloud_prompt_template_delete_blocked_message,
                    template.name,
                    references.size,
                    references.joinToString("、")
                )
            )
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private data class TemplateEntry(
        val template: PromptTemplate,
        val referencingPresets: List<String>
    )

    companion object {
        internal fun intentFor(context: Context): Intent =
            Intent(context, PromptTemplateLibraryActivity::class.java)
    }
}
