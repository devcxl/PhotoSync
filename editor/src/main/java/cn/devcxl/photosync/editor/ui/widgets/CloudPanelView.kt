package cn.devcxl.photosync.editor.ui.widgets

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.text.Editable
import android.text.TextWatcher
import android.util.AttributeSet
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

import androidx.core.view.isVisible

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.cloud.PromptTemplate
import cn.devcxl.photosync.editor.databinding.DialogCloudTemplatePickerBinding
import cn.devcxl.photosync.editor.databinding.ItemCloudTemplatePickerBinding
import cn.devcxl.photosync.editor.ui.CloudPanelPort
import cn.devcxl.photosync.editor.ui.widgets.CloudPanelView.Companion.MAX_PROMPT_LENGTH

/**
 * Everything the AI 改图 panel needs to render one frame of controller state.
 *
 * @property prompt Current prompt draft, restored when the panel is rebound.
 * @property templateName Display name of the applied template, or `null` when none is applied.
 * @property templateModified True when the prompt diverged from the applied template's body.
 * @property hasLayer True when the graph already contains a `CloudEditLayer`.
 * @property opacity Current layer opacity in `0..100`.
 */
internal data class CloudPanelState(
    val prompt: String,
    val templateName: String?,
    val templateModified: Boolean,
    val hasLayer: Boolean,
    val opacity: Int
)

/** User intents raised by [CloudPanelView]. */
internal interface CloudPanelListener {

    /** The user asked to open the prompt template picker. */
    fun onCloudTemplatePickerClicked()

    /** The user picked a template in the picker. */
    fun onCloudTemplateSelected(templateId: String)

    /** The user cleared the applied template while keeping the prompt text. */
    fun onCloudTemplateCleared()

    /** The prompt text changed. */
    fun onCloudPromptChanged(text: String)

    /** The user asked to send the edit. */
    fun onCloudGenerateClicked()

    /** The opacity slider moved; this is a live preview update, not an undo step. */
    fun onCloudOpacityChanged(opacity: Int)

    /** The user released the opacity slider; this is the undoable commit. */
    fun onCloudOpacityCommitted(opacity: Int)

    /** The user asked to remove the current cloud layer. */
    fun onCloudRemoveLayerClicked()
}

/**
 * Tier-1 panel of `AI -> AI 改图`: whole-image cloud editing with an optional prompt template.
 *
 * A pure presentation binder: it never writes the `EditGraph` or talks to the network. Template
 * picking, prompt edits, generation, the opacity slider and layer removal are forwarded through
 * [CloudPanelListener], while [renderCloudPanel] repaints from controller state. The template
 * picker is a full-height bottom sheet listing only name and prompt summary of each template.
 */
internal class CloudPanelView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : LinearLayout(context, attrs), CloudPanelPort {

    /** Intent callbacks; assigned by the controller during integration. */
    var listener: CloudPanelListener? = null

    private val templatePickerButton: TextView
    private val templateSourceText: TextView
    private val templateClearButton: TextView
    private val promptInput: EditText
    private val promptCount: TextView
    private val generateButton: TextView
    private val layerControls: LinearLayout
    private val opacitySeek: SeekBar
    private val opacityValue: TextView
    private val removeLayerButton: TextView
    private var pickerDialog: Dialog? = null
    private var binding = false

    init {
        orientation = VERTICAL
        visibility = GONE
        LayoutInflater.from(context).inflate(R.layout.editor_cloud_panel, this, true)
        templatePickerButton = findViewById(R.id.cloudTemplatePickerButton)
        templateSourceText = findViewById(R.id.cloudTemplateSourceText)
        templateClearButton = findViewById(R.id.cloudTemplateClearButton)
        promptInput = findViewById(R.id.cloudPromptInput)
        promptCount = findViewById(R.id.cloudPromptCount)
        generateButton = findViewById(R.id.cloudGenerateButton)
        layerControls = findViewById(R.id.cloudLayerControls)
        opacitySeek = findViewById(R.id.cloudOpacitySeek)
        opacityValue = findViewById(R.id.cloudOpacityValue)
        removeLayerButton = findViewById(R.id.cloudRemoveLayerButton)
        bindActions()
        updatePromptCount()
    }

