package cn.devcxl.photosync.activity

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

/**
 * "AI tools" page: runtime policy, model management, the sky library and the elimination defaults.
 *
 * N1 keeps exactly the items this page already had. The RAW-denoise rows arrive with the R2 ticket,
 * which owns both the keys and the copy; adding them here would ship controls with nothing to read.
 */
internal class SettingsAiSection(
    private val activity: AppCompatActivity,
    private val binding: SettingsGroupAiBinding,
    onSkyImportRequested: () -> Unit,
    private val editorSettings: EditorSettings = EditorSettings(activity),
    private val appSettings: AppSettings = AppSettings(activity),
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
    }

    /** Repaints the six values and the live-preset switch from preferences. */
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
    }

    /** Dismisses the sky library dialog and cancels its listing. */
    override fun release() {
        library.release()
    }

    /** Imports the sky photograph selected through the host activity's SAF launcher. */
    fun importSky(uri: Uri) {
        library.importAsset(uri)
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
}
