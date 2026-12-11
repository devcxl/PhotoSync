package cn.devcxl.photosync.editor.cloud

import java.io.File
import java.util.UUID

import android.app.Application
import android.content.SharedPreferences

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Seam under test: [CloudProviderConfigStore] with multiple models per provider — persistence,
 * legacy mapping, the single-secret rule and the "session pick is not persisted" contract.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CloudProviderConfigStoreModelTest {

    private lateinit var context: Application
    private lateinit var prefs: SharedPreferences
    private lateinit var secretDir: File
    private lateinit var store: CloudProviderConfigStore

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        prefs = context.getSharedPreferences(
            "cloud-model-test-${UUID.randomUUID()}",
            Application.MODE_PRIVATE
        )
        secretDir = File(context.noBackupFilesDir, "byok-model-test-${UUID.randomUUID()}")
        store = newStore()
    }

    @Test
    fun shouldExposeTheLegacySingleModel_whenOnlyTheOldFieldWasSaved() {
        store.saveProfile(openAiProfile(), ByokCredential("openai-default", apiKey = "sk-legacy"))

        val models = store.loadModels("openai-default")

        assertEquals(1, models.size)
        assertEquals("user-model-x", models.single().modelName)
        assertEquals("openai-default", store.activeProfileId())
        assertEquals("sk-legacy", store.loadCredential("openai-default")?.apiKey)
    }

    @Test
    fun shouldStoreSeveralModelsUnderOneProfile_whenTheyAreSaved() {
        store.saveProfile(openAiProfile(), ByokCredential("openai-default", apiKey = "sk-legacy"))

        assertTrue(store.saveModel("openai-default", knownModel("m-fast", "Fast", "model-fast")).isSuccess)
        assertTrue(store.saveModel("openai-default", knownModel("m-hq", "HQ", "model-hq")).isSuccess)

        val models = store.loadModels("openai-default")
        assertEquals(
            listOf("user-model-x", "Fast", "HQ"),
            models.map { it.displayName }
        )
        assertEquals(
            "Adding a model must not silently change the default",
            "user-model-x",
            store.activeModel("openai-default")?.modelName
        )
    }

    @Test
    fun shouldKeepExactlyOneSecretCopy_whenModelsAreAdded() {
        store.saveProfile(openAiProfile(), ByokCredential("openai-default", apiKey = "sk-one-copy"))
        val secretFile = File(secretDir, ByokSecretStore.FILE_NAME)
        val before = secretFile.readBytes()

        store.saveModel("openai-default", knownModel("m-fast", "Fast", "model-fast"))
        store.saveModel("openai-default", knownModel("m-hq", "HQ", "model-hq"))

        assertTrue("Adding a model must not rewrite the credential", before.contentEquals(secretFile.readBytes()))
        assertEquals("sk-one-copy", store.loadCredential("openai-default")?.apiKey)
    }

    @Test
    fun shouldPersistEveryCapabilityField_whenAModelIsSaved() {
        store.saveProfile(openAiProfile(), ByokCredential("openai-default", apiKey = "sk-legacy"))
        val capability = CloudModelCapability(
            tasks = setOf(CloudModelTask.WHOLE_IMAGE_EDIT, CloudModelTask.BACKGROUND_REPLACE),
            maskMode = CloudMaskMode.SOFT,
            maxLongEdgePx = 1536,
            maxUploadBytes = 4L * 1024L * 1024L,
            inputFormats = setOf("image/png"),
            outputFormats = setOf("image/png", "image/webp"),
            supportsTransparentOutput = true,
            safetyRequirement = "endpoint moderation applies",
            workflowRequirement = "workflow must keep its mask node"
        )

        store.saveModel(
            "openai-default",
            CloudModel("m-declared", "Declared", "model-declared", capability)
        )

        val reloaded = newStore().loadModels("openai-default").first { it.modelId == "m-declared" }
        assertEquals(capability, reloaded.capability)
    }

    @Test
    fun shouldKeepUnknownCapabilityModelsStorableButOutOfCandidates() {
        store.saveProfile(openAiProfile(), ByokCredential("openai-default", apiKey = "sk-legacy"))

        assertTrue(
            store.saveModel(
                "openai-default",
                CloudModel("m-blank", "No declaration", "model-blank")
            ).isSuccess
        )

        val stored = store.loadModels("openai-default").first { it.modelId == "m-blank" }
        assertFalse(stored.capabilityKnown)
        assertTrue(
            "An undeclared model must never become an automatic candidate",
            store.modelCandidates(CloudModelTask.WHOLE_IMAGE_EDIT).none { it.modelId == "m-blank" }
        )
        assertTrue(
            "It must still be selectable by hand",
            store.allModelTargets().any { it.modelId == "m-blank" }
        )
    }

    @Test
    fun shouldRefuseToDeleteTheLastModel() {
        store.saveProfile(openAiProfile(), ByokCredential("openai-default", apiKey = "sk-legacy"))

        val result = store.deleteModel(
            "openai-default",
            CloudModelCatalog.LEGACY_MODEL_ID
        )

        assertTrue(result.isFailure)
        assertEquals(1, store.loadModels("openai-default").size)
    }

    @Test
    fun shouldFallBackToTheFirstModel_whenTheDefaultIsDeleted() {
        store.saveProfile(openAiProfile(), ByokCredential("openai-default", apiKey = "sk-legacy"))
        store.saveModel("openai-default", knownModel("m-fast", "Fast", "model-fast"))
        store.saveModel("openai-default", knownModel("m-hq", "HQ", "model-hq"))
        store.setActiveModel("openai-default", "m-hq")

        assertTrue(store.deleteModel("openai-default", "m-hq").isSuccess)

        assertEquals("user-model-x", store.activeModel("openai-default")?.modelName)
        assertEquals("user-model-x", store.findProfile("openai-default")?.model)
    }

    @Test
    fun shouldKeepModels_whenTheSettingsFormSavesTheProfileAgain() {
        store.saveProfile(openAiProfile(), ByokCredential("openai-default", apiKey = "sk-legacy"))
        store.saveModel("openai-default", knownModel("m-fast", "Fast", "model-fast"))

        // The existing form builds a profile without the model list; saving it must not wipe models.
        store.saveProfile(openAiProfile().copy(displayName = "Renamed gateway"))

        assertEquals(
            listOf("user-model-x", "Fast"),
            store.loadModels("openai-default").map { it.displayName }
        )
        assertEquals("user-model-x", store.activeModel("openai-default")?.modelName)
    }

    @Test
    fun shouldNotPersistTheSessionPick_whenTheStoreIsRecreated() {
        store.saveProfile(openAiProfile(), ByokCredential("openai-default", apiKey = "sk-legacy"))
        store.saveModel("openai-default", knownModel("m-fast", "Fast", "model-fast"))
        store.saveModel("openai-default", knownModel("m-hq", "HQ", "model-hq"))

        store.selectModelForSession("openai-default", "m-hq")

        assertEquals("m-hq", store.selectedModelTarget()?.modelId)
        assertEquals(
            "Restarting must fall back to the stored default",
            "user-model-x",
            newStore().selectedModelTarget()?.modelName
        )
    }

    @Test
    fun shouldResolveAModelOfAnotherProvider_whenAPickCrossesProviders() {
        store.saveProfile(openAiProfile(), ByokCredential("openai-default", apiKey = "sk-legacy"))
        store.saveProfile(geminiProfile(), ByokCredential("gemini-home", apiKey = "gem-key"))
        store.setActiveProfile("openai-default")
        store.saveModel("gemini-home", knownModel("g1", "Gemini model", "gemini-model"))

        store.selectModelForSession("gemini-home", "g1")

        val target = store.selectedModelTarget()
        assertEquals("gemini-home", target?.profileId)
        assertEquals("gemini-model", target?.modelName)
        assertEquals(
            "The stored default profile must stay untouched",
            "openai-default",
            newStore().activeProfileId()
        )
        assertEquals("sk-legacy", store.loadCredential("openai-default")?.apiKey)
        assertEquals("gem-key", store.loadCredential("gemini-home")?.apiKey)
    }

    @Test
    fun shouldRejectAModelWithoutAnIdentifier_whenTheProfileIsNotWorkflowOnly() {
        store.saveProfile(openAiProfile(), ByokCredential("openai-default", apiKey = "sk-legacy"))

        val result = store.saveModel(
            "openai-default",
            CloudModel("m-empty", "Empty", "", capability = knownCapability())
        )

        assertTrue(result.isFailure)
        assertNull(store.loadModels("openai-default").firstOrNull { it.modelId == "m-empty" })
    }

    private fun newStore() = CloudProviderConfigStore(prefs, ByokSecretStore(secretDir, FakeCipherBackend()))

    private fun knownCapability() = CloudModelCapability(
        tasks = setOf(CloudModelTask.WHOLE_IMAGE_EDIT),
        maskMode = CloudMaskMode.HARD
    )

    private fun knownModel(modelId: String, displayName: String, modelName: String) =
        CloudModel(modelId, displayName, modelName, knownCapability())

    private fun openAiProfile() = CloudProviderProfile(
        profileId = "openai-default",
        displayName = "OpenAI gateway",
        kind = CloudProviderKind.OPENAI_COMPATIBLE,
        baseUrl = "https://gateway.example.com",
        model = "user-model-x"
    )

    private fun geminiProfile() = CloudProviderProfile(
        profileId = "gemini-home",
        displayName = "Gemini",
        kind = CloudProviderKind.GEMINI,
        baseUrl = "https://gemini.example.com",
        model = "gemini-legacy-model"
    )
}
