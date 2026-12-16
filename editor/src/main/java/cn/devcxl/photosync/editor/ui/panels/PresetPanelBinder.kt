package cn.devcxl.photosync.editor.ui.panels

import java.io.IOException
import java.util.UUID

import android.content.Context
import android.view.View
import android.widget.PopupMenu

import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import timber.log.Timber

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.contract.EditStore
import cn.devcxl.photosync.editor.contract.EditorHostRegistry
import cn.devcxl.photosync.editor.contract.UserPresetRecord
import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditGraphJsonCodec
import cn.devcxl.photosync.editor.domain.EditParameterKey
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.PresetGraphMerger
import cn.devcxl.photosync.editor.ui.AndroidEditorModalPresenter
import cn.devcxl.photosync.editor.ui.EditorFeedback
import cn.devcxl.photosync.editor.ui.NoOpEditorFeedback
import cn.devcxl.photosync.editor.ui.widgets.PresetPanelView
import cn.devcxl.photosync.editor.ui.workspace.EditorModalRequest
import cn.devcxl.photosync.editor.ui.workspace.EditorModalRequester

/**
 * Binds the `预设` panel to the host `EditStore`: saves the current look, applies a preset onto the
 * live graph, renames/deletes user presets and toggles the `LiveTetherPreset`.
 *
 * Applying a preset is a real undo step under [EditParameterKey.PRESET], so one `撤销` returns to the
 * previous grade instead of a half-applied mixture of both. Tapping `无预设` clears the whole graph —
 * grade, portrait and frame geometry — back to the imported original.
 */
