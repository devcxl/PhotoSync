package cn.devcxl.photosync.editor.ui.panels

import android.content.Context
import android.view.View
import androidx.lifecycle.LifecycleOwner
import timber.log.Timber

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.cloud.CloudEditMode
import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.domain.CropRect
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditParameterKey
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.LiquifyBrushMode
import cn.devcxl.photosync.editor.domain.LiquifyBrushSettings
import cn.devcxl.photosync.editor.storage.SkyCustomAsset
import cn.devcxl.photosync.editor.domain.SkyOps
import cn.devcxl.photosync.editor.domain.SubjectBackgroundMode
import cn.devcxl.photosync.editor.lut.CubeLutStore
import cn.devcxl.photosync.editor.ui.EditorEditLock
import cn.devcxl.photosync.editor.ui.EditorFeedback
import cn.devcxl.photosync.editor.ui.InpaintBrushMode
import cn.devcxl.photosync.editor.ui.NoOpEditorFeedback
import cn.devcxl.photosync.editor.ui.gesture.CropHandleMath
import cn.devcxl.photosync.editor.settings.InpaintQualityMode
import cn.devcxl.photosync.editor.ui.gesture.EditorGroup
import cn.devcxl.photosync.editor.ui.gesture.EditorTool
import cn.devcxl.photosync.editor.ui.widgets.CurveChannel
import cn.devcxl.photosync.editor.ui.widgets.DialSeekBar
import cn.devcxl.photosync.editor.ui.widgets.PresetActionState
import cn.devcxl.photosync.editor.ui.workspace.EditorModalRequester
import cn.devcxl.photosync.editor.ui.workspace.EditorModalFocusAnchors

/**
 * Binds the three-tier drawer to the edit graph: the horizontal sub-tool chips of the active
 * category (rendered in the fixed drawer header), the tier-1 control slot (`DialSeekBar`, color,
 * spatial-detail, effect, liquify, subject or inpaint panels), the crop aspect chips and the value
 * read-out. The category rail in the workspace controller is the single category entry point.
 *
 * The `AI` category hosts the subject cut-out, the MI-GAN erase tool, the P3 sky tool, the cloud
 * layer and RAW denoise inside one chip container.
 */
