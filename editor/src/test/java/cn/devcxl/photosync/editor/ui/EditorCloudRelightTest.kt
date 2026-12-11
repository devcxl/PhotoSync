package cn.devcxl.photosync.editor.ui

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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.cloud.CloudConsentStore
import cn.devcxl.photosync.editor.cloud.CloudEditCommand
import cn.devcxl.photosync.editor.cloud.CloudEditConfirmation
import cn.devcxl.photosync.editor.cloud.CloudEditError
import cn.devcxl.photosync.editor.cloud.CloudEditExecutor
import cn.devcxl.photosync.editor.cloud.CloudEditOutcome
import cn.devcxl.photosync.editor.cloud.CloudEditProvider
import cn.devcxl.photosync.editor.cloud.CloudMaskMode
import cn.devcxl.photosync.editor.cloud.CloudGeometryDigest
import cn.devcxl.photosync.editor.cloud.CloudJobStage
import cn.devcxl.photosync.editor.cloud.CloudModel
import cn.devcxl.photosync.editor.cloud.CloudModelCapability
import cn.devcxl.photosync.editor.cloud.CloudModelTarget
import cn.devcxl.photosync.editor.cloud.CloudModelTask
import cn.devcxl.photosync.editor.cloud.CloudProviderKind
import cn.devcxl.photosync.editor.cloud.CloudProviderProfile
import cn.devcxl.photosync.editor.cloud.CloudProviderSource
import cn.devcxl.photosync.editor.cloud.CloudRelightCommand
import cn.devcxl.photosync.editor.cloud.CloudRelightExecutor
import cn.devcxl.photosync.editor.cloud.CloudRelightOutcome
import cn.devcxl.photosync.editor.domain.CloudEditLayerRef
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.GeometryOps
import cn.devcxl.photosync.editor.domain.LayerRole
import cn.devcxl.photosync.editor.domain.LayerTarget
import cn.devcxl.photosync.editor.domain.SubjectOps
import cn.devcxl.photosync.editor.ui.widgets.CloudPanelListener
import cn.devcxl.photosync.editor.ui.widgets.CloudPanelState
import cn.devcxl.photosync.editor.vision.SubjectMask

