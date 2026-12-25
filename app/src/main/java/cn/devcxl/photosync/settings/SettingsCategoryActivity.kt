package cn.devcxl.photosync.settings

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View

import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.LayoutRes
import androidx.appcompat.app.AppCompatActivity

import cn.devcxl.photosync.R
import cn.devcxl.photosync.data.settings.AppSettings
import cn.devcxl.photosync.databinding.ActivitySettingsCategoryBinding
import cn.devcxl.photosync.databinding.SettingsGroupAboutBinding
import cn.devcxl.photosync.databinding.SettingsGroupDiagnosticsBinding
import cn.devcxl.photosync.databinding.SettingsGroupAiBinding
import cn.devcxl.photosync.databinding.SettingsGroupEditorBinding
import cn.devcxl.photosync.databinding.SettingsGroupStorageBinding
import cn.devcxl.photosync.databinding.SettingsGroupTetherBinding
import cn.devcxl.photosync.editor.settings.EditorSettings
import cn.devcxl.photosync.ptp.diagnostics.DiagnosticReportBundler

/**
 * Level-two settings page: renders exactly one [SettingsCategory] group.
 *
 * The layout holds a top bar and an empty container; the group is inflated here at runtime, so a page
 * never pays for the five other groups (`<include>` would inflate all of them and move the
 * `TooManyViews` warning instead of removing it — ADR 0014 decision 3). Non-exported: the hub is the
 * only caller, and the category name is the sole input.
 *
 * Lifecycle: `onResume` calls [SettingsSection.refresh] for every category (this is the explicit fix
 * for the editor group that used to repaint only once), and `onDestroy` calls
 * [SettingsSection.release] so page-scoped work is cancelled instead of relying on
 * `lifecycleScope` teardown.
 */
class SettingsCategoryActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsCategoryBinding
    private lateinit var editorSettings: EditorSettings
    private lateinit var appSettings: AppSettings
    private var section: SettingsSection? = null

    private val lutImportLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val editor = section as? SettingsEditorSection
        if (uri != null && editor != null) editor.importLut(uri)
    }

    private val skyImportLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val ai = section as? SettingsAiSection
        if (uri != null && ai != null) ai.importSky(uri)
    }

    private val diagnosticExportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument(DiagnosticReportBundler.MIME_ZIP)
    ) { uri ->
        val diagnostics = section as? SettingsDiagnosticsSection
        if (uri != null && diagnostics != null) diagnostics.exportDiagnosticArchive(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val category = requireCategory(intent.getStringExtra(EXTRA_CATEGORY))
        binding = ActivitySettingsCategoryBinding.inflate(layoutInflater)
        setContentView(binding.root)
        editorSettings = EditorSettings(this)
        appSettings = AppSettings(this)
        binding.settingsBackButton.setOnClickListener { finish() }
        binding.settingsCategoryTitle.setText(category.titleRes)
        section = createSection(category)
    }

    override fun onResume() {
        super.onResume()
        section?.refresh()
    }

    override fun onDestroy() {
        section?.release()
        section = null
        super.onDestroy()
    }

    private fun requireCategory(raw: String?): SettingsCategory = SettingsCategory.fromExtra(raw)
        ?: throw IllegalArgumentException(
            "Unsupported settings category '$raw'; expected one of " +
                SettingsCategory.entries.joinToString { it.name }
        )

    private fun createSection(category: SettingsCategory): SettingsSection = when (category) {
        SettingsCategory.TETHER -> SettingsTetherSection(
            binding = SettingsGroupTetherBinding.bind(inflateGroup(R.layout.settings_group_tether)),
            appSettings = appSettings
        )

        SettingsCategory.EDITOR -> SettingsEditorSection(
            activity = this,
            binding = SettingsGroupEditorBinding.bind(inflateGroup(R.layout.settings_group_editor)),
            onLutImportRequested = { lutImportLauncher.launch(SAF_LUT_DOCUMENTS) },
            editorSettings = editorSettings
        )

        SettingsCategory.AI -> SettingsAiSection(
            activity = this,
            binding = SettingsGroupAiBinding.bind(inflateGroup(R.layout.settings_group_ai)),
            onSkyImportRequested = { skyImportLauncher.launch(SAF_SKY_IMAGES) },
            editorSettings = editorSettings,
            appSettings = appSettings
        )

        SettingsCategory.STORAGE -> SettingsStorageSection(
            activity = this,
            binding = SettingsGroupStorageBinding.bind(inflateGroup(R.layout.settings_group_storage))
        )

        SettingsCategory.DIAGNOSTICS -> SettingsDiagnosticsSection(
            activity = this,
            binding = SettingsGroupDiagnosticsBinding.bind(
                inflateGroup(R.layout.settings_group_diagnostics)
            ),
            editorSettings = editorSettings,
            appSettings = appSettings,
            onSaveDiagnosticArchiveRequested = { suggestedFileName ->
                diagnosticExportLauncher.launch(suggestedFileName)
            }
        )

        SettingsCategory.ABOUT -> SettingsAboutSection(
            activity = this,
            binding = SettingsGroupAboutBinding.bind(inflateGroup(R.layout.settings_group_about))
        )
    }

    private fun inflateGroup(@LayoutRes layoutRes: Int): View {
        val group = layoutInflater.inflate(layoutRes, binding.settingsCategoryContainer, false)
        binding.settingsCategoryContainer.addView(group)
        return group
    }

    companion object {

        /** Name of the [SettingsCategory] to render; the only value the intent may carry. */
        const val EXTRA_CATEGORY = "cn.devcxl.photosync.extra.SETTINGS_CATEGORY"

        /** MIME filter of the `.cube` LUT picker. */
        private val SAF_LUT_DOCUMENTS = arrayOf("*/*")

        /** MIME filter of the sky photograph picker. */
        private val SAF_SKY_IMAGES = arrayOf("image/*")

        /** Builds the intent the settings hub uses to open [category]. */
        internal fun intentFor(context: Context, category: SettingsCategory): Intent =
            Intent(context, SettingsCategoryActivity::class.java).putExtra(EXTRA_CATEGORY, category.name)
    }
}
