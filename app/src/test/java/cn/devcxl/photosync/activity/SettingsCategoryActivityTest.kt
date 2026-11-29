package cn.devcxl.photosync.activity

import java.io.File

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.CompoundButton
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

import androidx.core.content.pm.PackageInfoCompat

import cn.devcxl.photosync.R
import cn.devcxl.photosync.data.StorageCategory
import cn.devcxl.photosync.data.StorageUsageReporter
import cn.devcxl.photosync.data.settings.AppSettings
import cn.devcxl.photosync.editor.settings.EditorSettings
import cn.devcxl.photosync.editor.settings.PreviewMaxEdge
import cn.devcxl.photosync.editor.settings.SettingsStorage
import cn.devcxl.photosync.editor.vision.AiModelCatalog

/**
 * Seam under test: [SettingsCategoryActivity] — one level-two page per [SettingsCategory].
 *
 * Each test proves the page inflates **exactly one** group layout (never five, never the hub), that
 * the group's own controls still read and write their keys, that the SAF import launchers live here,
 * and that the resume refresh covers the editor group whose repaint used to be missing.
 *
 * Coroutines that measure disk usage run on `Dispatchers.IO`, so every asynchronous assertion idles the
 * paused main looper in a bounded loop instead of assuming an instant repaint.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SettingsCategoryActivityTest {

    private lateinit var context: Context

    @Before
    fun clearState() {
        context = RuntimeEnvironment.getApplication()
        SettingsStorage.open(context).edit().clear().commit()
        context.getSharedPreferences(AppSettings.LEGACY_PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        storageDirectories().forEach { it.deleteRecursively() }
    }

    @Test
    fun shouldInflateExactlyOneGroupPerCategory_whenOpened() {
        SettingsCategory.entries.forEach { category ->
            val controller = launch(category)
            val activity = controller.get()

            val container = activity.findViewById<FrameLayout>(R.id.settingsCategoryContainer)
            assertEquals("${category.name} must inflate exactly one group", 1, container.childCount)
            assertEquals(
                activity.getString(category.titleRes),
                activity.findViewById<TextView>(R.id.settingsCategoryTitle).text.toString()
            )
            assertNotNull(
                "${category.name} must render its own controls",
                activity.findViewById<View>(groupMarker(category))
            )
            groupMarkers().filterKeys { it != category }.forEach { (other, marker) ->
                assertNull(
                    "${category.name} must not inflate the ${other.name} group",
                    activity.findViewById<View>(marker)
                )
            }

            controller.destroy()
        }
    }

    @Test
    fun shouldReReadEditorValues_whenThePageIsResumedAgain() {
        val controller = launch(SettingsCategory.EDITOR)
        val activity = controller.get()
        assertEquals(
            activity.getString(R.string.settings_value_px, 2048),
            text(activity, R.id.settingsPreviewResolutionValue)
        )

        EditorSettings(context).previewMaxEdge = PreviewMaxEdge.EDGE_1024
        controller.pause().resume()

        assertEquals(
            "the editor group must repaint on resume, not only once in onCreate",
            activity.getString(R.string.settings_value_px, 1024),
            text(activity, R.id.settingsPreviewResolutionValue)
        )
    }

    @Test
    fun shouldRenderTetherDefaults_andPersistTheAutoFollowSwitch() {
        val activity = launch(SettingsCategory.TETHER).get()

        assertTrue(switchState(activity, R.id.settingsAutoFollowSwitch))
        assertFalse(switchState(activity, R.id.settingsDeleteOnCameraSwitch))
        assertTrue(switchState(activity, R.id.settingsKeepScreenOnSwitch))
        assertTrue(switchState(activity, R.id.settingsLivePresetEnabledSwitch))

        activity.findViewById<CompoundButton>(R.id.settingsAutoFollowSwitch).performClick()

        assertFalse(AppSettings(context).autoFollowEnabled)
    }

    @Test
    fun shouldRenderAiValues_whenOpened() {
        val activity = launch(SettingsCategory.AI).get()

        assertEquals(
            activity.getString(R.string.settings_value_auto),
            text(activity, R.id.settingsTierOverrideValue)
        )
        assertEquals("2", text(activity, R.id.settingsIntraThreadsValue))
        assertEquals(
            activity.getString(R.string.settings_value_seconds, 30),
            text(activity, R.id.settingsIdleReleaseValue)
        )
        assertEquals(
            activity.getString(R.string.settings_value_fine),
            text(activity, R.id.settingsInpaintModeValue)
        )
        assertEquals(activity.getString(R.string.settings_value_px, 64), text(activity, R.id.settingsInpaintBrushValue))
        assertTrue(switchState(activity, R.id.settingsLivePresetApplyAiSwitch))
    }

    @Test
    fun shouldOpenAiModelSettings_whenTheModelsRowIsClicked() {
        val activity = launch(SettingsCategory.AI).get()
        activity.findViewById<View>(R.id.settingsAiModelsRow).performClick()

        val started = shadowOf(activity).nextStartedActivity
        assertNotNull("the AI model row must start its management page", started)
        assertEquals(AiModelSettingsActivity::class.java.name, started.component?.className)
    }

    @Test
    fun shouldOpenTheLutLibraryAndRequestAnImport_whenTheEditorRowIsClicked() {
        val activity = launch(SettingsCategory.EDITOR).get()
        activity.findViewById<View>(R.id.settingsLutLibraryRow).performClick()
        val dialog = awaitDialog()

        assertEquals(
            activity.getString(R.string.settings_lut_library_title),
            dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.text?.toString()
        )
        assertEquals(
            activity.getString(R.string.settings_library_import),
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).text.toString()
        )

        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idleMainLooper()

        val requested = shadowOf(activity).nextStartedActivityForResult?.intent
        assertNotNull("the import button must reach the SAF picker", requested)
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, requested?.action)
        assertEquals(listOf("*/*"), requested?.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.toList())
    }

    @Test
    fun shouldOpenTheSkyLibraryAndRequestAnImageImport_whenTheAiRowIsClicked() {
        val activity = launch(SettingsCategory.AI).get()
        activity.findViewById<View>(R.id.settingsSkyAssetsRow).performClick()
        val dialog = awaitDialog()

        assertEquals(
            activity.getString(R.string.settings_sky_library_title),
            dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.text?.toString()
        )

        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idleMainLooper()

        val requested = shadowOf(activity).nextStartedActivityForResult?.intent
        assertNotNull("the sky import button must reach the image picker", requested)
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, requested?.action)
        assertEquals(listOf("image/*"), requested?.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.toList())
    }

    @Test
    fun shouldDismissTheAssetLibrary_whenThePageIsDestroyed() {
        val controller = launch(SettingsCategory.EDITOR)
        val activity = controller.get()
        activity.findViewById<View>(R.id.settingsLutLibraryRow).performClick()
        val dialog = awaitDialog()

        controller.destroy()

        assertFalse("release() must dismiss the library dialog", dialog.isShowing)
    }

    @Test
    fun shouldRenderLiveUsageForEveryCategory_whenFilesExist() {
        writeFile(StorageCategory.MODELS, "a.onnx", bytes = 100)
        writeFile(StorageCategory.AI_EDITS, "7/mask.png", bytes = 10)
        writeFile(StorageCategory.PREVIEW_CACHE, "7/preview.jpg", bytes = 20)
        writeFile(StorageCategory.LUTS, "film.lut16f", bytes = 30)
        writeFile(StorageCategory.SKY, "sky_abc.jpg", bytes = 40)
        val activity = launch(SettingsCategory.STORAGE).get()

        awaitText(activity, R.id.settingsStorageModelsValue, "100 B")
        assertEquals("10 B", text(activity, R.id.settingsStorageAiEditsValue))
        assertEquals("20 B", text(activity, R.id.settingsStoragePreviewCacheValue))
        assertEquals("30 B", text(activity, R.id.settingsStorageLutValue))
        assertEquals("40 B", text(activity, R.id.settingsStorageSkyValue))
        assertEquals(
            StorageUsageReporter.formatBytes(200L),
            text(activity, R.id.settingsStorageTotalValue)
        )
        assertTrue(activity.findViewById<View>(R.id.settingsStorageClearAllButton).isEnabled)
    }

    @Test
    fun shouldClearOneCategoryAndRefreshTheNumbers_whenConfirmingTheDialog() {
        writeFile(StorageCategory.MODELS, "a.onnx", bytes = 100)
        val activity = launch(SettingsCategory.STORAGE).get()
        awaitText(activity, R.id.settingsStorageModelsValue, "100 B")

        activity.findViewById<View>(R.id.settingsStorageModelsClearButton).performClick()
        val dialog = awaitDialog()
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idleMainLooper()

        awaitText(activity, R.id.settingsStorageModelsValue, "0 B")
        assertEquals("0 B", text(activity, R.id.settingsStorageTotalValue))
        assertTrue(
            "the model directory must be empty after its own cleanup",
            categoryDirectory(StorageCategory.MODELS).listFiles().orEmpty().isEmpty()
        )
    }

    @Test
    fun shouldRenderTheCompleteDiagnostics_whenTheAboutPageIsOpened() {
        val activity = launch(SettingsCategory.ABOUT).get()

        assertEquals(
            activity.getString(
                R.string.settings_about_version_value,
                packagedVersionName(),
                packagedVersionCode()
            ),
            text(activity, R.id.settingsAboutVersionValue)
        )
        assertEquals("1.22.0", text(activity, R.id.settingsAboutOrtVersionValue))
        assertNotPlaceholder(activity, R.id.settingsAboutRamTotalValue)
        assertNotPlaceholder(activity, R.id.settingsAboutRamTierValue)
        assertNotPlaceholder(activity, R.id.settingsAboutGlesDeviceValue)
        assertNotPlaceholder(activity, R.id.settingsAboutGlesRendererValue)
        assertNotPlaceholder(activity, R.id.settingsAboutGpuBlacklistValue)
        assertNotPlaceholder(activity, R.id.settingsAboutNetworkValue)
        assertNotPlaceholder(activity, R.id.settingsAboutEffectivePreview)
        assertNotPlaceholder(activity, R.id.settingsAboutEffectiveUndo)
        assertNotPlaceholder(activity, R.id.settingsAboutEffectiveAi)
        assertNotPlaceholder(activity, R.id.settingsAboutEffectiveBrush)
        assertNotPlaceholder(activity, R.id.settingsAboutEffectiveTether)
        assertNotPlaceholder(activity, R.id.settingsAboutEffectiveTier)
        assertNotPlaceholder(activity, R.id.settingsAboutEffectiveLivePreset)

        awaitCondition {
            activity.findViewById<LinearLayout>(R.id.settingsAboutModelsList).childCount ==
                AiModelCatalog.onDemandModels.size
        }
        val firstRow = activity.findViewById<LinearLayout>(R.id.settingsAboutModelsList)
            .getChildAt(0) as TextView
        assertTrue(
            "an uninstalled model must be reported as such",
            firstRow.text.contains(activity.getString(R.string.ai_models_status_not_installed))
        )
        assertNotPlaceholder(activity, R.id.settingsAboutModelsUsage)
    }

    @Test
    fun shouldStayUnexported_whenRegisteredInTheManifest() {
        val info = context.packageManager.getActivityInfo(
            ComponentName(context, SettingsCategoryActivity::class.java),
            0
        )
        assertFalse(
            "the level-two page is reachable only from the hub",
            info.exported
        )
    }

    @Test
    fun shouldRejectMissingUnknownAndCloudCategories_whenStarted() {
        listOf(null, "CLOUD", "NOT_A_CATEGORY").forEach { raw ->
            val error = assertThrows(IllegalArgumentException::class.java) {
                Robolectric.buildActivity(
                    SettingsCategoryActivity::class.java,
                    rawIntent(raw)
                ).setup()
            }
            assertTrue(
                "the page must reject '$raw' instead of guessing a page: ${error.message}",
                error.message.orEmpty().contains("Unsupported settings category")
            )
        }
    }

    private fun launch(category: SettingsCategory): ActivityController<SettingsCategoryActivity> =
        Robolectric.buildActivity(
            SettingsCategoryActivity::class.java,
            SettingsCategoryActivity.intentFor(context, category)
        ).setup()

    private fun rawIntent(raw: String?): Intent =
        Intent(context, SettingsCategoryActivity::class.java).apply {
            if (raw != null) putExtra(SettingsCategoryActivity.EXTRA_CATEGORY, raw)
        }

    private fun groupMarker(category: SettingsCategory): Int = groupMarkers().getValue(category)

    private fun groupMarkers(): Map<SettingsCategory, Int> = mapOf(
        SettingsCategory.TETHER to R.id.settingsAutoFollowSwitch,
        SettingsCategory.EDITOR to R.id.settingsPreviewResolutionValue,
        SettingsCategory.AI to R.id.settingsAiModelsRow,
        SettingsCategory.STORAGE to R.id.settingsStorageTotalValue,
        SettingsCategory.ABOUT to R.id.settingsAboutVersionValue
    )

    private fun switchState(activity: SettingsCategoryActivity, viewId: Int): Boolean =
        activity.findViewById<CompoundButton>(viewId).isChecked

    private fun text(activity: SettingsCategoryActivity, viewId: Int): String =
        activity.findViewById<TextView>(viewId).text.toString()

    private fun packagedVersionName(): String =
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()

    private fun packagedVersionCode(): Long = PackageInfoCompat.getLongVersionCode(
        context.packageManager.getPackageInfo(context.packageName, 0)
    )

    private fun assertNotPlaceholder(activity: SettingsCategoryActivity, viewId: Int) {
        val value = text(activity, viewId)
        assertTrue("$viewId must render a real value", value.isNotBlank())
        assertFalse(
            "$viewId must not stay at the placeholder",
            value == activity.getString(R.string.settings_storage_unknown)
        )
    }

    private fun awaitText(activity: SettingsCategoryActivity, viewId: Int, expected: String) {
        awaitCondition { text(activity, viewId) == expected }
        assertEquals(expected, text(activity, viewId))
    }

    private fun awaitDialog(): androidx.appcompat.app.AlertDialog = try {
        var dialog: androidx.appcompat.app.AlertDialog? = null
        awaitCondition {
            idleMainLooper()
            dialog = ShadowDialog.getLatestDialog() as? androidx.appcompat.app.AlertDialog
            dialog?.isShowing == true
        }
        checkNotNull(dialog)
    } catch (error: AssertionError) {
        throw AssertionError("Timed out waiting for a settings dialog", error)
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + AWAIT_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            idleMainLooper()
            if (condition()) return
            Thread.sleep(AWAIT_POLL_MS)
        }
        idleMainLooper()
        assertTrue("Timed out waiting for the settings page to settle", condition())
    }

    private fun idleMainLooper() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun storageDirectories(): List<File> = listOf(
        File(context.filesDir, StorageCategory.MODELS.directoryName),
        File(context.filesDir, StorageCategory.AI_EDITS.directoryName),
        File(context.filesDir, StorageCategory.LUTS.directoryName),
        File(context.filesDir, StorageCategory.SKY.directoryName),
        File(context.cacheDir, StorageCategory.PREVIEW_CACHE.directoryName)
    )

    private fun categoryDirectory(category: StorageCategory): File = when (category) {
        StorageCategory.PREVIEW_CACHE -> File(context.cacheDir, category.directoryName)
        else -> File(context.filesDir, category.directoryName)
    }

    private fun writeFile(category: StorageCategory, relativePath: String, bytes: Int) {
        val file = File(categoryDirectory(category), relativePath)
        val parent = checkNotNull(file.parentFile) { "No parent for $file" }
        if (!parent.isDirectory && !parent.mkdirs()) {
            throw IllegalStateException("Could not create $parent")
        }
        file.writeBytes(ByteArray(bytes) { 1 })
    }

    private companion object {
        const val AWAIT_TIMEOUT_MS = 5_000L
        const val AWAIT_POLL_MS = 5L
    }
}
