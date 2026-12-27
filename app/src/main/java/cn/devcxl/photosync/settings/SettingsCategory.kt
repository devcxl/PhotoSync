package cn.devcxl.photosync.settings

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes

import cn.devcxl.photosync.R

/**
 * Destination of one level-two settings page.
 *
 * The unified settings hub is a list of seven rows; six of them render a grouped page:
 * "cloud enhancement" keeps its own [CloudSettingsActivity] because the keys, the enable mirror and
 * the connection test must share one source of truth (ADR 0014). `CLOUD` is therefore **not** a
 * member here; a hub row targets it with a `null` [SettingsHubEntry.category] and starts the cloud
 * activity directly.
 *
 * @param titleRes label of the category, shown on the hub row and in the detail top bar.
 */
internal enum class SettingsCategory(@param:StringRes val titleRes: Int) {

    /** Tethering behaviour and gallery policy. */
    TETHER(R.string.settings_group_tether),

    /** Editor preview/export defaults and the LUT library. */
    EDITOR(R.string.settings_group_editor),

    /** AI runtime policy, model management and the sky library. */
    AI(R.string.settings_group_ai),

    /** Live usage of the five managed folders plus their cleanup actions. */
    STORAGE(R.string.settings_group_storage),

    /** Read-only device, model and effective-settings diagnostics plus USB/PTP logs. */
    DIAGNOSTICS(R.string.settings_group_diagnostics),

    /** App identity, version, in-app open-source licenses and the project homepage. */
    ABOUT(R.string.settings_group_about);

    companion object {

        /**
         * Resolves the category carried by [SettingsCategoryActivity.EXTRA_CATEGORY].
         *
         * Defensive by design: a missing extra, an unknown name or a retired value such as `CLOUD`
         * all resolve to `null`, and [SettingsCategoryActivity] rejects the launch instead of
         * guessing a page the caller never asked for.
         */
        fun fromExtra(raw: String?): SettingsCategory? =
            raw?.let { value -> entries.firstOrNull { it.name == value } }
    }
}

/**
 * The seven rows of the level-one settings hub.
 *
 * Presentation model only: a row knows its icon, its label and whether it opens a [SettingsCategory]
 * page or the standalone cloud activity. The summary text is computed from preferences at paint
 * time and never triggers disk IO or a model probe (ADR 0014 decision 2).
 */
internal enum class SettingsHubEntry(
    @param:DrawableRes val iconRes: Int,
    /** Detail page to open, or `null` when the row shortcuts straight to the cloud activity. */
    val category: SettingsCategory?
) {

    TETHER(R.drawable.ic_camera_24, SettingsCategory.TETHER),
    EDITOR(R.drawable.ic_edit_24, SettingsCategory.EDITOR),
    AI(R.drawable.ic_ai_models_24, SettingsCategory.AI),
    CLOUD(R.drawable.ic_export_24, null),
    STORAGE(R.drawable.ic_settings_24, SettingsCategory.STORAGE),
    DIAGNOSTICS(R.drawable.ic_diagnostics_24, SettingsCategory.DIAGNOSTICS),
    ABOUT(R.drawable.ic_info_24, SettingsCategory.ABOUT);

    /** Row label; the cloud shortcut reuses the cloud group label so both pages read the same. */
    @get:StringRes
    val titleRes: Int
        get() = category?.titleRes ?: R.string.settings_group_cloud
}
