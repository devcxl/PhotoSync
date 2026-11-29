package cn.devcxl.photosync.activity

import java.io.File

import android.app.Application
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

import cn.devcxl.photosync.R
import cn.devcxl.photosync.data.StorageCategory
import cn.devcxl.photosync.data.settings.AppSettings
import cn.devcxl.photosync.editor.cloud.CloudProviderConfigStore
import cn.devcxl.photosync.editor.settings.EditorSettings
import cn.devcxl.photosync.editor.settings.PreviewMaxEdge
import cn.devcxl.photosync.editor.settings.SettingsStorage

/**
 * Seam under test: [SettingsActivity] as the level-one hub.
 *
 * The hub is an index, not a settings page: six rows, a one-line summary per row, no disk
 * measurement, no model probe, no SAF import launcher and no settings write. Everything else lives on
 * a level-two page, so this class proves only the summarising and the routing; group rendering,
 * measurement and imports are covered by [SettingsCategoryActivityTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SettingsActivityTest {

    private lateinit var context: Context

    @Before
    fun clearState() {
        context = RuntimeEnvironment.getApplication()
        SettingsStorage.open(context).edit().clear().commit()
        context.getSharedPreferences(AppSettings.LEGACY_PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences(CloudProviderConfigStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        storageDirectories().forEach { it.deleteRecursively() }
    }

    @Test
    fun shouldRenderSixCategoryRows_whenOpened() {
        val activity = launch()

        val container = categories(activity)
        assertEquals(
            "the hub must render exactly one row per entry",
            SettingsHubEntry.entries.size,
            container.childCount
        )
        SettingsHubEntry.entries.forEach { entry ->
            val row = row(activity, entry)
            assertEquals(activity.getString(entry.titleRes), value(row, R.id.settingsCategoryTitle))
            assertTrue(
                "${entry.name} must carry a one-line summary",
                value(row, R.id.settingsCategorySummary).isNotBlank()
            )
            assertNotNull(
                "${entry.name} must paint its icon",
                row.findViewById<ImageView>(R.id.settingsCategoryIcon).drawable
            )
        }
    }

    @Test
    fun shouldRenderPreferenceOnlySummaries_whenOpenedWithCleanPreferences() {
        val activity = launch()

        assertEquals(
            activity.getString(
                R.string.settings_hub_tether_summary,
                activity.getString(R.string.settings_value_on),
                activity.getString(R.string.settings_value_off),
                activity.getString(R.string.settings_value_on)
            ),
            summary(activity, SettingsHubEntry.TETHER)
        )
        assertEquals(
            activity.getString(R.string.settings_hub_editor_summary, 2048, 95, 50),
            summary(activity, SettingsHubEntry.EDITOR)
        )
        assertEquals(
            activity.getString(
                R.string.settings_hub_ai_summary,
                activity.getString(R.string.settings_value_auto),
                2,
                activity.getString(R.string.settings_value_seconds, 30)
            ),
            summary(activity, SettingsHubEntry.AI)
        )
        assertEquals(
            activity.getString(R.string.settings_cloud_disabled),
            summary(activity, SettingsHubEntry.CLOUD)
        )
        assertEquals(
            activity.getString(R.string.settings_hub_storage_summary),
            summary(activity, SettingsHubEntry.STORAGE)
        )
        assertEquals(
            activity.getString(R.string.settings_hub_about_summary, packagedVersionName(), "1.22.0"),
            summary(activity, SettingsHubEntry.ABOUT)
        )
    }

    @Test
    fun shouldRecomputeSummaries_whenValuesChangeBetweenResumes() {
        val controller = launchController()
        val activity = controller.get()

        EditorSettings(context).apply {
            previewMaxEdge = PreviewMaxEdge.EDGE_1024
            exportJpegQuality = 90
            undoDepth = 80
        }
        AppSettings(context).autoFollowEnabled = false
        CloudProviderConfigStore(context).setCloudEnabled(true)

        controller.pause().resume()

        assertEquals(
            activity.getString(R.string.settings_hub_editor_summary, 1024, 90, 80),
            summary(activity, SettingsHubEntry.EDITOR)
        )
        assertEquals(
            activity.getString(
                R.string.settings_hub_tether_summary,
                activity.getString(R.string.settings_value_off),
                activity.getString(R.string.settings_value_off),
                activity.getString(R.string.settings_value_on)
            ),
            summary(activity, SettingsHubEntry.TETHER)
        )
        assertEquals(
            activity.getString(R.string.settings_cloud_enabled),
            summary(activity, SettingsHubEntry.CLOUD)
        )
    }

    @Test
    fun shouldOpenCloudSettingsDirectly_whenTheCloudRowIsClicked() {
        val activity = launch()
        row(activity, SettingsHubEntry.CLOUD).performClick()

        val started = shadowOf(activity).nextStartedActivity
        assertNotNull("the cloud row must start the cloud page", started)
        assertEquals(CloudSettingsActivity::class.java.name, started.component?.className)
        assertNull(
            "the cloud row is a shortcut, not a category page",
            started.getStringExtra(SettingsCategoryActivity.EXTRA_CATEGORY)
        )
    }

    @Test
    fun shouldOpenTheMatchingCategoryPage_whenANonCloudRowIsClicked() {
        val activity = launch()
        SettingsHubEntry.entries.filter { it.category != null }.forEach { entry ->
            row(activity, entry).performClick()

            val started = shadowOf(activity).nextStartedActivity
            assertNotNull("${entry.name} must start a secondary page", started)
            assertEquals(SettingsCategoryActivity::class.java.name, started.component?.className)
            assertEquals(
                entry.category?.name,
                started.getStringExtra(SettingsCategoryActivity.EXTRA_CATEGORY)
            )
        }
    }

    @Test
    fun shouldStayFreeOfMeasurementAndGroupControls_whenOpened() {
        writeFile(StorageCategory.MODELS, "a.onnx", bytes = 100)
        val activity = launch()

        // The fixed storage summary is the only storage text the hub can show: no measurement surface
        // exists here, so a folder scan cannot be triggered by opening or by clicking a row.
        assertEquals(
            activity.getString(R.string.settings_hub_storage_summary),
            summary(activity, SettingsHubEntry.STORAGE)
        )
        assertNull(
            "the hub must not inflate the storage rows",
            activity.findViewById<View>(R.id.settingsStorageModelsValue)
        )
        assertNull(
            "the hub must not inflate the storage total",
            activity.findViewById<View>(R.id.settingsStorageTotalValue)
        )
        assertNull(
            "imports are registered on the detail page only",
            activity.findViewById<View>(R.id.settingsLutLibraryRow)
        )
        assertNull(
            "imports are registered on the detail page only",
            activity.findViewById<View>(R.id.settingsSkyAssetsRow)
        )
        assertNull(
            "the hub must not own group controls",
            activity.findViewById<View>(R.id.settingsAutoFollowSwitch)
        )
        assertFalse(
            "the hub must hold no measuring collaborator",
            declaredCollaborators().any {
                it.endsWith("SettingsStorageSection") || it.endsWith("StorageUsageReporter")
            }
        )
        assertFalse(
            "the hub must hold no asset-library collaborator",
            declaredCollaborators().any { it.endsWith("SettingsAssetLibrary") }
        )
        assertFalse(
            "a measured byte count must never reach the hub",
            collectTexts(categories(activity)).any { it.contains("100 B") }
        )

        row(activity, SettingsHubEntry.STORAGE).performClick()
        row(activity, SettingsHubEntry.ABOUT).performClick()

        assertEquals(
            activity.getString(R.string.settings_hub_storage_summary),
            summary(activity, SettingsHubEntry.STORAGE)
        )
        assertEquals(
            SettingsCategoryActivity::class.java.name,
            shadowOf(activity).nextStartedActivity.component?.className
        )
        assertEquals(
            SettingsCategoryActivity::class.java.name,
            shadowOf(activity).nextStartedActivity.component?.className
        )
    }

    private fun launch(): SettingsActivity = launchController().get()

    private fun launchController() = Robolectric.buildActivity(SettingsActivity::class.java).setup()

    private fun categories(activity: SettingsActivity): LinearLayout =
        activity.findViewById(R.id.settingsCategoriesContainer)

    private fun row(activity: SettingsActivity, entry: SettingsHubEntry): View {
        val index = SettingsHubEntry.entries.indexOf(entry)
        check(index >= 0) { "${entry.name} is not a hub entry" }
        return categories(activity).getChildAt(index)
    }

    private fun summary(activity: SettingsActivity, entry: SettingsHubEntry): String =
        value(row(activity, entry), R.id.settingsCategorySummary)

    private fun value(row: View, viewId: Int): String =
        row.findViewById<TextView>(viewId).text.toString()

    private fun collectTexts(root: View): List<String> {
        val texts = mutableListOf<String>()
        fun visit(view: View) {
            if (view is TextView) texts += view.text.toString()
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) visit(view.getChildAt(index))
            }
        }
        visit(root)
        return texts
    }

    private fun declaredCollaborators(): List<String> =
        SettingsActivity::class.java.declaredFields.map { it.type.name }

    private fun packagedVersionName(): String =
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()

    private fun storageDirectories(): List<File> = listOf(
        File(context.filesDir, StorageCategory.MODELS.directoryName),
        File(context.filesDir, StorageCategory.AI_EDITS.directoryName),
        File(context.filesDir, StorageCategory.LUTS.directoryName),
        File(context.filesDir, StorageCategory.SKY.directoryName),
        File(context.cacheDir, StorageCategory.PREVIEW_CACHE.directoryName)
    )

    private fun writeFile(category: StorageCategory, relativePath: String, bytes: Int) {
        val directory = when (category) {
            StorageCategory.PREVIEW_CACHE -> File(context.cacheDir, category.directoryName)
            else -> File(context.filesDir, category.directoryName)
        }
        val file = File(directory, relativePath)
        val parent = checkNotNull(file.parentFile) { "No parent for $file" }
        if (!parent.isDirectory && !parent.mkdirs()) {
            throw IllegalStateException("Could not create $parent")
        }
        file.writeBytes(ByteArray(bytes) { 1 })
    }
}
