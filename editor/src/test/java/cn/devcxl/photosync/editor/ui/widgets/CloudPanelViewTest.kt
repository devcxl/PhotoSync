package cn.devcxl.photosync.editor.ui.widgets

import android.app.Dialog
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

import androidx.appcompat.view.ContextThemeWrapper

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.cloud.PromptTemplate

/**
 * Seam under test: [CloudPanelView] — the simplified AI 改图 layout, template source state and
 * the full-height template picker sheet. Only the panel and a recording listener are involved.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class CloudPanelViewTest {

    private lateinit var panel: CloudPanelView
    private lateinit var listener: RecordingListener

    @Before
    fun setUp() {
        val context = ContextThemeWrapper(
            RuntimeEnvironment.getApplication(),
            androidx.appcompat.R.style.Theme_AppCompat
        )
        panel = CloudPanelView(context)
        listener = RecordingListener()
        panel.bindListener(listener)
    }

    @After
    fun tearDown() {
        panel.dismissTemplatePicker()
    }

    @Test
    fun shouldRenderWholeImageControlsOnly_whenPanelIsShown() {
        panel.renderCloudPanel(emptyState())

        assertEquals(
            panel.context.getString(R.string.editor_cloud_panel_title),
            text(R.id.cloudPanelTitle)
        )
        assertEquals(
            panel.context.getString(R.string.editor_cloud_template_choose),
            text(R.id.cloudTemplatePickerButton)
        )
        assertEquals(
            panel.context.getString(R.string.editor_cloud_template_none),
            text(R.id.cloudTemplateSourceText)
        )
        assertEquals(View.GONE, panel.findViewById<View>(R.id.cloudTemplateClearButton).visibility)
        assertEquals("0/8000", text(R.id.cloudPromptCount))
        assertEquals(
            panel.context.getString(R.string.editor_cloud_generate),
            text(R.id.cloudGenerateButton)
        )
        assertEquals(View.GONE, panel.findViewById<View>(R.id.cloudLayerControls).visibility)
        assertNoForbiddenControls()
        assertEquals(1, editableInputs().size)
        assertEquals(
            panel.findViewById<View>(R.id.cloudPromptInput),
            editableInputs().single()
        )
    }

    @Test
    fun shouldShowTemplateSourceAndModifiedMarker_whenTemplateIsApplied() {
        panel.renderCloudPanel(
            CloudPanelState(
                prompt = "Make it warm",
                templateName = "Portrait",
                templateModified = false,
                hasLayer = false,
                opacity = 100
            )
        )
        assertEquals(
            panel.context.getString(R.string.editor_cloud_template_change, "Portrait"),
            text(R.id.cloudTemplatePickerButton)
        )
        assertEquals(
            panel.context.getString(R.string.editor_cloud_template_source, "Portrait"),
            text(R.id.cloudTemplateSourceText)
        )
        assertEquals(View.VISIBLE, panel.findViewById<View>(R.id.cloudTemplateClearButton).visibility)
        assertEquals("Make it warm", text(R.id.cloudPromptInput))
        assertEquals("12/8000", text(R.id.cloudPromptCount))

        panel.renderCloudPanel(
            CloudPanelState(
                prompt = "Make it warm and cinematic",
                templateName = "Portrait",
                templateModified = true,
                hasLayer = false,
                opacity = 100
            )
        )
        assertEquals(
            panel.context.getString(R.string.editor_cloud_template_source_modified, "Portrait"),
            text(R.id.cloudTemplateSourceText)
        )
        assertEquals(
            panel.context.getString(R.string.editor_cloud_template_change, "Portrait"),
            text(R.id.cloudTemplatePickerButton)
        )
    }

    @Test
    fun shouldShowLayerControlsWithCurrentOpacity_whenGraphHasLayer() {
        panel.renderCloudPanel(
            emptyState().copy(hasLayer = true, opacity = 40)
        )

        assertEquals(View.VISIBLE, panel.findViewById<View>(R.id.cloudLayerControls).visibility)
        assertEquals(
            panel.context.getString(R.string.editor_cloud_opacity_value, 40),
            text(R.id.cloudOpacityValue)
        )
        assertEquals(40, panel.findViewById<SeekBar>(R.id.cloudOpacitySeek).progress)
        assertEquals(
            panel.context.getString(R.string.editor_cloud_remove_layer),
            text(R.id.cloudRemoveLayerButton)
        )
    }

    @Test
    fun shouldForwardPromptButtonAndClearIntents_whenUserInteracts() {
        panel.renderCloudPanel(emptyState())

        panel.findViewById<EditText>(R.id.cloudPromptInput).setText("warm edit")
        panel.findViewById<View>(R.id.cloudTemplatePickerButton).performClick()
        panel.findViewById<View>(R.id.cloudGenerateButton).performClick()

        assertEquals(listOf("warm edit"), listener.promptChanges)
        assertEquals(1, listener.pickerClicks)
        assertEquals(1, listener.generateClicks)
        assertEquals("9/8000", text(R.id.cloudPromptCount))

        panel.renderCloudPanel(
            CloudPanelState("warm edit", "Portrait", true, hasLayer = true, opacity = 100)
        )
        panel.findViewById<View>(R.id.cloudTemplateClearButton).performClick()
        panel.findViewById<View>(R.id.cloudRemoveLayerButton).performClick()

        assertEquals(1, listener.clearClicks)
        assertEquals(1, listener.removeClicks)
    }

    @Test
    fun shouldOpenFullHeightPickerWithCardsAndCurrentHighlight_whenShown() {
        val templates = listOf(
            PromptTemplate("tpl_a", "Portrait", "Make the portrait warm"),
            PromptTemplate("tpl_b", "Sky", "Boost the clouds")
        )

        panel.showTemplatePicker(templates, selectedTemplateId = "tpl_a")

        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull(dialog)
        assertTrue(dialog.isShowing)
        assertEquals(
            WindowManager.LayoutParams.MATCH_PARENT,
            dialog.window?.attributes?.height
        )
        assertEquals(
            panel.context.getString(R.string.editor_cloud_template_picker_title),
            dialog.findViewById<TextView>(R.id.cloudTemplatePickerTitle)?.text.toString()
        )
        val list = dialog.findViewById<LinearLayout>(R.id.cloudTemplatePickerList)
        assertEquals(2, list.childCount)
        val first = list.getChildAt(0)
        val second = list.getChildAt(1)
        assertEquals("Portrait", first.findViewById<TextView>(R.id.cloudTemplatePickerName).text.toString())
        assertEquals(
            "Make the portrait warm",
            first.findViewById<TextView>(R.id.cloudTemplatePickerPrompt).text.toString()
        )
        assertTrue("current template must be highlighted", first.isSelected)
        assertFalse(second.isSelected)
        assertEquals(View.GONE, dialog.findViewById<View>(R.id.cloudTemplatePickerEmpty).visibility)
        assertNoSearchOrImportControls(dialog)

        second.performClick()
        idleMainLooper()

        assertEquals(listOf("tpl_b"), listener.selectedTemplateIds)
        assertFalse(dialog.isShowing)
    }

    @Test
    fun shouldShowEmptyGuidanceAndNoCards_whenNoTemplateExists() {
        panel.showTemplatePicker(emptyList(), selectedTemplateId = null)

        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull(dialog)
        val empty = dialog.findViewById<TextView>(R.id.cloudTemplatePickerEmpty)
        assertEquals(View.VISIBLE, empty.visibility)
        assertEquals(
            panel.context.getString(R.string.editor_cloud_template_picker_empty),
            empty.text.toString()
        )
        val list = dialog.findViewById<LinearLayout>(R.id.cloudTemplatePickerList)
        assertEquals(View.GONE, list.visibility)
        assertEquals(0, list.childCount)

        dialog.findViewById<View>(R.id.cloudTemplatePickerClose).performClick()
        idleMainLooper()
        assertFalse(dialog.isShowing)
    }

    @Test
    fun shouldDismissPicker_whenPanelIsDetached() {
        panel.showTemplatePicker(listOf(PromptTemplate("tpl_a", "A", "Body")), "tpl_a")
        val dialog = ShadowDialog.getLatestDialog()
        assertTrue(dialog.isShowing)

        panel.dismissTemplatePicker()
        idleMainLooper()

        assertFalse(dialog.isShowing)
    }

    private fun emptyState() = CloudPanelState(
        prompt = "",
        templateName = null,
        templateModified = false,
        hasLayer = false,
        opacity = 100
    )

    private fun text(id: Int): String =
        panel.findViewById<TextView>(id).text.toString()

    private fun editableInputs(): List<EditText> {
        val result = mutableListOf<EditText>()
        fun visit(node: View) {
            if (node is EditText) result.add(node)
            if (node is ViewGroup) {
                for (index in 0 until node.childCount) visit(node.getChildAt(index))
            }
        }
        visit(panel)
        return result
    }

    private fun assertNoForbiddenControls() {
        val forbidden = listOf(
            "涂抹", "重绘", "背景", "负向", "Negative", "尺寸", "种子", "Seed",
            "保存为预设", "Save preset", "配置切换", "模型切换", "羽化", "Feather"
        )
        val texts = mutableListOf<String>()
        collectTexts(panel, texts)
        for (value in texts) {
            for (needle in forbidden) {
                assertFalse("forbidden text '$needle' in '$value'", value.contains(needle, ignoreCase = true))
            }
        }
        val seekBars = mutableListOf<SeekBar>()
        fun visit(node: View) {
            if (node is SeekBar) seekBars.add(node)
            if (node is ViewGroup) {
                for (index in 0 until node.childCount) visit(node.getChildAt(index))
            }
        }
        visit(panel)
        assertEquals("only the layer opacity slider may remain", listOf(R.id.cloudOpacitySeek), seekBars.map { it.id })
    }

    private fun assertNoSearchOrImportControls(dialog: Dialog) {
        val forbidden = listOf("搜索", "Search", "导入", "Import", "导出", "Export", "分类", "Category", "保存预设")
        val edits = mutableListOf<EditText>()
        val texts = mutableListOf<String>()
        fun visit(node: View) {
            if (node is EditText) edits.add(node)
            if (node is TextView && node !is EditText) texts.add(node.text.toString())
            if (node is ViewGroup) {
                for (index in 0 until node.childCount) visit(node.getChildAt(index))
            }
        }
        visit(dialog.window!!.decorView)
        assertTrue("the picker must not contain search or other inputs", edits.isEmpty())
        for (value in texts) {
            for (needle in forbidden) {
                assertFalse("forbidden picker text '$needle' in '$value'", value.contains(needle, ignoreCase = true))
            }
        }
    }

    private fun collectTexts(view: View, out: MutableList<String>) {
        if (view is TextView && view.text.isNotEmpty()) out.add(view.text.toString())
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) collectTexts(view.getChildAt(index), out)
        }
    }

    private fun idleMainLooper() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    private class RecordingListener : CloudPanelListener {
        val promptChanges = mutableListOf<String>()
        val selectedTemplateIds = mutableListOf<String>()
        var pickerClicks = 0
        var clearClicks = 0
        var generateClicks = 0
        var removeClicks = 0

        override fun onCloudTemplatePickerClicked() {
            pickerClicks++
        }

        override fun onCloudTemplateSelected(templateId: String) {
            selectedTemplateIds += templateId
        }

        override fun onCloudTemplateCleared() {
            clearClicks++
        }

        override fun onCloudPromptChanged(text: String) {
            promptChanges += text
        }

        override fun onCloudGenerateClicked() {
            generateClicks++
        }

        override fun onCloudOpacityChanged(opacity: Int) = Unit

        override fun onCloudOpacityCommitted(opacity: Int) = Unit

        override fun onCloudRemoveLayerClicked() {
            removeClicks++
        }
    }
}
