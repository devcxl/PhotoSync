package cn.devcxl.photosync.activity

import android.net.Uri

import androidx.appcompat.app.AppCompatActivity

import cn.devcxl.photosync.R
import cn.devcxl.photosync.databinding.SettingsGroupEditorBinding
import cn.devcxl.photosync.editor.settings.EditorSettings
import cn.devcxl.photosync.editor.settings.PreviewMaxEdge

/**
 * "Editor" page: preview resolution, export quality, undo depth and the LUT library.
 *
 * This group is the one that used to be painted only once in `onCreate`, so a value changed in the
 * editor showed a stale number after returning. Level-two navigation fixes it structurally:
 * [refresh] runs from `onResume` for every category (ADR 0014 decision 5).
 */
internal class SettingsEditorSection(
    private val activity: AppCompatActivity,
    private val binding: SettingsGroupEditorBinding,
    onLutImportRequested: () -> Unit,
    private val editorSettings: EditorSettings = EditorSettings(activity),
    private val library: SettingsAssetLibrary = SettingsAssetLibrary(
        activity = activity,
        kind = SettingsAssetKind.LUT,
        onImportRequested = onLutImportRequested,
        editorSettings = editorSettings
    )
) : SettingsSection {

    init {
        binding.settingsPreviewResolutionRow.setOnClickListener { choosePreviewMaxEdge() }
        binding.settingsExportQualityRow.setOnClickListener { chooseExportQuality() }
        binding.settingsUndoDepthRow.setOnClickListener { chooseUndoDepth() }
        binding.settingsLutLibraryRow.setOnClickListener { library.open() }
    }

    /** Repaints the three numeric values from preferences. */
    override fun refresh() {
        renderValues()
    }

    /** Dismisses the LUT library dialog and cancels its listing. */
    override fun release() {
        library.release()
    }

    /** Imports the `.cube` document selected through the host activity's SAF launcher. */
    fun importLut(uri: Uri) {
        library.importAsset(uri)
    }

    private fun renderValues() {
        binding.settingsPreviewResolutionValue.text =
            activity.getString(R.string.settings_value_px, editorSettings.previewMaxEdge.maxEdgePx)
        binding.settingsExportQualityValue.text =
            activity.getString(R.string.settings_value_number, editorSettings.exportJpegQuality)
        binding.settingsUndoDepthValue.text =
            activity.getString(R.string.settings_value_number, editorSettings.undoDepth)
    }

    private fun choosePreviewMaxEdge() {
        val options = PreviewMaxEdge.entries
        SettingsControlDialogs.showChoice(
            activity,
            titleRes = R.string.settings_preview_resolution,
            labels = options.map { activity.getString(R.string.settings_value_px, it.maxEdgePx) },
            selectedIndex = options.indexOf(editorSettings.previewMaxEdge)
        ) { index ->
            editorSettings.previewMaxEdge = options[index]
            renderValues()
        }
    }

    private fun chooseExportQuality() {
        SettingsControlDialogs.showRange(
            activity,
            titleRes = R.string.settings_export_quality,
            range = EditorSettings.MIN_EXPORT_JPEG_QUALITY..EditorSettings.MAX_EXPORT_JPEG_QUALITY,
            current = editorSettings.exportJpegQuality,
            formatter = { activity.getString(R.string.settings_value_number, it) }
        ) { value ->
            editorSettings.exportJpegQuality = value
            renderValues()
        }
    }

    private fun chooseUndoDepth() {
        SettingsControlDialogs.showRange(
            activity,
            titleRes = R.string.settings_undo_depth,
            range = EditorSettings.MIN_UNDO_DEPTH..EditorSettings.MAX_UNDO_DEPTH,
            current = editorSettings.undoDepth,
            formatter = { activity.getString(R.string.settings_value_number, it) }
        ) { value ->
            editorSettings.undoDepth = value
            renderValues()
        }
    }
}