internal class PresetPanelBinder(
    private val context: Context,
    private val binding: ActivityEditorBinding,
    private val undoController: EditorUndoController,
    private val owner: LifecycleOwner,
    private val feedback: EditorFeedback = NoOpEditorFeedback,
    private val host: Host,
    private val modalRequester: EditorModalRequester? = null,
    private val isEditLocked: () -> Boolean = { false },
    private val onControlsChanged: () -> Unit = {}
) {

    /** Callbacks the activity implements when a preset changes the graph. */
    interface Host {
        /** A preset (or the `无预设` chip) changed the graph; render at full quality. */
        fun onPresetApplied(graph: EditGraph)

        /**
         * Clears the photo back to its original: grade, portrait and frame geometry.
         *
         * @return False when the photo is already untouched.
         */
        fun onPresetCleared(): Boolean

        /** The active `LiveTetherPreset` changed. */
        fun onLiveTetherPresetChanged(presetId: String?)
    }

    private val store: EditStore?
        get() = EditorHostRegistry.editStore

    private var cachedPresets: List<UserPresetRecord> = emptyList()

    private val panel = PresetPanelView(
        context = context,
        binding = binding.presetPanel,
        onSaveCurrent = ::saveCurrentGraphAsPreset,
        onNoPreset = ::clearPresetAxes,
        onPresetSelected = ::applyPreset,
        onPresetLongPressed = ::showPresetMenu
    )

    init {
        observePresetLibrary()
    }

    /** Shows the panel only for the `预设` group. */
    fun setVisible(visible: Boolean) = panel.setVisible(visible)

    /** Re-highlights whichever preset matches [graph], or `无预设` on a neutral graph. */
    fun refresh(graph: EditGraph) {
        val matched = PresetGraphMerger.matchingPresetId(
            graph,
            cachedPresets.map { it.id to it.graphSubsetJson }
        )
        panel.select(matched)
    }

    /** Key of the selected preset chip for session memory. */
    fun currentSelectedKey(): String? = panel.selectedKey

    private fun observePresetLibrary() {
        val currentStore = store
        if (currentStore == null) {
            Timber.w("Preset library unavailable: the host never installed an EditStore")
            return
        }
        owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    currentStore.observePresets().collect { presets ->
                        cachedPresets = presets
                        panel.render(presets, currentStore.getLiveTetherPresetId())
                        refresh(undoController.currentGraph)
                        onControlsChanged()
                    }
                }
                launch {
                    currentStore.observeLiveTetherPresetId().collect { liveId ->
                        panel.render(cachedPresets, liveId)
                        refresh(undoController.currentGraph)
                        onControlsChanged()
                    }
                }
            }
        }
    }

    private fun clearPresetAxes() {
        if (isEditLocked()) return
        if (!host.onPresetCleared()) {
            feedback.show(R.string.editor_preset_already_clear)
            return
        }
        feedback.show(R.string.editor_preset_cleared)
    }

    private fun applyPreset(preset: UserPresetRecord) {
        if (isEditLocked()) return
        val target = EditGraphJsonCodec.decode(preset.graphSubsetJson)
        if (target == null) {
            Timber.w("Preset %s carries corrupt JSON", preset.id)
            feedback.show(R.string.editor_preset_save_failed)
            return
        }
        val merged = PresetGraphMerger.applyPreset(target, undoController.currentGraph)
        commitPresetStep(merged)
        feedback.show(context.getString(R.string.editor_preset_applied, preset.name))
    }

    private fun commitPresetStep(graph: EditGraph) {
        undoController.onParameterDrag(graph, EditParameterKey.PRESET)
        undoController.onParameterRelease()
        host.onPresetApplied(graph)
    }

    private fun saveCurrentGraphAsPreset() {
        if (isEditLocked()) return
        val graph = undoController.currentGraph
        if (graph.isIdentity()) {
            feedback.show(R.string.editor_preset_save_failed)
            return
        }
        // Persist the whole appearance (grade + portrait work) but never this frame's crop:
        // a preset that carried the crop would letterbox the next photo.
        val graphJson = EditGraphJsonCodec.encode(PresetGraphMerger.extractPreset(graph))
        showNamePrompt(
            titleRes = R.string.editor_preset_save_title,
            initial = null,
            trigger = binding.presetPanel.presetSaveCurrentChip
        ) { name -> persistPreset(name, graphJson) }
    }

    private fun persistPreset(name: String, graphJson: String) {
        val currentStore = store ?: return
        val preset = UserPresetRecord(
            id = "user_${UUID.randomUUID()}",
            name = name,
            graphSubsetJson = graphJson
        )
        owner.lifecycleScope.launch {
            try {
                currentStore.savePreset(preset)
                feedback.show(context.getString(R.string.editor_preset_saved, name))
            } catch (io: IOException) {
                Timber.e(io, "Failed to persist a user preset")
                feedback.show(R.string.editor_preset_save_failed)
            } catch (error: RuntimeException) {
                Timber.e(error, "Database failure persisting a user preset")
                feedback.show(R.string.editor_preset_save_failed)
            }
        }
    }

    private fun showPresetMenu(preset: UserPresetRecord, anchor: View) {
        if (isEditLocked()) return
        val menu = PopupMenu(context, anchor)
        val isLive = store?.getLiveTetherPresetId() == preset.id
        val toggleLabel = if (isLive) {
            R.string.editor_preset_menu_clear_live
        } else {
            R.string.editor_preset_menu_set_live
        }
        menu.menu.add(0, MENU_TOGGLE_LIVE, 0, toggleLabel)
        if (!preset.isBuiltin) {
            menu.menu.add(0, MENU_RENAME, 1, R.string.editor_preset_menu_rename)
            menu.menu.add(0, MENU_DELETE, 2, R.string.editor_preset_menu_delete)
        }
        menu.setOnMenuItemClickListener { item ->
            onPresetMenuItem(item.itemId, preset, isLive, anchor)
        }
        menu.show()
    }

    private fun onPresetMenuItem(
        itemId: Int,
        preset: UserPresetRecord,
        isLive: Boolean,
        anchor: View
    ): Boolean {
        when (itemId) {
            MENU_TOGGLE_LIVE -> toggleLivePreset(preset.id, isLive)
            MENU_RENAME -> showRenamePrompt(preset, anchor)
            MENU_DELETE -> confirmDelete(preset)
            else -> Unit
        }
        return true
    }

    private fun toggleLivePreset(presetId: String, isLive: Boolean) {
        val currentStore = store ?: return
        val next = if (isLive) null else presetId
        currentStore.setLiveTetherPresetId(next)
        host.onLiveTetherPresetChanged(next)
        val messageRes = if (next == null) {
            R.string.editor_preset_live_off
        } else {
            R.string.editor_preset_live_on
        }
        feedback.show(messageRes)
    }

    private fun showRenamePrompt(preset: UserPresetRecord, trigger: View?) {
        showNamePrompt(
            titleRes = R.string.editor_preset_rename_title,
            initial = preset.name,
            trigger = trigger
        ) { name ->
            renamePreset(preset.id, name)
        }
    }

    private fun renamePreset(presetId: String, name: String) {
        val currentStore = store ?: return
        owner.lifecycleScope.launch {
            try {
                currentStore.renamePreset(presetId, name)
            } catch (io: IOException) {
                Timber.e(io, "Failed to rename a user preset")
            } catch (error: RuntimeException) {
                Timber.e(error, "Database failure renaming a user preset")
            }
        }
    }

    private fun confirmDelete(preset: UserPresetRecord) {
        AlertDialog.Builder(context)
            .setTitle(context.getString(R.string.editor_preset_delete_title, preset.name))
            .setPositiveButton(R.string.editor_preset_delete_confirm) { _, _ -> deletePreset(preset.id) }
            .setNegativeButton(R.string.editor_hint_cancel, null)
            .show()
    }

    private fun deletePreset(presetId: String) {
        val currentStore = store ?: return
        owner.lifecycleScope.launch {
            try {
                currentStore.deletePreset(presetId)
            } catch (io: IOException) {
                Timber.e(io, "Failed to delete a user preset")
            } catch (error: RuntimeException) {
                Timber.e(error, "Database failure deleting a user preset")
            }
        }
    }

    private fun showNamePrompt(
        titleRes: Int,
        initial: String?,
        trigger: View?,
        onName: (String) -> Unit
    ) {
        val request = EditorModalRequest.PresetNameInput(
            titleRes = titleRes,
            initialName = initial,
            onConfirm = onName,
            trigger = trigger
        )
        val requester = modalRequester
        if (requester != null) {
            requester.request(request)
            return
        }
        AndroidEditorModalPresenter(context).show(request) {}
    }

    private companion object {
        const val MENU_TOGGLE_LIVE = 1
        const val MENU_RENAME = 2
        const val MENU_DELETE = 3
    }
}
