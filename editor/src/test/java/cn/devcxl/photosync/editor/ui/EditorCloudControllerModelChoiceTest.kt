package cn.devcxl.photosync.editor.ui

import java.io.File
import java.util.UUID

import android.app.Application
import android.content.Context
import android.graphics.Bitmap

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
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

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.cloud.ByokCredential
import cn.devcxl.photosync.editor.cloud.ByokSecretStore
import cn.devcxl.photosync.editor.cloud.CloudConsentStore
import cn.devcxl.photosync.editor.cloud.CloudEditCommand
import cn.devcxl.photosync.editor.cloud.CloudEditConfirmation
import cn.devcxl.photosync.editor.cloud.CloudEditExecutor
import cn.devcxl.photosync.editor.cloud.CloudEditMode
import cn.devcxl.photosync.editor.cloud.CloudEditError
import cn.devcxl.photosync.editor.cloud.CloudEditOutcome
import cn.devcxl.photosync.editor.cloud.CloudEditProvider
import cn.devcxl.photosync.editor.cloud.CloudGeometryDigest
import cn.devcxl.photosync.editor.cloud.CloudJobStage
import cn.devcxl.photosync.editor.cloud.CloudMaskMode
import cn.devcxl.photosync.editor.cloud.CloudModel
import cn.devcxl.photosync.editor.cloud.CloudModelCapability
import cn.devcxl.photosync.editor.cloud.CloudModelTarget
import cn.devcxl.photosync.editor.cloud.CloudModelTask
import cn.devcxl.photosync.editor.cloud.CloudProviderConfigStore
import cn.devcxl.photosync.editor.cloud.CloudProviderKind
import cn.devcxl.photosync.editor.cloud.CloudProviderProfile
import cn.devcxl.photosync.editor.cloud.CloudProviderSource
import cn.devcxl.photosync.editor.cloud.ConfigStoreCloudProviderSource
import cn.devcxl.photosync.editor.cloud.FakeCipherBackend
import cn.devcxl.photosync.editor.domain.CloudEditLayerRef
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.GeometryOps
import cn.devcxl.photosync.editor.domain.LayerRole
import cn.devcxl.photosync.editor.ui.widgets.CloudPanelListener
import cn.devcxl.photosync.editor.ui.widgets.CloudPanelState
import cn.devcxl.photosync.editor.vision.SubjectMask

