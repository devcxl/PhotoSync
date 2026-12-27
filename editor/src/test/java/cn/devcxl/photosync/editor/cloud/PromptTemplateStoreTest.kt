package cn.devcxl.photosync.editor.cloud

import java.io.File
import java.lang.reflect.Proxy
import java.util.UUID

import android.app.Application
import android.content.SharedPreferences

import org.json.JSONObject

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PromptTemplateStoreTest {

    private lateinit var context: Application
    private lateinit var prefsName: String
    private lateinit var prefs: SharedPreferences
    private lateinit var store: PromptTemplateStore

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        prefsName = "prompt-template-test-${UUID.randomUUID()}"
        prefs = context.getSharedPreferences(prefsName, Application.MODE_PRIVATE)
        store = PromptTemplateStore(prefs)
    }

    @Test
    fun shouldStartEmpty_whenNothingWasSaved() {
        assertEquals(emptyList<PromptTemplate>(), store.loadTemplates())
        assertFalse(File(context.applicationInfo.dataDir, "shared_prefs/$prefsName.xml").exists())
    }

    @Test
    fun shouldUseItsOwnPreferencesFileAndJsonShape_whenSavedThroughAppConstructor() {
        val appStore = PromptTemplateStore(context)
        assertTrue(appStore.saveTemplate(template("tpl_1", "Portrait", "Make it warm")).isSuccess)

        val appPrefs = context.getSharedPreferences(
            PromptTemplateStore.PREFERENCES_NAME,
            Application.MODE_PRIVATE
        )
        assertEquals(
            setOf("templates_json"),
            appPrefs.all.keys
        )
        val raw = appPrefs.getString("templates_json", null)!!
        val root = JSONObject(raw)
        assertEquals(1, root.getInt("schemaVersion"))
        val array = root.getJSONArray("templates")
        assertEquals(1, array.length())
        val entry = array.getJSONObject(0)
        assertEquals(setOf("id", "name", "prompt"), entry.keys().asSequence().toSet())
        assertEquals("tpl_1", entry.getString("id"))
        assertEquals("Portrait", entry.getString("name"))
        assertEquals("Make it warm", entry.getString("prompt"))
    }

    @Test
    fun shouldRoundTripTemplatesInInsertionOrder_whenSavedAndUpdated() {
        assertTrue(store.saveTemplate(template("tpl_a", "A", "First")).isSuccess)
        assertTrue(store.saveTemplate(template("tpl_b", "B", "Second")).isSuccess)
        assertTrue(store.saveTemplate(template("tpl_a", "A2", "First edited")).isSuccess)

        assertEquals(
            listOf(
                PromptTemplate("tpl_a", "A2", "First edited"),
                PromptTemplate("tpl_b", "B", "Second")
            ),
            store.loadTemplates()
        )
    }

    @Test
    fun shouldAllowDuplicateNames_whenIdsDiffer() {
        assertTrue(store.saveTemplate(template("tpl_a", "Same", "One")).isSuccess)
        assertTrue(store.saveTemplate(template("tpl_b", "Same", "Two")).isSuccess)

        assertEquals(2, store.loadTemplates().size)
    }

    @Test
    fun shouldDeleteOnlyTheRequestedTemplate_whenDeleting() {
        store.saveTemplate(template("tpl_a", "A", "First"))
        store.saveTemplate(template("tpl_b", "B", "Second"))

        assertTrue(store.deleteTemplate("tpl_a").isSuccess)
        assertEquals(listOf(PromptTemplate("tpl_b", "B", "Second")), store.loadTemplates())
        assertTrue("deleting a missing id succeeds", store.deleteTemplate("missing").isSuccess)
        assertEquals(listOf(PromptTemplate("tpl_b", "B", "Second")), store.loadTemplates())
    }

    @Test
    fun shouldTrimFieldsBeforeSavingAndValidating() {
        val result = store.saveTemplate(
            template(" tpl_trim ", "  Portrait  ", "\n  Make it warm  \n")
        )

        assertTrue(result.isSuccess)
        assertEquals(
            listOf(PromptTemplate("tpl_trim", "Portrait", "Make it warm")),
            store.loadTemplates()
        )
    }

    @Test
    fun shouldAcceptBoundaryLengths_whenExactlyAtLimits() {
        val name = "n".repeat(PromptTemplateStore.MAX_NAME_LENGTH)
        val prompt = "p".repeat(PromptTemplateStore.MAX_PROMPT_LENGTH)

        assertTrue(store.saveTemplate(template("tpl_max", name, prompt)).isSuccess)
        val loaded = store.loadTemplates().single()
        assertEquals(name, loaded.name)
        assertEquals(prompt.length, loaded.prompt.length)
    }

    @Test
    fun shouldRejectEmptyOrOversizedFields_whenSaving() {
        val overLongName = "n".repeat(PromptTemplateStore.MAX_NAME_LENGTH + 1)
        val overLongPrompt = "p".repeat(PromptTemplateStore.MAX_PROMPT_LENGTH + 1)
        val invalidTemplates = listOf(
            template("tpl_1", "   ", "Body"),
            template("tpl_2", "Name", " \n "),
            template("tpl_3", overLongName, "Body"),
            template("tpl_4", "Name", overLongPrompt),
            template("", "Name", "Body")
        )

        for (invalid in invalidTemplates) {
            val result = store.saveTemplate(invalid)
            assertTrue("must reject $invalid", result.isFailure)
        }
        assertEquals(emptyList<PromptTemplate>(), store.loadTemplates())
        assertEquals(
            PromptTemplateFieldError.NAME_REQUIRED,
            PromptTemplateStore.validateFields("", "Body")
        )
        assertEquals(
            PromptTemplateFieldError.NAME_TOO_LONG,
            PromptTemplateStore.validateFields(overLongName, "Body")
        )
        assertEquals(
            PromptTemplateFieldError.PROMPT_REQUIRED,
            PromptTemplateStore.validateFields("Name", "")
        )
        assertEquals(
            PromptTemplateFieldError.PROMPT_TOO_LONG,
            PromptTemplateStore.validateFields("Name", overLongPrompt)
        )
    }

    @Test
    fun shouldReturnEmptyList_whenStoredJsonIsCorruptOrHasTheWrongShape() {
        val badValues = listOf(
            "not json",
            """[]""",
            """{"schemaVersion":1}""",
            """{"schemaVersion":1,"templates":{}}""",
            """{"templates":[]}""",
            """{"schemaVersion":"one","templates":[]}"""
        )

        for (raw in badValues) {
            prefs.edit().putString("templates_json", raw).commit()
            assertEquals("must tolerate $raw", emptyList<PromptTemplate>(), store.loadTemplates())
        }
    }

    @Test
    fun shouldSkipOnlyBadEntries_whenCataloguePartiallyValid() {
        val raw = """
            {"schemaVersion":1,"templates":[
              {"id":"tpl_ok","name":"Keep","prompt":"Body"},
              {"id":"","name":"No id","prompt":"Body"},
              {"name":"Missing id","prompt":"Body"},
              {"id":"tpl_bad_name","name":"","prompt":"Body"},
              {"id":"tpl_bad_prompt","name":"Name","prompt":"   "},
              "not an object",
              {"id":"tpl_long","name":"${"n".repeat(61)}","prompt":"Body"}
            ]}
        """.trimIndent()
        prefs.edit().putString("templates_json", raw).commit()

        assertEquals(
            listOf(PromptTemplate("tpl_ok", "Keep", "Body")),
            store.loadTemplates()
        )
    }

    @Test
    fun shouldTreatUnknownSchemaVersionAsUnreadableWithoutOverwriting() {
        val original = """{"schemaVersion":2,"templates":[{"id":"tpl_future","name":"Future","prompt":"Body"}]}"""
        prefs.edit().putString("templates_json", original).commit()

        assertEquals(emptyList<PromptTemplate>(), store.loadTemplates())
        val save = store.saveTemplate(template("tpl_new", "New", "Body"))
        val delete = store.deleteTemplate("tpl_future")

        assertTrue(save.isFailure)
        assertTrue(delete.isFailure)
        assertEquals(original, prefs.getString("templates_json", null))
    }

    @Test
    fun shouldReturnFailure_whenTheWriteCannotBeCommitted() {
        val readOnlyPrefs = failingPreferences(
            """{"schemaVersion":1,"templates":[{"id":"tpl_a","name":"A","prompt":"Body"}]}"""
        )
        val failingStore = PromptTemplateStore(readOnlyPrefs)

        assertEquals(1, failingStore.loadTemplates().size)
        assertTrue(failingStore.saveTemplate(template("tpl_b", "B", "Body")).isFailure)
        assertTrue(failingStore.deleteTemplate("tpl_a").isFailure)
    }

    @Test
    fun shouldNotStoreCategoryModeSourceOrNegativeFields_whenSaved() {
        assertTrue(store.saveTemplate(template("tpl_a", "A", "Body")).isSuccess)

        val raw = prefs.getString("templates_json", null)!!
        val entry = JSONObject(raw).getJSONArray("templates").getJSONObject(0)
        val keys = entry.keys().asSequence().toSet()
        assertEquals(setOf("id", "name", "prompt"), keys)
        for (forbidden in listOf("category", "negativePrompt", "modes", "source")) {
            assertFalse(raw.contains(forbidden))
        }
    }

    private fun template(id: String, name: String, prompt: String) =
        PromptTemplate(id = id, name = name, prompt = prompt)

    private fun failingPreferences(stored: String): SharedPreferences {
        val editor = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java)
        ) { proxy, method, _ ->
            when (method.name) {
                "putString", "putBoolean", "putInt", "putLong", "putFloat",
                "putStringSet", "remove", "clear" -> proxy
                "commit" -> false
                "apply" -> Unit
                else -> null
            }
        } as SharedPreferences.Editor
        return Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getString" -> stored
                "edit" -> editor
                "getAll" -> emptyMap<String, Any>()
                "contains" -> true
                else -> null
            }
        } as SharedPreferences
    }
}
