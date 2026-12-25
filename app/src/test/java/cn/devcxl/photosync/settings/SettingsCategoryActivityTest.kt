package cn.devcxl.photosync.settings

import java.io.File
import java.io.RandomAccessFile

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
import android.widget.SeekBar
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
import cn.devcxl.photosync.editor.settings.RawDenoiseExportMode
import cn.devcxl.photosync.editor.settings.RawDenoiseIsoThreshold
import cn.devcxl.photosync.editor.settings.SettingsStorage
import cn.devcxl.photosync.editor.vision.AiModelCatalog
import cn.devcxl.photosync.editor.vision.AiModelSpec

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
        assertEquals(
            activity.getString(R.string.settings_value_denoise_auto),
            text(activity, R.id.settingsRawDenoiseModeValue)
        )
        assertEquals(
            activity.getString(R.string.settings_value_iso, 1600),
            text(activity, R.id.settingsRawDenoiseIsoValue)
        )
        assertEquals(
            activity.getString(R.string.settings_value_percent, 70),
            text(activity, R.id.settingsRawDenoiseStrengthValue)
        )
        assertEquals(
            activity.getString(R.string.settings_raw_denoise_model_missing),
            text(activity, R.id.settingsRawDenoiseModelValue)
        )
        assertTrue(
            "the auto mode must keep the threshold row interactive",
            activity.findViewById<View>(R.id.settingsRawDenoiseIsoRow).isEnabled
        )
    }

    @Test
    fun shouldDisableTheThresholdRow_whenTheModeIsNotAutoHighIso() {
        EditorSettings(context).aiRawDenoiseExportMode = RawDenoiseExportMode.ALWAYS
        val activity = launch(SettingsCategory.AI).get()

        val row = activity.findViewById<View>(R.id.settingsRawDenoiseIsoRow)
        assertFalse("always mode must not offer an ISO threshold", row.isEnabled)
        assertEquals(0.4f, row.alpha)
        row.performClick()
        assertNull(
            "a dimmed row must not open its picker",
            ShadowDialog.getLatestDialog()
        )
    }

    @Test
    fun shouldPersistTheRawDenoiseModeAndThreshold_whenTheirRowsChange() {
        val activity = launch(SettingsCategory.AI).get()
        val settings = EditorSettings(context)

        activity.findViewById<View>(R.id.settingsRawDenoiseModeRow).performClick()
        selectChoice(awaitDialog(), RawDenoiseExportMode.ALWAYS.ordinal)
        assertEquals(RawDenoiseExportMode.ALWAYS, settings.aiRawDenoiseExportMode)
        assertEquals(
            activity.getString(R.string.settings_value_denoise_always),
            text(activity, R.id.settingsRawDenoiseModeValue)
        )
        assertFalse(activity.findViewById<View>(R.id.settingsRawDenoiseIsoRow).isEnabled)

        settings.aiRawDenoiseExportMode = RawDenoiseExportMode.AUTO_HIGH_ISO
        val autoActivity = launch(SettingsCategory.AI).get()
        autoActivity.findViewById<View>(R.id.settingsRawDenoiseIsoRow).performClick()
        selectChoice(awaitDialog(), RawDenoiseIsoThreshold.ISO_6400.ordinal)

        assertEquals(RawDenoiseIsoThreshold.ISO_6400, settings.aiRawDenoiseIsoThreshold)
        assertEquals(
            autoActivity.getString(R.string.settings_value_iso, 6400),
            text(autoActivity, R.id.settingsRawDenoiseIsoValue)
        )
    }

    @Test
    fun shouldPersistTheRawDenoiseStrengthInSteps_whenTheRangeIsConfirmed() {
        val activity = launch(SettingsCategory.AI).get()
        val settings = EditorSettings(context)

        activity.findViewById<View>(R.id.settingsRawDenoiseStrengthRow).performClick()
        val dialog = awaitDialog()
        val seekBar = checkNotNull(findSeekBar(dialog)) { "the strength dialog must show a slider" }
        seekBar.progress = 15
        idleMainLooper()
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idleMainLooper()

        assertEquals(75, settings.aiRawDenoiseStrength)
        assertEquals(
            activity.getString(R.string.settings_value_percent, 75),
            text(activity, R.id.settingsRawDenoiseStrengthValue)
        )
    }

    @Test
    fun shouldShowTheInstalledModelStateAndOpenModelManagement_whenTheModelRowIsTapped() {
        writeModelFile(AiModelCatalog.RAW_DENOISE_TREENET_LIGHT)
        val activity = launch(SettingsCategory.AI).get()

        assertEquals(
            activity.getString(R.string.settings_raw_denoise_model_installed),
            text(activity, R.id.settingsRawDenoiseModelValue)
        )
        activity.findViewById<View>(R.id.settingsRawDenoiseModelRow).performClick()

        assertEquals(
            AiModelSettingsActivity::class.java.name,
            shadowOf(activity).nextStartedActivity.component?.className
        )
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
        val activity = launch(SettingsCategory.DIAGNOSTICS).get()

        assertEquals("1.22.0", text(activity, R.id.settingsDiagnosticsOrtVersionValue))
        assertNotPlaceholder(activity, R.id.settingsDiagnosticsRamTotalValue)
        assertNotPlaceholder(activity, R.id.settingsDiagnosticsRamTierValue)
        assertNotPlaceholder(activity, R.id.settingsDiagnosticsGlesDeviceValue)
        assertNotPlaceholder(activity, R.id.settingsDiagnosticsGlesRendererValue)
        assertNotPlaceholder(activity, R.id.settingsDiagnosticsGpuBlacklistValue)
        assertNotPlaceholder(activity, R.id.settingsDiagnosticsNetworkValue)
        assertNotPlaceholder(activity, R.id.settingsDiagnosticsEffectivePreview)
        assertNotPlaceholder(activity, R.id.settingsDiagnosticsEffectiveUndo)
        assertNotPlaceholder(activity, R.id.settingsDiagnosticsEffectiveAi)
        assertNotPlaceholder(activity, R.id.settingsDiagnosticsEffectiveBrush)
        assertNotPlaceholder(activity, R.id.settingsDiagnosticsEffectiveRawDenoiseMode)
        assertNotPlaceholder(activity, R.id.settingsDiagnosticsEffectiveRawDenoiseIso)
        assertNotPlaceholder(activity, R.id.settingsDiagnosticsEffectiveRawDenoiseStrength)
        assertNotPlaceholder(activity, R.id.settingsDiagnosticsEffectiveTether)
        assertNotPlaceholder(activity, R.id.settingsDiagnosticsEffectiveTier)
        assertNotPlaceholder(activity, R.id.settingsDiagnosticsEffectiveLivePreset)

        assertEquals(
            activity.getString(
                R.string.settings_effective_raw_denoise_mode,
                activity.getString(R.string.settings_value_denoise_auto)
            ),
            text(activity, R.id.settingsDiagnosticsEffectiveRawDenoiseMode)
        )
        assertEquals(
            activity.getString(
                R.string.settings_effective_raw_denoise_iso,
                activity.getString(R.string.settings_value_iso, 1600)
            ),
            text(activity, R.id.settingsDiagnosticsEffectiveRawDenoiseIso)
        )
        assertEquals(
            activity.getString(R.string.settings_effective_raw_denoise_strength, 70),
            text(activity, R.id.settingsDiagnosticsEffectiveRawDenoiseStrength)
        )

        awaitCondition {
            activity.findViewById<LinearLayout>(R.id.settingsDiagnosticsModelsList).childCount ==
                AiModelCatalog.onDemandModels.size
        }
        val firstRow = activity.findViewById<LinearLayout>(R.id.settingsDiagnosticsModelsList)
            .getChildAt(0) as TextView
        assertTrue(
            "an uninstalled model must be reported as such",
            firstRow.text.contains(activity.getString(R.string.ai_models_status_not_installed))
        )
        assertNotPlaceholder(activity, R.id.settingsDiagnosticsModelsUsage)
    }

    @Test
    fun shouldLaunchSafZipExport_whenSaveDiagnosticReportIsClicked() {
        val activity = launch(SettingsCategory.DIAGNOSTICS).get()

        assertNotPlaceholder(activity, R.id.settingsDiagnosticsPtpDiagPrivacyHint)
        activity.findViewById<View>(R.id.settingsDiagnosticsPtpDiagSaveButton).performClick()
        idleMainLooper()

        val requested = shadowOf(activity).nextStartedActivityForResult?.intent
        assertNotNull("the diagnostic save button must open SAF CreateDocument", requested)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, requested?.action)
        assertEquals("application/zip", requested?.type)
        val suggestedName = requested?.getStringExtra(Intent.EXTRA_TITLE).orEmpty()
        assertTrue("default filename must end with .zip: $suggestedName", suggestedName.endsWith(".zip"))
        assertTrue(
            "default filename must carry photosync-ptp-diag prefix: $suggestedName",
            suggestedName.startsWith("photosync-ptp-diag-")
        )
    }

    @Test
    fun shouldWriteValidSanitizedZipBundle_whenSafCreateDocumentReturnsTargetUri() {
        val activity = launch(SettingsCategory.DIAGNOSTICS).get()
        val outFile = File(context.cacheDir, "test-export-report.zip").apply { delete() }

        activity.findViewById<View>(R.id.settingsDiagnosticsPtpDiagSaveButton).performClick()
        idleMainLooper()
        val started = checkNotNull(shadowOf(activity).nextStartedActivityForResult) {
            "CreateDocument request must be launched"
        }
        shadowOf(activity).receiveResult(
            started.intent,
            android.app.Activity.RESULT_OK,
            Intent().setData(android.net.Uri.fromFile(outFile))
        )

        awaitCondition { outFile.isFile && outFile.length() > 0L }
        val entries = cn.devcxl.photosync.ptp.diagnostics.DiagnosticTestFixtures.unzipUtf8(outFile)
        assertEquals(setOf("environment.txt", "ptp-log.txt"), entries.keys)
        assertTrue(entries.getValue("environment.txt").contains("app_version="))
        assertTrue(entries.getValue("ptp-log.txt").contains("No historical"))
        outFile.delete()
    }

    @Test
    fun shouldShareSanitizedZipViaFileProviderAndCleanStaleTempFiles_whenShareClicked() {
        val shareDir = File(context.cacheDir, "ptp_diag_share").apply {
            deleteRecursively()
            mkdirs()
        }
        val stale = File(shareDir, "stale-old-report.zip").apply { writeText("old") }
        val activity = launch(SettingsCategory.DIAGNOSTICS).get()

        activity.findViewById<View>(R.id.settingsDiagnosticsPtpDiagShareButton).performClick()

        var chooser: Intent? = null
        awaitCondition {
            chooser = shadowOf(activity).nextStartedActivity
            chooser != null
        }
        assertEquals(Intent.ACTION_CHOOSER, chooser?.action)
        @Suppress("DEPRECATION")
        val target = chooser?.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        assertNotNull("Chooser must wrap an ACTION_SEND intent", target)
        assertEquals(Intent.ACTION_SEND, target?.action)
        assertEquals("application/zip", target?.type)
        assertTrue(
            "Share intent must grant read URI permission",
            ((target?.flags ?: 0) and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0
        )
        @Suppress("DEPRECATION")
        val uri = target?.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM)
        assertNotNull("Share intent must carry EXTRA_STREAM URI", uri)
        assertEquals("${context.packageName}.ptp_diag_fileprovider", uri?.authority)
        assertFalse("Stale temporary zip must be removed before sharing", stale.exists())

        val generatedFiles = shareDir.listFiles().orEmpty().filter { it.name.endsWith(".zip") }
        assertEquals("Exactly one fresh share zip should exist", 1, generatedFiles.size)
        val entries = cn.devcxl.photosync.ptp.diagnostics.DiagnosticTestFixtures.unzipUtf8(generatedFiles.single())
        assertEquals(setOf("environment.txt", "ptp-log.txt"), entries.keys)
        shareDir.deleteRecursively()
    }

    @Test
    fun shouldDisableDiagnosticClearAndShowEmptySummary_whenNoDiagnosticLogsExist() {
        File(context.cacheDir, "ptp_diagnostics").deleteRecursively()
        val activity = launch(SettingsCategory.DIAGNOSTICS).get()

        awaitText(
            activity,
            R.id.settingsDiagnosticsPtpDiagStatus,
            activity.getString(R.string.settings_diagnostics_ptp_diag_status_empty)
        )
        assertFalse(
            "Clear button must be disabled when no diagnostic log files exist",
            activity.findViewById<View>(R.id.settingsDiagnosticsPtpDiagClearButton).isEnabled
        )
        assertTrue(activity.findViewById<View>(R.id.settingsDiagnosticsPtpDiagSaveButton).isEnabled)
        assertTrue(activity.findViewById<View>(R.id.settingsDiagnosticsPtpDiagShareButton).isEnabled)
    }

    @Test
    fun shouldShowRecordedUsageClearWithConfirmationAndRotateSalt_whenDiagnosticLogsExist() {
        val diagDir = File(context.cacheDir, "ptp_diagnostics").apply {
            deleteRecursively()
            mkdirs()
        }
        val logFile = File(diagDir, "ptp-current.log").apply {
            writeText("2026-11-30T15:00:00Z [s1] [ptp] tx op=0x1002 code=0x201e\n")
        }
        val saltStore = cn.devcxl.photosync.ptp.diagnostics.SharedPrefsDiagnosticSaltStore(context)
        val beforeFingerprint = cn.devcxl.photosync.ptp.diagnostics.DiagnosticSanitizer(saltStore)
            .fingerprintSerial("BODY-SN-777")

        val activity = launch(SettingsCategory.DIAGNOSTICS).get()
        val expectedUsage = activity.getString(
            R.string.settings_diagnostics_ptp_diag_status_usage,
            StorageUsageReporter.formatBytes(logFile.length())
        )
        awaitText(activity, R.id.settingsDiagnosticsPtpDiagStatus, expectedUsage)
        assertTrue(activity.findViewById<View>(R.id.settingsDiagnosticsPtpDiagClearButton).isEnabled)

        activity.findViewById<View>(R.id.settingsDiagnosticsPtpDiagClearButton).performClick()
        val dialog = awaitDialog()
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idleMainLooper()

        awaitText(
            activity,
            R.id.settingsDiagnosticsPtpDiagStatus,
            activity.getString(R.string.settings_diagnostics_ptp_diag_status_empty)
        )
        assertFalse(activity.findViewById<View>(R.id.settingsDiagnosticsPtpDiagClearButton).isEnabled)
        assertTrue(
            "Rolling diagnostic files must be deleted after clearing",
            diagDir.listFiles().orEmpty().isEmpty()
        )
        val afterFingerprint = cn.devcxl.photosync.ptp.diagnostics.DiagnosticSanitizer(saltStore)
            .fingerprintSerial("BODY-SN-777")
        assertTrue(
            "Clearing diagnostic logs must rotate the installation serial salt",
            beforeFingerprint != afterFingerprint
        )
    }

    @Test
    fun shouldRenderOnlyAboutContent_whenAboutPageIsOpened() {
        val activity = launch(SettingsCategory.ABOUT).get()

        assertEquals(
            activity.getString(
                R.string.settings_about_version_value,
                packagedVersionName(),
                packagedVersionCode()
            ),
            text(activity, R.id.settingsAboutVersionValue)
        )
        assertEquals(activity.getString(R.string.app_name), text(activity, R.id.settingsAboutAppNameValue))
        assertNotNull(activity.findViewById<View>(R.id.settingsAboutLicenseRow))
        assertEquals(
            activity.getString(R.string.settings_about_project_value),
            text(activity, R.id.settingsAboutProjectValue)
        )
        assertNull(
            "the About page must not host diagnostics controls",
            activity.findViewById<View>(R.id.settingsDiagnosticsPtpDiagSaveButton)
        )
        assertNull(activity.findViewById<View>(R.id.settingsDiagnosticsOrtVersionValue))
    }

    @Test
    fun shouldShowBundledLicenseText_whenLicenseRowIsClicked() {
        val activity = launch(SettingsCategory.ABOUT).get()
        activity.findViewById<View>(R.id.settingsAboutLicenseRow).performClick()

        var dialog: androidx.appcompat.app.AlertDialog? = null
        awaitCondition {
            idleMainLooper()
            dialog = ShadowDialog.getLatestDialog() as? androidx.appcompat.app.AlertDialog
            dialog?.isShowing == true
        }
        val text = dialog!!.findViewById<TextView>(R.id.settingsAboutLicenseText)?.text?.toString().orEmpty()
        assertTrue("license dialog must include third-party notices", text.contains("LibRaw"))
        assertTrue("license dialog must include the MIT license", text.contains("MIT License"))
    }

    @Test
    fun shouldOpenProjectHomepage_whenProjectRowIsClicked() {
        val activity = launch(SettingsCategory.ABOUT).get()

        activity.findViewById<View>(R.id.settingsAboutProjectRow).performClick()

        val started = shadowOf(activity).nextStartedActivity
        assertNotNull(started)
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertEquals(
            "https://github.com/devcxl/PhotoSync",
            started.data?.toString()
        )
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
        SettingsCategory.DIAGNOSTICS to R.id.settingsDiagnosticsOrtVersionValue,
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

    /** Triggers the single-choice item listener of [dialog] without relying on a laid-out list. */
    private fun selectChoice(dialog: androidx.appcompat.app.AlertDialog, index: Int) {
        val list = checkNotNull(dialog.listView) { "the dialog has no choice list" }
        val listener = checkNotNull(list.onItemClickListener) {
            "the dialog list has no item listener"
        }
        listener.onItemClick(list, null, index, index.toLong())
    }

    /** Finds the first [SeekBar] inside [dialog]'s content window. */
    private fun findSeekBar(dialog: androidx.appcompat.app.AlertDialog): SeekBar? {
        val decor = dialog.window?.decorView ?: return null
        return findFirst(decor, SeekBar::class.java)
    }

    private fun <T : View> findFirst(root: View, type: Class<T>): T? {
        if (type.isInstance(root)) return type.cast(root)
        if (root is android.view.ViewGroup) {
            for (index in 0 until root.childCount) {
                findFirst(root.getChildAt(index), type)?.let { return it }
            }
        }
        return null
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

    /** Creates the pinned model file with its exact byte size so `isInstalled` sees it. */
    private fun writeModelFile(spec: AiModelSpec) {
        val file = File(
            context.filesDir,
            "${AiModelCatalog.MODELS_DIR_NAME}/${spec.id}/${spec.fileName}"
        )
        val parent = checkNotNull(file.parentFile) { "No parent for $file" }
        if (!parent.isDirectory && !parent.mkdirs()) {
            throw IllegalStateException("Could not create $parent")
        }
        RandomAccessFile(file, "rw").use { it.setLength(spec.byteSize) }
    }

    private companion object {
        const val AWAIT_TIMEOUT_MS = 5_000L
        const val AWAIT_POLL_MS = 5L
    }
}
