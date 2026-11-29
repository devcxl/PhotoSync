package cn.devcxl.photosync.activity

import java.io.IOException

import android.content.pm.PackageManager
import android.net.Uri
import android.widget.Toast

import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.R
import cn.devcxl.photosync.data.settings.AppSettings
import cn.devcxl.photosync.databinding.SettingsGroupAboutBinding
import cn.devcxl.photosync.ptp.diagnostics.AndroidDiagnosticSnapshotCollector
import cn.devcxl.photosync.ptp.diagnostics.DiagnosticReportBundler
import cn.devcxl.photosync.ptp.diagnostics.DiagnosticSanitizer
import cn.devcxl.photosync.ptp.diagnostics.SharedPrefsDiagnosticSaltStore

/**
 * Owns the USB/PTP connection diagnostics section inside `SettingsCategory.ABOUT`.
 *
 * Keeps export I/O and diagnostic UI actions separated from the static facts renderer so
 * [SettingsDiagnosticsSection] stays focused and single-responsibility.
 */
internal class SettingsPtpDiagnosticsController(
    private val activity: AppCompatActivity,
    private val binding: SettingsGroupAboutBinding,
    private val appSettings: AppSettings,
    private val onSaveArchiveRequested: (suggestedFileName: String) -> Unit,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val scope: CoroutineScope,
    private val logContentProvider: suspend () -> String? = { null }
) {

    private val snapshotCollector = AndroidDiagnosticSnapshotCollector(activity, appSettings)
    private var exportJob: Job? = null

    init {
        binding.settingsAboutPtpDiagSaveButton.setOnClickListener {
            onSaveArchiveRequested(DiagnosticReportBundler.defaultArchiveFileName(readVersionName()))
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

    /** Cancels any in-flight export job when the settings page is destroyed. */
    fun release() {
        exportJob?.cancel()
        exportJob = null
    }

    private suspend fun writeBundleToUri(uri: Uri): Boolean = try {
        val bundler = DiagnosticReportBundler(
            DiagnosticSanitizer(SharedPrefsDiagnosticSaltStore(activity))
        )
        val snapshot = snapshotCollector.collect()
        val logText = logContentProvider()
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

    private fun readVersionName(): String = try {
        activity.packageManager.getPackageInfo(activity.packageName, 0).versionName
            ?.takeIf { it.isNotBlank() }
            ?: "unknown"
    } catch (error: PackageManager.NameNotFoundException) {
        Timber.w(error, "Package version unavailable for diagnostic archive filename")
        "unknown"
    }
}
