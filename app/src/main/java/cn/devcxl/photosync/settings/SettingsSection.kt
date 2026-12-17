package cn.devcxl.photosync.settings

import android.net.Uri
import android.widget.Toast

import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.lifecycle.lifecycleScope

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import cn.devcxl.photosync.R
import cn.devcxl.photosync.data.StorageUsageReporter
import cn.devcxl.photosync.editor.storage.SkyCustomAsset
import cn.devcxl.photosync.editor.storage.SkyCustomAssetStore
import cn.devcxl.photosync.editor.lut.CubeLutInfo
import cn.devcxl.photosync.editor.lut.CubeLutStore
import cn.devcxl.photosync.editor.settings.EditorSettings

/**
 * Controller behind exactly one level-two settings page.
 *
 * The activity inflates a single group layout and hands its binding to one section; the section owns
 * every read and write of that group, so a page never repaints controls it did not inflate. The
 * lifecycle contract is fixed (ADR 0014): [refresh] runs on every resume — including the editor
 * group, whose repaint used to be missing — and [release] runs from `onDestroy` so work started on
 * behalf of the page is cancelled explicitly instead of relying on `lifecycleScope` teardown.
 */
internal interface SettingsSection {

    /** Re-reads the persisted values (and starts any measurement) so the page shows current state. */
    fun refresh()

    /** Cancels page-scoped work and dismisses any dialog the section opened. */
    fun release()
}

/**
 * One boolean row: keeps its write handler attached while the switch is repainted from a refresh.
 *
 * The listener is detached for the programmatic `isChecked` assignment so a repaint can never write
 * a value back to preferences.
 */
internal class SettingsSwitchRow(
    private val view: SwitchCompat,
    private val onChange: (Boolean) -> Unit
) {

    /** Shows [checked] without echoing it back through [onChange]. */
    fun render(checked: Boolean) {
        view.setOnCheckedChangeListener(null)
        view.isChecked = checked
        view.setOnCheckedChangeListener { _, value -> onChange(value) }
    }
}

/** Content-addressed asset store a library row manages. */
internal enum class SettingsAssetKind {

    /** `.cube` 3D LUTs, listed by [CubeLutStore]. */
    LUT,

    /** Imported sky photographs, listed by [SkyCustomAssetStore]. */
    SKY
}

/**
 * Library dialog of one asset kind: listing, per-item delete and the SAF import handoff.
 *
 * The editor page hosts the LUT kind and the AI page the sky kind, so enumerating a store happens
 * only where the user asked for it — the hub and the storage page never list assets. Import stays
 * with the host activity's `OpenDocument` launcher: the section only requests it.
 */
