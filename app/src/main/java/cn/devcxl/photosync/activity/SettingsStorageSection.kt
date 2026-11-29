package cn.devcxl.photosync.activity

import android.view.View
import android.widget.Toast

import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import cn.devcxl.photosync.R
import cn.devcxl.photosync.data.StorageCategory
import cn.devcxl.photosync.data.StorageUsageReporter
import cn.devcxl.photosync.data.StorageUsageSnapshot
import cn.devcxl.photosync.databinding.SettingsGroupStorageBinding

/**
 * "Storage and cache" page: live usage of the five managed folders plus their cleanup actions.
 *
 * The binding is narrowed to this group, so the page can only touch the five category rows and the
 * two clear buttons it inflated (ADR 0014 decision 4). Measurements run on [ioDispatcher]; the
 * LUT and sky library dialogs moved to the pages that list the assets, so enumerating a store can
 * never happen here.
 *
 * Cleanup never touches the `Room` database; the confirmation copy states exactly which files and
 * which edit effects are affected before anything is deleted.
 */
internal class SettingsStorageSection(
    private val activity: AppCompatActivity,
    private val binding: SettingsGroupStorageBinding,
    private val reporter: StorageUsageReporter = StorageUsageReporter(activity.filesDir, activity.cacheDir),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val scope: CoroutineScope = activity.lifecycleScope
) : SettingsSection {

    private var measurement: Job? = null

    init {
        bindClearButton(binding.settingsStorageModelsClearButton, StorageCategory.MODELS)
        bindClearButton(binding.settingsStorageAiEditsClearButton, StorageCategory.AI_EDITS)
        bindClearButton(binding.settingsStoragePreviewCacheClearButton, StorageCategory.PREVIEW_CACHE)
        bindClearButton(binding.settingsStorageLutClearButton, StorageCategory.LUTS)
        bindClearButton(binding.settingsStorageSkyClearButton, StorageCategory.SKY)
        binding.settingsStorageClearAllButton.setOnClickListener { confirmClearAll() }
    }

    /** Re-measures every category and repaints the group; a newer resume supersedes the last run. */
    override fun refresh() {
        measurement?.cancel()
        measurement = scope.launch {
            val measured = withContext(ioDispatcher) { reporter.snapshot() }
            render(measured)
        }
    }

    /** Cancels the pending measurement so no repaint can land after the page is gone. */
    override fun release() {
        measurement?.cancel()
        measurement = null
    }

    private fun render(measured: StorageUsageSnapshot) {
        binding.settingsStorageModelsValue.text =
            StorageUsageReporter.formatBytes(measured.bytes(StorageCategory.MODELS))
        binding.settingsStorageAiEditsValue.text =
            StorageUsageReporter.formatBytes(measured.bytes(StorageCategory.AI_EDITS))
        binding.settingsStoragePreviewCacheValue.text =
            StorageUsageReporter.formatBytes(measured.bytes(StorageCategory.PREVIEW_CACHE))
        binding.settingsStorageLutValue.text = StorageUsageReporter.formatBytes(measured.bytes(StorageCategory.LUTS))
        binding.settingsStorageSkyValue.text = StorageUsageReporter.formatBytes(measured.bytes(StorageCategory.SKY))
        binding.settingsStorageTotalValue.text = StorageUsageReporter.formatBytes(measured.totalBytes)

        setClearEnabled(binding.settingsStorageModelsClearButton, measured.bytes(StorageCategory.MODELS))
        setClearEnabled(binding.settingsStorageAiEditsClearButton, measured.bytes(StorageCategory.AI_EDITS))
        setClearEnabled(
            binding.settingsStoragePreviewCacheClearButton,
            measured.bytes(StorageCategory.PREVIEW_CACHE)
        )
        setClearEnabled(binding.settingsStorageLutClearButton, measured.bytes(StorageCategory.LUTS))
        setClearEnabled(binding.settingsStorageSkyClearButton, measured.bytes(StorageCategory.SKY))
        binding.settingsStorageClearAllButton.isEnabled = measured.totalBytes > 0L
    }

    private fun setClearEnabled(view: View, bytes: Long) {
        view.isEnabled = bytes > 0L
        view.alpha = if (bytes > 0L) 1.0f else 0.45f
    }

    private fun bindClearButton(view: View, category: StorageCategory) {
        view.setOnClickListener { confirmClear(category) }
    }

    private fun confirmClear(category: StorageCategory) {
        val title = when (category) {
            StorageCategory.MODELS -> R.string.settings_storage_clear_models_title
            StorageCategory.AI_EDITS -> R.string.settings_storage_clear_ai_edits_title
            StorageCategory.PREVIEW_CACHE -> R.string.settings_storage_clear_preview_title
            StorageCategory.LUTS -> R.string.settings_storage_clear_lut_title
            StorageCategory.SKY -> R.string.settings_storage_clear_sky_title
        }
        val message = when (category) {
            StorageCategory.MODELS -> R.string.settings_storage_clear_models_message
            StorageCategory.AI_EDITS -> R.string.settings_storage_clear_ai_edits_message
            StorageCategory.PREVIEW_CACHE -> R.string.settings_storage_clear_preview_message
            StorageCategory.LUTS -> R.string.settings_storage_clear_lut_message
            StorageCategory.SKY -> R.string.settings_storage_clear_sky_message
        }
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(R.string.settings_dialog_confirm) { _, _ -> clear(category) }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun confirmClearAll() {
        AlertDialog.Builder(activity)
            .setTitle(R.string.settings_storage_clear_all_title)
            .setMessage(R.string.settings_storage_clear_all_message)
            .setPositiveButton(R.string.settings_dialog_confirm) { _, _ -> clearAll() }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun clear(category: StorageCategory) {
        scope.launch {
            val freed = withContext(ioDispatcher) { reporter.clear(category) }
            toast(activity.getString(R.string.settings_storage_cleared, StorageUsageReporter.formatBytes(freed)))
            refresh()
        }
    }

    private fun clearAll() {
        scope.launch {
            val freed = withContext(ioDispatcher) { reporter.clearAll() }
            toast(activity.getString(R.string.settings_storage_cleared, StorageUsageReporter.formatBytes(freed)))
            refresh()
        }
    }

    private fun toast(message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }
}
