package cn.devcxl.photosync.activity

import cn.devcxl.photosync.data.settings.AppSettings
import cn.devcxl.photosync.databinding.SettingsGroupTetherBinding

/**
 * "Tethering and gallery" page: the four behaviour switches behind `AppSettings`.
 *
 * Every switch writes its own key immediately; there is no apply button, and no cross-page summary
 * to refresh because the hub recomputes its summaries from preferences on every resume.
 */
internal class SettingsTetherSection(
    private val binding: SettingsGroupTetherBinding,
    private val appSettings: AppSettings
) : SettingsSection {

    private val autoFollow = SettingsSwitchRow(binding.settingsAutoFollowSwitch) {
        appSettings.autoFollowEnabled = it
    }
    private val deleteOnCamera = SettingsSwitchRow(binding.settingsDeleteOnCameraSwitch) {
        appSettings.deleteOnCamera = it
    }
    private val keepScreenOn = SettingsSwitchRow(binding.settingsKeepScreenOnSwitch) {
        appSettings.keepScreenOn = it
    }
    private val livePreset = SettingsSwitchRow(binding.settingsLivePresetEnabledSwitch) {
        appSettings.livePresetEnabled = it
    }

    /** Repaints the four switches from the persisted values. */
    override fun refresh() {
        autoFollow.render(appSettings.autoFollowEnabled)
        deleteOnCamera.render(appSettings.deleteOnCamera)
        keepScreenOn.render(appSettings.keepScreenOn)
        livePreset.render(appSettings.livePresetEnabled)
    }

    /** Nothing outlives the page: the switches only write preferences synchronously. */
    override fun release() = Unit
}
