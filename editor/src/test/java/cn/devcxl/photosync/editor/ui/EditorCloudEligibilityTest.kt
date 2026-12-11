package cn.devcxl.photosync.editor.ui

import java.util.UUID

import android.app.Application
import android.content.Context
import android.graphics.Bitmap

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

import cn.devcxl.photosync.editor.cloud.ArkSplitCommand
import cn.devcxl.photosync.editor.cloud.ArkSplitExecutor
import cn.devcxl.photosync.editor.cloud.ArkSplitOutcome
import cn.devcxl.photosync.editor.cloud.CloudConsentStore
import cn.devcxl.photosync.editor.cloud.CloudEditCommand
import cn.devcxl.photosync.editor.cloud.CloudEditConfirmation
import cn.devcxl.photosync.editor.cloud.CloudEditExecutor
import cn.devcxl.photosync.editor.cloud.CloudEditMode
import cn.devcxl.photosync.editor.cloud.CloudEditOutcome
import cn.devcxl.photosync.editor.cloud.CloudEditProvider
import cn.devcxl.photosync.editor.cloud.CloudGeometryDigest
import cn.devcxl.photosync.editor.cloud.CloudJobStage
import cn.devcxl.photosync.editor.cloud.CloudMaskMode
import cn.devcxl.photosync.editor.cloud.CloudModel
import cn.devcxl.photosync.editor.cloud.CloudModelCapability
import cn.devcxl.photosync.editor.cloud.CloudModelTarget
import cn.devcxl.photosync.editor.cloud.CloudModelTask
import cn.devcxl.photosync.editor.cloud.CloudProviderKind
import cn.devcxl.photosync.editor.cloud.CloudProviderProfile
import cn.devcxl.photosync.editor.cloud.CloudProviderSource
import cn.devcxl.photosync.editor.domain.CloudEditLayerRef
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.GeometryOps
import cn.devcxl.photosync.editor.domain.LayerRole
import cn.devcxl.photosync.editor.ui.widgets.CloudPanelListener
import cn.devcxl.photosync.editor.ui.widgets.CloudPanelState
import cn.devcxl.photosync.editor.vision.SubjectMask

