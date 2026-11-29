package cn.devcxl.photosync.activity

import java.io.File

import android.content.Intent
import android.net.Uri

import androidx.appcompat.app.AppCompatActivity

import cn.devcxl.photosync.R
import cn.devcxl.photosync.data.settings.AppSettings
import cn.devcxl.photosync.databinding.SettingsGroupAiBinding
import cn.devcxl.photosync.editor.settings.AiIdleRelease
import cn.devcxl.photosync.editor.settings.AiTierOverride
import cn.devcxl.photosync.editor.settings.EditorSettings
import cn.devcxl.photosync.editor.settings.InpaintQualityMode
import cn.devcxl.photosync.editor.settings.RawDenoiseExportMode
import cn.devcxl.photosync.editor.settings.RawDenoiseIsoThreshold
import cn.devcxl.photosync.editor.vision.AiModelCatalog
import cn.devcxl.photosync.editor.vision.AiModelDownloadManager

/**
 * "AI tools" page: runtime policy, model management, the sky library, the elimination defaults and
 * the RAW direct-export denoise block (spec §7.1).
 *
 * The denoise rows own the three `ai_raw_denoise_*` keys. The ISO threshold row is only interactive
 * while the mode is "auto high ISO"; the model row is a read-only status line that opens the model
 * management page. The installed check is a plain file-existence test, never a model read, which is
 * what keeps the page paint synchronous (ADR 0014).
 */
