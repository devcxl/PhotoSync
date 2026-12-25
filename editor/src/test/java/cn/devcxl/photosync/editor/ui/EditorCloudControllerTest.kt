package cn.devcxl.photosync.editor.ui

import java.util.UUID

import android.app.Application
import android.content.Context
import android.graphics.Bitmap

import kotlinx.coroutines.CompletableDeferred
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
import cn.devcxl.photosync.editor.cloud.CloudEditExecutor
import cn.devcxl.photosync.editor.cloud.CloudEditError
import cn.devcxl.photosync.editor.cloud.CloudEditMode
import cn.devcxl.photosync.editor.cloud.CloudEditOutcome
import cn.devcxl.photosync.editor.cloud.CloudEditProvider
import cn.devcxl.photosync.editor.cloud.CloudGeometryDigest
import cn.devcxl.photosync.editor.cloud.CloudJobStage
import cn.devcxl.photosync.editor.cloud.CloudProviderKind
import cn.devcxl.photosync.editor.cloud.CloudProviderProfile
import cn.devcxl.photosync.editor.cloud.CloudProviderSource
import cn.devcxl.photosync.editor.cloud.CloudTemplateSource
import cn.devcxl.photosync.editor.cloud.PromptTemplate
import cn.devcxl.photosync.editor.domain.CloudEditLayerRef
import cn.devcxl.photosync.editor.domain.CropRect
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditParameterKey
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.GeometryOps
import cn.devcxl.photosync.editor.ui.widgets.CloudPanelListener
import cn.devcxl.photosync.editor.ui.widgets.CloudPanelState
import cn.devcxl.photosync.editor.vision.SubjectMask