/**
 * Seam under test: [EditorCloudController] with model selection — the pre-send confirmation gate,
 * the "unknown capability never sends" rule and the session-only cross-provider pick.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class EditorCloudControllerModelChoiceTest {

    private lateinit var application: Application
    private lateinit var scope: CoroutineScope
    private lateinit var undoController: EditorUndoController
    private lateinit var consent: CloudConsentStore
    private lateinit var source: FakeSource
    private lateinit var executor: FakeExecutor
    private lateinit var host: FakeHost
    private lateinit var panel: FakePanel

    @Before
    fun setUp() {
        application = RuntimeEnvironment.getApplication()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        undoController = EditorUndoController(EditGraph())
        consent = CloudConsentStore(
            application.getSharedPreferences("model-consent-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        )
        consent.accept()
        source = FakeSource()
        executor = FakeExecutor()
        host = FakeHost()
        panel = FakePanel()
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun shouldNotSendAnything_whenTheConfirmationHasNotBeenApproved() {
        host.autoConfirm = false
        val controller = controller()
        controller.onCloudPromptChanged("make it cinematic")

        controller.onCloudGenerateClicked()

        assertTrue("No executor call may happen before the user confirms", executor.commands.isEmpty())
        assertEquals(1, host.confirmations.size)
    }

    @Test
    fun shouldSendOnce_whenTheConfirmationIsApproved() {
        host.autoConfirm = false
        val controller = controller()
        controller.onCloudPromptChanged("make it cinematic")
        controller.onCloudGenerateClicked()

        host.confirmCallbacks.single().invoke()

        assertEquals(1, executor.commands.size)
    }

    @Test
    fun shouldNameEndpointModelAndUploadsInTheConfirmation() {
        val controller = controller()
        controller.onCloudPromptChanged("make it cinematic")

        controller.onCloudGenerateClicked()

        val confirmation = host.confirmations.single()
        assertEquals("Loopback gateway", confirmation.providerName)
        assertEquals("https://gateway.example.test", confirmation.endpoint)
        assertEquals("model-fast", confirmation.modelName)
        assertTrue(confirmation.capabilityKnown)
        assertEquals(CloudEditMode.WHOLE_IMAGE, confirmation.mode)
        assertEquals(2048, confirmation.uploadLongEdgePx)
        assertEquals(1024, confirmation.uploadShortEdgePx)
        assertNull("A whole-image edit uploads no mask", confirmation.maskWidthPx)
        assertEquals(1, confirmation.requestCount)
        assertTrue(confirmation.extraCostNotice)
    }

    @Test
    fun shouldConfirmTheArkEndpoint_whenTheSessionPickIsAnArkModel() {
        // The active profile stays the OpenAI-compatible default; only the picked model is Ark.
        source.targets = listOf(
            target(
                profileId = "ark-session",
                modelId = "ark-img",
                displayName = "Ark static image",
                modelName = "doubao-seededit",
                capability = CloudModelCapability(
                    tasks = setOf(
                        CloudModelTask.WHOLE_IMAGE_EDIT,
                        CloudModelTask.PAINTED_MASK_EDIT,
                        CloudModelTask.BACKGROUND_REPLACE
                    ),
                    // Ark has no mask field; local edits are semantic bbox prompts.
                    maskMode = CloudMaskMode.SOFT
                ),
                baseUrl = "https://ark.cn-beijing.volces.com/api/v3",
                kind = CloudProviderKind.ARK,
                profileName = "Ark (Beijing)"
            )
        )
        val controller = controller()
        controller.onCloudModeSelected(CloudEditMode.PAINTED_MASK)
        controller.onCloudPromptChanged("把天空换成傍晚")

        controller.onCloudGenerateClicked()

        val confirmation = host.confirmations.single()
        assertEquals(
            "the sheet must name the endpoint of the picked model, not the active default",
            "https://ark.cn-beijing.volces.com/api/v3",
            confirmation.endpoint
        )
        assertEquals("Ark (Beijing)", confirmation.providerName)
        assertEquals("ark-session", confirmation.profileId)
        assertEquals("doubao-seededit", confirmation.modelName)
        assertEquals(CloudEditMode.PAINTED_MASK, confirmation.mode)
        assertTrue("Ark's soft contract must not block a masked request", confirmation.capabilityKnown)
        assertFalse(
            "a SOFT mask channel is usable, so it must not be reported as unsupported",
            host.toasts.contains(R.string.editor_cloud_mask_unsupported)
        )
        assertNull("nothing blocks a SOFT masked task", state().modelBlockedHintRes)
    }

    @Test
    fun shouldIncludeTheMaskSize_whenALocalMaskIsUploaded() {
        val controller = controller()
        controller.onCloudModeSelected(CloudEditMode.PAINTED_MASK)
        controller.onCloudPromptChanged("repaint the jacket")

        controller.onCloudGenerateClicked()

        val confirmation = host.confirmations.single()
        assertEquals(CloudEditMode.PAINTED_MASK, confirmation.mode)
        assertEquals(2048, confirmation.maskWidthPx)
        assertEquals(1024, confirmation.maskHeightPx)
    }

    @Test
    fun shouldBlockTheSend_whenTheSelectedModelHasNoDeclaredCapability() {
        source.targets = listOf(target(modelId = "m-blank", capability = null))
        val controller = controller()
        controller.refresh()
        controller.onCloudPromptChanged("make it cinematic")

        controller.onCloudGenerateClicked()

        assertTrue(executor.commands.isEmpty())
        assertTrue(host.confirmations.isEmpty())
        assertTrue(host.toasts.contains(R.string.editor_cloud_model_capability_unknown))
        assertTrue("The panel must mark the unknown capability", state().modelCapabilityUnknown)
    }

    @Test
    fun shouldHideTheCloudEntry_whenNoProviderIsConfigured() {
        source.profile = null
        val controller = controller()

        controller.refresh()

        assertFalse(panel.cloudPanelVisible)
    }

    @Test
    fun shouldShowTheSelectedModelAndThePicker_whenSeveralModelsExist() {
        source.targets = listOf(
            target(modelId = "m-fast", displayName = "Fast model", modelName = "model-fast"),
            target(modelId = "m-hq", displayName = "HQ model", modelName = "model-hq")
        )
        val controller = controller()

        controller.refresh()

        assertEquals("model-fast", state().modelLabel)
        assertTrue(state().modelPickerAvailable)
        assertFalse(state().modelCapabilityUnknown)
    }

    @Test
    fun shouldApplyThePickedModel_whenThePanelRowIsTapped() {
        source.targets = listOf(
            target(modelId = "m-fast", displayName = "Fast model", modelName = "model-fast"),
            target(modelId = "m-hq", displayName = "HQ model", modelName = "model-hq")
        )
        val controller = controller()
        controller.refresh()

        controller.onCloudModelPickerRequested()

        assertEquals(2, host.pickerOptions.size)
        host.modelPickCallbacks.single().invoke(source.targets[1])

        assertEquals("model-hq", state().modelLabel)
        assertEquals("m-hq", source.sessionPick?.modelId)
    }

    @Test
    fun shouldKeepTheStoredDefault_whenAPickCrossesProvidersForOneSession() {
        val stores = realStores()
        val primary = stores.first
        val controller = controller(providers = ConfigStoreCloudProviderSource(primary))
        controller.refresh()

        controller.onCloudModelPickerRequested()
        host.modelPickCallbacks.single().invoke(
            checkNotNull(primary.allModelTargets().firstOrNull { it.profileId == "gemini-home" })
        )

        assertEquals("gemini-model", state().modelLabel)
        assertEquals(
            "A restart must fall back to the stored default profile",
            "openai-default",
            stores.second.activeProfileId()
        )
        assertEquals("legacy-model", stores.second.selectedModelTarget()?.modelName)
    }

    @Test
    fun shouldDisableAndLabelModelsThatCannotRunTheCurrentTask() {
        source.targets = listOf(
            target(modelId = "m-whole", displayName = "Whole", modelName = "model-whole"),
            target(
                modelId = "m-painted",
                displayName = "Painted only",
                modelName = "model-painted",
                capability = capabilityOf(setOf(CloudModelTask.PAINTED_MASK_EDIT))
            )
        )
        val controller = controller()
        controller.refresh()

        controller.onCloudModelPickerRequested()

        val whole = host.pickerOptions.first { it.target.modelId == "m-whole" }
        val painted = host.pickerOptions.first { it.target.modelId == "m-painted" }
        assertTrue("A task candidate is recommended", whole.enabled && whole.recommended)
        assertFalse("A model that declares another task is not selectable", painted.enabled)
        assertEquals(
            R.string.editor_cloud_model_task_unsupported_hint,
            painted.statusRes
        )
    }

    @Test
    fun shouldBlockTheSend_whenTheSelectedModelOnlySupportsAnotherTask() {
        source.targets = listOf(
            target(
                modelId = "m-painted",
                displayName = "Painted only",
                modelName = "model-painted",
                capability = capabilityOf(setOf(CloudModelTask.PAINTED_MASK_EDIT))
            )
        )
        val controller = controller()
        controller.refresh()
        controller.onCloudPromptChanged("make it cinematic")

        controller.onCloudGenerateClicked()

        assertTrue("A known-but-wrong-task model must not upload", executor.commands.isEmpty())
        assertTrue(host.confirmations.isEmpty())
        assertTrue(host.toasts.contains(R.string.editor_cloud_model_task_unsupported))
        assertEquals(
            R.string.editor_cloud_model_task_unsupported_hint,
            state().modelBlockedHintRes
        )
    }

    @Test
    fun shouldBlockTheSend_whenTheUploadExceedsTheDeclaredLimit() {
        source.targets = listOf(
            target(
                modelId = "m-small",
                capability = capabilityOf(
                    setOf(CloudModelTask.WHOLE_IMAGE_EDIT),
                    maxLongEdgePx = 1024
                )
            )
        )
        val controller = controller()
        controller.refresh()
        controller.onCloudPromptChanged("make it cinematic")

        controller.onCloudGenerateClicked()

        assertTrue(executor.commands.isEmpty())
        assertTrue(host.toasts.contains(R.string.editor_cloud_model_limit_exceeded))
    }

    @Test
    fun shouldReturnToTheStoredDefault_whenTheGenerationFinishes() {
        source.targets = listOf(
            target(modelId = "m-fast", displayName = "Fast model", modelName = "model-fast"),
            target(modelId = "m-hq", displayName = "HQ model", modelName = "model-hq")
        )
        val controller = controller()
        controller.refresh()
        pickSecondModel(controller)
        controller.onCloudPromptChanged("make it cinematic")

        controller.onCloudGenerateClicked()

        assertEquals(1, executor.commands.size)
        assertNull("A manual pick must not outlive the request", source.sessionPick)
        assertEquals("model-fast", state().modelLabel)
    }

    @Test
    fun shouldReturnToTheStoredDefault_whenTheGenerationFails() {
        source.targets = listOf(
            target(modelId = "m-fast", displayName = "Fast model", modelName = "model-fast"),
            target(modelId = "m-hq", displayName = "HQ model", modelName = "model-hq")
        )
        executor.outcome = CloudEditOutcome.Failed(CloudEditError.Server(500))
        val controller = controller()
        controller.refresh()
        pickSecondModel(controller)
        controller.onCloudPromptChanged("make it cinematic")

        controller.onCloudGenerateClicked()

        assertNull(source.sessionPick)
        assertEquals("model-fast", state().modelLabel)
    }

    @Test
    fun shouldReturnToTheStoredDefault_whenTheGenerationIsCancelled() {
        source.targets = listOf(
            target(modelId = "m-fast", displayName = "Fast model", modelName = "model-fast"),
            target(modelId = "m-hq", displayName = "HQ model", modelName = "model-hq")
        )
        val controller = controller()
        controller.refresh()
        pickSecondModel(controller)

        controller.cancel()

        assertNull(source.sessionPick)
    }

    @Test
    fun shouldShowAnEndpointWithoutCredentialsInTheConfirmation() {
        source.targets = listOf(
            target(
                modelId = "m-fast",
                baseUrl = "https://gateway-key:gateway-secret@gateway.example.test/v1?token=abc"
            )
        )
        val controller = controller()
        controller.onCloudPromptChanged("make it cinematic")

        controller.onCloudGenerateClicked()

        val confirmation = host.confirmations.single()
        assertEquals("https://gateway.example.test/v1", confirmation.endpoint)
        assertEquals("openai-default", confirmation.profileId)
        assertFalse(confirmation.endpoint.contains("gateway-secret"))
        assertFalse(confirmation.endpoint.contains("token"))
    }

    private fun pickSecondModel(controller: EditorCloudController) {
        controller.onCloudModelPickerRequested()
        host.modelPickCallbacks.single().invoke(source.targets[1])
        assertEquals("model-hq", state().modelLabel)
    }

    private fun capabilityOf(
        tasks: Set<CloudModelTask>,
        maxLongEdgePx: Int? = null
    ) = CloudModelCapability(
        tasks = tasks,
        maskMode = CloudMaskMode.HARD,
        maxLongEdgePx = maxLongEdgePx
    )

    private fun state(): CloudPanelState = checkNotNull(panel.state) {
        "the cloud panel was never rendered"
    }

    private fun controller(providers: CloudProviderSource = source): EditorCloudController =
        EditorCloudController(
            scope = scope,
            host = host,
            panel = panel,
            undoController = undoController,
            providers = providers,
            executor = executor,
            consent = consent,
            frameDispatcher = Dispatchers.Unconfined
        )

    /** Two real stores over the same preferences file: the second represents an app restart. */
    private fun realStores(): Pair<CloudProviderConfigStore, CloudProviderConfigStore> {
        val prefs = application.getSharedPreferences(
            "cloud-model-real-${UUID.randomUUID()}",
            Context.MODE_PRIVATE
        )
        val secretDir = File(application.noBackupFilesDir, "byok-model-${UUID.randomUUID()}")
        fun newStore() = CloudProviderConfigStore(
            prefs,
            ByokSecretStore(secretDir, FakeCipherBackend())
        )
        val store = newStore()
        store.saveProfile(
            CloudProviderProfile(
                profileId = "openai-default",
                displayName = "OpenAI",
                kind = CloudProviderKind.OPENAI_COMPATIBLE,
                baseUrl = "https://openai.example.test",
                model = "legacy-model",
                models = listOf(model("m-primary", "Primary", "legacy-model")),
                activeModelId = "m-primary"
            ),
            ByokCredential("openai-default", apiKey = "sk-primary")
        )
        store.saveProfile(
            CloudProviderProfile(
                profileId = "gemini-home",
                displayName = "Gemini",
                kind = CloudProviderKind.GEMINI,
                baseUrl = "https://gemini.example.test",
                model = "gemini-legacy",
                models = listOf(model("g1", "Gemini model", "gemini-model")),
                activeModelId = "g1"
            ),
            ByokCredential("gemini-home", apiKey = "gem-key")
        )
        store.setCloudEnabled(true)
        return store to newStore()
    }

    private fun model(
        modelId: String,
        displayName: String,
        modelName: String,
        capability: CloudModelCapability? = declaredCapability()
    ) = CloudModel(modelId, displayName, modelName, capability)

    private fun declaredCapability() = CloudModelCapability(
        tasks = setOf(
            CloudModelTask.WHOLE_IMAGE_EDIT,
            CloudModelTask.PAINTED_MASK_EDIT,
            CloudModelTask.BACKGROUND_REPLACE
        ),
        maskMode = CloudMaskMode.HARD
    )

    private fun target(
        profileId: String = "openai-default",
        modelId: String,
        displayName: String = "Fast model",
        modelName: String = "model-fast",
        capability: CloudModelCapability? = declaredCapability(),
        baseUrl: String = "https://gateway.example.test",
        kind: CloudProviderKind = CloudProviderKind.OPENAI_COMPATIBLE,
        profileName: String = "Loopback gateway"
    ) = CloudModelTarget(
        profileId = profileId,
        profileName = profileName,
        kind = kind,
        baseUrl = baseUrl,
        model = CloudModel(modelId, displayName, modelName, capability)
    )

    private class FakePanel : CloudPanelPort {
        var cloudPanelVisible: Boolean = false
            private set

        var state: CloudPanelState? = null
            private set

        override fun setCloudPanelVisible(visible: Boolean) {
            cloudPanelVisible = visible
        }

        override fun renderCloudPanel(state: CloudPanelState) {
            this.state = state
        }

        override fun bindListener(listener: CloudPanelListener) = Unit
    }

    private class FakeHost : EditorCloudHost {
        private val source = Bitmap.createBitmap(4096, 2048, Bitmap.Config.ARGB_8888)
        private val painted = Bitmap.createBitmap(4096, 2048, Bitmap.Config.ARGB_8888)
        private val subject = SubjectMask(4, 4, FloatArray(16) { 1.0f })

        /** Upright pre-crop aspect; square by default so it agrees with the 4×4 subject mask. */
        var sourceAspect: Float? = 1.0f

        val toasts = mutableListOf<Int>()
        val confirmations = mutableListOf<CloudEditConfirmation>()
        val confirmCallbacks = mutableListOf<() -> Unit>()
        val modelPickCallbacks = mutableListOf<(CloudModelTarget) -> Unit>()

        var pickerOptions: List<CloudModelPickerOption> = emptyList()
            private set

        /** Tests that assert the "nothing before confirmation" rule set this to `false`. */
        var autoConfirm = true

        override fun currentPostPassABitmap(): Bitmap = source

        override fun paintedMaskBitmap(): Bitmap = painted

        override fun subjectMask(): SubjectMask = subject

        override fun sourceFrameAspect(): Float? = sourceAspect

        override fun showProgress(labelRes: Int, initialPercent: Int) = Unit

        override fun updateProgress(labelRes: Int, percent: Int) = Unit

        override fun hideProgress() = Unit

        override fun showToast(messageRes: Int) {
            toasts += messageRes
        }

        override fun showConsentDialog(onAccepted: () -> Unit) = Unit

        override fun showCloudSendConfirmation(
            confirmation: CloudEditConfirmation,
            onConfirm: () -> Unit
        ) {
            confirmations += confirmation
            confirmCallbacks += onConfirm
            if (autoConfirm) onConfirm()
        }

        override fun showCloudModelPicker(
            options: List<CloudModelPickerOption>,
            current: CloudModelTarget?,
            onPick: (CloudModelTarget) -> Unit
        ) {
            pickerOptions = options
            modelPickCallbacks += onPick
        }

        override fun showGeometryConflictDialog(
            roles: List<LayerRole>,
            onRemoveLayer: () -> Unit,
            onCancel: () -> Unit
        ) = Unit

        override fun showBackgroundCandidateDecision(
            onAcceptBackground: () -> Unit,
            onPreviewRelight: () -> Unit,
            onDiscard: () -> Unit
        ) = Unit

        override fun showRelightConfirmation(
            confirmation: CloudEditConfirmation,
            onConfirm: () -> Unit,
            onDecline: () -> Unit
        ) = Unit

        override fun showRelightPreviewDecision(onAccept: () -> Unit, onReject: () -> Unit) = Unit

        override fun onCloudCandidatePreviewChanged(graph: EditGraph?) = Unit

        override fun onGraphCommitted(graph: EditGraph) = Unit

        override fun onCloudLayerPreviewChanged(layer: CloudEditLayerRef?) = Unit
    }

    private class FakeExecutor : CloudEditExecutor {
        val commands = mutableListOf<CloudEditCommand>()

        var outcome: CloudEditOutcome? = null

        override suspend fun execute(
            command: CloudEditCommand,
            onStage: (CloudJobStage) -> Unit
        ): CloudEditOutcome {
            commands += command
            return outcome ?: CloudEditOutcome.Applied(
                CloudEditLayerRef(
                    imageRelPath = "edits/1/cloud_layer_${"a".repeat(64)}.png",
                    sha256 = "a".repeat(64),
                    opacity = 100,
                    geometryDigest = CloudGeometryDigest.digest(command.geometry)
                )
            )
        }
    }

    private class FakeSource : CloudProviderSource {
        var enabled = true
        var profile: CloudProviderProfile? = CloudProviderProfile(
            profileId = "openai-default",
            displayName = "OpenAI",
            kind = CloudProviderKind.OPENAI_COMPATIBLE,
            baseUrl = "https://gateway.example.test"
        )
        var targets: List<CloudModelTarget> = listOf(
            CloudModelTarget(
                profileId = "openai-default",
                profileName = "Loopback gateway",
                kind = CloudProviderKind.OPENAI_COMPATIBLE,
                baseUrl = "https://gateway.example.test",
                model = CloudModel(
                    modelId = "m-fast",
                    displayName = "Fast model",
                    modelName = "model-fast",
                    capability = CloudModelCapability(
                        tasks = setOf(
                            CloudModelTask.WHOLE_IMAGE_EDIT,
                            CloudModelTask.PAINTED_MASK_EDIT,
                            CloudModelTask.BACKGROUND_REPLACE
                        ),
                        maskMode = CloudMaskMode.HARD
                    )
                )
            )
        )

        var sessionPick: CloudModelTarget? = null
            private set

        override fun isCloudEnabled(): Boolean = enabled


        /** These suites exercise the experimental layered flows, so they opt in. */

        var layeredEnabled = true


        override fun isLayeredEditingEnabled(): Boolean = layeredEnabled

        override fun activeProfile(): CloudProviderProfile? = profile

        override fun createProvider(): Result<CloudEditProvider> =
            Result.failure(IllegalStateException("The controller must not create providers"))

        override fun selectedModelTarget(): CloudModelTarget? = sessionPick ?: targets.firstOrNull()

        override fun allModelTargets(): List<CloudModelTarget> = targets

        override fun modelCandidates(task: CloudModelTask): List<CloudModelTarget> =
            targets.filter { it.capability?.supports(task) == true }

        override fun selectModelForSession(profileId: String, modelId: String) {
            sessionPick = targets.firstOrNull {
                it.profileId == profileId && it.modelId == modelId
            }
        }

        override fun clearSessionModelSelection() {
            sessionPick = null
        }

        override fun createProviderFor(profileId: String?): Result<CloudEditProvider> =
            createProvider()
    }
}