internal class SettingsAiSection(
    private val activity: AppCompatActivity,
    private val binding: SettingsGroupAiBinding,
    onSkyImportRequested: () -> Unit,
    private val editorSettings: EditorSettings = EditorSettings(activity),
    private val appSettings: AppSettings = AppSettings(activity),
    private val downloads: AiModelDownloadManager = AiModelDownloadManager(
        File(activity.filesDir, AiModelCatalog.MODELS_DIR_NAME)
    ),
    private val library: SettingsAssetLibrary = SettingsAssetLibrary(
        activity = activity,
        kind = SettingsAssetKind.SKY,
        onImportRequested = onSkyImportRequested,
        editorSettings = editorSettings
    )
) : SettingsSection {

    private val applyAi = SettingsSwitchRow(binding.settingsLivePresetApplyAiSwitch) {
        appSettings.livePresetApplyAi = it
    }

    init {
        binding.settingsAiModelsRow.setOnClickListener {
            activity.startActivity(Intent(activity, AiModelSettingsActivity::class.java))
        }
        binding.settingsSkyAssetsRow.setOnClickListener { library.open() }
        binding.settingsTierOverrideRow.setOnClickListener { chooseTierOverride() }
        binding.settingsIntraThreadsRow.setOnClickListener { chooseIntraThreads() }
        binding.settingsIdleReleaseRow.setOnClickListener { chooseIdleRelease() }
        binding.settingsInpaintModeRow.setOnClickListener { chooseInpaintMode() }
        binding.settingsInpaintBrushRow.setOnClickListener { chooseInpaintBrush() }
        binding.settingsRawDenoiseModeRow.setOnClickListener { chooseRawDenoiseMode() }
        binding.settingsRawDenoiseIsoRow.setOnClickListener {
            if (binding.settingsRawDenoiseIsoRow.isEnabled) chooseRawDenoiseIsoThreshold()
        }
        binding.settingsRawDenoiseStrengthRow.setOnClickListener { chooseRawDenoiseStrength() }
        binding.settingsRawDenoiseModelRow.setOnClickListener {
            activity.startActivity(Intent(activity, AiModelSettingsActivity::class.java))
        }
    }

    /** Repaints every value of the page, including the RAW denoise block, from preferences. */
    override fun refresh() {
        binding.settingsTierOverrideValue.text =
            SettingsOptionLabels.tierOverride(activity, editorSettings.tierOverride)
        binding.settingsIntraThreadsValue.text =
            activity.getString(R.string.settings_value_number, editorSettings.intraOpThreads)
        binding.settingsIdleReleaseValue.text =
            SettingsOptionLabels.idleRelease(activity, editorSettings.idleRelease)
        binding.settingsInpaintModeValue.text =
            SettingsOptionLabels.inpaintMode(activity, editorSettings.inpaintDefaultMode)
        binding.settingsInpaintBrushValue.text =
            activity.getString(R.string.settings_value_px, editorSettings.inpaintBrushPx)
        applyAi.render(appSettings.livePresetApplyAi)
        refreshRawDenoise()
    }

    /** Dismisses the sky library dialog and cancels its listing. */
    override fun release() {
        library.release()
    }

    /** Imports the sky photograph selected through the host activity's SAF launcher. */
    fun importSky(uri: Uri) {
        library.importAsset(uri)
    }

    private fun refreshRawDenoise() {
        binding.settingsRawDenoiseModeValue.text = SettingsOptionLabels.rawDenoiseExportMode(
            activity,
            editorSettings.aiRawDenoiseExportMode
        )
        binding.settingsRawDenoiseIsoValue.text = SettingsOptionLabels.rawDenoiseIsoThreshold(
            activity,
            editorSettings.aiRawDenoiseIsoThreshold
        )
        binding.settingsRawDenoiseStrengthValue.text =
            activity.getString(R.string.settings_value_percent, editorSettings.aiRawDenoiseStrength)
        binding.settingsRawDenoiseModelValue.setText(
            if (isModelInstalled()) {
                R.string.settings_raw_denoise_model_installed
            } else {
                R.string.settings_raw_denoise_model_missing
            }
        )
        renderIsoAvailability()
    }

    /** The gate only exists in auto mode, so the threshold row is dimmed and disabled otherwise. */
    private fun renderIsoAvailability() {
        val autoMode = editorSettings.aiRawDenoiseExportMode == RawDenoiseExportMode.AUTO_HIGH_ISO
        binding.settingsRawDenoiseIsoRow.isEnabled = autoMode
        binding.settingsRawDenoiseIsoRow.alpha = if (autoMode) ENABLED_ALPHA else DISABLED_ALPHA
    }

    private fun isModelInstalled(): Boolean =
        downloads.isInstalled(AiModelCatalog.RAW_DENOISE_TREENET_LIGHT)

    private fun chooseRawDenoiseMode() {
        val options = RawDenoiseExportMode.entries
        SettingsControlDialogs.showChoice(
            activity,
            titleRes = R.string.settings_raw_denoise_mode,
            labels = options.map { SettingsOptionLabels.rawDenoiseExportMode(activity, it) },
            selectedIndex = options.indexOf(editorSettings.aiRawDenoiseExportMode)
        ) { index ->
            editorSettings.aiRawDenoiseExportMode = options[index]
            refreshRawDenoise()
        }
    }

    private fun chooseRawDenoiseIsoThreshold() {
        val options = RawDenoiseIsoThreshold.entries
        SettingsControlDialogs.showChoice(
            activity,
            titleRes = R.string.settings_raw_denoise_iso,
            labels = options.map { SettingsOptionLabels.rawDenoiseIsoThreshold(activity, it) },
            selectedIndex = options.indexOf(editorSettings.aiRawDenoiseIsoThreshold)
        ) { index ->
            editorSettings.aiRawDenoiseIsoThreshold = options[index]
            refreshRawDenoise()
        }
    }

    private fun chooseRawDenoiseStrength() {
        SettingsControlDialogs.showRange(
            activity,
            titleRes = R.string.settings_raw_denoise_strength,
            range = EditorSettings.MIN_RAW_DENOISE_STRENGTH..EditorSettings.MAX_RAW_DENOISE_STRENGTH,
            current = editorSettings.aiRawDenoiseStrength,
            step = RAW_DENOISE_STRENGTH_STEP,
            formatter = { activity.getString(R.string.settings_value_percent, it) }
        ) { value ->
            editorSettings.aiRawDenoiseStrength = value
            refreshRawDenoise()
        }
    }

    private fun chooseTierOverride() {
        val options = AiTierOverride.entries
        SettingsControlDialogs.showChoice(
            activity,
            titleRes = R.string.settings_tier_override,
            labels = options.map { SettingsOptionLabels.tierOverride(activity, it) },
            selectedIndex = options.indexOf(editorSettings.tierOverride)
        ) { index ->
            editorSettings.tierOverride = options[index]
            refresh()
        }
    }

    private fun chooseIntraThreads() {
        SettingsControlDialogs.showRange(
            activity,
            titleRes = R.string.settings_intra_threads,
            range = EditorSettings.MIN_INTRA_OP_THREADS..EditorSettings.MAX_INTRA_OP_THREADS,
            current = editorSettings.intraOpThreads,
            formatter = { activity.getString(R.string.settings_value_number, it) }
        ) { value ->
            editorSettings.intraOpThreads = value
            refresh()
        }
    }

    private fun chooseIdleRelease() {
        val options = AiIdleRelease.entries
        SettingsControlDialogs.showChoice(
            activity,
            titleRes = R.string.settings_idle_release,
            labels = options.map { SettingsOptionLabels.idleRelease(activity, it) },
            selectedIndex = options.indexOf(editorSettings.idleRelease)
        ) { index ->
            editorSettings.idleRelease = options[index]
            refresh()
        }
    }

    private fun chooseInpaintMode() {
        val options = InpaintQualityMode.entries
        SettingsControlDialogs.showChoice(
            activity,
            titleRes = R.string.settings_inpaint_mode,
            labels = options.map { SettingsOptionLabels.inpaintMode(activity, it) },
            selectedIndex = options.indexOf(editorSettings.inpaintDefaultMode)
        ) { index ->
            editorSettings.inpaintDefaultMode = options[index]
            refresh()
        }
    }

    private fun chooseInpaintBrush() {
        SettingsControlDialogs.showRange(
            activity,
            titleRes = R.string.settings_inpaint_brush,
            range = EditorSettings.MIN_INPAINT_BRUSH_PX..EditorSettings.MAX_INPAINT_BRUSH_PX,
            current = editorSettings.inpaintBrushPx,
            formatter = { activity.getString(R.string.settings_value_px, it) }
        ) { value ->
            editorSettings.inpaintBrushPx = value
            refresh()
        }
    }

    private companion object {

        /** Alpha of an enabled row. */
        const val ENABLED_ALPHA = 1.0f

        /** Alpha of a row that the current mode makes irrelevant. */
        const val DISABLED_ALPHA = 0.4f

        /** Persisted strength increment (spec §7.1). */
        const val RAW_DENOISE_STRENGTH_STEP = 5
    }
}