internal class EditorPanelController(
    private val context: Context,
    private val binding: ActivityEditorBinding,
    private val undoController: EditorUndoController,
    private val host: Host,
    lutStore: CubeLutStore,
    owner: LifecycleOwner,
    private val feedback: EditorFeedback = NoOpEditorFeedback,
    private val modalRequester: EditorModalRequester? = null,
    private val editLock: EditorEditLock = EditorEditLock()
) {

    /** Host callbacks that keep the preview canvas in sync with the drawer. */
    interface Host {
        /** The active sub-tool changed; the canvas overlay must follow. */
        fun onEditorToolChanged(tool: EditorTool)
        /** The graph changed through a continuous drawer interaction. */
        fun onGraphEdited(graph: EditGraph, parameterKey: EditParameterKey)
        /** A discrete edit that seals its own undo step. */
        fun onGraphCommitted(graph: EditGraph, parameterKey: EditParameterKey)
        /** Clears every adjustment of the photo; returns false when it is already untouched. */
        fun onResetAllRequested(): Boolean
        /** Width/height ratio of the frame the preview canvas is currently showing. */
        fun previewAspect(): Float
        /** The liquify brush mode, size or strength changed. */
        fun onLiquifySettingsChanged(settings: LiquifyBrushSettings)
        /** The user asked to clear every liquify displacement. */
        fun onLiquifyResetRequested()
        /** The user asked to import a `.cube` LUT through the system file chooser. */
        fun onLutImportRequested()

        /** The user selected a subject background mode; may start model download/inference. */
        fun onSubjectModeRequested(mode: SubjectBackgroundMode)

        /** Anchor-aware variant receiving the actual clicked mode chip. */
        fun onSubjectModeRequested(mode: SubjectBackgroundMode, anchor: View?) =
            onSubjectModeRequested(mode)

        /** The user picked a solid subject background colour. */
        fun onSubjectColorRequested(argb: Int)

        /** Anchor-aware variant receiving the actual clicked swatch. */
        fun onSubjectColorRequested(argb: Int, anchor: View?) =
            onSubjectColorRequested(argb)

        /** True when the P4 cloud switch is on, so the AI group may offer the cloud sub-tool. */
        fun isCloudToolAvailable(): Boolean

        /** The user selected a sky asset (or the original sky). */
        fun onSkySelected(sky: SkyOps)

        /** A sky slider moved; the graph is updated as a transient edit. */
        fun onSkyAdjusted(sky: SkyOps)

        /** The sky slider was released; the undo transaction can be sealed. */
        fun onSkyAdjustmentStopped()

        /** The user asked to import a sky photograph through SAF. */
        fun onSkyImportRequested()

        /** The user long-pressed an imported sky and asked to delete it. */
        fun onSkyDeleteRequested(sha256: String)

        /** Imported skies offered by the sky panel. */
        fun skyCustomAssets(): List<SkyCustomAsset>

        /** True when the current segmentation found a usable sky area. */
        fun skyHasSky(): Boolean

        /** True when the canvas source is a 16-bit linear RAW buffer. */
        fun isLinearRawSource(): Boolean

        /** `effectiveIso` of the current linear source, for the automatic ISO label. */
        fun effectiveRawDenoiseIso(): Float?

        /** True when the pinned TreeNet Light artifact is installed. */
        fun isRawDenoiseModelInstalled(): Boolean

        /** Shows the shared install sheet; [onReady] runs after a verified install. */
        fun requestRawDenoiseModel(onReady: () -> Unit)

        /** Default strength of a newly enabled RAW-denoise switch. */
        fun defaultRawDenoiseStrength(): Int

        /**
         * Reports whether each category currently has at least one modified tool so the rail can
         * show its modification dot.
         */
        fun onModifiedStatesChanged(states: Map<EditorGroup, Boolean>) = Unit

        /**
         * Restores a cloud request mode read back from saved state without treating it as a tap.
         *
         * Hosts forward this to the cloud controller so its next render keeps the restored mode.
         */
        fun onCloudModeRestored(mode: CloudEditMode) = Unit
    }

    /** Hook invoked after drawer content changes so the workspace can re-apply the edit lock. */
    var onControlsRefreshed: (() -> Unit)? = null

    var currentGroup: EditorGroup = EditorGroup.TONE
        private set

    var currentTool: EditorTool = EditorTool.EXPOSURE
        private set

    /** Physical aspect the crop frame is locked to, or `null` when the crop is free. */
    var lockedAspect: Float? = null
        private set

    private val formatter = EditorReadoutFormatter(context)
    private val liquifyPanel = LiquifyBrushPanelController(
        context = context,
        binding = binding,
        host = object : LiquifyBrushPanelController.Host {
            override fun onLiquifySettingsChanged(settings: LiquifyBrushSettings) {
                if (!editLock.isLocked) host.onLiquifySettingsChanged(settings)
            }

            override fun onLiquifyResetRequested() {
                if (!editLock.isLocked) host.onLiquifyResetRequested()
            }
        }
    )
    private val rotateFlipPanel = RotateFlipPanelBinder(binding) { key, anchor, transform ->
        lastGeometryTrigger = anchor
        commit(key, transform)
    }
    private val colorPanels = ColorPanelsBinder(
        binding = binding,
        undoController = undoController,
        onEdited = ::handleSubPanelEdited,
        onCommitted = ::handleSubPanelCommitted,
        isEditLocked = { editLock.isLocked }
    )
    private val detailPanels = DetailPanelsBinder(
        binding = binding,
        undoController = undoController,
        onEdited = ::handleSubPanelEdited,
        onCommitted = ::handleSubPanelCommitted,
        isEditLocked = { editLock.isLocked }
    )
    private val portraitPanels = PortraitPanelsBinder(
        binding = binding,
        undoController = undoController,
        onEdited = ::handleSubPanelEdited,
        onCommitted = ::handleSubPanelCommitted,
        isEditLocked = { editLock.isLocked }
    )
    private val effectsPanels = EffectsPanelsBinder(
        binding = binding,
        undoController = undoController,
        lutStore = lutStore,
        onImportRequested = { if (!editLock.isLocked) host.onLutImportRequested() },
        onEdited = ::handleSubPanelEdited,
        onCommitted = ::handleSubPanelCommitted,
        isEditLocked = { editLock.isLocked }
    )
    private val skyPanels = SkyPanelBinder(
        binding = binding,
        host = object : SkyPanelBinder.Host {
            override fun onSkySelected(sky: SkyOps) {
                if (!editLock.isLocked) host.onSkySelected(sky)
            }

            override fun onSkyAdjusted(sky: SkyOps) {
                if (!editLock.isLocked) host.onSkyAdjusted(sky)
            }

            override fun onSkyAdjustmentStopped() {
                if (!editLock.isLocked) host.onSkyAdjustmentStopped()
            }

            override fun onSkyImportRequested() {
                if (!editLock.isLocked) host.onSkyImportRequested()
            }

            override fun onSkyDeleteRequested(sha256: String) {
                if (!editLock.isLocked) host.onSkyDeleteRequested(sha256)
            }
            override fun skyCustomAssets(): List<SkyCustomAsset> = host.skyCustomAssets()
            override fun skyHasSky(): Boolean = host.skyHasSky()
        },
        isEditLocked = { editLock.isLocked }
    )
    private val subjectPanels = SubjectPanelBinder(
        binding = binding,
        host = object : SubjectPanelBinder.Host {
            override fun onSubjectModeRequested(mode: SubjectBackgroundMode, anchor: View?) {
                if (!editLock.isLocked) host.onSubjectModeRequested(mode, anchor)
            }

            override fun onSubjectColorRequested(argb: Int, anchor: View?) {
                if (!editLock.isLocked) host.onSubjectColorRequested(argb, anchor)
            }
        }
    )
    private val rawDenoisePanels = RawDenoisePanelBinder(
        context = context,
        binding = binding.rawDenoisePanel,
        undoController = undoController,
        defaultStrength = host::defaultRawDenoiseStrength,
        host = object : RawDenoisePanelBinder.Host {
            override fun isLinearRawSource(): Boolean = host.isLinearRawSource()
            override fun isRawDenoiseModelInstalled(): Boolean = host.isRawDenoiseModelInstalled()
            override fun requestRawDenoiseModel(onReady: () -> Unit) =
                host.requestRawDenoiseModel(onReady)

            override fun effectiveIso(): Float? = host.effectiveRawDenoiseIso()
            override fun onRawDenoiseEdited(graph: EditGraph, key: EditParameterKey) =
                handleSubPanelEdited(graph, key)

            override fun onRawDenoiseCommitted(graph: EditGraph, key: EditParameterKey) =
                handleSubPanelCommitted(graph, key)
        },
        isEditLocked = { editLock.isLocked }
    )
    private val presetPanels = PresetPanelBinder(
        context = context,
        binding = binding,
        undoController = undoController,
        owner = owner,
        feedback = feedback,
        host = object : PresetPanelBinder.Host {
            override fun onPresetApplied(graph: EditGraph) {
                if (editLock.isLocked) return
                host.onGraphCommitted(graph, EditParameterKey.PRESET)
                refresh()
            }

            override fun onPresetCleared(): Boolean {
                if (editLock.isLocked) return false
                val cleared = host.onResetAllRequested()
                if (cleared) refresh()
                return cleared
            }
        },
        modalRequester = modalRequester,
        isEditLocked = { editLock.isLocked },
        onControlsChanged = { onControlsRefreshed?.invoke() }
    )
    private val aspectRow = CropAspectChipRow(context, binding) { preset, anchor ->
        applyAspectPreset(preset, anchor)
    }
    private val chipRow = SubToolChipRow(
        context = context,
        binding = binding,
        onSelected = { spec -> selectTool(spec.tool) },
        onResetRequested = { spec ->
            resetTool(spec)
            selectTool(spec.tool, applyInstantAction = false)
        }
    )
    private data class PendingCropReset(val before: CropRect, val target: CropRect)

    private var dialTool: EditorTool? = null
    private var released = false
    private var pendingCropReset: PendingCropReset? = null
    private var lastGeometryTrigger: View? = null

    /** Session store of per-(category, tool) panel sub-selections. */
    internal val subSelections = EditorPanelSubSelectionStore()

    /** Current liquify brush settings, exposed for session-state regression tests. */
    internal val currentLiquifySettings: LiquifyBrushSettings
        get() = liquifyPanel.settings

    /** Key of the currently highlighted preset chip, for session-state regression tests. */
    internal fun currentPresetSelectedKey(): String? = presetPanels.currentSelectedKey()

    /**
     * Last visible geometry control that initiated a geometry write, when it can hold focus.
     *
     * Used by the cloud geometry guard to return focus to the rotate/aspect control after the
     * conflict modal closes; canvas overlay gestures are non-focusable and use the visible
     * category rail fallback instead.
     */
    internal fun geometryModalAnchor(): View? =
        lastGeometryTrigger?.takeIf(EditorModalFocusAnchors::isUsableFocusAnchor)

    /** True while the selected sub-tool chip awaits its next layout pass before scrolling. */
    internal val isSubToolChipScrollPending: Boolean
        get() = chipRow.hasPendingSelectedScroll

    /** True while the selected crop aspect chip awaits its next layout pass before scrolling. */
    internal val isAspectChipScrollPending: Boolean
        get() = aspectRow.hasPendingSelectedScroll

    init {
        setupDial()
        showTierOneControl(null)
        applyCloudPanelVisibility()
        aspectRow.setVisible(false)
    }

    /** Stops late refreshes and releases the RAW denoise panel lifecycle. Idempotent. */
    fun release() {
        if (released) return
        released = true
        pendingCropReset = null
        rawDenoisePanels.release()
        onControlsRefreshed = null
    }

    /**
     * Drops a deferred crop reset target that will never commit.
     *
     * Called when the cloud geometry conflict is cancelled or rejected so a later graph reaching
     * the abandoned target (for example through undo or redo) cannot clear the aspect lock by
     * mistake.
     */
    fun discardPendingCropReset() {
        pendingCropReset = null
    }

    /** Re-reads the graph and refreshes every chip state, panel and read-out. */
    fun refresh() {
        if (released) return
        val graph = undoController.currentGraph
        reconcilePendingCropReset(graph)
        chipRow.refresh(graph, currentTool)
        dialTool?.let { tool ->
            EditorToolCatalog.specFor(tool)?.let { binding.dialSeekBar.setValue(it.readValue(graph)) }
        }
        colorPanels.refresh(graph)
        detailPanels.refresh(graph)
        effectsPanels.refresh(graph)
        portraitPanels.refresh(graph)
        subjectPanels.refresh(graph)
        skyPanels.refresh(graph.sky)
        rawDenoisePanels.refresh(graph)
        presetPanels.refresh(graph)
        rotateFlipPanel.refresh(graph)
        refreshHeaderReadout(graph)
        aspectRow.setVisible(currentTool == EditorTool.CROP)
        aspectRow.refresh(lockedAspect, host.previewAspect())
        applyCloudPanelVisibility()
        notifyModifiedStates(graph)
        onControlsRefreshed?.invoke()
    }

    /**
     * Captures the active panel sub-selection and returns a copy of every remembered snapshot.
     *
     * Called when the activity saves instance state; the returned map only contains inline panel
     * selections and never the cloud prompt draft or any modal input.
     */
    fun snapshotSubSelections(): Map<EditorPanelKey, EditorPanelSubSelection> {
        if (currentTool != EditorTool.NONE &&
            EditorToolCatalog.specFor(currentTool)?.group == currentGroup
        ) {
            captureSubSelection()
        }
        return subSelections.snapshot()
    }

    /**
     * Replaces the remembered sub-selections with [restored] snapshots from saved state.
     *
     * Keys that do not map to a real tool are dropped; individual invalid sub-selection values are
     * tolerated by the strict restore path below.
     */
    fun importSubSelections(restored: Map<EditorPanelKey, EditorPanelSubSelection>) {
        val valid = restored.filterKeys { key ->
            key.tool != EditorTool.NONE && EditorToolCatalog.specFor(key.tool)?.group == key.group
        }
        subSelections.replaceAll(valid)
    }

    /**
     * Restores a category/tool selection after process recreation without capturing widget
     * defaults over the restored snapshots.
     *
     * When [tool] is not part of [group] or is currently unavailable (for example the cloud chip
     * with the feature switched off), the group's first available tool is selected instead.
     *
     * @return True when the exact saved tool could be selected.
     */
    fun restoreSelection(group: EditorGroup, tool: EditorTool): Boolean {
        val tools = availableTools(group)
        if (tools.isEmpty()) {
            currentGroup = group
            enterUnavailableGroup(group)
            return false
        }
        val resolved = tools.firstOrNull { it.tool == tool }?.tool ?: tools.first().tool
        currentGroup = group
        chipRow.build(tools)
        applyToolSelection(resolved, applyInstantAction = false, restoreState = true)
        return resolved == tool
    }

    /**
     * Restores only the category/tool shell before the persisted graph has loaded.
     *
     * Chip row, labels and tier-1 control visibility follow the restored selection, but restored
     * sub-selections are not applied, the graph-dependent panels are not refreshed, and the host
     * is not notified until [restoreSelection] runs from the graph-loaded callback.
     *
     * @return True when the exact saved tool shell could be selected.
     */
    fun restoreSelectionShell(group: EditorGroup, tool: EditorTool): Boolean {
        val tools = availableTools(group)
        if (tools.isEmpty()) return false
        val resolved = tools.firstOrNull { it.tool == tool }?.tool ?: tools.first().tool
        currentGroup = group
        chipRow.build(tools)
        applyToolSelection(
            tool = resolved,
            applyInstantAction = false,
            restoreState = false,
            refresh = false,
            notifyHost = false
        )
        return resolved == tool
    }

    /** Selects a category and, when it has tools, its first sub-tool. */
    fun selectGroup(group: EditorGroup) {
        captureSubSelection()
        currentGroup = group
        val tools = availableTools(group)
        if (tools.isEmpty()) {
            enterUnavailableGroup(group)
            return
        }
        chipRow.build(tools)
        applyToolSelection(tools.first().tool, applyInstantAction = false, restoreState = true)
    }

    /** Selects a sub-tool, applying its one-tap action when [applyInstantAction] is true. */
    fun selectTool(tool: EditorTool, applyInstantAction: Boolean = true) {
        val spec = EditorToolCatalog.specFor(tool) ?: return
        val changed = tool != currentTool || spec.group != currentGroup
        if (changed) captureSubSelection()
        applyToolSelection(
            tool = tool,
            applyInstantAction = applyInstantAction,
            restoreState = changed
        )
    }

    private fun applyToolSelection(
        tool: EditorTool,
        applyInstantAction: Boolean,
        restoreState: Boolean,
        refresh: Boolean = true,
        notifyHost: Boolean = true
    ) {
        val spec = EditorToolCatalog.specFor(tool) ?: return
        if (spec.group != currentGroup) {
            currentGroup = spec.group
            chipRow.build(availableTools(spec.group))
        }
        currentTool = tool
        configureTierOneControl(spec)
        binding.activeToolLabel.setText(spec.labelRes)
        val action = spec.instantAction
        if (applyInstantAction && !editLock.isLocked &&
            spec.controlStyle == EditorControlStyle.INSTANT && action != null
        ) {
            commit(spec.parameterKey) { action(it) }
        }
        if (restoreState) restoreSubSelection(tool)
        if (refresh) refresh()
        if (notifyHost) host.onEditorToolChanged(tool)
    }

    private fun captureSubSelection() {
        val key = EditorPanelKey(currentGroup, currentTool)
        val previous = subSelections.get(key)
        val rawIso = rawDenoisePanels.captureSubSelection()
        val presetState = presetPanels.captureSubSelection()
        subSelections.put(
            key,
            EditorPanelSubSelection(
                hslBandIndex = binding.colorPanels.hslPanelView.selectedBandIndex,
                curveChannel = binding.colorPanels.curveEditorView.selectedChannel.name,
                splitToneZone = binding.colorPanels.splitToningPanelView.selectedZoneIndex,
                liquifyMode = liquifyPanel.settings.mode.name,
                inpaintBrushMode = binding.inpaintPanelView.brushMode.name,
                inpaintQualityMode = binding.inpaintPanelView.qualityMode.name,
                rawIsoManual = rawIso.manual,
                rawIsoExpanded = rawIso.expanded,
                presetActionRow = presetState.actionPresetId,
                presetConfirmState = presetState.confirmDeletePresetId,
                skySelection = skyPanels.currentSelectionSignature(),
                skyConfirmState = skyPanels.currentDeleteConfirmation(),
                cloudMode = binding.cloudPanelView.lastRenderedMode?.name ?: previous.cloudMode
            )
        )
    }

    private fun restoreSubSelection(tool: EditorTool) {
        val state = subSelections.get(EditorPanelKey(currentGroup, tool))
        state.hslBandIndex?.let { binding.colorPanels.hslPanelView.selectBand(it) }
        state.curveChannel?.let { name ->
            runCatching { CurveChannel.valueOf(name) }.getOrNull()?.let {
                binding.colorPanels.curveEditorView.selectChannel(it)
            }
        }
        state.splitToneZone?.let { binding.colorPanels.splitToningPanelView.selectZone(it) }
        state.liquifyMode?.let { name ->
            runCatching { LiquifyBrushMode.valueOf(name) }.getOrNull()?.let {
                liquifyPanel.restoreMode(it)
            }
        }
        val brushMode = state.inpaintBrushMode
            ?.let { runCatching { InpaintBrushMode.valueOf(it) }.getOrNull() }
            ?: binding.inpaintPanelView.brushMode
        val qualityMode = state.inpaintQualityMode
            ?.let { runCatching { InpaintQualityMode.valueOf(it) }.getOrNull() }
            ?: binding.inpaintPanelView.qualityMode
        binding.inpaintPanelView.restoreSubSelection(brushMode, qualityMode)
        if (state.rawIsoManual != null || state.rawIsoExpanded != null) {
            rawDenoisePanels.restoreSubSelection(
                RawDenoisePanelBinder.IsoSubSelection(
                    manual = state.rawIsoManual == true,
                    expanded = state.rawIsoExpanded == true
                )
            )
        }
        presetPanels.restoreSubSelection(
            PresetActionState(
                actionPresetId = state.presetActionRow,
                confirmDeletePresetId = state.presetConfirmState
            )
        )
        val currentSkySignature = skyPanels.selectionSignatureOf(undoController.currentGraph.sky)
        val restoredSkyConfirm = if (state.skySelection == currentSkySignature) {
            state.skyConfirmState
        } else {
            null
        }
        val restoredSkySignature = if (restoredSkyConfirm != null) state.skySelection else null
        skyPanels.restoreDeleteConfirmation(restoredSkyConfirm, restoredSkySignature)
        state.cloudMode?.let { name ->
            runCatching { CloudEditMode.valueOf(name) }.getOrNull()?.let { mode ->
                binding.cloudPanelView.restoreModeSelection(mode)
                host.onCloudModeRestored(mode)
            }
        }
    }

    private fun notifyModifiedStates(graph: EditGraph) {
        val states = EditorGroup.entries.associateWith { group ->
            EditorToolCatalog.toolsFor(group).any { spec -> spec.isModified(graph) }
        }
        host.onModifiedStatesChanged(states)
    }

    /** Releases or installs the crop aspect lock and re-fits the crop rectangle. */
    fun applyAspectPreset(preset: CropAspectPreset, anchor: View? = null) {
        if (editLock.isLocked) return
        pendingCropReset = null
        if (anchor != null) lastGeometryTrigger = anchor
        val frameAspect = host.previewAspect().takeIf { it.isFinite() && it > 0.0f } ?: 1.0f
        val aspect = preset.aspectOf(frameAspect)
        lockedAspect = aspect
        val rect = if (aspect == null) {
            CropRect()
        } else {
            CropHandleMath.centredWithAspect(aspect, frameAspect)
        }
        val spec = EditorToolCatalog.specFor(EditorTool.CROP) ?: return
        commit(spec.parameterKey) { it.copy(geometry = it.geometry.copy(crop = rect)) }
        host.onEditorToolChanged(EditorTool.CROP)
        refresh()
    }

    /**
     * Returns the sub-tools of [group] the host may currently offer.
     *
     * The cloud chip is filtered out while the P4 switch is off, so a disabled cloud feature never
     * leaks into the AI group's chip row.
     */
    private fun availableTools(group: EditorGroup): List<EditorToolSpec> =
        EditorToolCatalog.toolsFor(group).filter { spec ->
            spec.tool != EditorTool.AI_CLOUD || host.isCloudToolAvailable()
        }

    /**
     * Re-reads the P4 switch, for example after the user returns from the settings screen.
     *
     * When cloud was switched off while its tool was active, the AI group falls back to the first
     * tool the host still offers so the drawer never shows an empty chip row.
     */
    fun refreshCloudAvailability() {
        if (currentTool == EditorTool.AI_CLOUD && !host.isCloudToolAvailable()) {
            selectGroup(EditorGroup.AI)
        } else if (currentGroup == EditorGroup.AI) {
            chipRow.build(availableTools(EditorGroup.AI))
        }
        refresh()
    }

    private fun applyCloudPanelVisibility() {
        val visible = currentTool == EditorTool.AI_CLOUD && host.isCloudToolAvailable()
        binding.cloudPanelView.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun handleSubPanelEdited(graph: EditGraph, key: EditParameterKey) {
        if (editLock.isLocked) return
        refreshHeaderReadout(graph)
        host.onGraphEdited(graph, key)
    }

    private fun handleSubPanelCommitted(graph: EditGraph, key: EditParameterKey) {
        if (editLock.isLocked) return
        host.onGraphCommitted(graph, key)
        refresh()
    }

    private fun refreshHeaderReadout(graph: EditGraph) {
        if (currentTool != EditorTool.NONE) {
            binding.activeValueText.text = formatter.valueText(currentTool, graph, host.previewAspect())
        }
    }

    private fun enterUnavailableGroup(group: EditorGroup) {
        currentTool = EditorTool.NONE
        dialTool = null
        chipRow.build(emptyList())
        binding.dialSeekBar.visibility = View.GONE
        showTierOneControl(null)
        applyCloudPanelVisibility()
        aspectRow.setVisible(false)
        binding.activeToolLabel.setText(groupLabelRes(group))
        binding.activeValueText.setText(R.string.editor_tool_coming_soon)
        feedback.show(R.string.editor_tool_coming_soon)
        host.onEditorToolChanged(EditorTool.NONE)
    }

    private fun setupDial() {
        binding.dialSeekBar.listener = object : DialSeekBar.OnDialChangeListener {
            override fun onValueChanged(value: Float, fromUser: Boolean) {
                if (!fromUser || editLock.isLocked) return
                val spec = EditorToolCatalog.specFor(dialTool ?: return) ?: return
                val updated = spec.writeValue(undoController.currentGraph, value)
                val applied = undoController.onParameterDrag(updated, spec.parameterKey)
                binding.activeValueText.text = formatter.formatDialValue(spec, spec.readValue(applied))
                host.onGraphEdited(applied, spec.parameterKey)
            }

            override fun onStopTrackingTouch() {
                if (editLock.isLocked) return
                undoController.onParameterRelease()
                val spec = EditorToolCatalog.specFor(dialTool ?: return) ?: return
                host.onGraphCommitted(undoController.currentGraph, spec.parameterKey)
                refresh()
            }
        }
    }

    private fun resetTool(spec: EditorToolSpec) {
        if (editLock.isLocked) return
        if (spec.controlStyle == EditorControlStyle.LIQUIFY) {
            host.onLiquifyResetRequested()
            return
        }
        if (spec.tool == EditorTool.PRESET) {
            // "无预设" clears the out-of-graph liquify grid too, so it must go through the shared
            // history coordinator instead of a plain parameter commit.
            host.onResetAllRequested()
            return
        }
        if (spec.tool == EditorTool.CROP) {
            val before = undoController.currentGraph
            val target = spec.reset(before)
            commit(spec.parameterKey) { spec.reset(it) }
            val after = undoController.currentGraph
            when {
                after.geometry.crop == target.geometry.crop -> {
                    lockedAspect = null
                    pendingCropReset = null
                }
                target.geometry.crop != before.geometry.crop -> {
                    pendingCropReset = PendingCropReset(
                        before = before.geometry.crop,
                        target = target.geometry.crop
                    )
                }
            }
            return
        }
        commit(spec.parameterKey) { spec.reset(it) }
    }

    /**
     * Resolves a crop reset that was deferred by the cloud geometry guard.
     *
     * A target crop means the deferred commit finally landed; a different crop means another edit
     * superseded it; the original crop keeps the pending state alive while the conflict sheet may
     * still be open or was just cancelled.
     */
    private fun reconcilePendingCropReset(graph: EditGraph) {
        val pending = pendingCropReset ?: return
        val crop = graph.geometry.crop
        when {
            crop == pending.target -> {
                lockedAspect = null
                pendingCropReset = null
            }
            crop == pending.before -> Unit
            else -> pendingCropReset = null
        }
    }

    private fun configureTierOneControl(spec: EditorToolSpec) {
        showTierOneControl(spec.controlStyle)
        applyCloudPanelVisibility()
        val dial = spec.dial
        dialTool = if (dial == null) null else spec.tool
        if (dial == null) {
            binding.dialSeekBar.visibility = View.GONE
            return
        }
        binding.dialSeekBar.visibility = View.VISIBLE
        binding.dialSeekBar.minValue = dial.min
        binding.dialSeekBar.maxValue = dial.max
        binding.dialSeekBar.stepSize = dial.step
        binding.dialSeekBar.zeroSnapThreshold = dial.zeroSnapThreshold
        binding.dialSeekBar.setValue(spec.readValue(undoController.currentGraph))
    }

    /** Shows or hides every tier-1 control panel for [style]; `null` hides all of them. */
    private fun showTierOneControl(style: EditorControlStyle?) {
        liquifyPanel.setVisible(style == EditorControlStyle.LIQUIFY)
        colorPanels.showFor(style)
        detailPanels.showFor(style)
        effectsPanels.showFor(style)
        portraitPanels.showFor(style)
        subjectPanels.setVisible(style == EditorControlStyle.SUBJECT)
        skyPanels.setVisible(style == EditorControlStyle.SKY)
        rawDenoisePanels.setVisible(style == EditorControlStyle.RAW_DENOISE)
        binding.inpaintPanelView.visibility =
            if (style == EditorControlStyle.INPAINT) View.VISIBLE else View.GONE
        presetPanels.setVisible(style == EditorControlStyle.PRESET)
        rotateFlipPanel.setVisible(style == EditorControlStyle.ROTATE_FLIP)
    }

    private fun commit(parameterKey: EditParameterKey, transform: (EditGraph) -> EditGraph) {
        if (editLock.isLocked) return
        val updated = undoController.onParameterDrag(transform(undoController.currentGraph), parameterKey)
        undoController.onParameterRelease()
        host.onGraphCommitted(updated, parameterKey)
    }

    private fun groupLabelRes(group: EditorGroup): Int = when (group) {
        EditorGroup.PRESET -> R.string.editor_tab_preset
        EditorGroup.GEOMETRY -> R.string.editor_tab_geometry
        EditorGroup.TONE -> R.string.editor_tab_tone
        EditorGroup.COLOR -> R.string.editor_tab_color
        EditorGroup.DETAIL -> R.string.editor_tab_detail
        EditorGroup.PORTRAIT -> R.string.editor_tab_portrait
        EditorGroup.AI -> R.string.editor_tab_ai
    }
}
