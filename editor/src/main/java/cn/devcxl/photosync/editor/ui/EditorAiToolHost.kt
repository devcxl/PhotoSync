package cn.devcxl.photosync.editor.ui

import java.io.File
import java.io.InputStream

import android.content.Context
import android.graphics.Bitmap
import android.view.View

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import cn.devcxl.photosync.editor.cloud.PromptTemplate
import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.GeometryMath
import cn.devcxl.photosync.editor.domain.LiquifySession
import cn.devcxl.photosync.editor.domain.PortraitAnalysis
import cn.devcxl.photosync.editor.domain.SubjectBackgroundMode
import cn.devcxl.photosync.editor.storage.SkyCustomAsset
import cn.devcxl.photosync.editor.domain.SkyOps
import cn.devcxl.photosync.editor.domain.SubjectOps
import cn.devcxl.photosync.editor.render.EditorPreviewSession
import cn.devcxl.photosync.editor.ui.gesture.CanvasTransform
import cn.devcxl.photosync.editor.ui.gesture.EditorTool
import cn.devcxl.photosync.editor.ui.panels.AiInferenceBarController
import cn.devcxl.photosync.editor.ui.panels.EditorPanelController
import cn.devcxl.photosync.editor.ui.widgets.SubjectPanelView
import cn.devcxl.photosync.editor.ui.workspace.EditorModalFocusAnchors
import cn.devcxl.photosync.editor.ui.workspace.EditorModalRequester
import cn.devcxl.photosync.editor.ui.workspace.EditorWorkspaceController

/**
 * Owns every AI tool of the editor: the shared inference bar, the subject cut-out, the erase brush
 * pair and the P4 cloud workflow.
 *
 * Keeping the wiring here lets [EditorActivity] stay a lifecycle shell: the activity only hands in
 * the binding, the session state and the render callbacks, while this host owns cancellation,
 * SAF model import routing, the shared-ORT lifecycle and the cloud controller.
 */
