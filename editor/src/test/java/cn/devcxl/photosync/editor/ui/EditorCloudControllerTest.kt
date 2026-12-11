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
import cn.devcxl.photosync.editor.cloud.CloudEditExecutor
import cn.devcxl.photosync.editor.cloud.CloudEditMode
import cn.devcxl.photosync.editor.cloud.CloudEditError
import cn.devcxl.photosync.editor.cloud.CloudEditOutcome
import cn.devcxl.photosync.editor.cloud.CloudEditProvider
import cn.devcxl.photosync.editor.cloud.CloudGeometryDigest
import cn.devcxl.photosync.editor.cloud.CloudJobStage
import cn.devcxl.photosync.editor.cloud.CloudModelTarget
import cn.devcxl.photosync.editor.cloud.CloudProviderKind
import cn.devcxl.photosync.editor.cloud.CloudProviderProfile
import cn.devcxl.photosync.editor.cloud.CloudProviderSource
import cn.devcxl.photosync.editor.domain.CloudEditLayerRef
import cn.devcxl.photosync.editor.domain.CropRect
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditParameterKey
import cn.devcxl.photosync.editor.domain.EditGraphJsonCodec
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.GeometryOps
import cn.devcxl.photosync.editor.domain.LayerRole
import cn.devcxl.photosync.editor.domain.LayerTarget
import cn.devcxl.photosync.editor.domain.SubjectOps
import cn.devcxl.photosync.editor.settings.CloudLayerTargetStore
import cn.devcxl.photosync.editor.settings.InMemoryCloudLayerTargetStore
import cn.devcxl.photosync.editor.ui.widgets.CloudLayerProblem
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

    private companion object {
        val FIXED_MASK_REF = "edits/1/subject_mask_${"a".repeat(64)}.png"
    }

    private lateinit var application: Application
    private lateinit var scope: CoroutineScope
    private lateinit var undoController: EditorUndoController
    private lateinit var consent: CloudConsentStore
    private lateinit var source: FakeProviderSource
    private lateinit var executor: FakeExecutor
    private lateinit var host: FakeHost
    private lateinit var panel: FakePanel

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
    fun shouldHideTheCloudEntry_whenTheGlobalSwitchIsOff() {
        source.enabled = false
        val controller = controller()

        controller.refresh()

        assertFalse(panel.cloudPanelVisible)
        assertNull(panel.state)
    }

    @Test
    fun shouldShowTheCloudEntryAndRenderState_whenTheSwitchIsOn() {
        val controller = controller()

        controller.refresh()

        assertTrue(panel.cloudPanelVisible)
        assertEquals(CloudEditMode.WHOLE_IMAGE, panel.state?.mode)
        assertFalse(state().hasLayer)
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
        assertTrue(undoController.currentGraph.cloudLayers.isNotEmpty())
        assertEquals(1, undoController.undoDepth)
        assertEquals(R.string.editor_cloud_applied, host.toasts.last())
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

        assertTrue(undoController.currentGraph.cloudLayers.isEmpty())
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
    fun shouldWarnAboutSoftBoundaries_whenGeminiHandlesALocalMode() {
        source.profile = profile(CloudProviderKind.GEMINI)
        val controller = controller()
        controller.refresh()

        controller.onCloudModeSelected(CloudEditMode.PAINTED_MASK)
        assertTrue(state().softMaskWarning)

        controller.onCloudModeSelected(CloudEditMode.SUBJECT_BACKGROUND)
        assertTrue(state().softMaskWarning)

        controller.onCloudModeSelected(CloudEditMode.WHOLE_IMAGE)
        assertFalse(state().softMaskWarning)
    }

    @Test
    fun shouldBlockMaskedModes_whenTheEndpointHasNoMaskNode() {
        source.profile = profile(CloudProviderKind.COMFY_UI, maskNodeId = "")
        val controller = controller()
        controller.refresh()

        controller.onCloudModeSelected(CloudEditMode.PAINTED_MASK)

        assertEquals(CloudEditMode.WHOLE_IMAGE, state().mode)
        assertTrue(host.toasts.contains(R.string.editor_cloud_mask_unsupported))
    }

    @Test
    fun shouldVetoTheGeometryChange_whenTheCloudDigestNoLongerMatches() {
        val oldGeometry = GeometryOps()
        val newGeometry = GeometryOps(crop = CropRect(0.1f, 0.1f, 0.9f, 0.9f))
        undoController.resetTo(EditGraph(cloudLayers = listOf(layer(oldGeometry))))
        val controller = installedController()

        val applied = undoController.onParameterDrag(
            undoController.currentGraph.copy(geometry = newGeometry),
            EditParameterKey.GEOMETRY_CROP
        )

        assertEquals(oldGeometry, applied.geometry)
        assertEquals(1, host.conflictCallbacks.size)
        assertTrue("The layer must survive until the user decides", undoController.currentGraph.cloudLayers.isNotEmpty())
        assertTrue(controller.isEnabled())
    }

    @Test
    fun shouldRemoveTheLayerAndApplyGeometry_whenTheConflictIsConfirmed() {
        val oldGeometry = GeometryOps()
        val newGeometry = GeometryOps(crop = CropRect(0.1f, 0.1f, 0.9f, 0.9f))
        undoController.resetTo(EditGraph(cloudLayers = listOf(layer(oldGeometry))))
        installedController()
        undoController.onParameterDrag(
            undoController.currentGraph.copy(geometry = newGeometry),
            EditParameterKey.GEOMETRY_CROP
        )

        host.conflictCallbacks.single().invoke()

        assertEquals(newGeometry, undoController.currentGraph.geometry)
        assertTrue(undoController.currentGraph.cloudLayers.isEmpty())
        assertEquals(1, undoController.undoDepth)
        assertEquals(1, host.committedGraphs.size)
        assertTrue(host.toasts.contains(R.string.editor_cloud_geometry_removed))
    }

    @Test
    fun shouldKeepTheLayerAndGeometry_whenTheConflictIsCancelled() {
        val oldGeometry = GeometryOps()
        val newGeometry = GeometryOps(crop = CropRect(0.1f, 0.1f, 0.9f, 0.9f))
        val layer = layer(oldGeometry)
        undoController.resetTo(EditGraph(cloudLayers = listOf(layer)))
        installedController()
        undoController.onParameterDrag(
            undoController.currentGraph.copy(geometry = newGeometry),
            EditParameterKey.GEOMETRY_CROP
        )

        host.conflictCancels.single().invoke()

        assertEquals(oldGeometry, undoController.currentGraph.geometry)
        assertEquals(layer, undoController.currentGraph.cloudLayers.firstOrNull())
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
    fun shouldApplyGeometryWithoutADialog_whenTheDigestMatches() {
        val newGeometry = GeometryOps(rotate90 = 1)
        val layer = layer(newGeometry)
        undoController.resetTo(EditGraph(geometry = GeometryOps(), cloudLayers = listOf(layer)))
        installedController()

        val applied = undoController.onParameterDrag(
            undoController.currentGraph.copy(geometry = newGeometry),
            EditParameterKey.GEOMETRY_ROTATE_FLIP
        )

        assertEquals(newGeometry, applied.geometry)
        assertTrue(host.conflictCallbacks.isEmpty())
        assertEquals(layer, undoController.currentGraph.cloudLayers.firstOrNull())
    }

    @Test
    fun shouldHideTheChipAndPanel_whenTheP4SwitchIsOff() {
        source.enabled = false
        val controller = controller()

        controller.refresh()

        assertFalse(panel.cloudPanelVisible)
        assertEquals(false, controller.isEnabled())
    }

    @Test
    fun shouldCommitOpacityAsOneUndoStep_whenTheSliderIsReleased() {
        undoController.resetTo(EditGraph(cloudLayers = listOf(layer(GeometryOps()).copy(opacity = 100))))
        val controller = controller()

        controller.onCloudOpacityCommitted(40)

        assertEquals(40, undoController.currentGraph.cloudLayers.firstOrNull()?.opacity)
        assertEquals(1, undoController.undoDepth)
    }

    @Test
    fun shouldSendTheFeather_whenALocalMaskModeIsGenerated() {
        consent.accept()
        val controller = controller()
        controller.refresh()
        controller.onCloudModeSelected(CloudEditMode.PAINTED_MASK)
        controller.onCloudFeatherChanged(24)
        controller.onCloudPromptChanged("repaint the jacket")

        assertEquals(24, state().featherPx)
        assertTrue(state().supportsMask)
        controller.onCloudGenerateClicked()

        assertEquals(24.0f, executor.commands.single().featherPx, 0.0f)
    }

    @Test
    fun shouldRemoveTheLayer_whenTheRemoveButtonIsTapped() {
        undoController.resetTo(EditGraph(cloudLayers = listOf(layer(GeometryOps()))))
        val controller = controller()

        controller.onCloudRemoveLayerClicked()

        assertTrue(undoController.currentGraph.cloudLayers.isEmpty())
        assertEquals(1, undoController.undoDepth)
        assertTrue(host.toasts.contains(R.string.editor_cloud_layer_removed))
    }

    @Test
    fun shouldPreviewOpacityWithoutAnUndoStep_whenTheSliderMoves() {
        undoController.resetTo(EditGraph(cloudLayers = listOf(layer(GeometryOps()))))
        val controller = controller()

        controller.onCloudOpacityChanged(70)

        assertEquals(100, undoController.currentGraph.cloudLayers.firstOrNull()?.opacity)
        assertEquals(70, host.previewLayer?.opacity)
        assertEquals(0, undoController.undoDepth)
    }

    @Test
    fun shouldKeepBothLayersAndGeometry_whenThePerLayerConflictIsCancelled() {
        val oldGeometry = GeometryOps()
        val newGeometry = GeometryOps(crop = CropRect(0.1f, 0.1f, 0.9f, 0.9f))
        val subject = roleLayer(oldGeometry, LayerRole.SUBJECT, "fg")
        val background = roleLayer(oldGeometry, LayerRole.BACKGROUND, "bg")
        undoController.resetTo(EditGraph(cloudLayers = listOf(subject, background)))
        installedController()
        undoController.onParameterDrag(
            undoController.currentGraph.copy(geometry = newGeometry),
            EditParameterKey.GEOMETRY_CROP
        )

        host.conflictCancels.single().invoke()

        assertEquals(oldGeometry, undoController.currentGraph.geometry)
        assertEquals(listOf(subject, background), undoController.currentGraph.cloudLayers)
        assertEquals(0, undoController.undoDepth)
        assertTrue(host.committedGraphs.isEmpty())
    }

    @Test
    fun shouldRemoveOnlyTheMismatchedLayer_whenTheConflictIsConfirmed() {
        val oldGeometry = GeometryOps()
        val newGeometry = GeometryOps(crop = CropRect(0.1f, 0.1f, 0.9f, 0.9f))
        val staleSubject = roleLayer(oldGeometry, LayerRole.SUBJECT, "fg")
        val matchingBackground = roleLayer(newGeometry, LayerRole.BACKGROUND, "bg")
        undoController.resetTo(EditGraph(cloudLayers = listOf(staleSubject, matchingBackground)))
        installedController()
        undoController.onParameterDrag(
            undoController.currentGraph.copy(geometry = newGeometry),
            EditParameterKey.GEOMETRY_CROP
        )

        host.conflictCallbacks.single().invoke()

        assertEquals(
            "the sheet must name exactly the stale layer",
            listOf(LayerRole.SUBJECT),
            host.conflictRoles.single()
        )
        assertEquals(newGeometry, undoController.currentGraph.geometry)
        assertEquals(
            "only the mismatched subject layer may be removed",
            listOf(matchingBackground),
            undoController.currentGraph.cloudLayers
        )
        assertEquals(1, undoController.undoDepth)
    }

    @Test
    fun shouldNameOnlyTheStaleBackground_whenTheSubjectStillMatches() {
        val oldGeometry = GeometryOps()
        val newGeometry = GeometryOps(crop = CropRect(0.1f, 0.1f, 0.9f, 0.9f))
        val matchingSubject = roleLayer(newGeometry, LayerRole.SUBJECT, "fg")
        val staleBackground = roleLayer(oldGeometry, LayerRole.BACKGROUND, "bg")
        undoController.resetTo(EditGraph(cloudLayers = listOf(matchingSubject, staleBackground)))
        installedController()
        undoController.onParameterDrag(
            undoController.currentGraph.copy(geometry = newGeometry),
            EditParameterKey.GEOMETRY_CROP
        )

        assertEquals(
            "a matching layer must not be threatened by the sheet",
            listOf(LayerRole.BACKGROUND),
            host.conflictRoles.single()
        )
        val message = CloudDialogs.geometryConflictMessage(application, host.conflictRoles.single())
        assertTrue(message.contains(application.getString(R.string.editor_cloud_target_background)))
        assertFalse(message.contains(application.getString(R.string.editor_cloud_target_subject)))
    }

    @Test
    fun shouldNameBothLayers_whenTheWholeLayerSetIsStale() {
        val oldGeometry = GeometryOps()
        val newGeometry = GeometryOps(crop = CropRect(0.1f, 0.1f, 0.9f, 0.9f))
        val subject = roleLayer(oldGeometry, LayerRole.SUBJECT, "fg")
        val background = roleLayer(oldGeometry, LayerRole.BACKGROUND, "bg")
        undoController.resetTo(EditGraph(cloudLayers = listOf(subject, background)))
        installedController()
        undoController.onParameterDrag(
            undoController.currentGraph.copy(geometry = newGeometry),
            EditParameterKey.GEOMETRY_CROP
        )

        assertEquals(
            "both stale layers must be listed, never only one of them",
            listOf(LayerRole.SUBJECT, LayerRole.BACKGROUND),
            host.conflictRoles.single()
        )
        val roles = host.conflictRoles.single()
        val message = CloudDialogs.geometryConflictMessage(application, roles)
        assertTrue(message.contains(application.getString(R.string.editor_cloud_target_subject)))
        assertTrue(message.contains(application.getString(R.string.editor_cloud_target_background)))
        assertTrue(
            "the positive button must state how many layers it removes",
            CloudDialogs.geometryConflictRemoveLabel(application, roles.size).contains("2")
        )

        host.conflictCallbacks.single().invoke()

        assertEquals(newGeometry, undoController.currentGraph.geometry)
        assertTrue(undoController.currentGraph.cloudLayers.isEmpty())
    }

    @Test
    fun shouldWriteTheSelectedRoleAndKeepTheOtherLayer_whenGenerating() {
        consent.accept()
        val currentGeometry = GeometryOps()
        val existingSubject = roleLayer(currentGeometry, LayerRole.SUBJECT, "fg")
        undoController.resetTo(
            EditGraph(
                subject = SubjectOps(maskRef = FIXED_MASK_REF),
                cloudLayers = listOf(existingSubject)
            )
        )
        val controller = controller()
        controller.onCloudTargetSelected(LayerTarget.BACKGROUND)
        controller.onCloudPromptChanged("replace the sky")

        controller.onCloudGenerateClicked()

        val layers = undoController.currentGraph.cloudLayers
        assertEquals(2, layers.size)
        assertEquals(existingSubject, undoController.currentGraph.layerForRole(LayerRole.SUBJECT))
        val background = undoController.currentGraph.layerForRole(LayerRole.BACKGROUND)
        assertEquals(LayerRole.BACKGROUND, background?.role)
        assertEquals(
            "the result must bind to the generation-time fixed mask",
            FIXED_MASK_REF,
            background?.fixedMaskRef
        )
        assertEquals(1, undoController.undoDepth)
    }

    @Test
    fun shouldSendLegacyWholeImageWithoutARole_whenNoTargetIsSelected() {
        consent.accept()
        val controller = controller()
        controller.onCloudPromptChanged("make it cinematic")

        controller.onCloudGenerateClicked()

        assertEquals(1, executor.commands.size)
        assertEquals(CloudEditMode.WHOLE_IMAGE, executor.commands.single().mode)
        val layer = undoController.currentGraph.cloudLayers.single()
        assertEquals(
            "a whole-image request must not be stamped with a role",
            LayerRole.UNSPECIFIED,
            layer.role
        )
        assertEquals(R.string.editor_cloud_applied, host.toasts.last())
    }

    @Test
    fun shouldNotSendAndShouldNotReportSuccess_whenALayeredTaskHasNoFixedMask() {
        consent.accept()
        val controller = controller()
        controller.onCloudTargetSelected(LayerTarget.BACKGROUND)
        controller.onCloudPromptChanged("replace the sky")

        controller.onCloudGenerateClicked()

        assertTrue(
            "a layered task without a fixed mask must not spend a request",
            executor.commands.isEmpty()
        )
        assertTrue(undoController.currentGraph.cloudLayers.isEmpty())
        assertEquals(0, undoController.undoDepth)
        assertTrue(host.toasts.contains(R.string.editor_cloud_subject_mask_missing))
        assertFalse(host.toasts.contains(R.string.editor_cloud_applied))
    }

    @Test
    fun shouldCommitToTheSnapshotTarget_whenTheTargetIsSwitchedMidRequest() {
        consent.accept()
        val existingBackground = roleLayer(GeometryOps(), LayerRole.BACKGROUND, "bg")
        undoController.resetTo(
            EditGraph(
                subject = SubjectOps(maskRef = FIXED_MASK_REF),
                cloudLayers = listOf(existingBackground)
            )
        )
        val controller = controller()
        controller.onCloudTargetSelected(LayerTarget.SUBJECT)
        controller.onCloudPromptChanged("fix the face")

        controller.onCloudGenerateClicked()
        controller.onCloudTargetSelected(LayerTarget.BACKGROUND)

        val subject = undoController.currentGraph.layerForRole(LayerRole.SUBJECT)
        assertNotNull("the result belongs to the generation-time subject target", subject)
        assertEquals(FIXED_MASK_REF, subject?.fixedMaskRef)
        assertEquals(existingBackground, undoController.currentGraph.layerForRole(LayerRole.BACKGROUND))
    }

    @Test
    fun shouldLeaveExistingLayersUntouched_whenTheRequestFails() {
        consent.accept()
        val subject = roleLayer(GeometryOps(), LayerRole.SUBJECT, "fg")
        val background = roleLayer(GeometryOps(), LayerRole.BACKGROUND, "bg")
        undoController.resetTo(
            EditGraph(
                subject = SubjectOps(maskRef = FIXED_MASK_REF),
                cloudLayers = listOf(subject, background)
            )
        )
        executor = FakeExecutor(CloudEditOutcome.Failed(CloudEditError.Unknown(null)))
        val controller = controller()
        controller.onCloudTargetSelected(LayerTarget.SUBJECT)
        controller.onCloudPromptChanged("repaint the jacket")

        controller.onCloudGenerateClicked()

        assertEquals(listOf(subject, background), undoController.currentGraph.cloudLayers)
        assertEquals(0, undoController.undoDepth)
        assertTrue(host.toasts.contains(R.string.editor_cloud_failed))
    }

    @Test
    fun shouldKeepLayers_whenTheRequestIsCancelled() {
        consent.accept()
        val subject = roleLayer(GeometryOps(), LayerRole.SUBJECT, "fg")
        undoController.resetTo(
            EditGraph(
                subject = SubjectOps(maskRef = FIXED_MASK_REF),
                cloudLayers = listOf(subject)
            )
        )
        executor = FakeExecutor(CloudEditOutcome.Failed(CloudEditError.Cancelled))
        val controller = controller()
        controller.onCloudTargetSelected(LayerTarget.SUBJECT)
        controller.onCloudPromptChanged("repaint the jacket")

        controller.onCloudGenerateClicked()

        assertEquals(listOf(subject), undoController.currentGraph.cloudLayers)
        assertEquals(0, undoController.undoDepth)
        assertTrue(host.toasts.contains(R.string.editor_cloud_cancelled))
    }

    @Test
    fun shouldPersistBothRolesAcrossReopen_whenTwoLayeredGenerationsSucceed() {
        consent.accept()
        undoController.resetTo(EditGraph(subject = SubjectOps(maskRef = FIXED_MASK_REF)))
        val controller = controller()

        controller.onCloudTargetSelected(LayerTarget.BACKGROUND)
        controller.onCloudPromptChanged("replace the sky")
        controller.onCloudGenerateClicked()

        controller.onCloudTargetSelected(LayerTarget.SUBJECT)
        controller.onCloudPromptChanged("fix the face")
        controller.onCloudGenerateClicked()

        val reopened = checkNotNull(
            EditGraphJsonCodec.decode(EditGraphJsonCodec.encode(undoController.currentGraph))
        )
        assertEquals(LayerRole.SUBJECT, reopened.layerForRole(LayerRole.SUBJECT)?.role)
        assertEquals(LayerRole.BACKGROUND, reopened.layerForRole(LayerRole.BACKGROUND)?.role)
        assertEquals(FIXED_MASK_REF, reopened.layerForRole(LayerRole.SUBJECT)?.fixedMaskRef)
        assertEquals(FIXED_MASK_REF, reopened.layerForRole(LayerRole.BACKGROUND)?.fixedMaskRef)
        assertTrue(reopened.hasRoleLayers())
    }

    @Test
    fun shouldShowTheMaskChangedHint_whenTheLayerSetIsDegraded() {
        val controller = controller(problemInspector = { CloudLayerProblem.MASK_CHANGED })

        controller.refresh()

        assertEquals(CloudLayerProblem.MASK_CHANGED, state().problem)
    }

    @Test
    fun shouldRestoreTheLastLayerTarget_whenANewControllerIsCreated() {
        val store = InMemoryCloudLayerTargetStore()
        controller(layerTargetStore = store).onCloudTargetSelected(LayerTarget.BACKGROUND)

        val reopened = controller(layerTargetStore = store)
        reopened.refresh()

        assertEquals(LayerTarget.BACKGROUND, state().target)
    }

    @Test
    fun shouldExposeTheSelectedTarget_whenThePanelIsRendered() {
        val controller = controller()
        controller.refresh()

        assertNull("the default remains the legacy single layer", state().target)

        controller.onCloudTargetSelected(LayerTarget.BACKGROUND)

        assertEquals(LayerTarget.BACKGROUND, state().target)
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
        problemInspector: (EditGraph) -> CloudLayerProblem? = { null },
        layerTargetStore: CloudLayerTargetStore = InMemoryCloudLayerTargetStore()
    ): EditorCloudController = EditorCloudController(
        scope = scope,
        host = host,
        panel = panel,
        undoController = undoController,
        providers = source,
        executor = executor,
        consent = consent,
        frameDispatcher = Dispatchers.Unconfined,
        problemInspector = problemInspector,
        layerTargetStore = layerTargetStore
    )

    private fun layer(geometry: GeometryOps): CloudEditLayerRef = CloudEditLayerRef(
        imageRelPath = "edits/1/cloud_layer_${"a".repeat(64)}.png",
        sha256 = "a".repeat(64),
        opacity = 100,
        geometryDigest = CloudGeometryDigest.digest(geometry)
    )

    private fun roleLayer(
        geometry: GeometryOps,
        role: LayerRole,
        name: String
    ): CloudEditLayerRef = CloudEditLayerRef(
        imageRelPath = "edits/1/cloud_layer_${name}_${"a".repeat(64)}.png",
        sha256 = "a".repeat(64),
        opacity = 100,
        geometryDigest = CloudGeometryDigest.digest(geometry),
        role = role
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
        var cloudPanelVisible: Boolean = false
            private set

        var state: CloudPanelState? = null
            private set

        override fun setCloudPanelVisible(visible: Boolean) {
            this.cloudPanelVisible = visible
        }

        override fun renderCloudPanel(state: CloudPanelState) {
            this.state = state
        }

        override fun bindListener(listener: CloudPanelListener) = Unit
    }

    private class FakeHost : EditorCloudHost {
        private val bitmap: Bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        private val painted: Bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        private val subject: SubjectMask = SubjectMask(4, 4, FloatArray(16) { 1.0f })

        /** Upright pre-crop aspect; square by default so it agrees with the 4×4 subject mask. */
        var sourceAspect: Float? = 1.0f

        val toasts = mutableListOf<Int>()
        val consentCallbacks = mutableListOf<() -> Unit>()
        val conflictCallbacks = mutableListOf<() -> Unit>()
        val conflictCancels = mutableListOf<() -> Unit>()
        val conflictRoles = mutableListOf<List<LayerRole>>()
        val committedGraphs = mutableListOf<EditGraph>()
        val sendConfirmations = mutableListOf<CloudEditConfirmation>()
        val modelPickCallbacks = mutableListOf<(CloudModelTarget) -> Unit>()

        /** Tests that assert the "nothing before confirmation" rule set this to `false`. */
        var autoConfirm = true

        var pickerOptions: List<CloudModelPickerOption> = emptyList()
            private set

        var pickerCurrent: CloudModelTarget? = null
            private set

        var previewLayer: CloudEditLayerRef? = null
            private set

        var progressVisible: Boolean = false
            private set

        override fun currentPostPassABitmap(): Bitmap = bitmap

        override fun paintedMaskBitmap(): Bitmap = painted

        override fun subjectMask(): SubjectMask = subject

        override fun sourceFrameAspect(): Float? = sourceAspect

        override fun showProgress(labelRes: Int, initialPercent: Int) {
            progressVisible = true
        }

        override fun updateProgress(labelRes: Int, percent: Int) = Unit

        override fun hideProgress() {
            progressVisible = false
        }

        override fun showToast(messageRes: Int) {
            toasts += messageRes
        }

        override fun showConsentDialog(onAccepted: () -> Unit) {
            consentCallbacks += onAccepted
        }

        override fun showCloudSendConfirmation(
            confirmation: CloudEditConfirmation,
            onConfirm: () -> Unit
        ) {
            sendConfirmations += confirmation
            if (autoConfirm) onConfirm()
        }

        override fun showCloudModelPicker(
            options: List<CloudModelPickerOption>,
            current: CloudModelTarget?,
            onPick: (CloudModelTarget) -> Unit
        ) {
            pickerOptions = options
            pickerCurrent = current
            modelPickCallbacks += onPick
        }

        override fun showGeometryConflictDialog(
            roles: List<LayerRole>,
            onRemoveLayer: () -> Unit,
            onCancel: () -> Unit
        ) {
            conflictRoles += roles
            conflictCallbacks += onRemoveLayer
            conflictCancels += onCancel
        }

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


        /** These suites exercise the experimental layered flows, so they opt in. */

        var layeredEnabled = true


        override fun isLayeredEditingEnabled(): Boolean = layeredEnabled

        override fun activeProfile(): CloudProviderProfile? = profile

        override fun createProvider(): Result<CloudEditProvider> =
            Result.failure(IllegalStateException("The controller must not create providers"))
    }
}
