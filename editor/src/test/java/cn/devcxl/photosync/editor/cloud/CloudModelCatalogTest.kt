package cn.devcxl.photosync.editor.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Seam under test: [CloudModelCatalog] — the pure provider -> model -> capability rules that decide
 * which entries exist, which may auto-run a task and which model a request would use.
 */
class CloudModelCatalogTest {

    @Test
    fun shouldMapEachEditModeToItsTask() {
        assertEquals(CloudModelTask.WHOLE_IMAGE_EDIT, CloudEditMode.WHOLE_IMAGE.modelTask())
        assertEquals(CloudModelTask.PAINTED_MASK_EDIT, CloudEditMode.PAINTED_MASK.modelTask())
        assertEquals(CloudModelTask.BACKGROUND_REPLACE, CloudEditMode.SUBJECT_BACKGROUND.modelTask())
    }

    @Test
    fun shouldSynthesizeOneLegacyModel_whenTheProfileWasSavedBeforeModelsExisted() {
        val profile = profile(model = "gpt-image-user")

        val models = CloudModelCatalog.modelsOf(profile)

        assertEquals(1, models.size)
        assertEquals(CloudModelCatalog.LEGACY_MODEL_ID, models.single().modelId)
        assertEquals("gpt-image-user", models.single().modelName)
        assertTrue("A legacy entry keeps the capability it had", models.single().capabilityKnown)
    }

    @Test
    fun shouldDeriveLegacyComfyCapabilityFromTheMaskNode() {
        val withoutMask = profile(kind = CloudProviderKind.COMFY_UI, maskNodeId = "")
        val withMask = profile(kind = CloudProviderKind.COMFY_UI, maskNodeId = "11")

        val maskedTasks = CloudModelCatalog.modelsOf(withMask).single().capability?.tasks.orEmpty()
        val plainTasks = CloudModelCatalog.modelsOf(withoutMask).single().capability?.tasks.orEmpty()

        assertTrue(maskedTasks.contains(CloudModelTask.PAINTED_MASK_EDIT))
        assertFalse(plainTasks.contains(CloudModelTask.PAINTED_MASK_EDIT))
        assertEquals(CloudMaskMode.NONE, CloudModelCatalog.modelsOf(withoutMask).single().capability?.maskMode)
    }

    @Test
    fun shouldNotClaimMaskTasks_whenTheLegacyProviderHasNoMaskProtocol() {
        val gemini = profile(kind = CloudProviderKind.GEMINI, model = "legacy-gemini-model")

        val tasks = CloudModelCatalog.modelsOf(gemini).single().capability?.tasks.orEmpty()

        assertEquals(
            "A legacy Gemini profile may only claim what its protocol proves",
            setOf(CloudModelTask.WHOLE_IMAGE_EDIT),
            tasks
        )
    }

    @Test
    fun shouldKeepProtocolProvenMaskTasks_whenTheLegacyProviderSendsAMaskPart() {
        val openAi = profile(kind = CloudProviderKind.OPENAI_COMPATIBLE, model = "legacy-model")

        val tasks = CloudModelCatalog.modelsOf(openAi).single().capability?.tasks.orEmpty()

        assertEquals(
            setOf(
                CloudModelTask.WHOLE_IMAGE_EDIT,
                CloudModelTask.PAINTED_MASK_EDIT,
                CloudModelTask.BACKGROUND_REPLACE
            ),
            tasks
        )
    }

    @Test
    fun shouldTreatStoredModelsAsAuthoritative_whenTheLegacyModelFieldIsAlsoSet() {
        val profile = profile(
            model = "legacy-name",
            models = listOf(model("m-b", "Model B", "model-b"))
        )

        val models = CloudModelCatalog.modelsOf(profile)

        assertEquals(listOf("Model B"), models.map { it.displayName })
        assertEquals("m-b", CloudModelCatalog.defaultModel(profile)?.modelId)
    }

    @Test
    fun shouldExcludeUnknownCapabilityModels_whenCollectingCandidatesForATask() {
        val profile = profile(
            models = listOf(
                model("m-known", "Known", "model-known", capability = declaredCapability()),
                model("m-unknown", "Unknown", "model-unknown", capability = null)
            )
        )

        val candidates = CloudModelCatalog.candidates(
            listOf(profile),
            CloudModelTask.PAINTED_MASK_EDIT,
            profile.profileId
        )

        assertEquals(listOf("m-known"), candidates.map { it.modelId })
    }

