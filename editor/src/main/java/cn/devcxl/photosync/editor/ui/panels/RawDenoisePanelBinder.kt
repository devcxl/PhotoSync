package cn.devcxl.photosync.editor.ui.panels

import android.content.Context
import android.view.View
import android.widget.ArrayAdapter
import android.widget.SeekBar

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

    private val isoChoices: List<Int> = COMMON_ISO_VALUES

    /** The adapter's initial selection and programmatic selections must never write the graph. */
    private var suppressSpinnerCallback = true
    private var released = false
    private var isoSelectorExpanded = false

    /** Returns the current ISO mode and expansion state for session memory. */
    fun captureSubSelection(): IsoSubSelection = IsoSubSelection(
        manual = binding.rawDenoiseIsoSpinner.visibility == View.VISIBLE,
        expanded = isoSelectorExpanded
    )

    /** Restores the expansion flag; the manual/auto mode itself remains graph-backed. */
    fun restoreSubSelection(state: IsoSubSelection) {
        isoSelectorExpanded = state.expanded
    }

    init {
        val adapter = ArrayAdapter(
            context,
            android.R.layout.simple_spinner_item,
            isoChoices.map { context.getString(R.string.editor_raw_denoise_iso_value, it) }
        )
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        binding.rawDenoiseIsoSpinner.adapter = adapter
        binding.rawDenoiseIsoSpinner.onItemSelectedListener =
            object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: android.widget.AdapterView<*>?,
                    view: View?,
                    position: Int,
                    id: Long
                ) {
                    if (suppressSpinnerCallback || !binding.rawDenoiseIsoSpinner.isShown) return
                    if (isEditLocked()) {
                        undoController.currentGraph.rawDenoise.isoOverride?.let(::selectSpinnerIso)
                        return
                    }
                    if (!host.isLinearRawSource()) return
                    val iso = isoChoices.getOrNull(position) ?: return
                    val current = undoController.currentGraph.rawDenoise
                    if (current.isoOverride == iso) return
                    commit { graph ->
                        graph.copy(rawDenoise = graph.rawDenoise.copy(isoOverride = iso))
                    }
                }

                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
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
                    if (!fromUser || isEditLocked()) return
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
                    if (isEditLocked()) return
                    undoController.onParameterRelease()
                    host.onRawDenoiseCommitted(undoController.currentGraph, EditParameterKey.AI_RAW_DENOISE)
                }
            }
        )
        binding.rawDenoiseIsoAutoChip.setOnClickListener {
            if (isEditLocked()) return@setOnClickListener
            if (undoController.currentGraph.rawDenoise.isoOverride == null) {
                return@setOnClickListener
            }
            commit { graph -> graph.copy(rawDenoise = graph.rawDenoise.copy(isoOverride = null)) }
        }
        binding.rawDenoiseIsoManualChip.setOnClickListener {
            if (!isEditLocked()) enableManualIso()
        }
        // The adapter's first selection arrives during inflation; release the guard only after it
        // had a chance to run, so a restored manual ISO is never overwritten by the default row.
        binding.rawDenoiseIsoSpinner.post { suppressSpinnerCallback = false }
    }

    /** Repaints from [graph] and the current source/install facts. */
    fun refresh(graph: EditGraph) {
        if (released) return
        val linear = host.isLinearRawSource()
        val enabled = graph.rawDenoise.enabled
        val ops = graph.rawDenoise
        binding.rawDenoiseSwitch.isChecked = enabled
        binding.rawDenoiseSwitch.isEnabled = linear
        binding.rawDenoiseStrengthSeekBar.isEnabled = linear && enabled
        binding.rawDenoiseStrengthSeekBar.progress = ops.strength / STRENGTH_STEP
        binding.rawDenoiseStrengthValue.text = percentText(ops.strength)
        binding.rawDenoiseIsoAutoChip.isEnabled = linear && enabled
        binding.rawDenoiseIsoManualChip.isEnabled = linear && enabled
        val manual = ops.isoOverride != null
        binding.rawDenoiseIsoAutoChip.alpha = if (!manual) 1.0f else 0.6f
        binding.rawDenoiseIsoManualChip.alpha = if (manual) 1.0f else 0.6f
        val effective = host.effectiveIso()?.toInt()
        binding.rawDenoiseIsoAutoChip.text = if (effective != null) {
            context.getString(R.string.editor_raw_denoise_iso_auto_fmt, effective)
        } else {
            context.getString(R.string.editor_raw_denoise_iso_auto)
        }
        isoSelectorExpanded = manual
        binding.rawDenoiseIsoSpinner.visibility = if (manual) View.VISIBLE else View.GONE
        binding.rawDenoiseIsoSpinner.isEnabled = linear && enabled
        if (manual) selectSpinnerIso(ops.isoOverride ?: DEFAULT_MANUAL_ISO)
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

    private fun onSwitchToggled() {
        if (isEditLocked()) {
            binding.rawDenoiseSwitch.isChecked = undoController.currentGraph.rawDenoise.enabled
            return
        }
        val graph = undoController.currentGraph
        if (!host.isLinearRawSource()) {
            binding.rawDenoiseSwitch.isChecked = graph.rawDenoise.enabled
            return
        }
        if (!binding.rawDenoiseSwitch.isChecked) {
            commit { it.copy(rawDenoise = RawDenoiseOps()) }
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
        if (released || !host.isLinearRawSource()) return
        val graph = undoController.currentGraph
        if (graph.rawDenoise.enabled) return
        commit { current ->
            current.copy(
                rawDenoise = RawDenoiseOps(
                    enabled = true,
                    strength = defaultStrength().coerceIn(
                        RawDenoiseOps.MIN_STRENGTH,
                        RawDenoiseOps.MAX_STRENGTH
                    )
                )
            )
        }
    }

    private fun enableManualIso() {
        val current = undoController.currentGraph.rawDenoise
        if (current.isoOverride != null) return
        val iso = isoChoices.firstOrNull { it >= 1600 } ?: isoChoices.last()
        commit { graph -> graph.copy(rawDenoise = graph.rawDenoise.copy(isoOverride = iso)) }
    }

    private fun selectSpinnerIso(iso: Int) {
        val index = isoChoices.indexOfFirst { it >= iso }
        if (index < 0 || binding.rawDenoiseIsoSpinner.selectedItemPosition == index) return
        suppressSpinnerCallback = true
        binding.rawDenoiseIsoSpinner.setSelection(index)
        binding.rawDenoiseIsoSpinner.post { suppressSpinnerCallback = false }
    }

    private fun commit(transform: (EditGraph) -> EditGraph) {
        if (isEditLocked()) return
        val updated = undoController.onParameterDrag(
            transform(undoController.currentGraph),
            EditParameterKey.AI_RAW_DENOISE
        )
        undoController.onParameterRelease()
        host.onRawDenoiseCommitted(updated, EditParameterKey.AI_RAW_DENOISE)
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

        /** Common camera ISO steps offered by the manual picker, all inside the schema range. */
        val COMMON_ISO_VALUES = listOf(
            50, 100, 200, 400, 800, 1600, 3200, 6400, 12_800, 25_600, 51_200, 65_535
        )
    }
}
