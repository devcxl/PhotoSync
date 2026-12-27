package cn.devcxl.photosync.settings

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle

import androidx.appcompat.app.AppCompatActivity

import timber.log.Timber

import cn.devcxl.photosync.R
import cn.devcxl.photosync.data.settings.AppSettings
import cn.devcxl.photosync.databinding.ActivitySettingsBinding
import cn.devcxl.photosync.databinding.ItemSettingsCategoryBinding
import cn.devcxl.photosync.editor.cloud.CloudProviderConfigStore
import cn.devcxl.photosync.editor.settings.EditorSettings
import cn.devcxl.photosync.editor.settings.RawDenoiseExportMode

/**
 * Level-one settings hub: seven entry rows, one per user-intent group.
 *
 * The hub is a pure index. It renders the seven [SettingsHubEntry] rows, computes each one-line summary
 * from preferences, package metadata and constants only, and opens either a [SettingsCategoryActivity]
 * page or — for "cloud enhancement" — the existing [CloudSettingsActivity]. It holds **no** settings
 * writes and registers **no** SAF import launcher, so there is exactly one page that can change a
 * given key (ADR 0014).
 *
 * Opening the hub does zero disk IO: no folder measurement and no model probe happen here, and
 * [onResume] only recomputes the six summaries, which is a handful of `SharedPreferences` reads.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var editorSettings: EditorSettings
    private lateinit var appSettings: AppSettings
    private lateinit var cloudStore: CloudProviderConfigStore
    private val rows = LinkedHashMap<SettingsHubEntry, ItemSettingsCategoryBinding>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        editorSettings = EditorSettings(this)
        appSettings = AppSettings(this)
        cloudStore = CloudProviderConfigStore(this)

        binding.settingsBackButton.setOnClickListener { finish() }
        inflateRows()
        refreshSummaries()
    }

    override fun onResume() {
        super.onResume()
        refreshSummaries()
    }

    private fun inflateRows() {
        SettingsHubEntry.entries.forEach { entry ->
            val row = ItemSettingsCategoryBinding.inflate(
                layoutInflater,
                binding.settingsCategoriesContainer,
                true
            )
            row.settingsCategoryIcon.setImageResource(entry.iconRes)
            row.settingsCategoryTitle.setText(entry.titleRes)
            row.root.setOnClickListener { open(entry) }
            rows[entry] = row
        }
    }

    private fun refreshSummaries() {
        rows.forEach { (entry, row) -> row.settingsCategorySummary.text = summary(entry) }
    }

    private fun summary(entry: SettingsHubEntry): String = when (entry) {
        SettingsHubEntry.TETHER -> getString(
            R.string.settings_hub_tether_summary,
            SettingsOptionLabels.onOff(this, appSettings.autoFollowEnabled),
            SettingsOptionLabels.onOff(this, appSettings.deleteOnCamera),
            SettingsOptionLabels.onOff(this, appSettings.keepScreenOn)
        )

        SettingsHubEntry.EDITOR -> getString(
            R.string.settings_hub_editor_summary,
            editorSettings.previewMaxEdge.maxEdgePx,
            editorSettings.exportJpegQuality,
            editorSettings.undoDepth
        )

        SettingsHubEntry.AI -> aiSummary()

        SettingsHubEntry.CLOUD -> getString(
            if (cloudStore.isCloudEnabled()) {
                R.string.settings_cloud_enabled
            } else {
                R.string.settings_cloud_disabled
            }
        )

        SettingsHubEntry.STORAGE -> getString(R.string.settings_hub_storage_summary)

        SettingsHubEntry.DIAGNOSTICS -> getString(R.string.settings_hub_diagnostics_summary)

        SettingsHubEntry.ABOUT -> getString(
            R.string.settings_hub_about_summary,
            versionName()
        )
    }

    private fun versionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName?.takeIf { it.isNotBlank() }
            ?: getString(R.string.settings_about_version_unknown)
    } catch (error: PackageManager.NameNotFoundException) {
        Timber.w(error, "Package info unavailable for the settings hub summary")
        getString(R.string.settings_about_version_unknown)
    }

    /**
     * Base AI summary plus the RAW-denoise segment when the export mode is not off.
     *
     * Everything here is a `SharedPreferences` read: the hub never asks whether the model file
     * exists, because that answer belongs to the AI page (ADR 0014 decision 2).
     */
    private fun aiSummary(): String {
        val base = getString(
            R.string.settings_hub_ai_summary,
            SettingsOptionLabels.tierOverride(this, editorSettings.tierOverride),
            editorSettings.intraOpThreads,
            SettingsOptionLabels.idleRelease(this, editorSettings.idleRelease)
        )
        val denoise = rawDenoiseSummary() ?: return base
        return getString(R.string.settings_hub_ai_append_denoise, base, denoise)
    }

    /** One-line RAW denoise summary, or `null` when the export path is off. */
    private fun rawDenoiseSummary(): String? {
        val strength = editorSettings.aiRawDenoiseStrength
        return when (editorSettings.aiRawDenoiseExportMode) {
            RawDenoiseExportMode.OFF -> null
            RawDenoiseExportMode.AUTO_HIGH_ISO -> getString(
                R.string.settings_hub_ai_denoise_auto,
                editorSettings.aiRawDenoiseIsoThreshold.iso,
                strength
            )
            RawDenoiseExportMode.ALWAYS -> getString(
                R.string.settings_hub_ai_denoise_always,
                strength
            )
        }
    }

    private fun open(entry: SettingsHubEntry) {
        val category = entry.category
        if (category == null) {
            startActivity(Intent(this, CloudSettingsActivity::class.java))
        } else {
            startActivity(SettingsCategoryActivity.intentFor(this, category))
        }
    }
}
