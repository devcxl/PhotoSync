package cn.devcxl.photosync.editor.ui.widgets

import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

import androidx.core.view.isVisible

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.cloud.CloudEditMode
import cn.devcxl.photosync.editor.domain.LayerTarget
import cn.devcxl.photosync.editor.ui.CloudPanelPort
import cn.devcxl.photosync.editor.ui.panels.PanelChipFactory

/** Visible degradation of the selected subject/background layer set. */
internal enum class CloudLayerProblem(val messageRes: Int) {

    /** The layer payload is missing or fails its content-addressed check. */
    ASSET_MISSING(R.string.editor_cloud_problem_asset_missing),

    /** Only the subject role is damaged; the background role/base still renders. */
    SUBJECT_DEGRADED(R.string.editor_cloud_problem_subject_degraded),

    /** Only the background role is damaged; the subject role/base still renders. */
    BACKGROUND_DEGRADED(R.string.editor_cloud_problem_background_degraded),

    /** Only the legacy base is damaged; the role layers still overlay the original. */
    BASE_DEGRADED(R.string.editor_cloud_problem_base_degraded),

    /** The layer was generated against a fixed SubjectMask that the graph no longer references. */
    MASK_CHANGED(R.string.editor_cloud_problem_mask_changed),

    /** The graph has no readable fixed SubjectMask, so the role layer cannot be composed. */
    FIXED_MASK_MISSING(R.string.editor_cloud_problem_fixed_mask_missing),

    /** The framing needs the original photo's aspect to map the fixed mask, and it is unavailable. */
    SOURCE_ASPECT_MISSING(R.string.editor_cloud_problem_source_aspect_missing),

    /** Every role layer is fully transparent, so the set renders nothing. */
    OPACITY_ZERO(R.string.editor_cloud_problem_opacity_zero),

    /** The roles are unusable because the mask changed, but the legacy base is still applied. */
    BASE_KEPT_MASK_CHANGED(R.string.editor_cloud_problem_base_kept_mask_changed),

    /** The roles are unusable for lack of a fixed mask, but the legacy base is still applied. */
    BASE_KEPT_FIXED_MASK_MISSING(R.string.editor_cloud_problem_base_kept_fixed_mask_missing),

    /** The roles are unusable for lack of a source aspect, but the legacy base is still applied. */
    BASE_KEPT_SOURCE_ASPECT_MISSING(R.string.editor_cloud_problem_base_kept_source_aspect_missing),

    /** The layer belongs to a different Pass A framing. */
    GEOMETRY_MISMATCH(R.string.editor_cloud_problem_geometry_mismatch)
}

/**
 * Everything the cloud panel needs to render one frame of controller state.
 *
 * @property mode Selected request shape.
 * @property prompt Current prompt text, restored when the panel is rebound.
 * @property target The subject/background layer a new edit is applied to; `null` keeps the legacy
 *   single-layer behaviour.
 * @property hasLayer True when the selected layer already exists.
 * @property opacity Current layer opacity in `0..100`.
 * @property featherPx Blend-mask feather in `0..32` upload pixels for the next local request.
 * @property supportsMask True when the selected request shape carries a local mask.
 * @property softMaskWarning True when the selected provider only supports advisory masks.
 * @property modelLabel Model the next request would use, or `null` when nothing is selectable.
 * @property modelCapabilityUnknown True when the selected model never declared its capability.
 * @property modelPickerAvailable True when more than one model can be picked.
 * @property modelBlockedHintRes Localized reason the selected model cannot run the current request;
 *   `null` when it can.
 * @property problem Visible, non-destructive degradation of the layer set; `null` when healthy.
 * @property relightAvailable True when an optional relight can accompany a background request.
 * @property relightRequested True when the next background request holds its result for the
 *   relight decision.
 * @property splitAvailable True when the selected model declares Ark layer decomposition, the
 *   experimental gate is on, and the entry may be shown.
 * @property layeredEntriesVisible True when the experimental layered-editing gate is on, so the
 *   subject/background target chips may be shown at all.
 */