    override fun bindListener(listener: CloudPanelListener) {
        this.listener = listener
    }

    override fun renderCloudPanel(state: CloudPanelState) {
        binding = true
        if (promptInput.text.toString() != state.prompt) promptInput.setText(state.prompt)
        updatePromptCount()
        if (state.templateName != null) {
            templatePickerButton.text = context.getString(
                R.string.editor_cloud_template_change,
                state.templateName
            )
            templateSourceText.text = context.getString(
                if (state.templateModified) {
                    R.string.editor_cloud_template_source_modified
                } else {
                    R.string.editor_cloud_template_source
                },
                state.templateName
            )
            templateClearButton.isVisible = true
        } else {
            templatePickerButton.setText(R.string.editor_cloud_template_choose)
            templateSourceText.setText(R.string.editor_cloud_template_none)
            templateClearButton.isVisible = false
        }
        layerControls.isVisible = state.hasLayer
        val opacity = state.opacity.coerceIn(0, 100)
        opacitySeek.progress = opacity
        opacityValue.text = context.getString(R.string.editor_cloud_opacity_value, opacity)
        binding = false
    }

    override fun showTemplatePicker(templates: List<PromptTemplate>, selectedTemplateId: String?) {
        dismissTemplatePicker()
        val dialog = Dialog(context)
        val content = DialogCloudTemplatePickerBinding.inflate(LayoutInflater.from(context))
        dialog.setContentView(content.root)
        content.cloudTemplatePickerClose.setOnClickListener { dialog.dismiss() }
        content.cloudTemplatePickerEmpty.isVisible = templates.isEmpty()
        content.cloudTemplatePickerList.isVisible = templates.isNotEmpty()
        val inflater = LayoutInflater.from(context)
        for (template in templates) {
            val row = ItemCloudTemplatePickerBinding.inflate(
                inflater,
                content.cloudTemplatePickerList,
                true
            )
            row.cloudTemplatePickerName.text = template.name
            row.cloudTemplatePickerPrompt.text = template.prompt
            val selected = template.id == selectedTemplateId
            row.root.isSelected = selected
            row.root.setBackgroundResource(
                if (selected) R.drawable.bg_editor_chip_selected else R.drawable.bg_editor_card
            )
            row.root.setOnClickListener {
                listener?.onCloudTemplateSelected(template.id)
                dialog.dismiss()
            }
        }
        dialog.setOnDismissListener {
            if (pickerDialog === dialog) pickerDialog = null
        }
        dialog.show()
        dialog.window?.apply {
            setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT
            )
            setGravity(Gravity.BOTTOM)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }
        pickerDialog = dialog
    }

    override fun dismissTemplatePicker() {
        pickerDialog?.dismiss()
        pickerDialog = null
    }

    override fun onDetachedFromWindow() {
        dismissTemplatePicker()
        super.onDetachedFromWindow()
    }

    private fun bindActions() {
        templatePickerButton.setOnClickListener { listener?.onCloudTemplatePickerClicked() }
        templateClearButton.setOnClickListener { listener?.onCloudTemplateCleared() }
        promptInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit

            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = Unit

            override fun afterTextChanged(text: Editable?) {
                updatePromptCount()
                if (!binding) listener?.onCloudPromptChanged(text?.toString().orEmpty())
            }
        })
        generateButton.setOnClickListener { listener?.onCloudGenerateClicked() }
        removeLayerButton.setOnClickListener { listener?.onCloudRemoveLayerClicked() }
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
    }

    private fun updatePromptCount() {
        promptCount.text = context.getString(
            R.string.editor_cloud_prompt_counter,
            promptInput.text?.length ?: 0,
            MAX_PROMPT_LENGTH
        )
    }

    companion object {
        /** Maximum prompt length shown in the counter and enforced by the input filter. */
        const val MAX_PROMPT_LENGTH = 8000
    }
}
