package cn.devcxl.photosync.editor.ui.widgets

import android.content.Context
import android.view.View
import android.widget.TextView

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.contract.UserPresetRecord
import cn.devcxl.photosync.editor.databinding.EditorPresetPanelBinding
import cn.devcxl.photosync.editor.ui.panels.PanelChipFactory
import cn.devcxl.photosync.editor.ui.workspace.EditorModalFocusAnchors

/**
 * Snapshot of the inline preset action row and delete confirmation for session memory.
 *
 * @property actionPresetId Preset whose action row is open, or `null`.
 * @property confirmDeletePresetId Preset awaiting inline delete confirmation, or `null`.
 */
internal data class PresetActionState(
    val actionPresetId: String?,
    val confirmDeletePresetId: String?
)

/**
 * Renders the preset chip row inside `editor_preset_panel.xml`: the `＋ 保存当前为预设` action, the
 * `无预设` reset chip and one chip per library entry with a `⚡` badge on the active
 * `LiveTetherPreset`.
 *
 * Long pressing a preset opens the drawer's inline action row (live toggle, rename and inline
 * delete confirmation) without any popup or dialog window. The view owns only transient UI state;
 * [PresetPanelBinder] performs storage writes and routes rename through the shared modal arbiter.
 */
internal class PresetPanelView(
    private val context: Context,
    private val binding: EditorPresetPanelBinding,
    private val onSaveCurrent: () -> Unit,
    private val onNoPreset: () -> Unit,
    private val onPresetSelected: (UserPresetRecord) -> Unit,
    private val onPresetLongPressed: () -> Boolean,
    private val onPresetLiveToggled: (UserPresetRecord) -> Boolean,
    private val onPresetRenameRequested: (UserPresetRecord, View) -> Boolean,
    private val onPresetDeleteConfirmed: (UserPresetRecord) -> Boolean
) {

    private val density = context.resources.displayMetrics.density
    private var lastPresets: List<UserPresetRecord> = emptyList()
    private var lastLiveId: String? = null
    private var actionPresetId: String? = null
    private var confirmDeletePresetId: String? = null
    private var actionPreset: UserPresetRecord? = null
    private var confirmPreset: UserPresetRecord? = null
    private var actionTriggerChip: View? = null

    /** Key of the currently highlighted chip, or `null` before the first selection. */
    var selectedKey: String? = null
        private set

    init {
        binding.presetSaveCurrentChip.setOnClickListener { onSaveCurrent() }
        binding.presetActionLive.setOnClickListener { view ->
            if (!view.isEnabled) return@setOnClickListener
            val preset = actionPreset ?: return@setOnClickListener
            if (onPresetLiveToggled(preset)) clearActionState(focusTrigger = true)
        }
        binding.presetActionRename.setOnClickListener { view ->
            if (!view.isEnabled) return@setOnClickListener
            val preset = actionPreset ?: return@setOnClickListener
            onPresetRenameRequested(preset, view)
        }
        binding.presetActionDelete.setOnClickListener { view ->
            if (!view.isEnabled) return@setOnClickListener
            val preset = actionPreset ?: return@setOnClickListener
            if (preset.isBuiltin) return@setOnClickListener
            showDeleteConfirm(preset, requestFocus = true)
        }
        binding.presetActionClose.setOnClickListener { view ->
            if (!view.isEnabled) return@setOnClickListener
            clearActionState(focusTrigger = true)
        }
        binding.presetDeleteCancel.setOnClickListener { view ->
            if (!view.isEnabled) return@setOnClickListener
            cancelDeleteConfirm()
        }
        binding.presetDeleteConfirm.setOnClickListener { view ->
            if (!view.isEnabled) return@setOnClickListener
            val preset = confirmPreset ?: return@setOnClickListener
            if (onPresetDeleteConfirmed(preset)) clearActionState(focusTrigger = false)
        }
    }

    /** Shows or hides the whole panel; the group is unreachable while hidden. */
    fun setVisible(visible: Boolean) {
        binding.presetPanelRoot.visibility = if (visible) View.VISIBLE else View.GONE
    }

    /**
     * Rebuilds the chip row for [presets], badging the entry whose id is [livePresetId].
     *
     * Rebuilding is skipped when neither argument changed, so a slider drag that refreshes the drawer
     * every frame does not re-inflate a dozen TextViews.
     */
    fun render(presets: List<UserPresetRecord>, livePresetId: String?) {
        if (presets == lastPresets && livePresetId == lastLiveId) return
        lastPresets = presets
        lastLiveId = livePresetId
        binding.presetChipContainer.removeAllViews()
        addChip(NO_PRESET_KEY, context.getString(R.string.editor_preset_none), null)
        presets.forEach { preset -> addChip(preset.id, label(preset, livePresetId), preset) }
        binding.presetEmptyHint.visibility = if (presets.isEmpty()) View.VISIBLE else View.GONE
        reconcileActionState()
    }

    /** Highlights [presetId], or the `无预设` chip when it is `null`. */
    fun select(presetId: String?) {
        selectedKey = presetId ?: NO_PRESET_KEY
        for (index in 0 until binding.presetChipContainer.childCount) {
            val chip = binding.presetChipContainer.getChildAt(index) as? TextView ?: continue
            val key = chip.tag as? String
            val selected = key == (presetId ?: NO_PRESET_KEY)
            PanelChipFactory.applySelection(context, chip, selected)
            chip.alpha = if (selected) 1.0f else 0.88f
        }
    }

    /** Current inline action-row / confirmation ids for session memory. */
    fun actionState(): PresetActionState = PresetActionState(
        actionPresetId = actionPresetId,
        confirmDeletePresetId = confirmDeletePresetId
    )

    /** Restores the inline action row and delete confirmation from session memory. */
    fun restoreActionState(state: PresetActionState) {
        val preset = state.actionPresetId?.let { id -> lastPresets.firstOrNull { it.id == id } }
        if (preset == null) {
            clearActionState(focusTrigger = false)
            return
        }
        actionPresetId = preset.id
        actionPreset = preset
        confirmDeletePresetId = null
        confirmPreset = null
        actionTriggerChip = null
        updateActionRowContent(preset)
        if (state.confirmDeletePresetId == preset.id && !preset.isBuiltin) {
            showDeleteConfirm(preset, requestFocus = false)
        } else {
            binding.presetDeleteConfirmRow.visibility = View.GONE
            binding.presetActionRow.visibility = View.VISIBLE
        }
    }

    private fun reconcileActionState() {
        val actionId = actionPresetId
        if (actionId == null) {
            binding.presetActionRow.visibility = View.GONE
            binding.presetDeleteConfirmRow.visibility = View.GONE
            return
        }
        val preset = lastPresets.firstOrNull { it.id == actionId }
        if (preset == null) {
            clearActionState(focusTrigger = false)
            return
        }
        actionPreset = preset
        updateActionRowContent(preset)
        val confirmId = confirmDeletePresetId
        if (confirmId == null) {
            binding.presetDeleteConfirmRow.visibility = View.GONE
            binding.presetActionRow.visibility = View.VISIBLE
            return
        }
        val confirm = lastPresets.firstOrNull { it.id == confirmId }
        if (confirm == null || confirm.isBuiltin || confirm.id != preset.id) {
            confirmDeletePresetId = null
            confirmPreset = null
            binding.presetDeleteConfirmRow.visibility = View.GONE
            binding.presetActionRow.visibility = View.VISIBLE
        } else {
            confirmPreset = confirm
            binding.presetDeleteConfirmTitle.text =
                context.getString(R.string.editor_preset_delete_title, confirm.name)
            binding.presetDeleteConfirmRow.visibility = View.VISIBLE
            binding.presetActionRow.visibility = View.GONE
        }
    }

    private fun showActionRow(preset: UserPresetRecord, trigger: View?) {
        actionPresetId = preset.id
        actionPreset = preset
        confirmDeletePresetId = null
        confirmPreset = null
        actionTriggerChip = trigger
        updateActionRowContent(preset)
        binding.presetDeleteConfirmRow.visibility = View.GONE
        binding.presetActionRow.visibility = View.VISIBLE
        binding.presetActionLive.post {
            EditorModalFocusAnchors.focusAnchor(binding.presetActionLive)
        }
    }

    private fun updateActionRowContent(preset: UserPresetRecord) {
        binding.presetActionTarget.text =
            context.getString(R.string.editor_preset_action_title, preset.name)
        val isLive = lastLiveId == preset.id
        binding.presetActionLive.setText(
            if (isLive) {
                R.string.editor_preset_action_clear_live
            } else {
                R.string.editor_preset_action_set_live
            }
        )
        binding.presetActionRename.visibility = if (preset.isBuiltin) View.GONE else View.VISIBLE
        binding.presetActionDelete.visibility = if (preset.isBuiltin) View.GONE else View.VISIBLE
    }

    private fun showDeleteConfirm(preset: UserPresetRecord, requestFocus: Boolean) {
        confirmDeletePresetId = preset.id
        confirmPreset = preset
        binding.presetDeleteConfirmTitle.text =
            context.getString(R.string.editor_preset_delete_title, preset.name)
        binding.presetActionRow.visibility = View.GONE
        binding.presetDeleteConfirmRow.visibility = View.VISIBLE
        if (requestFocus) {
            binding.presetDeleteCancel.post {
                EditorModalFocusAnchors.focusAnchor(binding.presetDeleteCancel)
            }
        }
    }

    private fun cancelDeleteConfirm() {
        confirmDeletePresetId = null
        confirmPreset = null
        binding.presetDeleteConfirmRow.visibility = View.GONE
        if (actionPreset != null) {
            binding.presetActionRow.visibility = View.VISIBLE
            binding.presetActionDelete.post {
                EditorModalFocusAnchors.focusAnchor(binding.presetActionDelete)
            }
        }
    }

    private fun clearActionState(focusTrigger: Boolean) {
        val trigger = actionTriggerChip
        actionPresetId = null
        actionPreset = null
        confirmDeletePresetId = null
        confirmPreset = null
        actionTriggerChip = null
        binding.presetActionRow.visibility = View.GONE
        binding.presetDeleteConfirmRow.visibility = View.GONE
        if (focusTrigger && trigger != null) {
            binding.root.post { EditorModalFocusAnchors.focusAnchor(trigger) }
        }
    }

    private fun label(preset: UserPresetRecord, livePresetId: String?): CharSequence {
        val badges = mutableListOf<String>()
        if (preset.id == livePresetId) badges += context.getString(R.string.editor_preset_live_badge)
        if (preset.cloudTemplateId != null) badges += context.getString(R.string.editor_preset_ai_badge)
        return if (badges.isEmpty()) {
            preset.name
        } else {
            "${badges.joinToString(" ")} ${preset.name}"
        }
    }

    private fun addChip(key: String, label: CharSequence, preset: UserPresetRecord?) {
        val chip = PanelChipFactory.createWithText(
            context = context,
            label = label,
            heightPx = (CHIP_HEIGHT_DP * density).toInt(),
            textSizeSp = 11.0f,
            paddingPx = (CHIP_PADDING_DP * density).toInt()
        )
        chip.tag = key
        PanelChipFactory.applySelection(context, chip, selected = false)
        chip.setOnClickListener { view ->
            if (!view.isEnabled) return@setOnClickListener
            clearActionState(focusTrigger = false)
            if (preset == null) onNoPreset() else onPresetSelected(preset)
        }
        if (preset != null) {
            chip.contentDescription = context.getString(
                R.string.editor_preset_chip_description,
                preset.name
            )
            chip.setOnLongClickListener { view ->
                if (!view.isEnabled) return@setOnLongClickListener true
                if (onPresetLongPressed()) showActionRow(preset, view)
                true
            }
        }
        binding.presetChipContainer.addView(chip)
    }

    private companion object {
        /** Chip tag of the `无预设` reset chip. */
        const val NO_PRESET_KEY = "__none__"
        const val CHIP_HEIGHT_DP = 34.0f
        const val CHIP_PADDING_DP = 8.0f
    }
}