internal data class CloudPanelState(
    val mode: CloudEditMode,
    val prompt: String,
    val target: LayerTarget?,
    val hasLayer: Boolean,
    val opacity: Int,
    val featherPx: Int,
    val supportsMask: Boolean,
    val softMaskWarning: Boolean,
    val modelLabel: String? = null,
    val modelCapabilityUnknown: Boolean = false,
    val modelPickerAvailable: Boolean = false,
    val modelBlockedHintRes: Int? = null,
    val problem: CloudLayerProblem? = null,
    val relightAvailable: Boolean = false,
    val relightRequested: Boolean = false,
    val splitAvailable: Boolean = false,
    val layeredEntriesVisible: Boolean = false
)

/** User intents raised by [CloudPanelView]. */
internal interface CloudPanelListener {

    /** The user switched the request shape. */
    fun onCloudModeSelected(mode: CloudEditMode)

    /** The user switched the subject/background layer a new edit targets. */
    fun onCloudTargetSelected(target: LayerTarget?)

    /** The prompt text changed. */
    fun onCloudPromptChanged(text: String)

    /** The user asked to send the edit. */
    fun onCloudGenerateClicked()

    /** The opacity slider moved; this is a live preview update, not an undo step. */
    fun onCloudOpacityChanged(opacity: Int)

    /** The user released the opacity slider; this is the undoable commit. */
    fun onCloudOpacityCommitted(opacity: Int)

    /** The local-mask feather changed; the next generation request carries the new radius. */
    fun onCloudFeatherChanged(featherPx: Int)

    /** The user asked to remove the current cloud layer. */
    fun onCloudRemoveLayerClicked()

    /** The user asked to change the model for this session. */
    fun onCloudModelPickerRequested()

    /** The user opted in or out of the optional relight preview of the next background request. */
    fun onCloudRelightRequestedChanged(enabled: Boolean)

    /** The user asked for an Ark native layer decomposition. */
    fun onCloudSplitRequested()
}

/**
 * Tier-1 panel of `AI -> 云端`.
 *
 * A pure presentation binder: it never writes the `EditGraph` or talks to the network. Mode chips,
 * prompt edits, generation, the opacity slider and layer removal are forwarded through
 * [CloudPanelListener], while [renderCloudPanel] repaints from controller state. The Gemini
 * advisory sits next to the generate button so a local repaint never hides the loose-boundary
 * warning.
 */
internal class CloudPanelView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : LinearLayout(context, attrs), CloudPanelPort {

    /** Intent callbacks; assigned by the controller during integration. */
    var listener: CloudPanelListener? = null

    private val modeChips = linkedMapOf<CloudEditMode, TextView>()
    private val targetChips = linkedMapOf<LayerTarget?, TextView>()
    private val promptInput: EditText
    private val modeRow: LinearLayout
    private val targetRow: LinearLayout
    private val softMaskWarning: TextView
    private val providerHint: TextView
    private val layerProblem: TextView
    private val generateButton: TextView
    private val layerControls: LinearLayout
    private val opacitySeek: SeekBar
    private val opacityValue: TextView
    private val featherRow: LinearLayout
    private val featherSeek: SeekBar
    private val featherValue: TextView
    private val removeLayerButton: TextView
    private val modelRow: LinearLayout
    private val modelValue: TextView
    private val modelUnknownBadge: TextView
    private val modelBlockedHint: TextView
    private val relightRow: LinearLayout
    private val relightToggle: TextView
    private val splitButton: TextView
    private var binding = false

