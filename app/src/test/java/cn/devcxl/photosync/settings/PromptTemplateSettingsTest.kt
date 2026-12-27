package cn.devcxl.photosync.settings

import android.app.Application
import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

import androidx.appcompat.app.AlertDialog

import cn.devcxl.photosync.R
import cn.devcxl.photosync.editor.cloud.PromptTemplate
import cn.devcxl.photosync.editor.cloud.PromptTemplateStore

/**
 * Seam under test: the settings-side prompt template flow — the entry row in
 * [CloudSettingsActivity], the library page and the shared create/edit page.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PromptTemplateSettingsTest {

    private lateinit var context: Application
    private lateinit var store: PromptTemplateStore

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(PromptTemplateStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        store = PromptTemplateStore(context)
        PromptTemplateReferences.lookup = PromptTemplateReferenceLookup { emptyList() }
    }

    @After
    fun tearDown() {
        PromptTemplateReferences.lookup = PromptTemplateReferenceLookup { emptyList() }
        context.getSharedPreferences(PromptTemplateStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun shouldShowZeroTemplateCountAndOpenLibrary_whenCloudSettingsResumes() {
        val activity = Robolectric.buildActivity(CloudSettingsActivity::class.java).setup().get()

        awaitCondition {
            text(activity, R.id.cloudPromptTemplatesSummary) ==
                activity.getString(R.string.cloud_prompt_templates_entry_summary, 0)
        }
        assertEquals(
            activity.getString(R.string.cloud_prompt_templates_entry_title),
            findText(activity.findViewById<View>(R.id.cloudPromptTemplatesRow)).first()
        )

        activity.findViewById<View>(R.id.cloudPromptTemplatesRow).performClick()

        val started = shadowOf(activity).nextStartedActivity
        assertEquals(
            PromptTemplateLibraryActivity::class.java.name,
            started.component?.className
        )
    }

    @Test
    fun shouldRefreshTemplateCount_whenReturningFromLibrary() {
        store.saveTemplate(PromptTemplate("tpl_a", "A", "One"))
        store.saveTemplate(PromptTemplate("tpl_b", "B", "Two"))
        val controller = Robolectric.buildActivity(CloudSettingsActivity::class.java).setup()
        val activity = controller.get()

        awaitCondition {
            text(activity, R.id.cloudPromptTemplatesSummary) ==
                activity.getString(R.string.cloud_prompt_templates_entry_summary, 2)
        }
    }

    @Test
    fun shouldShowEmptyStateWithNewButton_whenLibraryHasNoTemplates() {
        val activity = Robolectric.buildActivity(PromptTemplateLibraryActivity::class.java).setup().get()

        awaitCondition {
            activity.findViewById<View>(R.id.promptTemplateEmptyState).visibility == View.VISIBLE
        }
        assertEquals(
            activity.getString(R.string.cloud_prompt_templates_new),
            activity.findViewById<Button>(R.id.promptTemplateNewButton).text.toString()
        )
        assertEquals(0, activity.findViewById<ViewGroup>(R.id.promptTemplateList).childCount)
        assertNoForbiddenTemplateControls(activity.window.decorView)

        activity.findViewById<View>(R.id.promptTemplateNewButton).performClick()

        val started = shadowOf(activity).nextStartedActivity
        assertEquals(PromptTemplateEditorActivity::class.java.name, started.component?.className)
        assertNull(started.getStringExtra(PromptTemplateEditorActivity.EXTRA_TEMPLATE_ID))
    }

    @Test
    fun shouldRenderTemplateCardsAndOpenEditor_whenTemplateIsClicked() {
        store.saveTemplate(PromptTemplate("tpl_a", "Portrait", "Make the sky warm"))
        val controller = Robolectric.buildActivity(PromptTemplateLibraryActivity::class.java).setup()
        val activity = controller.get()

        awaitCondition { activity.findViewById<ViewGroup>(R.id.promptTemplateList).childCount == 1 }
        val list = activity.findViewById<ViewGroup>(R.id.promptTemplateList)
        val card = list.getChildAt(0)
        assertEquals("Portrait", text(card, R.id.promptTemplateName))
        assertEquals("Make the sky warm", text(card, R.id.promptTemplatePrompt))
        assertEquals(View.GONE, card.findViewById<View>(R.id.promptTemplateReferencedBadge).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.promptTemplateEmptyState).visibility)
        assertNoForbiddenTemplateControls(card)

        card.performClick()

        val started = shadowOf(activity).nextStartedActivity
        assertEquals(PromptTemplateEditorActivity::class.java.name, started.component?.className)
        assertEquals("tpl_a", started.getStringExtra(PromptTemplateEditorActivity.EXTRA_TEMPLATE_ID))
    }

    @Test
    fun shouldFinish_whenLibraryBackIsClicked() {
        val activity = Robolectric.buildActivity(PromptTemplateLibraryActivity::class.java).setup().get()

        activity.findViewById<View>(R.id.promptTemplateBackButton).performClick()

        assertTrue(activity.isFinishing)
    }

    @Test
    fun shouldRejectEmptyAndOverlongInput_whenCreatingTemplate() {
        val controller = Robolectric.buildActivity(PromptTemplateEditorActivity::class.java).setup()
        val activity = controller.get()
        assertEquals(
            activity.getString(R.string.cloud_prompt_template_editor_title_new),
            text(activity, R.id.promptTemplateEditorTitle)
        )
        assertEquals(View.GONE, activity.findViewById<View>(R.id.promptTemplateEditorDeleteButton).visibility)
        assertEquals("0/60", text(activity, R.id.promptTemplateNameCount))
        assertEquals("0/8000", text(activity, R.id.promptTemplatePromptCount))

        activity.findViewById<Button>(R.id.promptTemplateEditorSaveButton).performClick()
        awaitCondition {
            activity.findViewById<View>(R.id.promptTemplateEditorError).visibility == View.VISIBLE
        }
        assertEquals(
            activity.getString(R.string.cloud_prompt_template_error_name_required),
            text(activity, R.id.promptTemplateEditorError)
        )
        assertFalse(activity.isFinishing)

        activity.findViewById<EditText>(R.id.promptTemplateNameInput)
            .setText("n".repeat(PromptTemplateStore.MAX_NAME_LENGTH + 1))
        activity.findViewById<EditText>(R.id.promptTemplatePromptInput).setText("Body")
        activity.findViewById<Button>(R.id.promptTemplateEditorSaveButton).performClick()
        idleMainLooper()
        assertEquals(
            activity.getString(R.string.cloud_prompt_template_error_name_too_long),
            text(activity, R.id.promptTemplateEditorError)
        )
        assertFalse(activity.isFinishing)

        activity.findViewById<EditText>(R.id.promptTemplateNameInput).setText("Portrait")
        activity.findViewById<EditText>(R.id.promptTemplatePromptInput)
            .setText("p".repeat(PromptTemplateStore.MAX_PROMPT_LENGTH + 1))
        assertEquals(
            activity.getString(R.string.cloud_prompt_template_counter, 8001, 8000),
            text(activity, R.id.promptTemplatePromptCount)
        )
        activity.findViewById<Button>(R.id.promptTemplateEditorSaveButton).performClick()
        idleMainLooper()
        assertEquals(
            activity.getString(R.string.cloud_prompt_template_error_prompt_too_long),
            text(activity, R.id.promptTemplateEditorError)
        )
        assertEquals(emptyList<PromptTemplate>(), store.loadTemplates())
    }

    @Test
    fun shouldTrimAndSaveNewTemplate_whenInputIsValid() {
        val activity = Robolectric.buildActivity(PromptTemplateEditorActivity::class.java).setup().get()
        activity.findViewById<EditText>(R.id.promptTemplateNameInput).setText("  Portrait  ")
        activity.findViewById<EditText>(R.id.promptTemplatePromptInput).setText("\nMake it warm\n")

        activity.findViewById<Button>(R.id.promptTemplateEditorSaveButton).performClick()

        awaitCondition { activity.isFinishing }
        val saved = store.loadTemplates().single()
        assertTrue(saved.id.startsWith("tpl_"))
        assertEquals("Portrait", saved.name)
        assertEquals("Make it warm", saved.prompt)
        assertEquals(2, editableInputs(activity.window.decorView).size)
    }

    @Test
    fun shouldLoadAndUpdateExistingTemplate_whenEditing() {
        store.saveTemplate(PromptTemplate("tpl_a", "Portrait", "Old body"))
        val intent = PromptTemplateEditorActivity.intentFor(context, "tpl_a")
        val controller = Robolectric.buildActivity(PromptTemplateEditorActivity::class.java, intent).setup()
        val activity = controller.get()

        awaitCondition {
            text(activity, R.id.promptTemplateNameInput) == "Portrait"
        }
        assertEquals(
            activity.getString(R.string.cloud_prompt_template_editor_title_edit),
            text(activity, R.id.promptTemplateEditorTitle)
        )
        assertEquals("Old body", text(activity, R.id.promptTemplatePromptInput))
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.promptTemplateEditorDeleteButton).visibility)

        activity.findViewById<EditText>(R.id.promptTemplatePromptInput).setText("New body")
        activity.findViewById<Button>(R.id.promptTemplateEditorSaveButton).performClick()

        awaitCondition { activity.isFinishing }
        assertEquals(
            listOf(PromptTemplate("tpl_a", "Portrait", "New body")),
            store.loadTemplates()
        )
    }

    @Test
    fun shouldDeleteTemplate_whenUnreferenced() {
        store.saveTemplate(PromptTemplate("tpl_a", "Portrait", "Body"))
        val intent = PromptTemplateEditorActivity.intentFor(context, "tpl_a")
        val activity = Robolectric.buildActivity(PromptTemplateEditorActivity::class.java, intent).setup().get()
        awaitCondition { text(activity, R.id.promptTemplateNameInput) == "Portrait" }

        activity.findViewById<Button>(R.id.promptTemplateEditorDeleteButton).performClick()

        awaitCondition { activity.isFinishing }
        assertEquals(emptyList<PromptTemplate>(), store.loadTemplates())
    }

    @Test
    fun shouldBlockDeletingReferencedTemplate_whenEditorDeletes() {
        PromptTemplateReferences.lookup = PromptTemplateReferenceLookup { listOf("Warm portrait") }
        store.saveTemplate(PromptTemplate("tpl_a", "Portrait", "Body"))
        val intent = PromptTemplateEditorActivity.intentFor(context, "tpl_a")
        val activity = Robolectric.buildActivity(PromptTemplateEditorActivity::class.java, intent).setup().get()
        awaitCondition { text(activity, R.id.promptTemplateNameInput) == "Portrait" }

        activity.findViewById<Button>(R.id.promptTemplateEditorDeleteButton).performClick()

        var dialog: AlertDialog? = null
        awaitCondition {
            idleMainLooper()
            dialog = ShadowDialog.getLatestDialog() as? AlertDialog
            dialog?.isShowing == true
        }
        val message = awaitDialogText(dialog!!)
        assertTrue(message.contains("Portrait"))
        assertTrue(message.contains("Warm portrait"))
        assertFalse(activity.isFinishing)
        assertEquals(1, store.loadTemplates().size)
        assertNoForbiddenTemplateControls(activity.window.decorView)
    }

    @Test
    fun shouldShowReferencedBadgeAndBlockDeleting_whenLibraryDeletesReferencedTemplate() {
        PromptTemplateReferences.lookup = PromptTemplateReferenceLookup { listOf("Warm portrait") }
        store.saveTemplate(PromptTemplate("tpl_a", "Portrait", "Body"))
        val activity = Robolectric.buildActivity(PromptTemplateLibraryActivity::class.java).setup().get()
        awaitCondition { activity.findViewById<ViewGroup>(R.id.promptTemplateList).childCount == 1 }
        val card = activity.findViewById<ViewGroup>(R.id.promptTemplateList).getChildAt(0)
        assertEquals(View.VISIBLE, card.findViewById<View>(R.id.promptTemplateReferencedBadge).visibility)

        card.findViewById<Button>(R.id.promptTemplateDeleteButton).performClick()

        var dialog: AlertDialog? = null
        awaitCondition {
            idleMainLooper()
            dialog = ShadowDialog.getLatestDialog() as? AlertDialog
            dialog?.isShowing == true
        }
        awaitDialogText(dialog!!, contains = "Warm portrait")
        assertEquals(1, store.loadTemplates().size)
        assertEquals(1, activity.findViewById<ViewGroup>(R.id.promptTemplateList).childCount)
    }

    @Test
    fun shouldDeleteAndRefreshList_whenLibraryDeletesUnreferencedTemplate() {
        store.saveTemplate(PromptTemplate("tpl_a", "Portrait", "Body"))
        val activity = Robolectric.buildActivity(PromptTemplateLibraryActivity::class.java).setup().get()
        awaitCondition { activity.findViewById<ViewGroup>(R.id.promptTemplateList).childCount == 1 }
        val card = activity.findViewById<ViewGroup>(R.id.promptTemplateList).getChildAt(0)
        assertEquals(View.GONE, card.findViewById<View>(R.id.promptTemplateReferencedBadge).visibility)
        card.findViewById<Button>(R.id.promptTemplateDeleteButton).performClick()

        awaitCondition {
            activity.findViewById<ViewGroup>(R.id.promptTemplateList).childCount == 0 &&
                activity.findViewById<View>(R.id.promptTemplateEmptyState).visibility == View.VISIBLE
        }
        assertEquals(emptyList<PromptTemplate>(), store.loadTemplates())
    }

    @Test
    fun shouldFinish_whenEditorBackIsClicked() {
        val activity = Robolectric.buildActivity(PromptTemplateEditorActivity::class.java).setup().get()

        activity.findViewById<View>(R.id.promptTemplateEditorBackButton).performClick()

        assertTrue(activity.isFinishing)
    }

    private fun assertNoForbiddenTemplateControls(root: View) {
        val forbidden = listOf(
            "保存预设", "Save preset", "导入", "Import", "导出", "Export",
            "搜索", "Search", "分类", "Category", "负向", "Negative",
            "内置模板", "Built-in"
        )
        val texts = mutableListOf<String>()
        collectTexts(root, texts)
        for (value in texts) {
            for (needle in forbidden) {
                assertFalse("forbidden control text '$needle' in '$value'", value.contains(needle, ignoreCase = true))
            }
        }
    }

    private fun collectTexts(view: View, out: MutableList<String>) {
        if (view is TextView && view.text.isNotEmpty()) out.add(view.text.toString())
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) collectTexts(view.getChildAt(index), out)
        }
    }

    private fun editableInputs(view: View): List<EditText> {
        val result = mutableListOf<EditText>()
        fun visit(node: View) {
            if (node is EditText) result.add(node)
            if (node is ViewGroup) {
                for (index in 0 until node.childCount) visit(node.getChildAt(index))
            }
        }
        visit(view)
        return result
    }

    private fun findText(view: View): List<String> {
        val result = mutableListOf<String>()
        collectTexts(view, result)
        return result
    }

    private fun text(root: View, id: Int): String =
        root.findViewById<TextView>(id)?.text?.toString().orEmpty()

    private fun text(activity: android.app.Activity, id: Int): String =
        activity.findViewById<TextView>(id)?.text?.toString().orEmpty()

    private fun awaitDialogText(dialog: AlertDialog, contains: String? = null): String {
        val message = dialog.findViewById<TextView>(android.R.id.message)?.text?.toString().orEmpty()
        if (contains != null) assertTrue("dialog message '$message' must contain '$contains'", message.contains(contains))
        return message
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + AWAIT_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            idleMainLooper()
            if (condition()) return
            Thread.sleep(AWAIT_POLL_MS)
        }
        idleMainLooper()
        assertTrue("Timed out waiting for the template page to settle", condition())
    }

    private fun idleMainLooper() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    private companion object {
        const val AWAIT_TIMEOUT_MS = 5_000L
        const val AWAIT_POLL_MS = 5L
    }
}