/**
 * Seam under test: [EditorCloudController]'s main-thread budget and cancel/exit eligibility.
 *
 * The panel must answer "can this model run this request" from metadata, not by rasterizing the
 * Post-Pass A frame on the main thread for every refresh and every picker row. And once the user
 * cancels or leaves, a consent/confirmation sheet or a provider completion that arrives late must
 * not send anything or write a layer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class EditorCloudEligibilityTest {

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
            application.getSharedPreferences("eligibility-${UUID.randomUUID()}", Context.MODE_PRIVATE)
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
    fun shouldNotRenderPostPassA_whenThePanelRefreshes() {
        val controller = controller()

        controller.refresh()

        assertTrue(panel.cloudPanelVisible)
        assertEquals(
            "A panel repaint must not rasterize the Post-Pass A frame",
            0,
            host.frameReads
        )
    }

    @Test
    fun shouldNotRenderPostPassA_whenTheModelPickerOpensForEveryModel() {
        source.targets = (1..3).map { index ->
            target(modelId = "m-$index", displayName = "Model $index", modelName = "model-$index")
        }
        val controller = controller()
        controller.refresh()

        controller.onCloudModelPickerRequested()

        assertEquals(3, host.pickerOptions.size)
        assertEquals(
            "Pre-flighting candidate models must not read pixels",
            0,
            host.frameReads
        )
    }

    @Test
    fun shouldNotRenderPostPassA_whenTheOpacitySliderIsDragged() {
        undoController.resetTo(EditGraph(cloudLayers = listOf(layer())))
        val controller = controller()

        controller.onCloudOpacityChanged(70)
        controller.onCloudOpacityCommitted(70)

        assertEquals(1, undoController.undoDepth)
        assertEquals(0, host.frameReads)
    }

    @Test
    fun shouldUseMetadataForTheLimitHint_whenAModelIsTooSmallForTheUpload() {
        val tooSmall = CloudUploadGeometry.expectedUploadLongEdgePx() - 1
        source.targets = listOf(
            target(modelId = "m-small", capability = capabilityOf(maxLongEdgePx = tooSmall))
        )
        val controller = controller()

        controller.refresh()

        assertNotNull(
            "The panel must mark the model as blocked without measuring pixels",
            panel.state?.modelBlockedHintRes
        )
        assertEquals(0, host.frameReads)
    }

    @Test
    fun shouldIgnoreTheConfirmation_whenItArrivesAfterCancel() {
        host.autoConfirm = false
        val controller = controller()
        controller.onCloudPromptChanged("make it cinematic")
        controller.onCloudGenerateClicked()
        assertEquals(1, host.confirmCallbacks.size)

        controller.cancel()
        host.confirmCallbacks.single().invoke()

        assertTrue("A cancelled sheet must never send", executor.commands.isEmpty())
        assertTrue(undoController.currentGraph.cloudLayers.isEmpty())
        assertEquals(0, undoController.undoDepth)
    }

    @Test
    fun shouldIgnoreTheConfirmation_whenItArrivesAfterRelease() {
        host.autoConfirm = false
        val controller = controller()
        controller.onCloudPromptChanged("make it cinematic")
        controller.onCloudGenerateClicked()

        controller.release()
        host.confirmCallbacks.single().invoke()

        assertTrue(executor.commands.isEmpty())
        assertTrue(undoController.currentGraph.cloudLayers.isEmpty())
    }

    @Test
    fun shouldIgnoreTheConsent_whenItIsAcceptedAfterCancel() {
        val controller = controller(consentStore = unacceptedConsent())
        controller.onCloudPromptChanged("make it cinematic")
        controller.onCloudGenerateClicked()
        assertEquals(1, host.consentCallbacks.size)

        controller.cancel()
        host.consentCallbacks.single().invoke()

        assertTrue(host.confirmations.isEmpty())
        assertTrue(executor.commands.isEmpty())
    }

    @Test
    fun shouldNotCommit_whenTheGenerationIsCancelledInFlight() {
        val gate = CompletableDeferred<Unit>()
        executor.gate = gate
        val controller = controller()
        controller.onCloudPromptChanged("make it cinematic")
        controller.onCloudGenerateClicked()
        assertEquals(1, executor.commands.size)

        controller.cancel()
        gate.complete(Unit)

        assertTrue(
            "A completion that lands after cancel must not write a layer",
            undoController.currentGraph.cloudLayers.isEmpty()
        )
        assertEquals(0, undoController.undoDepth)
    }

    @Test
    fun shouldCancelTheSplitEntry_whenTheCloudControllerIsCancelled() {
        val graph = EditGraph(
            subject = EditGraph().subject.copy(maskRef = FIXED_MASK_REF)
        )
        undoController.resetTo(graph)
        source.targets = listOf(arkTarget())
        source.profile = CloudProviderProfile(
            profileId = PROFILE_ID,
            displayName = "Ark",
            kind = CloudProviderKind.ARK,
            baseUrl = "https://ark.example.test"
        )
        val splitHost = FakeSplitHost()
        val splitExecutor = FakeSplitExecutor()
        val split = ArkSplitController(
            scope = scope,
            host = splitHost,
            undoController = undoController,
            providers = source,
            executor = splitExecutor,
            fallbackExecutor = FakeFallbackExecutor(),
            consent = consent,
            frameDispatcher = Dispatchers.Unconfined
        )
        val controller = controller(splitController = split)

        controller.onCloudSplitRequested()
        assertNotNull("The split sheet must be waiting for the user", splitHost.pendingConfirm)

        controller.cancel()
        splitHost.pendingConfirm?.invoke()

        assertEquals(
            "Release must cancel the split entry, so its late confirmation sends nothing",
            0,
            splitExecutor.calls
        )
        assertNull(undoController.currentGraph.layerForRole(LayerRole.SUBJECT))
    }

    @Test
    fun shouldSeeAStaleToken_whenTheCancelledJobResumesInsideTheNextBegin() {
        val runner = CloudRequestRunner(
            scope = scope,
            dispatcher = Dispatchers.Unconfined,
            showProgress = { _, _ -> },
            updateProgress = { _, _ -> },
            hideProgress = {}
        )
        val first = runner.begin()
        var observedDuringCancel: Boolean? = null
        runner.launch {
            try {
                awaitCancellation()
            } finally {
                // Runs synchronously from inside the next begin()'s `job.cancel()`, i.e. before the
                // new serial is assigned. A completion that gets here must not see the old token as
                // current, or it would be free to commit or send for a request already superseded.
                observedDuringCancel = runner.isCurrent(first)
            }
        }

        val second = runner.begin()

        assertEquals(
            "a job resuming from its own cancellation must already see a stale token",
            false,
            observedDuringCancel
        )
        assertFalse(runner.isCurrent(first))
        assertTrue(runner.isCurrent(second))
    }

    @Test
    fun shouldNotCommitTheSupersededRequest_whenItResumesAfterANewerSend() {
        val gate = CompletableDeferred<Unit>()
        executor.gate = gate
        val controller = controller()
        controller.onCloudPromptChanged("make it cinematic")
        controller.onCloudGenerateClicked()
        controller.onCloudGenerateClicked()
        assertEquals("both sends reached the provider", 2, executor.commands.size)

        gate.complete(Unit)

        assertEquals(
            "only the newest send may write a layer; the superseded one must stay inert",
            1,
            undoController.currentGraph.cloudLayers.size
        )
        assertEquals(1, undoController.undoDepth)
    }

    private fun unacceptedConsent(): CloudConsentStore = CloudConsentStore(
        application.getSharedPreferences("unaccepted-${UUID.randomUUID()}", Context.MODE_PRIVATE)
    )

    private fun controller(
        providers: CloudProviderSource = source,
        consentStore: CloudConsentStore = consent,
        splitController: ArkSplitController? = null
    ): EditorCloudController = EditorCloudController(
        scope = scope,
        host = host,
        panel = panel,
        undoController = undoController,
        providers = providers,
        executor = executor,
        consent = consentStore,
        frameDispatcher = Dispatchers.Unconfined,
        splitController = splitController
    )

    private fun layer() = CloudEditLayerRef(
        imageRelPath = "edits/1/cloud_layer_${"a".repeat(64)}.png",
        sha256 = "a".repeat(64),
        opacity = 100,
        geometryDigest = CloudGeometryDigest.digest(GeometryOps())
    )

    private fun capabilityOf(
        tasks: Set<CloudModelTask> = setOf(
            CloudModelTask.WHOLE_IMAGE_EDIT,
            CloudModelTask.PAINTED_MASK_EDIT,
            CloudModelTask.BACKGROUND_REPLACE
        ),
        maxLongEdgePx: Int? = null
    ) = CloudModelCapability(
        tasks = tasks,
        maskMode = CloudMaskMode.HARD,
        maxLongEdgePx = maxLongEdgePx
    )

    private fun target(
        profileId: String = PROFILE_ID,
        modelId: String,
        displayName: String = modelId,
        modelName: String = modelId,
        capability: CloudModelCapability? = capabilityOf(),
        kind: CloudProviderKind = CloudProviderKind.OPENAI_COMPATIBLE,
        baseUrl: String = "https://gateway.example.test"
    ) = CloudModelTarget(
        profileId = profileId,
        profileName = "Loopback gateway",
        kind = kind,
        baseUrl = baseUrl,
        model = CloudModel(modelId, displayName, modelName, capability)
    )

    private fun arkTarget() = target(
        modelId = "m-ark",
        displayName = "Ark split",
        modelName = "ark-split-model",
        capability = capabilityOf(
            tasks = setOf(
                CloudModelTask.LAYER_DECOMPOSITION,
                CloudModelTask.BACKGROUND_REPLACE
            )
        ),
        kind = CloudProviderKind.ARK,
        baseUrl = "https://ark.example.test"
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
        private val frame = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
        private val painted = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
        private val subject = SubjectMask(4, 4, FloatArray(16) { 1.0f })

        /** How often the controller asked for a rasterized Post-Pass A frame. */
        var frameReads: Int = 0
            private set

        var autoConfirm = true

        val confirmations = mutableListOf<CloudEditConfirmation>()
        val confirmCallbacks = mutableListOf<() -> Unit>()
        val consentCallbacks = mutableListOf<() -> Unit>()
        var pickerOptions: List<CloudModelPickerOption> = emptyList()
            private set

        override fun currentPostPassABitmap(): Bitmap {
            frameReads += 1
            return frame
        }

        override fun paintedMaskBitmap(): Bitmap = painted

        override fun subjectMask(): SubjectMask = subject

        override fun sourceFrameAspect(): Float? = 4.0f / 3.0f

        override fun showProgress(labelRes: Int, initialPercent: Int) = Unit

        override fun updateProgress(labelRes: Int, percent: Int) = Unit

        override fun hideProgress() = Unit

        override fun showToast(messageRes: Int) = Unit

        override fun showConsentDialog(onAccepted: () -> Unit) {
            consentCallbacks += onAccepted
        }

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

        /** When set, the request stays in flight until the test completes it. */
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun execute(
            command: CloudEditCommand,
            onStage: (CloudJobStage) -> Unit
        ): CloudEditOutcome {
            commands += command
            gate?.await()
            return CloudEditOutcome.Applied(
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
        var profile: CloudProviderProfile? = CloudProviderProfile(
            profileId = PROFILE_ID,
            displayName = "Loopback gateway",
            kind = CloudProviderKind.OPENAI_COMPATIBLE,
            baseUrl = "https://gateway.example.test"
        )
        var targets: List<CloudModelTarget> = listOf(
            CloudModelTarget(
                profileId = PROFILE_ID,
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

        override fun isCloudEnabled(): Boolean = true

        override fun activeProfile(): CloudProviderProfile? = profile

        override fun isLayeredEditingEnabled(): Boolean = true

        override fun createProvider(): Result<CloudEditProvider> =
            Result.failure(IllegalStateException("The controller must not create providers"))

        override fun createProviderFor(profileId: String?): Result<CloudEditProvider> =
            createProvider()

        override fun selectedModelTarget(): CloudModelTarget? = targets.firstOrNull()

        override fun allModelTargets(): List<CloudModelTarget> = targets

        override fun modelCandidates(task: CloudModelTask): List<CloudModelTarget> =
            targets.filter { it.capability?.supports(task) == true }

        override fun profile(profileId: String): CloudProviderProfile? =
            profile?.takeIf { it.profileId == profileId }
    }

    private class FakeSplitHost : ArkSplitHost {
        private val frame = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
        private val mask = SubjectMask(4, 4, FloatArray(16) { 1.0f })

        var pendingConfirm: (() -> Unit)? = null
            private set

        override fun currentFrame(): Bitmap = frame

        override fun subjectMask(): SubjectMask = mask

        override fun sourceFrameAspect(): Float? = 4.0f / 3.0f

        override fun showProgress(labelRes: Int, initialPercent: Int) = Unit

        override fun updateProgress(labelRes: Int, percent: Int) = Unit

        override fun hideProgress() = Unit

        override fun showToast(messageRes: Int) = Unit

        override fun showConsentDialog(onAccepted: () -> Unit) = onAccepted()

        override fun showSplitConfirmation(
            confirmation: ArkSplitConfirmation,
            onConfirm: () -> Unit
        ) {
            pendingConfirm = onConfirm
        }

        override fun showSplitFailure(
            reasonRes: Int,
            canFallback: Boolean,
            onFallback: () -> Unit
        ) = Unit

        override fun onGraphCommitted(graph: EditGraph) = Unit
    }

    private class FakeSplitExecutor : ArkSplitExecutor {
        var calls: Int = 0
            private set

        override suspend fun execute(
            command: ArkSplitCommand,
            onStage: (CloudJobStage) -> Unit
        ): ArkSplitOutcome {
            calls += 1
            return ArkSplitOutcome.Applied(
                subject = CloudEditLayerRef(imageRelPath = "subject.png", role = LayerRole.SUBJECT),
                background = CloudEditLayerRef(
                    imageRelPath = "background.png",
                    role = LayerRole.BACKGROUND
                ),
                decisions = emptyList()
            )
        }
    }

    private class FakeFallbackExecutor : CloudEditExecutor {
        override suspend fun execute(
            command: CloudEditCommand,
            onStage: (CloudJobStage) -> Unit
        ): CloudEditOutcome = CloudEditOutcome.Failed(
            cn.devcxl.photosync.editor.cloud.CloudEditError.Server(500)
        )
    }

    private companion object {
        const val PROFILE_ID = "openai-default"
        const val FIXED_MASK_REF =
            "subject_mask_0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef.png"
    }
}
