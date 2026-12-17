package cn.devcxl.photosync.editor.ui

import android.view.View

import androidx.core.content.ContextCompat

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.domain.BaseLook

/**
 * Binds the visual state of the editor top bar (undo/redo enablement and alpha, `BaseLook` toggle,
 * Done spinner) to the edit history. Status-slot content (compare, export progress, feedback, new
 * photos) is owned by [cn.devcxl.photosync.editor.ui.workspace.EditorStatusSlot].
 *
 * Click and touch handlers are wired by [cn.devcxl.photosync.editor.ui.workspace.EditorWorkspaceController]
 * so the activity only assembles and forwards through the narrow workspace host.
 */
internal class EditorTopBarBinder(
    private val binding: ActivityEditorBinding,
    private val historyCoordinator: EditorHistoryCoordinator,
    private val isEditLocked: () -> Boolean = { false }
) {

    private var saving = false

    init {
        updateHistoryButtons()
    }

    /** Enables or dims undo/redo from the current history depth while no edit lock is active. */
    fun updateHistoryButtons() {
        val locked = isEditLocked()
        val canUndo = historyCoordinator.canUndo && !locked
        val canRedo = historyCoordinator.canRedo && !locked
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

    /** Shows an in-button circular spinner inside Done while preview persistence runs. */
    fun setSaving(saving: Boolean) {
        this.saving = saving
        binding.btnDone.isEnabled = !saving && !isEditLocked()
        val icon = if (saving) {
            null
        } else {
            ContextCompat.getDrawable(binding.btnDone.context, R.drawable.ic_editor_done_24)
        }
        binding.btnDone.setImageDrawable(icon)
        binding.btnDoneSpinner.visibility = if (saving) View.VISIBLE else View.GONE
    }

    /** Re-applies history/Done enablement after the shared edit lock toggles. */
    fun onEditLockChanged() {
        updateHistoryButtons()
        binding.btnDone.isEnabled = !saving && !isEditLocked()
    }

    /** Resets the Done save spinner and button state when the editor is destroyed. */
    fun release() {
        saving = false
        binding.btnDoneSpinner.visibility = View.GONE
        binding.btnDone.setImageDrawable(
            ContextCompat.getDrawable(binding.btnDone.context, R.drawable.ic_editor_done_24)
        )
        binding.btnDone.isEnabled = !isEditLocked()
        updateHistoryButtons()
    }

    private companion object {
        private const val DISABLED_ALPHA = 0.4f
    }
}