/**
 * Seam under test: [EditorCloudController] — visibility gating, consent gating, the Gemini advisory
 * and the non-destructive geometry conflict branches. The executor, panel and host are fakes, so no
 * network, dialog or Activity is involved.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class EditorCloudControllerTest {

    private lateinit var application: Application
    private lateinit var scope: CoroutineScope
    private lateinit var undoController: EditorUndoController
    private lateinit var consent: CloudConsentStore
    private lateinit var source: FakeProviderSource
    private lateinit var executor: FakeExecutor
    private lateinit var host: FakeHost
    private lateinit var panel: FakePanel
    private var templates: List<PromptTemplate> = emptyList()

    @Before
    fun setUp() {
        application = RuntimeEnvironment.getApplication()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        undoController = EditorUndoController(EditGraph())
        consent = CloudConsentStore(
            application.getSharedPreferences("consent-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        )
        source = FakeProviderSource()
        executor = FakeExecutor(
            CloudEditOutcome.Applied(layer(GeometryOps()))
        )
        host = FakeHost()
        panel = FakePanel()
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun shouldCancelAndReportFeedback_whenUserCancelsTheActiveCloudRun() {
        consent.accept()
        val gate = CompletableDeferred<CloudEditOutcome>()
        val cancellingExecutor = object : CloudEditExecutor {
            override suspend fun execute(
                command: CloudEditCommand,
                onStage: (CloudJobStage) -> Unit
            ): CloudEditOutcome {
                onStage(CloudJobStage.RUNNING)
                return gate.await()
            }
        }
        val controller = EditorCloudController(
            scope = scope,
            host = host,
            panel = panel,
            undoController = undoController,
            providers = source,
            executor = cancellingExecutor,
            consent = consent,
            frameDispatcher = Dispatchers.Unconfined
        )
        controller.onCloudPromptChanged("make it cinematic")
        controller.onCloudGenerateClicked()
        val runId = host.progressRunIds.single()

        controller.cancel(runId)

        assertFalse(host.progressVisible)
        assertEquals(host.toasts.last(), R.string.editor_cloud_cancelled)
        assertNull(undoController.currentGraph.cloudLayer)
        gate.complete(CloudEditOutcome.Applied(layer(GeometryOps())))
        assertNull("late completion after cancel must not commit", undoController.currentGraph.cloudLayer)
    }

    @Test
    fun shouldCancelActiveRunAndIgnoreLateCallbacks_whenReleased() {
        consent.accept()
        val gate = CompletableDeferred<CloudEditOutcome>()
        val cancellingExecutor = object : CloudEditExecutor {
            override suspend fun execute(
                command: CloudEditCommand,
                onStage: (CloudJobStage) -> Unit
            ): CloudEditOutcome {
                onStage(CloudJobStage.RUNNING)
                return gate.await()
            }
        }
        val controller = EditorCloudController(
            scope = scope,
            host = host,
            panel = panel,
            undoController = undoController,
            providers = source,
            executor = cancellingExecutor,
            consent = consent,
            frameDispatcher = Dispatchers.Unconfined
        )
        controller.onCloudPromptChanged("make it cinematic")
        controller.onCloudGenerateClicked()
        val toastsBefore = host.toasts.size

        controller.release()
        controller.release()
        gate.complete(CloudEditOutcome.Applied(layer(GeometryOps())))

        assertFalse(host.progressVisible)
        assertNull("a released controller must not commit late results", undoController.currentGraph.cloudLayer)
        assertEquals("destroy cancellation must not show feedback", toastsBefore, host.toasts.size)
        controller.onCloudPromptChanged("late")
        controller.onCloudGenerateClicked()
        assertNull(undoController.currentGraph.cloudLayer)
    }

    @Test
    fun shouldNotRenderState_whenTheGlobalSwitchIsOff() {
        source.enabled = false
        val controller = controller()

        controller.refresh()

        assertFalse(controller.isEnabled())
        assertNull(panel.state)
        assertEquals(0, panel.renderCount)
    }

    @Test
    fun shouldRenderState_whenTheSwitchIsOn() {
        val controller = controller()

        controller.refresh()

        assertTrue(controller.isEnabled())
        assertEquals("", state().prompt)
        assertNull(state().templateName)
        assertFalse(state().templateModified)
        assertFalse(state().hasLayer)
        assertEquals(1, panel.renderCount)
    }

    @Test
    fun shouldBlockTheSendAndAskForConsent_whenConsentWasNotAccepted() {
        val controller = controller()
        controller.onCloudPromptChanged("make it cinematic")

        controller.onCloudGenerateClicked()

        assertTrue(executor.commands.isEmpty())
        assertEquals(1, host.consentCallbacks.size)

        host.consentCallbacks.single().invoke()

        assertEquals(1, executor.commands.size)
        assertNotNull(undoController.currentGraph.cloudLayer)
        assertEquals(1, undoController.undoDepth)
        assertEquals(R.string.editor_cloud_applied, host.toasts.last())
    }

    @Test
    fun shouldNotAcceptOrSend_whenConsentIsCancelled() {
        val controller = controller()
        controller.onCloudPromptChanged("make it cinematic")

        controller.onCloudGenerateClicked()

        assertEquals(1, host.consentCallbacks.size)
        // Cancelling the consent sheet closes it without invoking the accept callback or a request.
        assertFalse(consent.isAccepted())
        assertTrue(executor.commands.isEmpty())
        assertNull(undoController.currentGraph.cloudLayer)
        assertEquals(0, undoController.undoDepth)
    }

    @Test
    fun shouldSendDirectly_whenConsentWasAlreadyAccepted() {
        consent.accept()
        val controller = controller()
        controller.onCloudPromptChanged("make it cinematic")

        controller.onCloudGenerateClicked()

        assertEquals(1, executor.commands.size)
        assertTrue(host.consentCallbacks.isEmpty())
    }

    @Test
    fun shouldDiscardTheLayer_whenTheGeometryChangedWhileGenerating() {
        consent.accept()
        executor = FakeExecutor(CloudEditOutcome.Applied(layer(GeometryOps(rotate90 = 1))))
        val controller = controller()
        controller.onCloudPromptChanged("rotate it")

        controller.onCloudGenerateClicked()

        assertNull(undoController.currentGraph.cloudLayer)
        assertTrue(host.toasts.contains(R.string.editor_cloud_failed))
    }

    @Test
    fun shouldRequireAPrompt_whenGenerateIsTappedWithAnEmptyField() {
        consent.accept()
        val controller = controller()

        controller.onCloudGenerateClicked()

        assertTrue(executor.commands.isEmpty())
        assertTrue(host.toasts.contains(R.string.editor_cloud_prompt_required))
    }

    @Test
    fun shouldVetoTheGeometryChange_whenTheCloudDigestNoLongerMatches() {
        val oldGeometry = GeometryOps()
        val newGeometry = GeometryOps(crop = CropRect(0.1f, 0.1f, 0.9f, 0.9f))
        undoController.resetTo(EditGraph(cloudLayer = layer(oldGeometry)))
        val controller = installedController()

        val applied = undoController.onParameterDrag(
            undoController.currentGraph.copy(geometry = newGeometry),
            EditParameterKey.GEOMETRY_CROP
        )

        assertEquals(oldGeometry, applied.geometry)
        assertEquals(1, host.conflictCallbacks.size)
        assertNotNull("The layer must survive until the user decides", undoController.currentGraph.cloudLayer)
        assertTrue(controller.isEnabled())
    }

    @Test
    fun shouldRemoveTheLayerAndApplyGeometry_whenTheConflictIsConfirmed() {
        val oldGeometry = GeometryOps()
        val newGeometry = GeometryOps(crop = CropRect(0.1f, 0.1f, 0.9f, 0.9f))
        undoController.resetTo(EditGraph(cloudLayer = layer(oldGeometry)))
        installedController()
        undoController.onParameterDrag(
            undoController.currentGraph.copy(geometry = newGeometry),
            EditParameterKey.GEOMETRY_CROP
        )

        host.conflictCallbacks.single().invoke()

        assertEquals(newGeometry, undoController.currentGraph.geometry)
        assertNull(undoController.currentGraph.cloudLayer)
        assertEquals(1, undoController.undoDepth)
        assertEquals(1, host.committedGraphs.size)
        assertTrue(host.toasts.contains(R.string.editor_cloud_geometry_removed))
    }

    @Test
    fun shouldKeepTheLayerAndGeometry_whenTheConflictIsCancelled() {
        val oldGeometry = GeometryOps()
        val newGeometry = GeometryOps(crop = CropRect(0.1f, 0.1f, 0.9f, 0.9f))
        val layer = layer(oldGeometry)
        undoController.resetTo(EditGraph(cloudLayer = layer))
        installedController()
        undoController.onParameterDrag(
            undoController.currentGraph.copy(geometry = newGeometry),
            EditParameterKey.GEOMETRY_CROP
        )

        host.conflictCancels.single().invoke()

        assertEquals(oldGeometry, undoController.currentGraph.geometry)
        assertEquals(layer, undoController.currentGraph.cloudLayer)
        assertEquals(0, undoController.undoDepth)
        assertTrue(host.committedGraphs.isEmpty())
        assertEquals(1, host.discardedGraphs.size)
        assertEquals(oldGeometry, host.discardedGraphs.single().geometry)
        // A later attempt must be able to open the sheet again.
        undoController.onParameterDrag(
            undoController.currentGraph.copy(geometry = newGeometry),
            EditParameterKey.GEOMETRY_CROP
        )
        assertEquals(2, host.conflictCallbacks.size)
    }

    @Test
    fun shouldNotQueueOrWedgeTheGuard_whenAnotherModalRejectsTheConflictRequest() {
        val oldGeometry = GeometryOps()
        val newGeometry = GeometryOps(crop = CropRect(0.1f, 0.1f, 0.9f, 0.9f))
        val layer = layer(oldGeometry)
        undoController.resetTo(EditGraph(cloudLayer = layer))
        host.geometryConflictRequestAccepted = false
        installedController()

        val applied = undoController.onParameterDrag(
            undoController.currentGraph.copy(geometry = newGeometry),
            EditParameterKey.GEOMETRY_CROP
        )

        assertEquals(oldGeometry, applied.geometry)
        assertTrue(host.conflictCallbacks.isEmpty())
        assertEquals(oldGeometry, undoController.currentGraph.geometry)
        assertEquals(layer, undoController.currentGraph.cloudLayer)
        assertEquals(0, undoController.undoDepth)
        assertEquals(1, host.discardedGraphs.size)
        assertEquals(oldGeometry, host.discardedGraphs.single().geometry)

        host.geometryConflictRequestAccepted = true
        undoController.onParameterDrag(
            undoController.currentGraph.copy(geometry = newGeometry),
            EditParameterKey.GEOMETRY_CROP
        )
        assertEquals(1, host.conflictCallbacks.size)
    }

    @Test
    fun shouldApplyGeometryWithoutADialog_whenTheDigestMatches() {
        val newGeometry = GeometryOps(rotate90 = 1)
        val layer = layer(newGeometry)
        undoController.resetTo(EditGraph(geometry = GeometryOps(), cloudLayer = layer))
        installedController()

        val applied = undoController.onParameterDrag(
            undoController.currentGraph.copy(geometry = newGeometry),
            EditParameterKey.GEOMETRY_ROTATE_FLIP
        )

        assertEquals(newGeometry, applied.geometry)
        assertTrue(host.conflictCallbacks.isEmpty())
        assertEquals(layer, undoController.currentGraph.cloudLayer)
    }

    @Test
    fun shouldNotRenderStateOrAllowInteraction_whenTheP4SwitchIsOff() {
        source.enabled = false
        val controller = controller()

        controller.refresh()
        controller.onCloudTemplatePickerClicked()

        assertNull("switch off must never render panel state", panel.state)
        assertEquals(0, panel.renderCount)
        assertEquals(0, panel.pickerShown)
        assertEquals(false, controller.isEnabled())
    }

    @Test
    fun shouldCommitOpacityAsOneUndoStep_whenTheSliderIsReleased() {
        undoController.resetTo(EditGraph(cloudLayer = layer(GeometryOps()).copy(opacity = 100)))
        val controller = controller()

        controller.onCloudOpacityCommitted(40)

        assertEquals(40, undoController.currentGraph.cloudLayer?.opacity)
        assertEquals(1, undoController.undoDepth)
    }

    @Test
    fun shouldSendWholeImageWithTheActiveProvider_whenGenerating() {
        consent.accept()
        val controller = controller()
        controller.onCloudPromptChanged("warm the portrait")

        controller.onCloudGenerateClicked()

        val command = executor.commands.single()
        assertEquals(CloudEditMode.WHOLE_IMAGE, command.mode)
        assertEquals("warm the portrait", command.prompt)
        assertNull(command.paintedMask)
        assertNull(command.subjectMask)
    }

    @Test
    fun shouldOpenTheTemplatePickerWithStoredTemplates_whenPickerButtonIsTapped() {
        templates = listOf(
            PromptTemplate("tpl_a", "Portrait", "Make it warm"),
            PromptTemplate("tpl_b", "Landscape", "Boost the sky")
        )
        val controller = controller()
        controller.refresh()

        controller.onCloudTemplatePickerClicked()

        assertEquals(templates, panel.pickerTemplates)
        assertNull(panel.pickerSelectedId)
        assertEquals(1, panel.pickerShown)
    }

    @Test
    fun shouldOpenAnEmptyPicker_whenNoTemplatesAreStored() {
        val controller = controller()
        controller.refresh()

        controller.onCloudTemplatePickerClicked()

        assertEquals(emptyList<PromptTemplate>(), panel.pickerTemplates)
        assertEquals(1, panel.pickerShown)
    }

    @Test
    fun shouldFillThePromptAndShowTheTemplate_whenTemplateIsPicked() {
        templates = listOf(PromptTemplate("tpl_a", "Portrait", "Make it warm"))
        val controller = controller()
        controller.refresh()
        controller.onCloudTemplatePickerClicked()

        controller.onCloudTemplateSelected("tpl_a")

        assertEquals("tpl_a", controller.selectedTemplateId())
        assertEquals("Make it warm", controller.currentPrompt())
        assertEquals("Portrait", state().templateName)
        assertFalse(state().templateModified)
        assertEquals("Make it warm", state().prompt)
    }

    @Test
    fun shouldIgnoreUnknownTemplateSelection_whenIdWasNotOffered() {
        templates = listOf(PromptTemplate("tpl_a", "Portrait", "Make it warm"))
        val controller = controller()
        controller.refresh()
        controller.onCloudTemplatePickerClicked()

        controller.onCloudTemplateSelected("tpl_missing")

        assertNull(controller.selectedTemplateId())
        assertEquals("", state().prompt)
    }

    @Test
    fun shouldHighlightTheCurrentTemplate_whenReopeningThePicker() {
        templates = listOf(PromptTemplate("tpl_a", "Portrait", "Make it warm"))
        val controller = controller()
        controller.refresh()
        controller.onCloudTemplatePickerClicked()
        controller.onCloudTemplateSelected("tpl_a")

        controller.onCloudTemplatePickerClicked()

        assertEquals("tpl_a", panel.pickerSelectedId)
        assertEquals(2, panel.pickerShown)
    }

    @Test
    fun shouldMarkTemplateModified_whenPromptIsEditedTemporarily() {
        templates = listOf(PromptTemplate("tpl_a", "Portrait", "Make it warm"))
        val controller = controller()
        controller.refresh()
        controller.onCloudTemplatePickerClicked()
        controller.onCloudTemplateSelected("tpl_a")

        controller.onCloudPromptChanged("Make it warm and cinematic")

        assertEquals("Portrait", state().templateName)
        assertTrue(state().templateModified)
        assertEquals("Make it warm and cinematic", state().prompt)
        assertEquals("tpl_a", controller.selectedTemplateId())

        controller.onCloudPromptChanged("Make it warm")
        assertFalse("reverting to the exact template text clears the marker", state().templateModified)
    }

    @Test
    fun shouldKeepThePromptAndClearOnlyTheTemplateMarker_whenClearIsTapped() {
        templates = listOf(PromptTemplate("tpl_a", "Portrait", "Make it warm"))
        val controller = controller()
        controller.refresh()
        controller.onCloudTemplatePickerClicked()
        controller.onCloudTemplateSelected("tpl_a")
        controller.onCloudPromptChanged("Custom warm edit")

        controller.onCloudTemplateCleared()

        assertNull(controller.selectedTemplateId())
        assertNull(state().templateName)
        assertFalse(state().templateModified)
        assertEquals("Custom warm edit", state().prompt)
        assertEquals("Custom warm edit", controller.currentPrompt())
    }

    @Test
    fun shouldAllowFreePromptGeneration_whenNoTemplateIsSelected() {
        consent.accept()
        val controller = controller()
        controller.refresh()
        controller.onCloudPromptChanged("free-form edit")

        controller.onCloudGenerateClicked()

        assertEquals("free-form edit", executor.commands.single().prompt)
        assertEquals(CloudEditMode.WHOLE_IMAGE, executor.commands.single().mode)
        assertNull(state().templateName)
    }

    @Test
    fun shouldNotifyHost_whenAManualCloudEditIsApplied() {
        consent.accept()
        var applied = 0
        val controller = controller(onCloudEditApplied = { applied++ })
        controller.onCloudPromptChanged("make it warm")

        controller.onCloudGenerateClicked()

        assertEquals(1, applied)
    }

    @Test
    fun shouldNotNotifyHost_whenAManualCloudEditFails() {
        consent.accept()
        executor = FakeExecutor(CloudEditOutcome.Failed(CloudEditError.Server(500)))
        var applied = 0
        val controller = controller(onCloudEditApplied = { applied++ })
        controller.onCloudPromptChanged("make it warm")

        controller.onCloudGenerateClicked()

        assertEquals(0, applied)
        assertNull(undoController.currentGraph.cloudLayer)
    }

    @Test
    fun shouldAllowSavingTheTemplateIdAndCurrentPrompt_whenTemplateIsApplied() {
        val template = PromptTemplate("tpl_a", "Portrait", "Make it warm")
        val controller = controller()
        controller.applyTemplate(template)
        controller.onCloudPromptChanged("Temporarily changed")

        assertEquals("tpl_a", controller.selectedTemplateId())
        assertEquals("Temporarily changed", controller.currentPrompt())
        assertEquals("Make it warm", template.prompt)
    }

    @Test
    fun shouldRemoveTheLayer_whenTheRemoveButtonIsTapped() {
        undoController.resetTo(EditGraph(cloudLayer = layer(GeometryOps())))
        val controller = controller()

        controller.onCloudRemoveLayerClicked()

        assertNull(undoController.currentGraph.cloudLayer)
        assertEquals(1, undoController.undoDepth)
        assertTrue(host.toasts.contains(R.string.editor_cloud_layer_removed))
    }

    @Test
    fun shouldPreviewOpacityWithoutAnUndoStep_whenTheSliderMoves() {
        undoController.resetTo(EditGraph(cloudLayer = layer(GeometryOps())))
        val controller = controller()

        controller.onCloudOpacityChanged(70)

        assertEquals(100, undoController.currentGraph.cloudLayer?.opacity)
        assertEquals(70, host.previewLayer?.opacity)
        assertEquals(0, undoController.undoDepth)
    }

    private fun state(): CloudPanelState = checkNotNull(panel.state) {
        "the cloud panel was never rendered"
    }

    private fun installedController(): EditorCloudController {
        val controller = controller()
        controller.installGeometryGuard(undoController)
        return controller
    }

    private fun controller(
        onCloudEditApplied: () -> Unit = {}
    ): EditorCloudController = EditorCloudController(
        scope = scope,
        host = host,
        panel = panel,
        undoController = undoController,
        providers = source,
        executor = executor,
        consent = consent,
        templateSource = CloudTemplateSource { templates },
        templateDispatcher = Dispatchers.Unconfined,
        frameDispatcher = Dispatchers.Unconfined,
        onCloudEditApplied = onCloudEditApplied
    )

    private fun layer(geometry: GeometryOps): CloudEditLayerRef = CloudEditLayerRef(
        imageRelPath = "edits/1/cloud_layer_${"a".repeat(64)}.png",
        sha256 = "a".repeat(64),
        opacity = 100,
        geometryDigest = CloudGeometryDigest.digest(geometry)
    )

    private fun profile(
        kind: CloudProviderKind,
        maskNodeId: String = "mask_node"
    ): CloudProviderProfile = CloudProviderProfile(
        profileId = "profile-$kind",
        displayName = "Test provider",
        kind = kind,
        baseUrl = "https://example.test",
        maskNodeId = maskNodeId
    )

    private class FakePanel : CloudPanelPort {
        var state: CloudPanelState? = null
            private set

        var renderCount: Int = 0
            private set

        var pickerTemplates: List<PromptTemplate> = emptyList()
            private set

        var pickerSelectedId: String? = null
            private set

        var pickerShown: Int = 0
            private set

        var pickerDismissed: Int = 0
            private set

        override fun renderCloudPanel(state: CloudPanelState) {
            this.state = state
            renderCount++
        }

        override fun bindListener(listener: CloudPanelListener) = Unit

        override fun showTemplatePicker(templates: List<PromptTemplate>, selectedTemplateId: String?) {
            pickerTemplates = templates
            pickerSelectedId = selectedTemplateId
            pickerShown++
        }

        override fun dismissTemplatePicker() {
            pickerDismissed++
        }
    }

    private class FakeHost : EditorCloudHost {
        private val bitmap: Bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        private val painted: Bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        private val subject: SubjectMask = SubjectMask(4, 4, FloatArray(16) { 1.0f })

        val toasts = mutableListOf<Int>()
        val consentCallbacks = mutableListOf<() -> Unit>()
        val conflictCallbacks = mutableListOf<() -> Unit>()
        val conflictCancels = mutableListOf<() -> Unit>()
        var geometryConflictRequestAccepted: Boolean = true
        val committedGraphs = mutableListOf<EditGraph>()

        var previewLayer: CloudEditLayerRef? = null
            private set

        var progressVisible: Boolean = false
            private set

        val failures = mutableListOf<Int>()
        val progressRunIds = mutableListOf<Long>()
        val failureRunIds = mutableListOf<Long>()
        private var nextRunId = 0L
        private var activeRunId = 0L

        override fun currentPostPassABitmap(): Bitmap = bitmap

        override fun paintedMaskBitmap(): Bitmap = painted

        override fun subjectMask(): SubjectMask = subject

        override fun showProgress(labelRes: Int, initialPercent: Int): Long {
            progressVisible = true
            val runId = ++nextRunId
            activeRunId = runId
            progressRunIds += runId
            return runId
        }

        override fun isProgressRunCurrent(runId: Long): Boolean = runId == activeRunId

        override fun setProgressCancelHandler(runId: Long, handler: () -> Unit) = Unit

        override fun updateProgress(runId: Long, labelRes: Int, percent: Int) = Unit

        override fun hideProgress(runId: Long) {
            progressVisible = false
        }

        override fun showFailure(runId: Long, labelRes: Int) {
            failureRunIds += runId
            failures += labelRes
        }

        override fun showFeedback(messageRes: Int) {
            toasts += messageRes
        }

        override fun showConsentDialog(onAccepted: () -> Unit) {
            consentCallbacks += onAccepted
        }

        override fun showGeometryConflictDialog(onRemoveLayer: () -> Unit, onCancel: () -> Unit) {
            conflictCallbacks += onRemoveLayer
            conflictCancels += onCancel
        }

        override fun requestGeometryConflictDialog(
            onRemoveLayer: () -> Unit,
            onCancel: () -> Unit
        ): Boolean {
            if (!geometryConflictRequestAccepted) return false
            showGeometryConflictDialog(onRemoveLayer, onCancel)
            return true
        }

        val discardedGraphs = mutableListOf<EditGraph>()

        override fun onGraphCommitted(graph: EditGraph) {
            committedGraphs += graph
        }

        override fun onGeometryChangeDiscarded(graph: EditGraph) {
            discardedGraphs += graph
        }

        override fun onCloudLayerPreviewChanged(layer: CloudEditLayerRef?) {
            previewLayer = layer
        }
    }

    private class FakeExecutor(
        private val outcome: CloudEditOutcome
    ) : CloudEditExecutor {
        val commands = mutableListOf<CloudEditCommand>()

        override suspend fun execute(
            command: CloudEditCommand,
            onStage: (CloudJobStage) -> Unit
        ): CloudEditOutcome {
            commands += command
            onStage(CloudJobStage.RUNNING)
            return outcome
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

        override fun isCloudEnabled(): Boolean = enabled

        override fun activeProfile(): CloudProviderProfile? = profile

        override fun createProvider(): Result<CloudEditProvider> =
            Result.failure(IllegalStateException("The controller must not create providers"))
    }
}
