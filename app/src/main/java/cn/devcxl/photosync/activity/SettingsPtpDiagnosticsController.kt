package cn.devcxl.photosync.activity

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.widget.Toast

import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.App
import cn.devcxl.photosync.R
import cn.devcxl.photosync.data.StorageUsageReporter
import cn.devcxl.photosync.data.settings.AppSettings
import cn.devcxl.photosync.databinding.SettingsGroupAboutBinding
import cn.devcxl.photosync.ptp.diagnostics.AndroidDiagnosticSnapshotCollector
import cn.devcxl.photosync.ptp.diagnostics.DiagnosticReportBundler
import cn.devcxl.photosync.ptp.diagnostics.RollingPtpDiagnosticStore
import cn.devcxl.photosync.ptp.diagnostics.SharedPrefsDiagnosticSaltStore

/**
 * Owns the USB/PTP connection diagnostics section inside `SettingsCategory.ABOUT`.
 *
 * Keeps export/share/clear I/O and diagnostic UI actions separated from the static facts renderer
 * so [SettingsDiagnosticsSection] stays focused and single-responsibility.
 */
internal class SettingsPtpDiagnosticsController(
    private val activity: AppCompatActivity,
    private val binding: SettingsGroupAboutBinding,
    private val appSettings: AppSettings,
    private val onSaveArchiveRequested: (suggestedFileName: String) -> Unit,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val scope: CoroutineScope,
    private val diagnosticStore: RollingPtpDiagnosticStore = resolveDiagnosticStore(activity)
) {

    private val snapshotCollector = AndroidDiagnosticSnapshotCollector(activity, appSettings)
    private var statusJob: Job? = null
    private var exportJob: Job? = null
    private var clearDialog: AlertDialog? = null

    init {
        binding.settingsAboutPtpDiagSaveButton.setOnClickListener {
            onSaveArchiveRequested(DiagnosticReportBundler.defaultArchiveFileName(readVersionName()))
        }
        binding.settingsAboutPtpDiagShareButton.setOnClickListener {
            shareArchive()
        }
        binding.settingsAboutPtpDiagClearButton.setOnClickListener {
            confirmClearLogs()
        }
    }

    /** Re-reads the recorded diagnostic byte count and updates the status summary and Clear state. */
    fun refresh() {
        statusJob?.cancel()
        statusJob = scope.launch {
            val bytes = withContext(ioDispatcher) { diagnosticStore.recordedBytes() }
            renderStatus(bytes)
        }
    }

    /** Writes the sanitized `.zip` diagnostic bundle into the SAF target [uri]. */
    fun exportArchiveTo(uri: Uri) {
        exportJob?.cancel()
        exportJob = scope.launch {
            val saved = withContext(ioDispatcher) { writeBundleToUri(uri) }
            val messageRes = if (saved) {
                R.string.settings_about_ptp_diag_saved
            } else {
                R.string.settings_about_ptp_diag_export_failed
            }
            Toast.makeText(activity, messageRes, Toast.LENGTH_SHORT).show()
        }
    }

    /** Cancels in-flight jobs and dismisses any confirmation dialog on page teardown. */
    fun release() {
        statusJob?.cancel()
        statusJob = null
        exportJob?.cancel()
        exportJob = null
        clearDialog?.dismiss()
        clearDialog = null
    }

    private fun renderStatus(bytes: Long) {
        val hasLogs = bytes > 0L
        binding.settingsAboutPtpDiagStatus.text = if (hasLogs) {
            activity.getString(
                R.string.settings_about_ptp_diag_status_usage,
                StorageUsageReporter.formatBytes(bytes)
            )
        } else {
            activity.getString(R.string.settings_about_ptp_diag_status_empty)
        }
        binding.settingsAboutPtpDiagClearButton.isEnabled = hasLogs
        val colorRes = if (hasLogs) R.color.darkroom_text_secondary else R.color.darkroom_text_muted
        binding.settingsAboutPtpDiagClearButton.setTextColor(ContextCompat.getColor(activity, colorRes))
    }

    private fun confirmClearLogs() {
        clearDialog?.dismiss()
        clearDialog = AlertDialog.Builder(activity)
            .setTitle(R.string.settings_about_ptp_diag_clear_title)
            .setMessage(R.string.settings_about_ptp_diag_clear_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.settings_dialog_confirm) { _, _ -> clearLogs() }
            .show()
    }

    private fun clearLogs() {
        exportJob?.cancel()
        exportJob = scope.launch {
            withContext(ioDispatcher) {
                diagnosticStore.clearAndRotateSalt(extraCleanupDir = File(activity.cacheDir, SHARE_DIR_NAME))
            }
            renderStatus(0L)
            Toast.makeText(activity, R.string.settings_about_ptp_diag_cleared, Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareArchive() {
        exportJob?.cancel()
        exportJob = scope.launch {
            val shareUri = withContext(ioDispatcher) { prepareShareFileUri() }
            if (shareUri == null) {
                Toast.makeText(activity, R.string.settings_about_ptp_diag_export_failed, Toast.LENGTH_SHORT).show()
                return@launch
            }
            launchShareChooser(shareUri)
        }
    }

    private suspend fun prepareShareFileUri(): Uri? = try {
        val shareDir = File(activity.cacheDir, SHARE_DIR_NAME)
        cleanShareDirectory(shareDir)
        if (!shareDir.isDirectory && !shareDir.mkdirs()) {
            throw IOException("Unable to create diagnostic share directory")
        }
        val fileName = DiagnosticReportBundler.defaultArchiveFileName(readVersionName())
        val target = File(shareDir, fileName)
        val bundler = buildBundler()
        val snapshot = snapshotCollector.collect()
        val logText = diagnosticStore.readMergedLog()
        FileOutputStream(target).use { out ->
            bundler.writeZip(out, snapshot) { logText }
        }
        FileProvider.getUriForFile(activity, "${activity.packageName}$FILE_PROVIDER_SUFFIX", target)
    } catch (error: IOException) {
        Timber.w(error, "Failed to write diagnostic zip for sharing")
        null
    } catch (error: IllegalArgumentException) {
        Timber.w(error, "FileProvider rejected diagnostic share path")
        null
    } catch (error: RuntimeException) {
        Timber.w(error, "Unexpected failure preparing diagnostic share zip")
        null
    }

    private fun launchShareChooser(shareUri: Uri) {
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = DiagnosticReportBundler.MIME_ZIP
            putExtra(Intent.EXTRA_STREAM, shareUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(
            sendIntent,
            activity.getString(R.string.settings_about_ptp_diag_share_chooser)
        )
        try {
            activity.startActivity(chooser)
        } catch (error: ActivityNotFoundException) {
            Timber.w(error, "No share target available for diagnostic archive")
            Toast.makeText(activity, R.string.settings_about_ptp_diag_share_no_app, Toast.LENGTH_SHORT).show()
        }
    }

    private suspend fun writeBundleToUri(uri: Uri): Boolean = try {
        val bundler = buildBundler()
        val snapshot = snapshotCollector.collect()
        val logText = diagnosticStore.readMergedLog()
        val output = activity.contentResolver.openOutputStream(uri)
            ?: throw IOException("ContentResolver returned null output stream")
        output.use { stream ->
            bundler.writeZip(stream, snapshot) { logText }
        }
        true
    } catch (error: IOException) {
        Timber.w(error, "Failed to write diagnostic zip to SAF document")
        false
    } catch (error: SecurityException) {
        Timber.w(error, "Permission denied while writing diagnostic zip")
        false
    } catch (error: RuntimeException) {
        Timber.w(error, "Unexpected failure while exporting diagnostic zip")
        false
    }

    private fun buildBundler(): DiagnosticReportBundler =
        DiagnosticReportBundler(diagnosticStore.sanitizer)

    private fun cleanShareDirectory(dir: File) {
        if (!dir.isDirectory) return
        dir.listFiles()?.forEach { child ->
            if (!child.deleteRecursively()) {
                Timber.w("Could not remove stale diagnostic share entry")
            }
        }
    }

    private fun readVersionName(): String = try {
        activity.packageManager.getPackageInfo(activity.packageName, 0).versionName
            ?.takeIf { it.isNotBlank() }
            ?: "unknown"
    } catch (error: PackageManager.NameNotFoundException) {
        Timber.w(error, "Package version unavailable for diagnostic archive filename")
        "unknown"
    }

    companion object {
        internal const val SHARE_DIR_NAME = "ptp_diag_share"
        internal const val FILE_PROVIDER_SUFFIX = ".ptp_diag_fileprovider"

        internal fun resolveDiagnosticStore(activity: AppCompatActivity): RollingPtpDiagnosticStore =
            (activity.application as? App)?.ptpDiagnosticStore
                ?: RollingPtpDiagnosticStore(
                    directory = File(activity.cacheDir, RollingPtpDiagnosticStore.DIR_NAME),
                    saltStore = SharedPrefsDiagnosticSaltStore(activity)
                )
    }
}