    init {
        orientation = VERTICAL
        visibility = GONE
        LayoutInflater.from(context).inflate(R.layout.editor_cloud_panel, this, true)
        promptInput = findViewById(R.id.cloudPromptInput)
        modeRow = findViewById(R.id.cloudModeRow)
        targetRow = findViewById(R.id.cloudTargetRow)
        softMaskWarning = findViewById(R.id.cloudSoftMaskWarning)
        providerHint = findViewById(R.id.cloudProviderHint)
        layerProblem = findViewById(R.id.cloudLayerProblem)
        generateButton = findViewById(R.id.cloudGenerateButton)
        layerControls = findViewById(R.id.cloudLayerControls)
        opacitySeek = findViewById(R.id.cloudOpacitySeek)
        opacityValue = findViewById(R.id.cloudOpacityValue)
        featherRow = findViewById(R.id.cloudFeatherRow)
        featherSeek = findViewById(R.id.cloudFeatherSeek)
        featherValue = findViewById(R.id.cloudFeatherValue)
        removeLayerButton = findViewById(R.id.cloudRemoveLayerButton)
        modelRow = findViewById(R.id.cloudModelRow)
        modelValue = findViewById(R.id.cloudModelValue)
        modelUnknownBadge = findViewById(R.id.cloudModelUnknownBadge)
        modelBlockedHint = findViewById(R.id.cloudModelBlockedHint)
        relightRow = findViewById(R.id.cloudRelightRow)
        relightToggle = findViewById(R.id.cloudRelightToggle)
        splitButton = findViewById(R.id.cloudSplitButton)
        buildModeChips()
        buildTargetChips()
        bindActions()
    }

    override fun setCloudPanelVisible(visible: Boolean) {
        visibility = if (visible) View.VISIBLE else View.GONE
    }

    override fun bindListener(listener: CloudPanelListener) {
        this.listener = listener
    }

    override fun renderCloudPanel(state: CloudPanelState) {
        binding = true
        modeChips.forEach { (mode, chip) ->
            PanelChipFactory.applySelection(context, chip, mode == state.mode)
            chip.alpha = if (mode == state.mode) 1.0f else 0.75f
        }
        targetChips.forEach { (target, chip) ->
            PanelChipFactory.applySelection(context, chip, target == state.target)
            chip.alpha = if (target == state.target) 1.0f else 0.75f
        }
        if (promptInput.text.toString() != state.prompt) promptInput.setText(state.prompt)
        softMaskWarning.visibility = if (state.softMaskWarning) View.VISIBLE else View.GONE
        layerProblem.visibility = if (state.problem != null) View.VISIBLE else View.GONE
        state.problem?.let { layerProblem.text = context.getString(it.messageRes) }
        providerHint.visibility = if (state.hasLayer) View.GONE else View.VISIBLE
        layerControls.visibility = if (state.hasLayer) View.VISIBLE else View.GONE
        featherRow.visibility = if (state.supportsMask) View.VISIBLE else View.GONE
        opacitySeek.progress = state.opacity.coerceIn(0, 100)
        opacityValue.text = context.getString(R.string.editor_cloud_opacity_value, state.opacity)
        featherSeek.progress = state.featherPx.coerceIn(0, MAX_FEATHER_PX)
        featherValue.text = context.getString(R.string.editor_cloud_feather_value, state.featherPx)
        val label = state.modelLabel
        modelRow.visibility = if (label == null) View.GONE else View.VISIBLE
        modelValue.text = label?.let { context.getString(R.string.editor_cloud_model_label, it) }
        modelUnknownBadge.visibility =
            if (state.modelCapabilityUnknown) View.VISIBLE else View.GONE
        modelRow.isClickable = state.modelPickerAvailable
        modelRow.isEnabled = state.modelPickerAvailable
        val blockedHint = state.modelBlockedHintRes
        modelBlockedHint.isVisible = blockedHint != null
        modelBlockedHint.text = blockedHint?.let(context::getString).orEmpty()
        // The gate hides the whole layered surface, not only its buttons: a visible target row on a
        // gate-closed build would advertise an entry the controller refuses.
        targetRow.visibility = if (state.layeredEntriesVisible) View.VISIBLE else View.GONE
        splitButton.visibility = if (state.splitAvailable) View.VISIBLE else View.GONE
        // A model that cannot serve the current request disables the button instead of letting the
        // user reach a failure after confirmation.
        generateButton.isEnabled = blockedHint == null
        generateButton.alpha = if (blockedHint == null) 1.0f else 0.5f
        relightRow.visibility = if (state.relightAvailable) View.VISIBLE else View.GONE
        PanelChipFactory.applySelection(context, relightToggle, state.relightRequested)
        relightToggle.isSelected = state.relightRequested
        relightToggle.alpha = if (state.relightRequested) 1.0f else 0.75f
        binding = false
    }