internal class SettingsAssetLibrary(
    private val activity: AppCompatActivity,
    private val kind: SettingsAssetKind,
    private val onImportRequested: () -> Unit,
    private val lutStore: CubeLutStore = CubeLutStore(activity.filesDir),
    private val skyStore: SkyCustomAssetStore = SkyCustomAssetStore(activity.filesDir),
    private val editorSettings: EditorSettings = EditorSettings(activity),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val scope: CoroutineScope = activity.lifecycleScope
) {

    private val importer = SettingsAssetImporter(
        activity = activity,
        lutStore = lutStore,
        skyStore = skyStore,
        editorSettings = editorSettings,
        onFinished = ::onImportFinished
    )
    private var dialog: AlertDialog? = null
    private var listingJob: Job? = null

    /** Lists the store on [ioDispatcher] and shows the dialog. */
    fun open() {
        listingJob?.cancel()
        listingJob = scope.launch {
            when (kind) {
                SettingsAssetKind.LUT -> showLuts(withContext(ioDispatcher) { lutStore.installedLuts() })
                SettingsAssetKind.SKY -> showSkies(withContext(ioDispatcher) { skyStore.list() })
            }
        }
    }

    /** Imports the document the user selected through SAF. */
    fun importAsset(uri: Uri) {
        when (kind) {
            SettingsAssetKind.LUT -> importer.importLut(uri)
            SettingsAssetKind.SKY -> importer.importSky(uri)
        }
    }

    /** Cancels the pending listing and dismisses the dialog. */
    fun release() {
        listingJob?.cancel()
        listingJob = null
        dismissDialog()
    }

    private fun showLuts(luts: List<CubeLutInfo>) {
        val rows = luts.map { lut ->
            SettingsLibraryDialogView.Row(
                title = lut.displayName,
                subtitle = StorageUsageReporter.formatBytes(lut.byteSize)
            )
        }
        showLibraryDialog(
            titleRes = R.string.settings_lut_library_title,
            rows = rows,
            totalBytes = luts.sumOf { it.byteSize },
            onDeleteRow = { index -> confirmDelete(luts[index].displayName) { deleteLut(luts[index]) } }
        )
    }

    private fun showSkies(assets: List<SkyCustomAsset>) {
        val rows = assets.map { asset ->
            SettingsLibraryDialogView.Row(
                title = activity.getString(
                    R.string.settings_library_sky_row,
                    asset.width,
                    asset.height,
                    StorageUsageReporter.formatBytes(asset.byteSize)
                ),
                subtitle = asset.sha256.take(SHA_PREFIX_LENGTH)
            )
        }
        showLibraryDialog(
            titleRes = R.string.settings_sky_library_title,
            rows = rows,
            totalBytes = assets.sumOf { it.byteSize },
            onDeleteRow = { index ->
                val asset = assets[index]
                confirmDelete(asset.sha256.take(SHA_PREFIX_LENGTH)) { deleteSky(asset) }
            }
        )
    }

    private fun deleteLut(lut: CubeLutInfo) {
        scope.launch {
            val deleted = withContext(ioDispatcher) { lutStore.delete(lut.id) }
            if (deleted) {
                toastText(activity.getString(R.string.settings_library_deleted, lut.displayName))
                open()
            } else {
                toastRes(R.string.settings_library_delete_failed)
            }
        }
    }

    private fun deleteSky(asset: SkyCustomAsset) {
        scope.launch {
            val deleted = withContext(ioDispatcher) { skyStore.delete(asset.sha256) }
            if (deleted) {
                toastText(
                    activity.getString(
                        R.string.settings_library_deleted,
                        asset.sha256.take(SHA_PREFIX_LENGTH)
                    )
                )
                open()
            } else {
                toastRes(R.string.settings_library_delete_failed)
            }
        }
    }

    private fun onImportFinished(outcome: SettingsAssetImportOutcome) {
        when (outcome) {
            SettingsAssetImportOutcome.LUT_IMPORTED -> {
                toastRes(R.string.settings_lut_import_success)
                open()
            }
            SettingsAssetImportOutcome.LUT_WRONG_TYPE -> toastRes(R.string.settings_lut_import_wrong_type)
            SettingsAssetImportOutcome.LUT_FAILED -> toastRes(R.string.settings_lut_import_failed)
            SettingsAssetImportOutcome.SKY_IMPORTED -> {
                toastRes(R.string.settings_sky_import_success)
                open()
            }
            SettingsAssetImportOutcome.SKY_FAILED -> toastRes(R.string.settings_sky_import_failed)
        }
    }

    private fun showLibraryDialog(
        titleRes: Int,
        rows: List<SettingsLibraryDialogView.Row>,
        totalBytes: Long,
        onDeleteRow: (Int) -> Unit
    ) {
        dismissDialog()
        val shown = SettingsLibraryDialogView.show(
            activity = activity,
            titleRes = titleRes,
            totalBytes = totalBytes,
            rows = rows,
            onDeleteRow = onDeleteRow,
            onImport = onImportRequested
        )
        dialog = shown
        shown.setOnDismissListener {
            if (dialog === shown) dialog = null
        }
    }

    private fun confirmDelete(label: String, onConfirmed: () -> Unit) {
        // Close the library first so the confirmation and the reopened library never stack.
        dismissDialog()
        SettingsLibraryDialogView.confirmDelete(activity, label, onConfirmed)
    }

    private fun dismissDialog() {
        dialog?.dismiss()
        dialog = null
    }

    private fun toastRes(messageRes: Int) {
        Toast.makeText(activity, messageRes, Toast.LENGTH_SHORT).show()
    }

    private fun toastText(message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        /** Prefix of a content-addressed sky digest shown as its readable label. */
        const val SHA_PREFIX_LENGTH = 12
    }
}
