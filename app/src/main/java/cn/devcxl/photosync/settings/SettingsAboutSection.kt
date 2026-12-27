package cn.devcxl.photosync.settings

import java.io.IOException

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.view.LayoutInflater
import android.widget.TextView
import android.widget.Toast

import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.pm.PackageInfoCompat
import androidx.lifecycle.lifecycleScope

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.R
import cn.devcxl.photosync.databinding.DialogAboutLicenseBinding
import cn.devcxl.photosync.databinding.SettingsGroupAboutBinding

/**
 * "About" group: app identity, version, in-app open-source licenses and the project homepage.
 *
 * Reads only local metadata and bundled assets; performs no network I/O on open and never exposes
 * device or diagnostic facts.
 */
internal class SettingsAboutSection(
    private val activity: AppCompatActivity,
    private val binding: SettingsGroupAboutBinding,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val scope: CoroutineScope = activity.lifecycleScope
) : SettingsSection {

    private var licenseJob: Job? = null
    private var licenseDialog: AlertDialog? = null

    fun showAbout() {
        binding.settingsAboutAppNameValue.setText(R.string.app_name)
        binding.settingsAboutLicenseRow.setOnClickListener { openLicenses() }
        binding.settingsAboutProjectRow.setOnClickListener { openProjectHome() }
        renderVersion()
    }

    override fun refresh() {
        showAbout()
    }

    override fun release() {
        licenseJob?.cancel()
        licenseJob = null
        licenseDialog?.dismiss()
        licenseDialog = null
    }

    private fun renderVersion() {
        val info = try {
            activity.packageManager.getPackageInfo(activity.packageName, 0)
        } catch (error: android.content.pm.PackageManager.NameNotFoundException) {
            Timber.w(error, "Package info unavailable for the about page")
            null
        }
        val versionName = info?.versionName?.takeIf { it.isNotBlank() }
            ?: activity.getString(R.string.settings_about_version_unknown)
        val versionCode = info?.let { PackageInfoCompat.getLongVersionCode(it) } ?: 0L
        binding.settingsAboutVersionValue.text = activity.getString(
            R.string.settings_about_version_value,
            versionName,
            versionCode
        )
    }

    private fun openLicenses() {
        licenseJob?.cancel()
        licenseJob = scope.launch {
            val text = try {
                withContext(ioDispatcher) { readLicenseText() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: IOException) {
                Timber.w(error, "About license assets could not be read")
                Toast.makeText(
                    activity,
                    R.string.settings_about_license_load_failed,
                    Toast.LENGTH_SHORT
                ).show()
                return@launch
            }
            showLicenseDialog(text)
        }
    }

    private fun readLicenseText(): String {
        val thirdParty = activity.assets.open(THIRD_PARTY_NOTICES_ASSET).bufferedReader().use {
            it.readText()
        }
        val license = activity.assets.open(LICENSE_ASSET).bufferedReader().use { it.readText() }
        return thirdParty.trimEnd() + "\n\n" + license.trim()
    }

    private fun showLicenseDialog(text: String) {
        licenseDialog?.dismiss()
        val content = DialogAboutLicenseBinding.inflate(LayoutInflater.from(activity))
        content.settingsAboutLicenseText.text = text
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.settings_about_license_title)
            .setView(content.root)
            .setPositiveButton(R.string.settings_library_close, null)
            .show()
        licenseDialog = dialog
        dialog.setOnDismissListener {
            if (licenseDialog === dialog) licenseDialog = null
        }
    }

    private fun openProjectHome() {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(PROJECT_HOME_URL))
        try {
            activity.startActivity(intent)
        } catch (error: ActivityNotFoundException) {
            Timber.w(error, "No browser available for the project homepage")
            Toast.makeText(
                activity,
                R.string.settings_about_project_no_browser,
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    internal companion object {
        const val THIRD_PARTY_NOTICES_ASSET = "THIRD_PARTY_NOTICES.md"
        const val LICENSE_ASSET = "LICENSE"
        const val PROJECT_HOME_URL = "https://github.com/devcxl/PhotoSync"
    }
}