    private fun buildModeChips() {
        val labels = listOf(
            CloudEditMode.WHOLE_IMAGE to R.string.editor_cloud_mode_whole,
            CloudEditMode.PAINTED_MASK to R.string.editor_cloud_mode_painted,
            CloudEditMode.SUBJECT_BACKGROUND to R.string.editor_cloud_mode_background
        )
        val density = resources.displayMetrics.density
        labels.forEach { (mode, labelRes) ->
            val chip = PanelChipFactory.create(
                context = context,
                labelRes = labelRes,
                heightPx = (30 * density).toInt(),
                textSizeSp = 12.0f,
                paddingPx = (12 * density).toInt()
            )
            chip.setOnClickListener { listener?.onCloudModeSelected(mode) }
            modeChips[mode] = chip
            modeRow.addView(chip)
        }
    }

    private fun buildTargetChips() {
        val labels = listOf(
            (null as LayerTarget?) to R.string.editor_cloud_target_legacy,
            LayerTarget.SUBJECT to R.string.editor_cloud_target_subject,
            LayerTarget.BACKGROUND to R.string.editor_cloud_target_background
        )
        val density = resources.displayMetrics.density
        labels.forEach { (target, labelRes) ->
            val chip = PanelChipFactory.create(
                context = context,
                labelRes = labelRes,
                heightPx = (28 * density).toInt(),
                textSizeSp = 11.0f,
                paddingPx = (10 * density).toInt()
            )
            chip.setOnClickListener { listener?.onCloudTargetSelected(target) }
            targetChips[target] = chip
            targetRow.addView(chip)
        }
    }

    private fun bindActions() {
        promptInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit

            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = Unit

            override fun afterTextChanged(text: Editable?) {
                if (!binding) listener?.onCloudPromptChanged(text?.toString().orEmpty())
            }
        })
        generateButton.setOnClickListener { listener?.onCloudGenerateClicked() }
        removeLayerButton.setOnClickListener { listener?.onCloudRemoveLayerClicked() }
        modelRow.setOnClickListener { listener?.onCloudModelPickerRequested() }
        relightToggle.setOnClickListener {
            // The chip is rebuilt from controller state on every render, so the click uses the
            // selection that was last rendered instead of a second local copy of the flag.
            listener?.onCloudRelightRequestedChanged(!relightToggle.isSelected)
        }
        splitButton.setOnClickListener { listener?.onCloudSplitRequested() }
        opacitySeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser || binding) return
                opacityValue.text = context.getString(R.string.editor_cloud_opacity_value, progress)
                listener?.onCloudOpacityChanged(progress)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) = Unit

            override fun onStopTrackingTouch(seekBar: SeekBar) {
                listener?.onCloudOpacityCommitted(seekBar.progress)
            }
        })
        featherSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser || binding) return
                featherValue.text = context.getString(R.string.editor_cloud_feather_value, progress)
                listener?.onCloudFeatherChanged(progress)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) = Unit

            override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
        })
    }

    private companion object {
        /** Upper bound of the persisted blend-mask feather in upload pixels. */
        const val MAX_FEATHER_PX = 32
    }
}
