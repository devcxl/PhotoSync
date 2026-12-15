package cn.devcxl.photosync.editor.ui

import android.view.View

import androidx.core.content.ContextCompat

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.domain.BaseLook

/**
 * Binds the visual state of the editor top bar (undo/redo enablement and alpha, `BaseLook` toggle,
 * Done/Export spinners, compare pill) to the edit history.
 *
 * Click and touch handlers are wired by [cn.devcxl.photosync.editor.ui.workspace.EditorWorkspaceController]
 * so the activity only assembles and forwards through the narrow workspace host.
 */
internal class EditorTopBarBinder(
    private val binding: ActivityEditorBinding,
    private val historyCoordinator: EditorHistoryCoordinator
) {

    init {
        updateHistoryButtons()
    }

    /** Enables or dims undo/redo from the current history depth. */
    fun updateHistoryButtons() {
        val canUndo = historyCoordinator.canUndo
        val canRedo = historyCoordinator.canRedo
        binding.btnUndo.isEnabled = canUndo
        binding.btnRedo.isEnabled = canRedo
        binding.btnUndo.alpha = if (canUndo) 1.0f else DISABLED_ALPHA
        binding.btnRedo.alpha = if (canRedo) 1.0f else DISABLED_ALPHA
    }

    /** Shows the `BaseLook` pill only for linear RAW sources and selects [baseLook]. */
    fun updateBaseLookPill(baseLook: BaseLook, visible: Boolean) {
        binding.baseLookToggle.visibility = if (visible) View.VISIBLE else View.GONE
        binding.baseLookToggleSlot.visibility = if (visible) View.VISIBLE else View.GONE
        binding.baseLookToggle.setLook(baseLook)
    }

    /** Shows or hides the in-button spinner and full-resolution export progress overlay. */
    fun setExporting(exporting: Boolean) {
        binding.btnExport.isEnabled = !exporting
        val icon = if (exporting) {
            null
        } else {
            ContextCompat.getDrawable(binding.btnExport.context, R.drawable.ic_editor_export_24)
        }
        binding.btnExport.setImageDrawable(icon)
        binding.btnExportSpinner.visibility = if (exporting) View.VISIBLE else View.GONE
        fadeOverlay(binding.exportProgressOverlay, exporting)
    }

    /** Shows an in-button circular spinner inside Done while preview persistence runs. */
    fun setSaving(saving: Boolean) {
        binding.btnDone.isEnabled = !saving
        val icon = if (saving) {
            null
        } else {
            ContextCompat.getDrawable(binding.btnDone.context, R.drawable.ic_editor_done_24)
        }
        binding.btnDone.setImageDrawable(icon)
        binding.btnDoneSpinner.visibility = if (saving) View.VISIBLE else View.GONE
    }

    /** Shows or hides the "comparing original" status pill. */
    fun setComparePillVisible(comparing: Boolean) {
        binding.compareStatusPill.visibility = if (comparing) View.VISIBLE else View.GONE
    }

    private fun fadeOverlay(overlay: View, visible: Boolean) {
        overlay.animate().cancel()
        if (visible) {
            overlay.alpha = 0.0f
            overlay.visibility = View.VISIBLE
            overlay.animate().alpha(1.0f).setDuration(OVERLAY_FADE_MS).withEndAction(null).start()
        } else if (overlay.visibility == View.VISIBLE) {
            overlay.animate()
                .alpha(0.0f)
                .setDuration(OVERLAY_FADE_MS)
                .withEndAction { overlay.visibility = View.GONE }
                .start()
        }
    }

    private companion object {
        private const val DISABLED_ALPHA = 0.4f
        private const val OVERLAY_FADE_MS = 180L
    }
}
