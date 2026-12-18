package cn.devcxl.photosync.editor.ui.panels

import android.content.Context
import android.view.View
import android.widget.SeekBar
import android.widget.TextView

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.databinding.EditorRawDenoisePanelBinding
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditParameterKey
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.RawDenoiseOps
import cn.devcxl.photosync.editor.vision.AiModelCatalog

/**
 * Tier-1 binder of `AI -> RAW 降噪`.
 *
 * The panel owns three controls that share [EditParameterKey.AI_RAW_DENOISE]: the enable switch, the
 * `0..100` strength slider and the automatic/manual ISO choice. Strength ticks only write the graph
 * — the coordinator re-blends the cached guarded frame, so dragging never restarts an inference.
 *
 * The manual ISO options are an inline expandable row inside the drawer instead of a popup chooser:
 * selecting an ISO commits immediately to the graph, the expanded list stays within the drawer and
 * every interaction refuses to mutate the graph while [isEditLocked] reports an export lock.
 *
 * The view is disabled with `alpha = 0.4` on a JPEG source; a `rawDenoise` group pasted from another
 * photo stays in the graph but the renderer treats it as a no-op, so the panel merely explains why
 * nothing changes instead of raising an error.
 */
internal class RawDenoisePanelBinder(
    private val context: Context,
    private val binding: EditorRawDenoisePanelBinding,
    private val undoController: EditorUndoController,
    private val host: Host,
    private val defaultStrength: () -> Int,
    private val isEditLocked: () -> Boolean = { false }
) {

    /** Everything the panel needs from the editor host. */
    interface Host {

        /** True when the canvas source is a 16-bit linear RAW buffer. */
        fun isLinearRawSource(): Boolean

        /** True when the pinned TreeNet Light artifact passed its install check. */
        fun isRawDenoiseModelInstalled(): Boolean

        /** Shows the shared install sheet; [onReady] runs after a verified install. */
        fun requestRawDenoiseModel(onReady: () -> Unit)

        /** The user changed a value; the canvas may re-render as a transient edit. */
        fun onRawDenoiseEdited(graph: EditGraph, key: EditParameterKey)

        /** The control was released; the undo step can be sealed. */
        fun onRawDenoiseCommitted(graph: EditGraph, key: EditParameterKey)

        /** `effectiveIso` of the staged source, or `null` when it is unavailable. */
        fun effectiveIso(): Float?
    }

    /** Snapshot of the RAW-denoiser ISO mode and selector expansion state. */
    data class IsoSubSelection(val manual: Boolean, val expanded: Boolean)

    private val density = context.resources.displayMetrics.density
    private val isoChips = mutableListOf<TextView>()
    private var isoSelectorExpanded = false
    private var lastManual: Boolean? = null
    private var isManualMode = false
    private var released = false

    /** Returns the current ISO mode and expansion state for session memory. */
    fun captureSubSelection(): IsoSubSelection = IsoSubSelection(
        manual = isManualMode,
        expanded = isManualMode && isoSelectorExpanded
    )

    /** Restores the expansion flag; the manual/auto mode itself remains graph-backed. */
    fun restoreSubSelection(state: IsoSubSelection) {
        lastManual = state.manual
        isManualMode = state.manual
        isoSelectorExpanded = state.manual && state.expanded
    }

    init {
        buildIsoOptions()
        binding.rawDenoiseIsoSelectorRow.setOnClickListener {
            if (!canEditRawGraph()) return@setOnClickListener
            val raw = undoController.currentGraph.rawDenoise
            if (raw.isoOverride == null) return@setOnClickListener
            isoSelectorExpanded = !isoSelectorExpanded
            renderIsoSelector(raw)
        }
        binding.rawDenoiseSwitch.setOnClickListener { onSwitchToggled() }
        binding.rawDenoiseStrengthSeekBar.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val strength = (progress * STRENGTH_STEP).coerceIn(
                        RawDenoiseOps.MIN_STRENGTH,
                        RawDenoiseOps.MAX_STRENGTH
                    )
                    binding.rawDenoiseStrengthValue.text = percentText(strength)
                    if (!fromUser) return
                    if (!canEditRawGraph()) {
                        val current = undoController.currentGraph.rawDenoise.strength
                        binding.rawDenoiseStrengthSeekBar.progress = current / STRENGTH_STEP
                        binding.rawDenoiseStrengthValue.text = percentText(current)
                        return
                    }
                    val updated = undoController.onParameterDrag(
                        undoController.currentGraph.copy(
                            rawDenoise = undoController.currentGraph.rawDenoise.copy(strength = strength)
                        ),
                        EditParameterKey.AI_RAW_DENOISE
                    )
                    host.onRawDenoiseEdited(updated, EditParameterKey.AI_RAW_DENOISE)
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    if (!canEditRawGraph()) return
                    undoController.onParameterRelease()
                    host.onRawDenoiseCommitted(undoController.currentGraph, EditParameterKey.AI_RAW_DENOISE)
                }
            }
        )
        binding.rawDenoiseIsoAutoChip.setOnClickListener {
            if (!canEditRawGraph()) return@setOnClickListener
            val raw = undoController.currentGraph.rawDenoise
            if (raw.isoOverride == null) return@setOnClickListener
            if (commit({ graph ->
                    graph.copy(rawDenoise = graph.rawDenoise.copy(isoOverride = null))
                })
            ) {
                isoSelectorExpanded = false
                refresh(undoController.currentGraph)
            }
        }
        binding.rawDenoiseIsoManualChip.setOnClickListener {
            if (!canEditRawGraph()) return@setOnClickListener
            val raw = undoController.currentGraph.rawDenoise
            if (raw.isoOverride != null) {
                isoSelectorExpanded = true
                renderIsoSelector(raw)
                return@setOnClickListener
            }
            enableManualIso()
        }
    }

    /** Repaints from [graph] and the current source/install facts. */
    fun refresh(graph: EditGraph) {
        if (released) return
        val linear = host.isLinearRawSource()
        val enabled = graph.rawDenoise.enabled
        val locked = isEditLocked()
        val ops = graph.rawDenoise
        binding.rawDenoiseSwitch.isChecked = enabled
        binding.rawDenoiseSwitch.isEnabled = linear && !locked
        binding.rawDenoiseStrengthSeekBar.isEnabled = linear && enabled && !locked
        binding.rawDenoiseStrengthSeekBar.progress = ops.strength / STRENGTH_STEP
        binding.rawDenoiseStrengthValue.text = percentText(ops.strength)
        binding.rawDenoiseIsoAutoChip.isEnabled = linear && enabled && !locked
        binding.rawDenoiseIsoManualChip.isEnabled = linear && enabled && !locked
        val manual = ops.isoOverride != null
        if (lastManual != manual) isoSelectorExpanded = manual
        lastManual = manual
        isManualMode = manual
        binding.rawDenoiseIsoAutoChip.alpha = if (!manual) 1.0f else 0.85f
        binding.rawDenoiseIsoManualChip.alpha = if (manual) 1.0f else 0.85f
        PanelChipFactory.applySelection(context, binding.rawDenoiseIsoAutoChip, !manual)
        PanelChipFactory.applySelection(context, binding.rawDenoiseIsoManualChip, manual)
        val effective = host.effectiveIso()?.toInt()
        binding.rawDenoiseIsoAutoChip.text = if (effective != null) {
            context.getString(R.string.editor_raw_denoise_iso_auto_fmt, effective)
        } else {
            context.getString(R.string.editor_raw_denoise_iso_auto)
        }
        renderIsoSelector(ops)
        binding.rawDenoiseModelStatus.text = modelStatusText()
        binding.rawDenoiseRawOnlyHint.visibility = if (linear) View.GONE else View.VISIBLE
        binding.root.isEnabled = linear
        binding.root.alpha = if (linear) 1.0f else 0.4f
        binding.rawDenoiseStrengthSeekBar.alpha = if (enabled) 1.0f else 0.5f
    }

    /** True when the panel is the active tier-1 control (the controller hides it otherwise). */
    fun setVisible(visible: Boolean) {
        binding.root.visibility = if (visible) View.VISIBLE else View.GONE
    }

    /** Stops the panel from touching a torn-down activity. */
    fun release() {
        released = true
    }

    private fun buildIsoOptions() {
        COMMON_ISO_VALUES.forEach { iso ->
            val label = context.getString(R.string.editor_raw_denoise_iso_value, iso)
            val chip = PanelChipFactory.createWithText(
                context = context,
                label = label,
                heightPx = (ISO_OPTION_HEIGHT_DP * density).toInt(),
                textSizeSp = 11.0f,
                paddingPx = (ISO_OPTION_PADDING_DP * density).toInt()
            )
            chip.tag = iso
            chip.contentDescription = label
            chip.setOnClickListener { onIsoOptionSelected(iso) }
            isoChips += chip
            binding.rawDenoiseIsoOptionRow.addView(chip)
        }
    }

    private fun onIsoOptionSelected(iso: Int) {
        if (!canEditRawGraph()) return
        val current = undoController.currentGraph.rawDenoise
        if (current.isoOverride == null) return
        if (current.isoOverride == iso) {
            isoSelectorExpanded = false
            renderIsoSelector(current)
            return
        }
        if (commit({ graph ->
                graph.copy(rawDenoise = graph.rawDenoise.copy(isoOverride = iso))
            })
        ) {
            isoSelectorExpanded = false
            refresh(undoController.currentGraph)
        }
    }

    private fun renderIsoSelector(ops: RawDenoiseOps) {
        val linear = host.isLinearRawSource()
        val canEdit = linear && ops.enabled && !isEditLocked()
        val manual = ops.isoOverride != null
        val current = ops.isoOverride
        val selector = binding.rawDenoiseIsoSelectorRow
        selector.visibility = if (manual) View.VISIBLE else View.GONE
        selector.isEnabled = canEdit
        selector.alpha = if (canEdit) 1.0f else 0.5f
        if (manual) {
            val iso = current ?: DEFAULT_MANUAL_ISO
            selector.text = context.getString(
                if (isoSelectorExpanded) {
                    R.string.editor_raw_denoise_iso_row_expanded
                } else {
                    R.string.editor_raw_denoise_iso_row_collapsed
                },
                iso
            )
            selector.contentDescription = context.getString(
                R.string.editor_raw_denoise_iso_row_description,
                iso
            )
        }
        val showOptions = manual && isoSelectorExpanded
        val optionScroll = binding.rawDenoiseIsoOptionScroll
        optionScroll.visibility = if (showOptions) View.VISIBLE else View.GONE
        optionScroll.isEnabled = canEdit
        isoChips.forEach { chip ->
            val iso = chip.tag as? Int ?: return@forEach
            val selected = iso == current
            chip.isEnabled = canEdit
            chip.isSelected = selected
            PanelChipFactory.applySelection(context, chip, selected)
            chip.alpha = if (selected) 1.0f else 0.75f
        }
    }

    private fun onSwitchToggled() {
        if (isEditLocked() || !host.isLinearRawSource()) {
            binding.rawDenoiseSwitch.isChecked = undoController.currentGraph.rawDenoise.enabled
            return
        }
        if (!binding.rawDenoiseSwitch.isChecked) {
            if (commit({ it.copy(rawDenoise = RawDenoiseOps()) }, requireEnabled = false)) {
                isoSelectorExpanded = false
                refresh(undoController.currentGraph)
            } else {
                binding.rawDenoiseSwitch.isChecked = undoController.currentGraph.rawDenoise.enabled
            }
            return
        }
        if (!host.isRawDenoiseModelInstalled()) {
            binding.rawDenoiseSwitch.isChecked = false
            host.requestRawDenoiseModel { enableWithDefaultStrength() }
            return
        }
        enableWithDefaultStrength()
    }

    private fun enableWithDefaultStrength() {
        if (released) return
        val graph = undoController.currentGraph
        if (graph.rawDenoise.enabled) return
        val committed = commit(
            transform = { current ->
                current.copy(
                    rawDenoise = RawDenoiseOps(
                        enabled = true,
                        strength = defaultStrength().coerceIn(
                            RawDenoiseOps.MIN_STRENGTH,
                            RawDenoiseOps.MAX_STRENGTH
                        )
                    )
                )
            },
            requireEnabled = false
        )
        if (committed) refresh(undoController.currentGraph) else {
            binding.rawDenoiseSwitch.isChecked = undoController.currentGraph.rawDenoise.enabled
        }
    }

    private fun enableManualIso() {
        if (!canEditRawGraph()) return
        val current = undoController.currentGraph.rawDenoise
        if (current.isoOverride != null) return
        val iso = COMMON_ISO_VALUES.firstOrNull { it >= 1600 } ?: COMMON_ISO_VALUES.last()
        if (commit({ graph ->
                graph.copy(rawDenoise = graph.rawDenoise.copy(isoOverride = iso))
            })
        ) {
            isoSelectorExpanded = true
            refresh(undoController.currentGraph)
        }
    }

    /**
     * Unified gate for every RAW graph mutation: RAW source, enabled group and export edit lock
     * must all allow the write. Failing any check rejects the action before touching graph, undo or
     * UI selection state.
     */
    private fun canEditRawGraph(requireEnabled: Boolean = true): Boolean {
        if (isEditLocked() || !host.isLinearRawSource()) return false
        return !requireEnabled || undoController.currentGraph.rawDenoise.enabled
    }

    private fun commit(
        transform: (EditGraph) -> EditGraph,
        requireEnabled: Boolean = true
    ): Boolean {
        if (!canEditRawGraph(requireEnabled)) return false
        val before = undoController.currentGraph
        val updated = undoController.onParameterDrag(
            transform(before),
            EditParameterKey.AI_RAW_DENOISE
        )
        if (updated == before) return false
        undoController.onParameterRelease()
        host.onRawDenoiseCommitted(updated, EditParameterKey.AI_RAW_DENOISE)
        return true
    }

    private fun percentText(strength: Int): String =
        context.getString(R.string.editor_raw_denoise_strength_value, strength)

    private fun modelStatusText(): String {
        val spec = AiModelCatalog.RAW_DENOISE_TREENET_LIGHT
        val modelName = context.getString(R.string.editor_raw_denoise_model_name)
        val installed = if (host.isRawDenoiseModelInstalled()) {
            context.getString(R.string.editor_raw_denoise_model_installed)
        } else {
            context.getString(R.string.editor_raw_denoise_model_missing)
        }
        return context.getString(
            R.string.editor_raw_denoise_model_status,
            modelName,
            spec.byteSize / 1_048_576.0,
            installed
        )
    }

    private companion object {

        /** Slider granularity: 20 ticks of five percent. */
        const val STRENGTH_STEP = 5

        /** ISO selected when manual mode is turned on without a previous value. */
        const val DEFAULT_MANUAL_ISO = 1600

        /** Inline ISO choice chip height and horizontal padding. */
        const val ISO_OPTION_HEIGHT_DP = 32.0f
        const val ISO_OPTION_PADDING_DP = 6.0f

        /** Common camera ISO steps offered by the manual picker, all inside the schema range. */
        val COMMON_ISO_VALUES = listOf(
            50, 100, 200, 400, 800, 1600, 3200, 6400, 12_800, 25_600, 51_200, 65_535
        )
    }
}