    @Test
    fun shouldExcludeModelsWhoseDeclaredTasksDoNotMatch() {
        val wholeOnly = model(
            "m-whole",
            "Whole only",
            "model-whole",
            capability = declaredCapability(tasks = setOf(CloudModelTask.WHOLE_IMAGE_EDIT))
        )

        val candidates = CloudModelCatalog.candidates(
            listOf(profile(models = listOf(wholeOnly))),
            CloudModelTask.BACKGROUND_REPLACE,
            null
        )

        assertTrue(candidates.isEmpty())
    }

    @Test
    fun shouldOrderCandidatesWithThePreferredProviderFirst() {
        val preferred = profile(profileId = "p-preferred", models = listOf(model("m1", "One", "one")))
        val other = profile(profileId = "p-other", models = listOf(model("m2", "Two", "two")))

        val candidates = CloudModelCatalog.candidates(
            listOf(other, preferred),
            CloudModelTask.WHOLE_IMAGE_EDIT,
            "p-preferred"
        )

        assertEquals(listOf("p-preferred", "p-other"), candidates.map { it.profileId })
    }

    @Test
    fun shouldResolveTheSessionPick_whenItStillExists() {
        val first = profile(profileId = "p1", models = listOf(model("m1", "One", "one")))
        val second = profile(profileId = "p2", models = listOf(model("m2", "Two", "two")))

        val target = CloudModelCatalog.resolve(
            listOf(first, second),
            "p1",
            CloudModelSessionSelection("p2", "m2")
        )

        assertEquals("p2", target?.profileId)
        assertEquals("m2", target?.modelId)
    }

    @Test
    fun shouldFallBackToTheStoredDefault_whenTheSessionPickNoLongerResolves() {
        val only = profile(profileId = "p1", models = listOf(model("m1", "One", "one")))

        val target = CloudModelCatalog.resolve(
            listOf(only),
            "p1",
            CloudModelSessionSelection("deleted-profile", "m9")
        )

        assertEquals("m1", target?.modelId)
    }

    @Test
    fun shouldReturnNoTarget_whenNothingIsConfigured() {
        assertNull(CloudModelCatalog.resolve(emptyList(), null, null))
        assertNull(CloudModelCatalog.resolve(listOf(profile(model = "")), null, null))
    }

    @Test
    fun shouldDeriveSemanticLocatorCapability_whenTheLegacyProfileIsArk() {
        val profile = profile(kind = CloudProviderKind.ARK, model = "user-selected-ark-model")

        val legacy = CloudModelCatalog.modelsOf(profile).single()

        assertEquals("user-selected-ark-model", legacy.modelName)
        assertEquals(
            "Ark has no binary mask, so local edits are prompt semantics only",
            CloudMaskMode.SOFT,
            legacy.capability?.maskMode
        )
        assertTrue(legacy.capability?.supports(CloudModelTask.PAINTED_MASK_EDIT) ?: false)
        assertTrue(legacy.capability?.supports(CloudModelTask.BACKGROUND_REPLACE) ?: false)
    }

    @Test
    fun shouldExposeUnknownCapabilityOnTheTarget_whenTheModelWasSavedWithoutOne() {
        val profile = profile(
            models = listOf(model("m-unknown", "Unknown", "model-unknown", capability = null))
        )

        val target = CloudModelCatalog.target(profile, "m-unknown")

        assertFalse(target?.capabilityKnown ?: true)
    }

    private fun declaredCapability(
        tasks: Set<CloudModelTask> = setOf(
            CloudModelTask.WHOLE_IMAGE_EDIT,
            CloudModelTask.PAINTED_MASK_EDIT
        ),
        maskMode: CloudMaskMode = CloudMaskMode.HARD
    ) = CloudModelCapability(tasks = tasks, maskMode = maskMode)

    private fun model(
        modelId: String,
        displayName: String,
        modelName: String,
        capability: CloudModelCapability? = declaredCapability()
    ) = CloudModel(
        modelId = modelId,
        displayName = displayName,
        modelName = modelName,
        capability = capability
    )

    private fun profile(
        profileId: String = "p1",
        kind: CloudProviderKind = CloudProviderKind.OPENAI_COMPATIBLE,
        model: String = "",
        maskNodeId: String = "",
        models: List<CloudModel> = emptyList()
    ) = CloudProviderProfile(
        profileId = profileId,
        displayName = "Provider $profileId",
        kind = kind,
        baseUrl = "https://gateway.example.test",
        model = model,
        maskNodeId = maskNodeId,
        models = models
    )
}