internal class EditorAiToolHost(
    context: Context,
    private val binding: ActivityEditorBinding,
    filesDir: File,
    photoId: Long,
    sourcePath: String,
    isRaw: Boolean,
    private val undoController: EditorUndoController,
    private val previewSession: EditorPreviewSession,
    private val scope: CoroutineScope,
    private val liquifySession: LiquifySession,
    private val analysisProvider: () -> PortraitAnalysis?,
    onCanvasTransform: (CanvasTransform) -> Unit,
    private val onGraphChanged: () -> Unit,
    onRepaintRequested: () -> Unit,
    launchImport: ((InputStream) -> Unit, () -> Unit) -> Unit,
    private val panelProvider: () -> EditorPanelController,
    private val onPreviewGraph: (EditGraph) -> Unit,
    workspaceController: EditorWorkspaceController,
    private val onRawDenoiseCancel: (Long) -> Unit = {},
    private val feedback: EditorFeedback = NoOpEditorFeedback,
    private val modalRequester: EditorModalRequester? = null
) {

    private val inferenceBar: AiInferenceBarController =
        workspaceController.createAiInferenceBar { }

    private lateinit var subjectController: EditorSubjectController
    private lateinit var skyController: EditorSkyController
    private lateinit var inpaintTools: EditorInpaintToolHost
    private lateinit var cloud: EditorCloudController
    private lateinit var rawDenoiseInstaller: RawDenoiseModelInstaller
    private val warpProvider = EditorInpaintWarpProvider(
        undoController = undoController,
        liquifySession = liquifySession,
        analysisProvider = analysisProvider
    )
    private var cloudEnabled = false
    private var released = false

    init {
        rawDenoiseInstaller = RawDenoiseModelInstaller(
            context = context,
            filesDir = filesDir,
            scope = scope,
            inferenceBar = inferenceBar,
            onImportRequested = { launchImport(::importRawDenoiseModel) { } },
            feedback = feedback,
            modalRequester = modalRequester,
            modalTrigger = { binding.rawDenoisePanel.rawDenoiseSwitch }
        )
        subjectController = EditorSubjectController(
            context = context,
            filesDir = filesDir,
            photoId = photoId,
            undoController = undoController,
            previewSession = previewSession,
            inferenceBar = inferenceBar,
            scope = scope,
            sourceProvider = { previewSession.source },
            onGraphCommitted = { _, _ -> onGraphChanged() },
            onImportRequested = {
                launchImport(subjectController::importModel, subjectController::importModelCancelled)
            },
            onRepaintRequested = onRepaintRequested,
            feedback = feedback,
            modalRequester = modalRequester,
            modalTrigger = { EditorModalFocusAnchors.preferred(binding) }
        )
        skyController = EditorSkyController(
            context = context,
            filesDir = filesDir,
            photoId = photoId,
            undoController = undoController,
            previewSession = previewSession,
            inferenceBar = inferenceBar,
            scope = scope,
            onGraphEdited = { graph, _ -> onPreviewGraph(graph) },
            onGraphCommitted = { _, _ -> onGraphChanged() },
            onUiRefresh = { panelProvider().refresh() },
            feedback = feedback
        )
        inpaintTools = EditorInpaintToolHost(
            context = context,
            binding = binding,
            filesDir = filesDir,
            photoId = photoId,
            sourcePath = sourcePath,
            isRaw = isRaw,
            undoController = undoController,
            previewSession = previewSession,
            inferenceBar = inferenceBar,
            scope = scope,
            analysisProvider = analysisProvider,
            liquifySession = liquifySession,
            onCanvasTransform = onCanvasTransform,
            onGraphChanged = onGraphChanged,
            onRepaintRequested = onRepaintRequested,
            onSubjectCompositeStale = {
                subjectController.refreshSourceComposite(undoController.currentGraph)
            },
            launchImport = launchImport,
            feedback = feedback,
            modalRequester = modalRequester
        )
        binding.subjectPanel.root.gradingListener = object : SubjectPanelView.GradingListener {
            override fun onSubjectAdjusted(subject: SubjectOps) =
                subjectController.requestAdjustment(subject)

            override fun onSubjectAdjustmentStopped() = subjectController.endAdjustment()
        }
        cloud = EditorCloudBindings.create(
            context = context,
            photoId = photoId,
            panelProvider = panelProvider,
            binding = binding,
            inferenceBar = inferenceBar,
            undoController = undoController,
            scope = scope,
            postPassAProvider = { postPassABitmap() },
            paintedMaskProvider = { paintedMaskBitmap() },
            subjectMaskProvider = { subjectController.currentMask() },
            onGraphCommitted = {
                panelProvider().refresh()
                onGraphChanged()
            },
            onCloudLayerPreview = { layer ->
                onPreviewGraph(undoController.currentGraph.copy(cloudLayer = layer))
            },
            feedback = feedback,
            modalRequester = modalRequester,
            onGeometryChangeDiscarded = {
                panelProvider().discardPendingCropReset()
            }
        )
        cloud.installGeometryGuard(undoController)
    }

    /** Routes a subject mode chip tap with its visible anchor for focus restoration. */
    fun requestSubjectMode(mode: SubjectBackgroundMode, anchor: View? = null) {
        if (!released) subjectController.requestMode(mode, anchor)
    }

    /** Routes a background swatch tap with its visible anchor for focus restoration. */
    fun requestSubjectColor(argb: Int, anchor: View? = null) {
        if (!released) subjectController.requestColor(argb, anchor)
    }

    /** Restores the cut-out after reopening the editor. */
    fun restoreSubject(graph: EditGraph) {
        if (!released) subjectController.restore(graph)
    }

    /** Restores the `< 3 %` hint after reopening a photo that already carries a sky mask. */
    fun restoreSky(graph: EditGraph) {
        if (!released) skyController.restore(graph)
    }


    /** Routes a sky chip tap. */
    fun requestSkySelected(sky: SkyOps) {
        if (!released) skyController.select(sky)
    }

    /** Routes one sky slider tick. */
    fun requestSkyAdjusted(sky: SkyOps) {
        if (!released) skyController.adjust(sky)
    }

    /** Seals the coalesced `AI_SKY` undo step. */
    fun endSkyAdjustment() {
        if (!released) skyController.endAdjustment()
    }

    /** Imported skies offered by the panel. */
    fun skyCustomAssets(): List<SkyCustomAsset> =
        if (released) emptyList() else skyController.assets()

    /** True when the current photo has a usable sky region. */
    fun skyHasSky(): Boolean = !released && skyController.lastSegmentationHasSky()

    /** Asks for confirmation before deleting an imported sky. */
    fun requestSkyDelete(sha256: String) {
        if (!released) skyController.requestDeleteCustom(sha256)
    }

    /** Imports a SAF-selected sky and selects it on success. */
    fun importSky(input: InputStream) {
        if (released) {
            runCatching { input.close() }
            return
        }
        skyController.importSky(input)
    }

    /**
     * Computes the photo's own `SubjectMask` when an applied preset carries subject parameters.
     *
     * Presets never copy the source photo's mask, so the first application on a mask-less photo
     * triggers the standard-tier segmentation here. Even when no mask is needed, applying a preset
     * still clears any pending subject slider generation so it cannot commit over the preset.
     */
    fun ensureSubjectMaskForPreset(graph: EditGraph) {
        if (!released) subjectController.ensureMaskForPreset()
    }

    /**
     * Computes the photo's own sky mask when an applied preset carries sky parameters.
     *
     * The classic segmenter needs no download, so this always runs on an eligible photo; a `< 3 %`
     * result only shows the gentle hint and leaves the graph's sky group as a no-op.
     */
    fun ensureSkyMaskForPreset(graph: EditGraph) {
        if (!released) skyController.ensureMaskForPreset(graph)
    }

    /** Id of the prompt template currently selected in the AI 改图 panel, or `null`. */
    fun selectedCloudTemplateId(): String? = if (released) null else cloud.selectedTemplateId()

    /** Selects [template] in the AI 改图 panel and fills its current prompt body. */
    fun applyCloudTemplate(template: PromptTemplate) {
        if (!released) cloud.applyTemplate(template)
    }

    /** Clears the AI 改图 template marker while keeping any prompt draft. */
    fun clearCloudTemplate() {
        if (!released) cloud.clearTemplateSelection()
    }

    /** True when the P4 cloud switch is on; read off the main thread during [refreshCloudAvailability]. */
    fun isCloudEnabled(): Boolean = cloudEnabled

    /**
     * Re-reads the P4 switch and repaints the drawer.
     *
     * Called from `onResume`, so returning from the settings screen takes effect without reopening
     * the editor: the cloud chip appears or disappears and the panel follows the active tool.
     */
    fun refreshCloudAvailability() {
        if (released) return
        scope.launch {
            val enabled = withContext(Dispatchers.IO) { cloud.isEnabled() }
            if (released) return@launch
            cloudEnabled = enabled
            cloud.refresh(enabled)
            panelProvider().refreshCloudAvailability()
        }
    }

    /** Shows the shared inference bar for the RAW-denoise run and returns its run id. */
    fun showRawDenoiseProgress(label: CharSequence, percent: Int): Long {
        if (released) return 0L
        val runId = inferenceBar.show(label, percent)
        inferenceBar.setCancelHandler(runId) { onRawDenoiseCancel(runId) }
        return runId
    }

    /** Updates the shared inference bar of [runId] for the RAW-denoise run. */
    fun updateRawDenoiseProgress(runId: Long, label: CharSequence, percent: Int) {
        if (released) return
        inferenceBar.updateLabel(runId, label)
        inferenceBar.updateProgress(runId, percent)
    }

    /** Hides the shared inference bar of [runId] after the RAW-denoise run finished. */
    fun hideRawDenoiseProgress(runId: Long) {
        if (released) return
        inferenceBar.dismiss(runId)
    }

    /** True when [runId] is still the active, non-cancelled AI inference run. */
    fun isAiRunCurrent(runId: Long): Boolean = !released && inferenceBar.isRunCurrent(runId)

    /**
     * Shows the shared failure state of [runId], or a fresh failure when no run started.
     *
     * @return False when another run currently owns the bar and this stale failure was ignored.
     */
    fun showRawDenoiseFailure(runId: Long?, label: CharSequence): Boolean {
        if (released) return false
        if (runId != null) {
            if (!inferenceBar.isRunCurrent(runId)) return false
            inferenceBar.fail(runId, label)
            return true
        }
        if (inferenceBar.hasActiveRun()) return false
        inferenceBar.fail(label)
        return true
    }

    /** True when the pinned TreeNet Light artifact passed its install check. */
    fun isRawDenoiseModelInstalled(): Boolean = rawDenoiseInstaller.isInstalled()

    /** Shows the shared install sheet; [onReady] runs after a verified install. */
    fun requestRawDenoiseModel(onReady: () -> Unit) {
        if (!released) rawDenoiseInstaller.requestInstall(onReady)
    }

    /** Imports a SAF-selected `.onnx` file and enables the pending RAW-denoise request. */
    fun importRawDenoiseModel(input: InputStream) {
        if (released) {
            runCatching { input.close() }
            return
        }
        rawDenoiseInstaller.import(input)
    }

    /** Cancels every AI job and drops the listeners; the shared ORT session stays alive. */
    fun release() {
        if (released) return
        released = true
        binding.subjectPanel.root.gradingListener = null
        cloud.release()
        rawDenoiseInstaller.release()
        inpaintTools.release()
        subjectController.release()
        skyController.release()
        inferenceBar.dismiss()
    }

    /** Convenience for the activity's tool-change hook. */
    fun onToolChanged(tool: EditorTool) {
        if (released) return
        if (tool == EditorTool.AI_ERASE) inpaintTools.onToolOpened()
        if (tool == EditorTool.AI_SKY) skyController.refreshAssets()
        if (tool == EditorTool.AI_CLOUD) cloud.refresh()
    }

    private fun postPassABitmap() =
        previewSession.renderPostPassABitmap(undoController.currentGraph, warpProvider())

    private fun paintedMaskBitmap(): Bitmap? {
        val strokes = binding.inpaintBrushOverlayView.strokeLayer
        if (strokes.isEmpty) return null
        val graph = undoController.currentGraph
        val sourceAspect = previewSession.source?.let { it.width.toFloat() / it.height } ?: 1.0f
        val (width, height) = CloudPaintedMask.sizeFor(
            GeometryMath.outputAspect(graph.geometry, sourceAspect)
        )
        return CloudPaintedMask.rasterize(strokes, width, height)
    }
}