/**
 * Seam under test: [EditorCloudController] + [EditorRelightFlow] — the optional relight that follows
 * a background replacement.
 *
 * The assertions are on user-visible state: what is committed, how many undo steps exist, and what
 * the preview shows. The host, panel, main executor and relight executor are fakes, so no dialog,
 * Activity, network or real provider is involved.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class EditorCloudRelightTest {

    private companion object {
        val FIXED_MASK_REF = "edits/1/subject_mask_${"a".repeat(64)}.png"
    }

    private lateinit var application: Application
    private lateinit var scope: CoroutineScope
    private lateinit var undoController: EditorUndoController
    private lateinit var consent: CloudConsentStore
    private lateinit var source: FakeProviderSource
    private lateinit var mainExecutor: FakeMainExecutor
    private lateinit var relightExecutor: FakeRelightExecutor
    private lateinit var host: FakeHost
    private lateinit var panel: FakePanel

    @Before
    fun setUp() {
        application = RuntimeEnvironment.getApplication()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        undoController = EditorUndoController(
            EditGraph(subject = SubjectOps(maskRef = FIXED_MASK_REF))
        )
        consent = CloudConsentStore(
            application.getSharedPreferences("consent-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        )
        consent.accept()
        source = FakeProviderSource()
        mainExecutor = FakeMainExecutor()
        relightExecutor = FakeRelightExecutor()
        host = FakeHost()
        panel = FakePanel()
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun shouldCommitTheBackgroundImmediately_whenRelightIsNotRequested() {
        val controller = controller()
        controller.onCloudTargetSelected(LayerTarget.BACKGROUND)
        controller.onCloudPromptChanged("replace the sky")

        controller.onCloudGenerateClicked()

        assertEquals(LayerRole.BACKGROUND, undoController.currentGraph.layerForRole(LayerRole.BACKGROUND)?.role)
        assertEquals(1, undoController.undoDepth)
        assertTrue(host.candidateSheets.isEmpty())
        assertTrue(relightExecutor.commands.isEmpty())
        assertTrue(host.toasts.contains(R.string.editor_cloud_applied))
    }

    @Test
    fun shouldHoldTheBackgroundAsACandidate_whenRelightIsRequested() {
        val controller = relightController()
        controller.onCloudTargetSelected(LayerTarget.BACKGROUND)
        controller.onCloudRelightRequestedChanged(true)
        controller.onCloudPromptChanged("replace the sky")

        controller.onCloudGenerateClicked()

        assertEquals("the main request is confirmed but not committed yet", 0, undoController.undoDepth)
        assertTrue(undoController.currentGraph.cloudLayers.isEmpty())
        assertEquals(1, host.candidateSheets.size)
        assertNotNull("the candidate must be previewed", host.candidatePreviews.last())
        assertEquals(
            LayerRole.BACKGROUND,
            host.candidatePreviews.last()?.layerForRole(LayerRole.BACKGROUND)?.role
        )
    }

    @Test
    fun shouldCommitOnlyTheBackground_whenTheCandidateIsAcceptedDirectly() {
        val controller = relightControllerWithCandidate()

        host.candidateSheets.single().acceptBackground.invoke()

        assertEquals(1, undoController.undoDepth)
        val background = undoController.currentGraph.layerForRole(LayerRole.BACKGROUND)
        assertEquals(
            "the background layer binds its fixed mask through its own field",
            FIXED_MASK_REF,
            background?.fixedMaskRef
        )
        assertNull(undoController.currentGraph.layerForRole(LayerRole.SUBJECT))
        assertTrue(host.toasts.contains(R.string.editor_cloud_applied))
    }

    @Test
    fun shouldDiscardTheCandidateWithoutAnUndoStep_whenTheUserDiscards() {
        val controller = relightControllerWithCandidate()

        host.candidateSheets.single().discard.invoke()

        assertEquals(0, undoController.undoDepth)
        assertTrue(undoController.currentGraph.cloudLayers.isEmpty())
        assertNull("discarding restores the committed preview", host.candidatePreviews.last())
        assertTrue(host.toasts.contains(R.string.editor_cloud_relight_discarded))
    }

    @Test
    fun shouldAskForASeparateConfirmationAndSpendNothing_beforeTheRelightIsConfirmed() {
        relightControllerWithCandidate()

        host.candidateSheets.single().previewRelight.invoke()

        assertEquals("no request may be sent before the extra confirmation", 0, relightExecutor.commands.size)
        val confirmation = host.relightConfirmations.single()
        assertEquals("the extra request is exactly one request", 1, confirmation.requestCount)
        assertTrue("the extra request must warn about its own cost", confirmation.extraCostNotice)
        assertEquals(32, confirmation.uploadLongEdgePx)
        assertEquals(32, confirmation.maskWidthPx ?: -1)
        assertEquals(R.string.editor_cloud_relight_confirm_title, host.relightConfirmationTitles.single())
    }

    @Test
    fun shouldSendTheRelightOnlyOnce_whenTheExtraConfirmationIsAccepted() {
        relightControllerWithCandidate()
        host.candidateSheets.single().previewRelight.invoke()

        host.relightConfirmationCallbacks.single().invoke()

        assertEquals(1, relightExecutor.commands.size)
        assertEquals(
            "the relight must reuse the generation-time fixed mask",
            FIXED_MASK_REF,
            relightExecutor.commands.single().fixedMaskRef
        )
        assertEquals(CloudRelightCommand.INSTRUCTION_PROMPT, relightExecutor.lastPrompt)
        assertEquals("no layer is committed before the preview decision", 0, undoController.undoDepth)
    }

    @Test
    fun shouldRelightWithTheModelThatProducedTheBackground_whenThePanelModelChangesMidFlow() {
        relightControllerWithCandidate()

        // The main request clears the session pick, so the panel now shows the stored default; the
        // relight must still use the model the background candidate was generated with.
        source.modelName = "other-model"
        host.candidateSheets.single().previewRelight.invoke()
        host.relightConfirmationCallbacks.single().invoke()

        assertEquals(
            "model-relight",
            relightExecutor.commands.single().modelTarget?.modelName
        )
    }

    @Test
    fun shouldCommitBackgroundAndRelightAsOneUndoStep_whenTheRelightIsAccepted() {
        val controller = relightControllerWithCandidate()
        host.candidateSheets.single().previewRelight.invoke()
        host.relightConfirmationCallbacks.single().invoke()

        assertEquals(
            "the relight preview must be shown before any commit",
            1,
            host.relightPreviewCallbacks.size
        )
        assertEquals("accepting must not commit before the decision", 0, undoController.undoDepth)
        host.relightPreviewCallbacks.single().accept.invoke()

        assertEquals("background + relight must be one undo step", 1, undoController.undoDepth)
        assertEquals(
            LayerRole.BACKGROUND,
            undoController.currentGraph.layerForRole(LayerRole.BACKGROUND)?.role
        )
        val relitSubject = undoController.currentGraph.layerForRole(LayerRole.SUBJECT)
        assertEquals(LayerRole.SUBJECT, relitSubject?.role)
        assertEquals(FIXED_MASK_REF, relitSubject?.fixedMaskRef)
        assertNull("a relight layer carries no provider blend mask", relitSubject?.maskRelPath)
        assertEquals(
            "the relight layer must carry the computed preview asset",
            relightExecutor.layer.imageRelPath,
            relitSubject?.imageRelPath
        )

        undoController.undo()

        assertTrue(
            "one undo must return to the graph before the confirmation",
            undoController.currentGraph.cloudLayers.isEmpty()
        )
        assertEquals(0, undoController.undoDepth)
    }

    @Test
    fun shouldKeepOnlyTheBackground_whenTheRelightIsRejected() {
        relightControllerWithCandidate()
        host.candidateSheets.single().previewRelight.invoke()
        host.relightConfirmationCallbacks.single().invoke()

        host.relightPreviewCallbacks.single().reject.invoke()

        assertEquals(1, undoController.undoDepth)
        assertEquals(
            LayerRole.BACKGROUND,
            undoController.currentGraph.layerForRole(LayerRole.BACKGROUND)?.role
        )
        assertNull(
            "rejecting the relight must not keep a relit subject",
            undoController.currentGraph.layerForRole(LayerRole.SUBJECT)
        )
        assertTrue(host.toasts.contains(R.string.editor_cloud_relight_rejected))
    }

    @Test
    fun shouldLeaveTheGraphUntouchedAndOfferTheBackgroundAgain_whenTheRelightFails() {
        relightExecutor.outcome = CloudRelightOutcome.Failed(CloudEditError.Server(500))
        relightControllerWithCandidate()
        host.candidateSheets.single().previewRelight.invoke()

        host.relightConfirmationCallbacks.single().invoke()

        assertEquals("a failed relight must not create an undo step", 0, undoController.undoDepth)
        assertTrue(undoController.currentGraph.cloudLayers.isEmpty())
        assertTrue(
            "the background candidate must still be available",
            host.candidateSheets.size >= 2
        )
        assertTrue(host.toasts.contains(R.string.editor_cloud_relight_failed))

        // The user may still keep the successful background request.
        host.candidateSheets.last().acceptBackground.invoke()
        assertEquals(1, undoController.undoDepth)
        assertEquals(
            LayerRole.BACKGROUND,
            undoController.currentGraph.layerForRole(LayerRole.BACKGROUND)?.role
        )
    }

    @Test
    fun shouldLeaveTheGraphUntouched_whenTheRelightIsCancelled() {
        relightExecutor.outcome = CloudRelightOutcome.Failed(CloudEditError.Cancelled)
        relightControllerWithCandidate()
        host.candidateSheets.single().previewRelight.invoke()

        host.relightConfirmationCallbacks.single().invoke()

        assertEquals(0, undoController.undoDepth)
        assertTrue(undoController.currentGraph.cloudLayers.isEmpty())
        assertTrue(host.toasts.contains(R.string.editor_cloud_cancelled))
    }

    @Test
    fun shouldKeepTheExistingSubjectLayer_whenTheRelightFails() {
        val existingSubject = roleLayer(LayerRole.SUBJECT, "fg")
        undoController.resetTo(
            EditGraph(
                subject = SubjectOps(maskRef = FIXED_MASK_REF),
                cloudLayers = listOf(existingSubject)
            )
        )
        relightExecutor.outcome = CloudRelightOutcome.Failed(CloudEditError.Server(500))
        relightControllerWithCandidate()
        host.candidateSheets.single().previewRelight.invoke()

        host.relightConfirmationCallbacks.single().invoke()

        assertEquals("a failed relight must not create an undo step", 0, undoController.undoDepth)
        assertEquals(
            "a failed relight must not modify the existing subject layer",
            existingSubject,
            undoController.currentGraph.layerForRole(LayerRole.SUBJECT)
        )
        assertNull(undoController.currentGraph.layerForRole(LayerRole.BACKGROUND))
    }

    @Test
    fun shouldKeepTheExistingSubjectLayer_whenTheRelightIsRejected() {
        val existingSubject = roleLayer(LayerRole.SUBJECT, "fg")
        undoController.resetTo(
            EditGraph(
                subject = SubjectOps(maskRef = FIXED_MASK_REF),
                cloudLayers = listOf(existingSubject)
            )
        )
        relightControllerWithCandidate()
        host.candidateSheets.single().previewRelight.invoke()
        host.relightConfirmationCallbacks.single().invoke()

        host.relightPreviewCallbacks.single().reject.invoke()

        assertEquals(
            "rejecting a relight must not modify the existing subject layer",
            existingSubject,
            undoController.currentGraph.layerForRole(LayerRole.SUBJECT)
        )
        assertEquals(
            LayerRole.BACKGROUND,
            undoController.currentGraph.layerForRole(LayerRole.BACKGROUND)?.role
        )
        assertEquals(1, undoController.undoDepth)
    }

    @Test
    fun shouldHideTheRelightEntry_whenTheTargetIsNotTheBackground() {
        val controller = relightController()
        controller.refresh()
        controller.onCloudTargetSelected(LayerTarget.SUBJECT)

        assertFalse(state().relightAvailable)

        controller.onCloudTargetSelected(LayerTarget.BACKGROUND)

        assertTrue(state().relightAvailable)
        assertFalse("the opt-in defaults to off", state().relightRequested)
    }

    private fun relightController(): EditorCloudController = EditorCloudController(
        scope = scope,
        host = host,
        panel = panel,
        undoController = undoController,
        providers = source,
        executor = mainExecutor,
        consent = consent,
        relightExecutor = relightExecutor,
        frameDispatcher = Dispatchers.Unconfined
    )

    private fun controller(): EditorCloudController = EditorCloudController(
        scope = scope,
        host = host,
        panel = panel,
        undoController = undoController,
        providers = source,
        executor = mainExecutor,
        consent = consent,
        relightExecutor = null,
        frameDispatcher = Dispatchers.Unconfined
    )

    private fun relightControllerWithCandidate(): EditorCloudController {
        val controller = relightController()
        controller.onCloudTargetSelected(LayerTarget.BACKGROUND)
        controller.onCloudRelightRequestedChanged(true)
        check(state().relightRequested) { "the relight opt-in was not recorded" }
        check(state().relightAvailable) { "the relight entry is not available" }
        controller.onCloudPromptChanged("replace the sky")
        controller.onCloudGenerateClicked()
        return controller
    }

    private fun state(): CloudPanelState = checkNotNull(panel.state) { "the panel was never rendered" }

    private fun roleLayer(role: LayerRole, name: String): CloudEditLayerRef = CloudEditLayerRef(
        imageRelPath = "edits/1/cloud_layer_${name}_${"a".repeat(64)}.png",
        sha256 = "a".repeat(64),
        opacity = 100,
        geometryDigest = CloudGeometryDigest.digest(GeometryOps()),
        role = role,
        fixedMaskRef = FIXED_MASK_REF
    )

    private class FakePanel : CloudPanelPort {
        var state: CloudPanelState? = null
            private set

        override fun setCloudPanelVisible(visible: Boolean) = Unit

        override fun renderCloudPanel(state: CloudPanelState) {
            this.state = state
        }

        override fun bindListener(listener: CloudPanelListener) = Unit
    }

    private class CandidateSheet(
        val acceptBackground: () -> Unit,
        val previewRelight: () -> Unit,
        val discard: () -> Unit
    )

    private class RelightPreviewDecision(val accept: () -> Unit, val reject: () -> Unit)

    private class FakeHost : EditorCloudHost {
        private val frame: Bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        private val painted: Bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        private val subject: SubjectMask = SubjectMask(8, 8, FloatArray(64) { 1.0f })

        val toasts = mutableListOf<Int>()
        val candidateSheets = mutableListOf<CandidateSheet>()
        val candidatePreviews = mutableListOf<EditGraph?>()
        val relightConfirmations = mutableListOf<CloudEditConfirmation>()
        val relightConfirmationTitles = mutableListOf<Int>()
        val relightConfirmationCallbacks = mutableListOf<() -> Unit>()
        val relightPreviewCallbacks = mutableListOf<RelightPreviewDecision>()
        val committed = mutableListOf<EditGraph>()
        val sendConfirmations = mutableListOf<CloudEditConfirmation>()

        override fun currentPostPassABitmap(): Bitmap = frame

        override fun paintedMaskBitmap(): Bitmap = painted

        override fun subjectMask(): SubjectMask = subject

        override fun sourceFrameAspect(): Float? = frame.width.toFloat() / frame.height

        override fun showProgress(labelRes: Int, initialPercent: Int) = Unit

        override fun updateProgress(labelRes: Int, percent: Int) = Unit

        override fun hideProgress() = Unit

        override fun showToast(messageRes: Int) {
            toasts += messageRes
        }

        override fun showConsentDialog(onAccepted: () -> Unit) = onAccepted()

        override fun showCloudSendConfirmation(
            confirmation: CloudEditConfirmation,
            onConfirm: () -> Unit
        ) {
            sendConfirmations += confirmation
            onConfirm()
        }

        override fun showCloudModelPicker(
            options: List<CloudModelPickerOption>,
            current: CloudModelTarget?,
            onPick: (CloudModelTarget) -> Unit
        ) = Unit

        override fun showGeometryConflictDialog(
            roles: List<LayerRole>,
            onRemoveLayer: () -> Unit,
            onCancel: () -> Unit
        ) = Unit

        override fun showBackgroundCandidateDecision(
            onAcceptBackground: () -> Unit,
            onPreviewRelight: () -> Unit,
            onDiscard: () -> Unit
        ) {
            candidateSheets += CandidateSheet(onAcceptBackground, onPreviewRelight, onDiscard)
        }

        override fun showRelightConfirmation(
            confirmation: CloudEditConfirmation,
            onConfirm: () -> Unit,
            onDecline: () -> Unit
        ) {
            relightConfirmations += confirmation
            relightConfirmationTitles += R.string.editor_cloud_relight_confirm_title
            relightConfirmationCallbacks += onConfirm
        }

        override fun showRelightPreviewDecision(onAccept: () -> Unit, onReject: () -> Unit) {
            relightPreviewCallbacks += RelightPreviewDecision(onAccept, onReject)
        }

        override fun onCloudCandidatePreviewChanged(graph: EditGraph?) {
            candidatePreviews += graph
        }

        override fun onGraphCommitted(graph: EditGraph) {
            committed += graph
        }

        override fun onCloudLayerPreviewChanged(layer: CloudEditLayerRef?) = Unit
    }

    private class FakeMainExecutor : CloudEditExecutor {
        val commands = mutableListOf<CloudEditCommand>()

        override suspend fun execute(
            command: CloudEditCommand,
            onStage: (CloudJobStage) -> Unit
        ): CloudEditOutcome {
            commands += command
            onStage(CloudJobStage.RUNNING)
            return CloudEditOutcome.Applied(
                CloudEditLayerRef(
                    imageRelPath = "edits/1/cloud_layer_${"b".repeat(64)}.png",
                    sha256 = "b".repeat(64),
                    opacity = 100,
                    geometryDigest = CloudGeometryDigest.digest(command.geometry)
                )
            )
        }
    }

    private class FakeRelightExecutor : CloudRelightExecutor {
        val commands = mutableListOf<CloudRelightCommand>()
        var lastPrompt: String? = null
        var outcome: CloudRelightOutcome? = null

        val layer: CloudEditLayerRef
            get() = CloudEditLayerRef(
                imageRelPath = "edits/1/cloud_layer_${"c".repeat(64)}.png",
                sha256 = "c".repeat(64),
                opacity = 100,
                geometryDigest = CloudGeometryDigest.digest(GeometryOps()),
                role = LayerRole.SUBJECT,
                fixedMaskRef = FIXED_MASK_REF
            )

        override suspend fun executeRelight(
            command: CloudRelightCommand,
            onStage: (CloudJobStage) -> Unit
        ): CloudRelightOutcome {
            commands += command
            lastPrompt = CloudRelightCommand.INSTRUCTION_PROMPT
            onStage(CloudJobStage.RUNNING)
            return outcome ?: CloudRelightOutcome.Preview(layer)
        }
    }

    private class FakeProviderSource : CloudProviderSource {
        var enabled: Boolean = true
        var profile: CloudProviderProfile? = CloudProviderProfile(
            profileId = "profile-openai",
            displayName = "OpenAI",
            kind = CloudProviderKind.OPENAI_COMPATIBLE,
            baseUrl = "https://example.test"
        )
        var modelName: String = "model-relight"
        var capability: CloudModelCapability? = CloudModelCapability(
            tasks = setOf(
                CloudModelTask.WHOLE_IMAGE_EDIT,
                CloudModelTask.PAINTED_MASK_EDIT,
                CloudModelTask.BACKGROUND_REPLACE
            ),
            maskMode = CloudMaskMode.HARD
        )

        override fun isCloudEnabled(): Boolean = enabled


        /** These suites exercise the experimental layered flows, so they opt in. */

        var layeredEnabled = true


        override fun isLayeredEditingEnabled(): Boolean = layeredEnabled

        override fun activeProfile(): CloudProviderProfile? = profile

        override fun profile(profileId: String): CloudProviderProfile? =
            profile?.takeIf { it.profileId == profileId }

        override fun selectedModelTarget(): CloudModelTarget? {
            val current = profile ?: return null
            return CloudModelTarget(
                profileId = current.profileId,
                profileName = current.displayName,
                kind = current.kind,
                baseUrl = current.baseUrl,
                model = CloudModel(
                    modelId = "m-relight",
                    displayName = "Relight model",
                    modelName = modelName,
                    capability = capability
                )
            )
        }

        override fun createProvider(): Result<CloudEditProvider> =
            Result.failure(IllegalStateException("The controller must not create providers"))
    }
}
