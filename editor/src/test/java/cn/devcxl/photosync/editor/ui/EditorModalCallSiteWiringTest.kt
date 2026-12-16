package cn.devcxl.photosync.editor.ui

import java.io.File

import android.view.LayoutInflater
import android.view.View
import android.widget.TextView

import androidx.appcompat.view.ContextThemeWrapper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.contract.EditorHostRegistry
import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.SubjectBackgroundMode
import cn.devcxl.photosync.editor.domain.ToneOps
import cn.devcxl.photosync.editor.lut.CubeLutStore
import cn.devcxl.photosync.editor.render.EditorGlRenderer
import cn.devcxl.photosync.editor.render.EditorPreviewSession
import cn.devcxl.photosync.editor.ui.panels.AiInferenceBarController
import cn.devcxl.photosync.editor.ui.panels.PresetPanelBinder
import cn.devcxl.photosync.editor.ui.workspace.EditorModalKind
import cn.devcxl.photosync.editor.ui.workspace.EditorModalRequest
import cn.devcxl.photosync.editor.vision.AiModelCatalog
import cn.devcxl.photosync.editor.vision.MiGanFailureReason
import cn.devcxl.photosync.editor.vision.MiGanInpaintException

/**
 * Wiring tests for ticket #77: preset naming, cloud consent/geometry conflict and every AI model
 * install prompt must route through [cn.devcxl.photosync.editor.ui.workspace.EditorModalRequester]
 * instead of bypassing the single modal slot with direct dialogs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi")
class EditorModalCallSiteWiringTest {

    private lateinit var application: android.app.Application
    private lateinit var themedContext: ContextThemeWrapper
    private lateinit var binding: ActivityEditorBinding

    @Before
    fun setUp() {
        application = RuntimeEnvironment.getApplication()
        themedContext = ContextThemeWrapper(
            application,
            androidx.appcompat.R.style.Theme_AppCompat_NoActionBar
        )
        binding = ActivityEditorBinding.inflate(LayoutInflater.from(themedContext))
    }

    @Test
    fun shouldRoutePresetSaveNamingThroughRequester_withoutShowingDirectDialogOnReject() {
        val original = EditorHostRegistry.editStore
        try {
            EditorHostRegistry.editStore = null
            val undo = EditorUndoController()
            undo.resetTo(EditGraph(tone = ToneOps(exposure = 0.35f)))
            val requests = mutableListOf<EditorModalRequest>()
            var accept = true
            val binder = PresetPanelBinder(
                context = themedContext,
                binding = binding,
                undoController = undo,
                owner = TestLifecycleOwner(),
                feedback = RecordingFeedback(),
                host = object : PresetPanelBinder.Host {
                    override fun onPresetApplied(graph: EditGraph) = Unit
                    override fun onPresetCleared(): Boolean = false
                    override fun onLiveTetherPresetChanged(presetId: String?) = Unit
                },
                modalRequester = { request ->
                    requests += request
                    accept
                }
            )
            binder.setVisible(true)

            binding.presetPanel.presetSaveCurrentChip.performClick()

            assertEquals(1, requests.size)
            val request = requests.single() as EditorModalRequest.PresetNameInput
            assertEquals(EditorModalKind.PRESET_NAME_INPUT, request.kind)
            assertEquals(R.string.editor_preset_save_title, request.titleRes)
            assertSame(binding.presetPanel.presetSaveCurrentChip, request.trigger)

            accept = false
            requests.clear()
            binding.presetPanel.presetSaveCurrentChip.performClick()
            assertEquals(1, requests.size)
        } finally {
            EditorHostRegistry.editStore = original
        }
    }

    @Test
    fun shouldRouteSubjectModelPromptAndDropPendingGuard_whenRequestIgnored() {
        val requests = mutableListOf<EditorModalRequest>()
        var accept = false
        var imported = 0
        var downloaded = 0
        var dismissed = 0
        val fallbackAnchor = TextView(themedContext).apply { isFocusable = true }
        val clickedChip = TextView(themedContext).apply { isFocusable = true }
        val installer = SubjectModelInstaller(
            context = themedContext,
            filesDir = File(application.filesDir, "modal-wiring-subject"),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            inferenceBar = dummyInferenceBar(),
            onImportRequested = { imported++ },
            feedback = NoEffectFeedback,
            modalRequester = { request ->
                requests += request
                accept
            },
            modalTrigger = { fallbackAnchor }
        )

        val firstShown = installer.showPrompt(
            onDownload = { downloaded++ },
            onDismiss = { dismissed++ },
            trigger = clickedChip
        )

        assertFalse(firstShown)
        assertEquals(1, requests.size)
        val rejected = requests.single() as EditorModalRequest.AiModelInstall
        assertEquals(AiModelCatalog.MODNET_PORTRAIT, rejected.spec)
        assertSame(clickedChip, rejected.trigger)
        assertEquals(1, dismissed)

        accept = true
        val secondShown = installer.showPrompt(onDownload = { downloaded++ }, onDismiss = { dismissed++ })
        assertTrue(secondShown)
        assertEquals(2, requests.size)
        val accepted = requests.last() as EditorModalRequest.AiModelInstall
        assertSame(fallbackAnchor, accepted.trigger)
        accepted.onImport()
        assertEquals(1, imported)
        accepted.onDownload()
        assertEquals(1, downloaded)
        assertEquals(1, dismissed)
    }

    @Test
    fun shouldRouteRawDenoiseModelPromptThroughRequester() {
        val requests = mutableListOf<EditorModalRequest>()
        var imported = 0
        var ready = 0
        val installer = RawDenoiseModelInstaller(
            context = themedContext,
            filesDir = File(application.filesDir, "modal-wiring-raw"),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            inferenceBar = dummyInferenceBar(),
            onImportRequested = { imported++ },
            feedback = NoEffectFeedback,
            modalRequester = { request ->
                requests += request
                true
            }
        )

        installer.requestInstall(onReady = { ready++ })

        assertEquals(1, requests.size)
        val request = requests.single() as EditorModalRequest.AiModelInstall
        assertEquals(AiModelCatalog.RAW_DENOISE_TREENET_LIGHT, request.spec)
        request.onImport()
        assertEquals(1, imported)
        assertEquals(0, ready)
    }

    @Test
    fun shouldRouteInpaintModelPromptThroughRequester() {
        val requests = mutableListOf<EditorModalRequest>()
        val controller = EditorInpaintController(
            context = themedContext,
            filesDir = File(application.cacheDir, "modal-wiring-inpaint"),
            photoId = 1L,
            sourcePath = "source.jpg",
            isRaw = false,
            undoController = EditorUndoController(),
            inferenceBar = dummyInferenceBar(),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            sourceProvider = { null },
            warpFieldProvider = { null },
            onCanvasTransform = {},
            onGraphCommitted = { _, _ -> },
            onPatchesApplied = {},
            onImportRequested = {},
            onConfirmRequested = {},
            feedback = NoEffectFeedback,
            modalRequester = { request ->
                requests += request
                true
            }
        )

        controller.onInpaintFailed(
            MiGanInpaintException(MiGanFailureReason.MODEL_MISSING, "missing")
        )

        assertEquals(1, requests.size)
        val request = requests.single() as EditorModalRequest.AiModelInstall
        assertEquals(AiModelCatalog.MI_GAN_PIPELINE, request.spec)
        controller.release()
    }

    @Test
    fun shouldRouteCloudConsentAndGeometryRequestsThroughRequester() {
        val window = EditorTestWindow()
        window.attach(binding.root)
        val widthPx = Math.round(800f * themedContext.resources.displayMetrics.density)
        val heightPx = Math.round(360f * themedContext.resources.displayMetrics.density)
        binding.bottomPanel.layoutParams = binding.bottomPanel.layoutParams.apply {
            width = widthPx
            height = heightPx
        }
        binding.bottomPanel.visibility = View.VISIBLE
        binding.cloudPanelView.visibility = View.VISIBLE
        binding.root.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
        )
        binding.root.layout(0, 0, widthPx, heightPx)
        try {
            assertCloudConsentAndGeometryRequests()
        } finally {
            window.close()
        }
    }

    private fun assertCloudConsentAndGeometryRequests() {
        val requests = mutableListOf<EditorModalRequest>()
        var accept = true
        var consentAccepted = 0
        var onAccepted = 0
        var removed = 0
        var cancelled = 0
        val bridge = EditorCloudHostBridge(
            context = themedContext,
            inferenceBar = dummyInferenceBar(),
            postPassAProvider = { null },
            paintedMaskProvider = { null },
            subjectMaskProvider = { null },
            onConsentAccepted = { consentAccepted++ },
            onGraphChanged = {},
            onCloudLayerPreview = {},
            feedback = NoEffectFeedback,
            modalRequester = { request ->
                requests += request
                accept
            },
            modalTrigger = { binding.cloudPanelView.findViewById(R.id.cloudGenerateButton) }
        )

        bridge.showConsentDialog { onAccepted++ }

        assertEquals(1, requests.size)
        val consent = requests.single() as EditorModalRequest.CloudConsent
        assertEquals(EditorModalKind.CLOUD_CONSENT, consent.kind)
        assertSame(
            binding.cloudPanelView.findViewById<View>(R.id.cloudGenerateButton),
            consent.trigger
        )
        assertEquals(0, consentAccepted)
        assertEquals(0, onAccepted)
        // Cancel path: neither callback runs.
        assertEquals(0, consentAccepted)
        consent.onAccept()
        assertEquals(1, consentAccepted)
        assertEquals(1, onAccepted)

        accept = false
        bridge.showConsentDialog { onAccepted++ }
        assertEquals(2, requests.size)
        assertEquals(1, consentAccepted)
        assertEquals(1, onAccepted)

        accept = true
        assertTrue(bridge.requestGeometryConflictDialog({ removed++ }, { cancelled++ }))
        assertEquals(3, requests.size)
        val conflict = requests.last() as EditorModalRequest.CloudGeometryConflict
        assertEquals(EditorModalKind.CLOUD_GEOMETRY_CONFLICT, conflict.kind)
        conflict.onRemoveLayer()
        assertEquals(1, removed)
        conflict.onCancel()
        assertEquals(1, cancelled)

        accept = false
        assertFalse(bridge.requestGeometryConflictDialog({ removed++ }, { cancelled++ }))
        assertEquals(4, requests.size)
    }

    @Test
    fun shouldForwardClickedSubjectAnchorThroughControllerToModelPrompt() {
        val filesDir = File(application.cacheDir, "modal-wiring-subject-controller-${System.nanoTime()}")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val undo = EditorUndoController()
        val renderer = EditorGlRenderer()
        val previewSession = EditorPreviewSession(
            renderer = renderer,
            cacheDir = File(filesDir, "cache"),
            photoId = 7L,
            lutStore = CubeLutStore(File(filesDir, "luts")),
            filesDir = filesDir
        )
        val requests = mutableListOf<EditorModalRequest>()
        val fallback = TextView(themedContext).apply { isFocusable = true }
        val controller = EditorSubjectController(
            context = themedContext,
            filesDir = filesDir,
            photoId = 7L,
            undoController = undo,
            previewSession = previewSession,
            inferenceBar = dummyInferenceBar(),
            scope = scope,
            sourceProvider = { null },
            onGraphCommitted = { _, _ -> },
            onImportRequested = {},
            onRepaintRequested = {},
            feedback = NoEffectFeedback,
            modalRequester = { request ->
                requests += request
                true
            },
            modalTrigger = { fallback }
        )

        val clickedMode = TextView(themedContext).apply {
            isFocusable = true
            visibility = View.VISIBLE
        }
        controller.requestMode(SubjectBackgroundMode.TRANSPARENT, clickedMode)
        assertSame(
            clickedMode,
            (requests.single() as EditorModalRequest.AiModelInstall).trigger
        )

        requests.clear()
        val clickedSwatch = View(themedContext).apply {
            isFocusable = true
            visibility = View.VISIBLE
        }
        controller.requestColor(0xFFFF0000.toInt(), clickedSwatch)
        assertSame(
            clickedSwatch,
            (requests.single() as EditorModalRequest.AiModelInstall).trigger
        )

        requests.clear()
        controller.requestMode(SubjectBackgroundMode.TRANSPARENT, anchor = null)
        assertSame(
            fallback,
            (requests.single() as EditorModalRequest.AiModelInstall).trigger
        )

        controller.release()
        scope.cancel()
    }

    private fun dummyInferenceBar(): AiInferenceBarController = AiInferenceBarController(
        host = object : AiInferenceBarController.Host {
            override fun setVisible(visible: Boolean) = Unit
            override fun setLabel(label: CharSequence) = Unit
            override fun setProgress(percent: Int) = Unit
        },
        onCancelRequested = {}
    )

    private object NoEffectFeedback : EditorFeedback {
        override fun show(messageRes: Int) = Unit
        override fun show(message: CharSequence) = Unit
    }

    private class RecordingFeedback : EditorFeedback {
        override fun show(messageRes: Int) = Unit
        override fun show(message: CharSequence) = Unit
    }

    private class TestLifecycleOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this).apply {
            currentState = Lifecycle.State.RESUMED
        }

        override val lifecycle: Lifecycle
            get() = registry
    }
}
