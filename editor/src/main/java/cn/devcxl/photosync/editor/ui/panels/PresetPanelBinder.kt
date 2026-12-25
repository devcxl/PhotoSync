package cn.devcxl.photosync.editor.ui.panels

import java.io.IOException
import java.util.UUID

import android.content.Context
import android.view.View

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.cloud.CloudConsentStore
import cn.devcxl.photosync.editor.cloud.CloudProviderConfigStore
import cn.devcxl.photosync.editor.cloud.ConfigStoreTetherCloudGate
import cn.devcxl.photosync.editor.cloud.PromptTemplate
import cn.devcxl.photosync.editor.cloud.PromptTemplateStore
import cn.devcxl.photosync.editor.cloud.TetherCloudGate
import cn.devcxl.photosync.editor.contract.EditStore
import cn.devcxl.photosync.editor.contract.EditorHostRegistry
import cn.devcxl.photosync.editor.contract.UserPresetRecord
import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditGraphJsonCodec
import cn.devcxl.photosync.editor.domain.EditParameterKey
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.PresetGraphMerger
import cn.devcxl.photosync.editor.ui.EditorFeedback
import cn.devcxl.photosync.editor.ui.NoOpEditorFeedback
import cn.devcxl.photosync.editor.ui.widgets.PresetActionState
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
 *
 * Long-press actions and delete confirmation stay inline in the drawer; only save/rename still open
 * the approved naming modal through [EditorModalRequester] (never a direct dialog bypass).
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
    private val onControlsChanged: () -> Unit = {},
    private val cloudConsent: CloudConsentStore = CloudConsentStore(context),
    private val tetherCloudGate: TetherCloudGate =
        ConfigStoreTetherCloudGate(CloudProviderConfigStore(context))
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

        /** Id of the prompt template currently selected in the AI 改图 panel, or `null`. */
        fun selectedCloudTemplateId(): String? = null

        /** Selects [template] in the AI 改图 panel and fills its current prompt body. */
        fun applyCloudTemplate(template: PromptTemplate) = Unit

        /** Clears the AI 改图 template marker when 「无预设」 restores the original. */
        fun clearCloudTemplate() = Unit
    }

    private val store: EditStore?
        get() = EditorHostRegistry.editStore

    private var cachedPresets: List<UserPresetRecord> = emptyList()
    private var pendingActionState: PresetActionState? = null
    private var templateApplyJob: Job? = null
    private var liveToggleJob: Job? = null
    private val templateStore: PromptTemplateStore by lazy { PromptTemplateStore(context) }

    private val panel = PresetPanelView(
        context = context,
        binding = binding.presetPanel,
        onSaveCurrent = ::saveCurrentGraphAsPreset,
        onNoPreset = ::clearPresetAxes,
        onPresetSelected = ::applyPreset,
        onPresetLongPressed = ::canOpenPresetActions,
        onPresetLiveToggled = ::toggleLivePreset,
        onPresetRenameRequested = ::requestRename,
        onPresetDeleteConfirmed = ::confirmPresetDelete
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

    /** Captures the open inline action row and delete confirmation for session memory. */
    fun captureSubSelection(): PresetActionState = panel.actionState()

    /**
     * Restores the inline action row and delete confirmation from session memory.
     *
     * After process recreation the preset library flow may not have emitted yet, so a pending
     * action state waits for the first library snapshot instead of being dropped during restore.
     */
    fun restoreSubSelection(state: PresetActionState) {
        if (state.actionPresetId != null &&
            cachedPresets.none { it.id == state.actionPresetId }
        ) {
            pendingActionState = state
            return
        }
        pendingActionState = null
        panel.restoreActionState(state)
    }

    private fun applyPendingActionState() {
        val pending = pendingActionState ?: return
        pendingActionState = null
        val restored = if (cachedPresets.any { it.id == pending.actionPresetId }) {
            pending
        } else {
            PresetActionState(actionPresetId = null, confirmDeletePresetId = null)
        }
        panel.restoreActionState(restored)
    }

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
                        applyPendingActionState()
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

    private fun canOpenPresetActions(): Boolean = !isEditLocked()

    private fun clearPresetAxes() {
        if (isEditLocked()) return
        templateApplyJob?.cancel()
        templateApplyJob = null
        host.clearCloudTemplate()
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
        val templateId = preset.cloudTemplateId
        if (templateId == null) {
            templateApplyJob?.cancel()
            templateApplyJob = null
            feedback.show(context.getString(R.string.editor_preset_applied, preset.name))
            return
        }
        templateApplyJob?.cancel()
        templateApplyJob = owner.lifecycleScope.launch {
            val template = withContext(Dispatchers.IO) {
                runCatching {
                    templateStore.loadTemplates().firstOrNull { it.id == templateId }
                }.getOrNull()
            }
            if (template == null) {
                feedback.show(
                    context.getString(R.string.editor_preset_applied_template_missing, preset.name)
                )
                return@launch
            }
            host.applyCloudTemplate(template)
            feedback.show(context.getString(R.string.editor_preset_applied, preset.name))
        }
    }

    private fun commitPresetStep(graph: EditGraph) {
        undoController.onParameterDrag(graph, EditParameterKey.PRESET)
        undoController.onParameterRelease()
        host.onPresetApplied(graph)
    }

    private fun saveCurrentGraphAsPreset() {
        if (isEditLocked()) return
        val graph = undoController.currentGraph
        val cloudTemplateId = host.selectedCloudTemplateId()
        if (graph.isIdentity() && cloudTemplateId == null) {
            feedback.show(R.string.editor_preset_save_failed)
            return
        }
        // Persist the whole appearance (grade + portrait work) but never this frame's crop:
        // a preset that carried the crop would letterbox the next photo. The template is stored
        // by stable id only, never as a snapshot of temporary prompt edits.
        val graphJson = EditGraphJsonCodec.encode(PresetGraphMerger.extractPreset(graph))
        showNamePrompt(
            titleRes = R.string.editor_preset_save_title,
            initial = null,
            trigger = binding.presetPanel.presetSaveCurrentChip
        ) { name -> persistPreset(name, graphJson, cloudTemplateId) }
    }

    private fun persistPreset(name: String, graphJson: String, cloudTemplateId: String?) {
        val currentStore = store ?: return
        val preset = UserPresetRecord(
            id = "user_${UUID.randomUUID()}",
            name = name,
            graphSubsetJson = graphJson,
            cloudTemplateId = cloudTemplateId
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

    private fun toggleLivePreset(preset: UserPresetRecord): Boolean {
        if (isEditLocked()) return false
        val currentStore = store ?: return false
        val isLive = currentStore.getLiveTetherPresetId() == preset.id
        if (isLive) {
            liveToggleJob?.cancel()
            liveToggleJob = null
            currentStore.setLiveTetherPresetId(null)
            feedback.show(R.string.editor_preset_live_off)
            return true
        }
        if (preset.cloudTemplateId == null) {
            liveToggleJob?.cancel()
            liveToggleJob = null
            currentStore.setLiveTetherPresetId(preset.id)
            feedback.show(R.string.editor_preset_live_on)
            return true
        }
        liveToggleJob?.cancel()
        liveToggleJob = owner.lifecycleScope.launch {
            val ready = withContext(Dispatchers.IO) {
                runCatching { tetherCloudGate.isReady() }.getOrDefault(false)
            }
            if (!ready) {
                feedback.show(R.string.editor_preset_live_requires_cloud)
                return@launch
            }
            if (cloudConsent.isAutoTetherAccepted()) {
                enableCloudLivePreset(currentStore, preset)
                return@launch
            }
            val requester = modalRequester
            if (requester == null) {
                Timber.w("Live cloud preset consent skipped: no modal arbiter requester installed")
                return@launch
            }
            requester.request(
                EditorModalRequest.CloudAutoTetherConsent(
                    onAccept = {
                        cloudConsent.acceptAutoTether()
                        enableCloudLivePreset(currentStore, preset)
                    },
                    trigger = binding.presetPanel.presetActionLive
                )
            )
        }
        return true
    }

    private fun enableCloudLivePreset(currentStore: EditStore, preset: UserPresetRecord) {
        currentStore.setLiveTetherPresetId(preset.id)
        feedback.show(R.string.editor_preset_live_on)
    }

    private fun requestRename(preset: UserPresetRecord, trigger: View): Boolean {
        if (isEditLocked()) return false
        showNamePrompt(
            titleRes = R.string.editor_preset_rename_title,
            initial = preset.name,
            trigger = trigger
        ) { name ->
            renamePreset(preset.id, name)
        }
        return true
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

    private fun confirmPresetDelete(preset: UserPresetRecord): Boolean {
        if (isEditLocked()) return false
        val currentStore = store ?: return false
        deletePreset(currentStore, preset.id)
        return true
    }

    private fun deletePreset(currentStore: EditStore, presetId: String) {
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
        Timber.w("Preset naming modal skipped: no modal arbiter requester installed")
    }
}
