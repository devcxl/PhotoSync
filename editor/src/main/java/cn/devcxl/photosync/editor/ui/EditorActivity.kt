package cn.devcxl.photosync.editor.ui

import java.io.InputStream

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View

import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import timber.log.Timber

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.cloud.PromptTemplate
import cn.devcxl.photosync.editor.contract.EditorHostRegistry
import cn.devcxl.photosync.editor.contract.EditorLaunchArgs
import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.domain.ActivePhotoEditRegistry
import cn.devcxl.photosync.editor.domain.BaseLook
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditParameterKey
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.LiquifyBrushSettings
import cn.devcxl.photosync.editor.storage.LiquifyMeshStore
import cn.devcxl.photosync.editor.domain.LiquifySession
import cn.devcxl.photosync.editor.storage.SkyCustomAsset
import cn.devcxl.photosync.editor.domain.SkyOps
import cn.devcxl.photosync.editor.domain.SubjectBackgroundMode
import cn.devcxl.photosync.editor.lut.CubeLutStore
import cn.devcxl.photosync.editor.render.CanvasRect
import cn.devcxl.photosync.editor.render.EditorGlRenderer
import cn.devcxl.photosync.editor.render.EditorPreviewSession
import cn.devcxl.photosync.editor.render.EditorSource
import cn.devcxl.photosync.editor.settings.DisplaySettings
import cn.devcxl.photosync.editor.settings.EditorRenderSettings
import cn.devcxl.photosync.editor.settings.EditorSettings
import cn.devcxl.photosync.editor.vision.DefaultRawDenoiseEngine
import cn.devcxl.photosync.editor.vision.RawDenoiseFailure
import cn.devcxl.photosync.editor.ui.gesture.CanvasTransform
import cn.devcxl.photosync.editor.ui.gesture.EditorGroup
import cn.devcxl.photosync.editor.ui.gesture.EditorTool
import cn.devcxl.photosync.editor.ui.panels.EditorPanelController
import cn.devcxl.photosync.editor.ui.panels.EditorPreviewGeometry
import cn.devcxl.photosync.editor.ui.workspace.EditorModalRequester
import cn.devcxl.photosync.editor.ui.workspace.EditorPendingNavigationRestore
import cn.devcxl.photosync.editor.ui.workspace.EditorSavedNavigationState
import cn.devcxl.photosync.editor.ui.workspace.EditorStateStore
import cn.devcxl.photosync.editor.ui.workspace.EditorStatusSlot
import cn.devcxl.photosync.editor.ui.workspace.EditorWorkspaceController
import cn.devcxl.photosync.editor.ui.workspace.EditorWorkspaceHost
import cn.devcxl.photosync.editor.ui.workspace.EditorWorkspaceLayout

/**
 * Full-screen non-destructive photo editor: 16-bit linear RAW + `BaseLook`, Pass A geometry /
 * liquify / portrait warps, Pass B tone and colour, Pass C spatial detail + portrait skin,
 * Pass D LUT, grain and vignette, and full-resolution streaming Bake export.
 */
class EditorActivity : AppCompatActivity(),
    EditorPanelController.Host,
    EditorCanvasBinder.Host {

    private lateinit var binding: ActivityEditorBinding
    private lateinit var previewSession: EditorPreviewSession
    private lateinit var saveCoordinator: EditorSaveCoordinator
    private lateinit var sessionLoader: EditorSessionLoader
    private lateinit var historyCoordinator: EditorHistoryCoordinator
    private lateinit var panel: EditorPanelController
    private lateinit var liquifySession: LiquifySession
    private lateinit var overlaySync: EditorOverlaySync
    private lateinit var topBar: EditorTopBarBinder
    private lateinit var canvas: EditorCanvasBinder
    private lateinit var lutImporter: EditorLutImportCoordinator
    private lateinit var exportCoordinator: EditorExportCoordinator
    private lateinit var portraitHost: EditorPortraitHost
    private lateinit var renderCoordinator: EditorRenderCoordinator
    private lateinit var rawDenoiseCoordinator: EditorRawDenoiseCoordinator
    private lateinit var gestureHost: EditorGestureHost
    private lateinit var aiTools: EditorAiToolHost
    private lateinit var statusSlot: EditorStatusSlot
    private lateinit var workspaceController: EditorWorkspaceController
    private val modelImport = EditorModelImportLauncher(this)
    private val renderer = EditorGlRenderer()
    private lateinit var redrawGate: EditorCanvasRedrawGate
    private lateinit var renderSettings: EditorRenderSettings
    private lateinit var editorSettings: EditorSettings
    private lateinit var undoController: EditorUndoController
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lutStore by lazy { CubeLutStore(filesDir) }
    private val editLock = EditorEditLock()
    private var pendingNavigationRestore: EditorPendingNavigationRestore? = null
    private var pendingNavigationBundle: Bundle? = null
    private var pendingRestoredNavigationState: EditorSavedNavigationState? = null
    private var activeSaveJob: Job? = null
    private var destroyCleanedUp: Boolean = false

    private var photoId: Long = 0L
    private var sourcePath: String = ""
    private var isRaw: Boolean = false
    private var preferLinearSource: Boolean = false

    private val settleFullQualityRunnable = Runnable { renderCoordinator.renderCurrentGraph(useProxy = false) }

    /**
     * Routes every approved application modal request into the workspace controller's arbiter.
     *
     * Modal requests only occur after `onCreate` finishes, so the controller is initialized by then.
     */
    private val modalRequester = EditorModalRequester { request ->
        if (::workspaceController.isInitialized) workspaceController.requestModal(request) else false
    }

    private val workspaceBackCallback = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            if (::workspaceController.isInitialized && workspaceController.handleBackPressed()) return
            isEnabled = false
            onBackPressedDispatcher.onBackPressed()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        binding = ActivityEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)
        redrawGate = EditorCanvasRedrawGate { binding.glSurfaceView.requestRender() }
        statusSlot = EditorStatusSlot(binding)
        applyImmersiveMode()
        applyScreenOnPolicy()
        // One coherent settings snapshot per editor session: preview resolution, quality and undo
        // depth all take effect now and stay stable for the lifetime of this activity.
        editorSettings = EditorSettings(this)
        renderSettings = EditorRenderSettings.from(editorSettings)
        undoController = EditorUndoController(maxDepth = renderSettings.undoDepth)
        undoController.editGuard = { editLock.allowsEdits() }

        photoId = intent.getLongExtra(EXTRA_PHOTO_ID, 0L)
        // Keep the photo's AI assets out of the offline GC sweep for the whole editor session.
        ActivePhotoEditRegistry.acquire(photoId)
        sourcePath = intent.getStringExtra(EXTRA_SOURCE_PATH).orEmpty()
        isRaw = intent.getBooleanExtra(EXTRA_IS_RAW, false)
        initCoordinators()
        canvas = EditorCanvasBinder(binding, renderer, undoController, liquifySession, this)
        preferLinearSource = canvas.configureSurfaceView()
        canvas.attachOverlays()
        topBar = EditorTopBarBinder(binding, historyCoordinator) { editLock.isLocked }
        panel = EditorPanelController(
            this,
            binding,
            undoController,
            this,
            lutStore,
            this,
            feedback = statusSlot,
            modalRequester = modalRequester,
            editLock = editLock
        )
        overlaySync = EditorOverlaySync(
            binding = binding,
            panel = panel,
            liquifySession = liquifySession,
            previewAspect = ::previewAspect,
            guides = { portraitHost.guides() },
            sourceSize = { previewSession.source?.let { source -> source.width to source.height } }
        )
        overlaySync.syncBrush()
        onBackPressedDispatcher.addCallback(this, workspaceBackCallback)
        workspaceController = EditorWorkspaceController(
            binding = binding,
            host = EditorWorkspaceHost.hostOverride ?: ActivityWorkspaceHost(),
            statusSlot = statusSlot,
            editLock = editLock
        )
        // Initialize every action host before bind(): the first layout callback synchronously
        // reaches the workspace host (compare reset, canvas resize and redraw), which dispatches
        // through gestureHost/renderCoordinator.
        initActionHosts()
        workspaceController.bind()
        panel.onControlsRefreshed = { workspaceController.refreshEditLockViews() }
        restoreNavigationOrSelectDefault(savedInstanceState)
        loadInitialPhotoAndEditState()
    }

    /**
     * Restores the saved navigation shell after process recreation, or selects the default
     * tone/exposure workspace on a fresh launch or invalid/old state.
     *
     * Graph-dependent panel sub-selections (sky delete confirmation, RAW ISO expansion, etc.) stay
     * pending until [loadInitialPhotoAndEditState] adopts the persisted EditGraph and calls
     * [completePendingNavigationRestore]. The saved-state keys and pending marker are consumed
     * only after that graph-loaded alignment; edit graph edits, undo history, gestures, compare,
     * feedback, modals and drafts stay out of saved state.
     */
    private fun restoreNavigationOrSelectDefault(savedInstanceState: Bundle?) {
        val restored = EditorStateStore.restore(savedInstanceState, photoId)
        if (restored != null) {
            val pending = EditorPendingNavigationRestore(workspaceController, panel)
            if (pending.restoreShell(restored)) {
                pendingNavigationRestore = pending
                pendingNavigationBundle = savedInstanceState
                pendingRestoredNavigationState = restored
                return
            }
        }
        if (savedInstanceState != null) EditorStateStore.clear(savedInstanceState)
        panel.selectGroup(EditorGroup.TONE)
    }

    /**
     * Aligns the restored panel selection with the loaded EditGraph once, then clears the restore
     * marker and saved-state keys so they cannot be applied a second time.
     */
    private fun completePendingNavigationRestore() {
        val pending = pendingNavigationRestore
        pendingNavigationRestore = null
        pendingRestoredNavigationState = null
        if (pending != null) pending.onGraphLoaded()
        pendingNavigationBundle?.let(EditorStateStore::clear)
        pendingNavigationBundle = null
    }

    private fun abandonPendingNavigationRestore() {
        pendingNavigationRestore?.cancel()
        pendingNavigationRestore = null
        pendingRestoredNavigationState = null
        pendingNavigationBundle?.let(EditorStateStore::clear)
        pendingNavigationBundle = null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // The editor restores only its whitelisted navigation snapshot; arbitrary view hierarchy
        // state (for example cloud prompt drafts or scroll/dial view state) must not survive.
        outState.remove(VIEW_HIERARCHY_STATE_KEY)
        if (!::workspaceController.isInitialized || !::panel.isInitialized) return
        // If the activity is saved again before the graph-loaded callback consumes the pending
        // restore, keep its panel sub-selections instead of snapshotting the not-yet-imported
        // default panel store.
        val subSelections = pendingRestoredNavigationState?.panelSubSelections
            ?: panel.snapshotSubSelections()
        val state = workspaceController.snapshotNavigationState(photoId, subSelections)
        EditorStateStore.save(outState, state)
    }

    private fun initCoordinators() {
        val meshStore = LiquifyMeshStore(filesDir)
        liquifySession = LiquifySession(meshStore::read)
        previewSession = EditorPreviewSession(
            renderer = renderer,
            cacheDir = cacheDir,
            photoId = photoId,
            lutStore = lutStore,
            filesDir = filesDir,
            previewMaxEdgePx = renderSettings.previewMaxEdgePx,
            skyPreviewMaxEdgePx = renderSettings.skyPreviewMaxEdgePx,
            previewCacheJpegQuality = renderSettings.previewCacheJpegQuality
        )
        sessionLoader = EditorSessionLoader(photoId, previewSession, liquifySession)
        historyCoordinator = EditorHistoryCoordinator(
            photoId = photoId,
            undoController = undoController,
            liquifySession = liquifySession,
            onMeshPublished = { renderCoordinator.publishLiquifyMesh() },
            onStateChanged = { graph ->
                mainHandler.removeCallbacks(settleFullQualityRunnable)
                renderCoordinator.applyHistoryGraph(graph)
                if (::rawDenoiseCoordinator.isInitialized) rawDenoiseCoordinator.refresh(graph)
            }
        )
        saveCoordinator = EditorSaveCoordinator(
            photoId = photoId,
            meshStore = meshStore,
            previewRenderer = EditorPreviewCacheRenderer { graph, warpField, skinMask ->
                previewSession.writePreviewCache(graph, warpField, skinMask)
            }
        )
    }

    private fun initActionHosts() {
        initPortraitAndRenderHosts()
        initGestureHost()
        initAiHost()
        initMediaHosts()
    }

    private fun initPortraitAndRenderHosts() {
        portraitHost = EditorPortraitHost(
            context = this,
            filesDir = filesDir,
            undoController = undoController,
            renderer = renderer,
            scope = lifecycleScope,
            panelProvider = { panel },
            sourceProvider = { previewSession.source },
            onWarpsPublished = { redrawGate.request() },
            onPreviewStatus = { EditorPortraitStatusBinder.render(binding, it) },
            onGraphEdited = { renderCoordinator.renderCurrentGraph(useProxy = true) },
            onGraphCommitted = {
                renderCoordinator.renderCurrentGraph(useProxy = false)
                renderCoordinator.updateHistoryButtons()
            }
        )
        renderCoordinator = EditorRenderCoordinator(
            binding = binding,
            renderer = renderer,
            previewSession = previewSession,
            liquifySession = liquifySession,
            undoController = undoController,
            topBar = topBar,
            portraitHost = portraitHost,
            scope = lifecycleScope,
            isRaw = { isRaw },
            panelProvider = { panel },
            overlaySyncProvider = { overlaySync },
            redraw = redrawGate
        )
        rawDenoiseCoordinator = EditorRawDenoiseCoordinator(
            sourcePath = sourcePath,
            scope = lifecycleScope,
            engine = DefaultRawDenoiseEngine(
                filesDir = filesDir,
                tier = editorSettings.resolveMemoryTier(this)
            ),
            host = rawDenoiseHost,
            proxyMaxEdgePx = previewSession.proxyMaxEdgePx,
            measuredTileMs = { tier, specKey ->
                editorSettings.getMeasuredRawDenoiseTileMs(tier, specKey)
            },
            recordTileMs = { tier, specKey, ms ->
                editorSettings.setMeasuredRawDenoiseTileMs(tier, specKey, ms)
            }
        )
    }

    /** Same-process UI host of [EditorRawDenoiseCoordinator]; strings stay here, not in the cache. */
    private val rawDenoiseHost = object : EditorRawDenoiseCoordinator.Host {
        override fun linearSource(): EditorSource.LinearRawSource? =
            previewSession.untouchedSource as? EditorSource.LinearRawSource

        override fun applyDenoisedSource(source: EditorSource.LinearRawSource?, graph: EditGraph) {
            previewSession.setDenoisedBase(source, graph)
            renderCoordinator.renderCurrentGraph(useProxy = false)
        }

        override fun showProgress(label: CharSequence, percent: Int): Long =
            aiTools.showRawDenoiseProgress(label, percent)

        override fun updateProgress(runId: Long, label: CharSequence, percent: Int) =
            aiTools.updateRawDenoiseProgress(runId, label, percent)

        override fun hideProgress(runId: Long) = aiTools.hideRawDenoiseProgress(runId)

        override fun isProgressRunCurrent(runId: Long): Boolean =
            ::aiTools.isInitialized && aiTools.isAiRunCurrent(runId)

        override fun progressLabel(completed: Int, total: Int, etaMillis: Long?): CharSequence =
            if (etaMillis != null && etaMillis > 0L) {
                getString(
                    R.string.editor_raw_denoise_progress_eta,
                    completed,
                    total,
                    (etaMillis / 1_000L).coerceAtLeast(1L)
                )
            } else {
                getString(R.string.editor_raw_denoise_progress, completed, total)
            }

        override fun onDenoiseFailed(runId: Long?, reason: RawDenoiseFailure) {
            if (reason == RawDenoiseFailure.CANCELLED) return
            if (::aiTools.isInitialized) {
                aiTools.showRawDenoiseFailure(
                    runId,
                    getString(R.string.editor_raw_denoise_failed)
                )
            }
            statusSlot.show(R.string.editor_raw_denoise_failed)
        }

        override fun currentGraph(): EditGraph = undoController.currentGraph
    }

    private fun initGestureHost() {
        gestureHost = EditorGestureHost(
            binding = binding,
            renderer = renderer,
            historyCoordinator = historyCoordinator,
            portraitHost = portraitHost,
            renderCoordinatorProvider = { renderCoordinator },
            cancelSettle = { mainHandler.removeCallbacks(settleFullQualityRunnable) },
            redraw = redrawGate
        )
    }

    private fun initAiHost() {
        aiTools = EditorAiToolHost(
            context = this,
            binding = binding,
            filesDir = filesDir,
            photoId = photoId,
            sourcePath = sourcePath,
            isRaw = isRaw,
            undoController = undoController,
            previewSession = previewSession,
            scope = lifecycleScope,
            liquifySession = liquifySession,
            analysisProvider = { portraitHost.analysis() },
            onCanvasTransform = ::onCanvasTransformChanged,
            onGraphChanged = {
                renderCoordinator.renderCurrentGraph(useProxy = false)
                renderCoordinator.updateHistoryButtons()
            },
            onRepaintRequested = { redrawGate.request() },
            launchImport = { importer, onCancelled -> modelImport.launch(importer, onCancelled) },
            panelProvider = { panel },
            onPreviewGraph = renderCoordinator::renderTransientGraph,
            workspaceController = workspaceController,
            onRawDenoiseCancel = { runId -> rawDenoiseCoordinator.cancel(runId) },
            feedback = statusSlot,
            modalRequester = modalRequester
        )
        EditorSyncPhotoChip(
            statusSlot = statusSlot,
            scope = lifecycleScope,
            lifecycle = lifecycle,
            events = EditorHostRegistry.tetheredPhotoEvents
        ).observe()
    }

    private fun initMediaHosts() {
        lutImporter = EditorLutImportCoordinator(
            activity = this,
            lutStore = lutStore,
            undoController = undoController,
            previewSession = previewSession,
            feedback = statusSlot
        ) {
            renderCoordinator.renderCurrentGraph(useProxy = false)
            renderCoordinator.updateHistoryButtons()
        }
        exportCoordinator = EditorExportCoordinator(
            context = this,
            scope = lifecycleScope,
            filesDir = filesDir,
            onExportingChanged = { exporting -> workspaceController.setExporting(exporting) },
            onFinished = { renderCoordinator.updateHistoryButtons() },
            feedback = statusSlot
        )
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveMode()
        applyScreenOnPolicy()
        binding.glSurfaceView.onResume()
        // The P4 switch may have changed on the settings screen; re-read it so the cloud chip and
        // the cloud panel follow immediately.
        aiTools.refreshCloudAvailability()
    }

    override fun onPause() {
        mainHandler.removeCallbacks(settleFullQualityRunnable)
        binding.glSurfaceView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        cleanupForRealDestroy()
        super.onDestroy()
    }

    /**
     * Cancels every activity-lifetime async task and releases its unpublished outputs.
     *
     * Runs only on real destruction: declared configuration/window/split-screen changes are handled
     * in [onConfigurationChanged] without recreating the activity, so in-flight work and UI state
     * stay untouched there. Idempotent because lifecycle teardown can be triggered twice by a
     * crashing/double-destroyed activity.
     */
    private fun cleanupForRealDestroy() {
        if (destroyCleanedUp) return
        destroyCleanedUp = true
        Timber.i("Editor destroyed for photoId=%d", photoId)
        abandonPendingNavigationRestore()
        mainHandler.removeCallbacksAndMessages(null)
        // Cancel the activity scope first so no late continuation can touch UI, graph or storage.
        lifecycleScope.cancel()
        activeSaveJob?.cancel()
        activeSaveJob = null
        modelImport.release()
        if (::lutImporter.isInitialized) lutImporter.release()
        if (::exportCoordinator.isInitialized) exportCoordinator.release()
        if (::saveCoordinator.isInitialized) saveCoordinator.release()
        if (::renderCoordinator.isInitialized) renderCoordinator.release()
        if (::rawDenoiseCoordinator.isInitialized) rawDenoiseCoordinator.release()
        if (::aiTools.isInitialized) aiTools.release()
        if (::panel.isInitialized) panel.release()
        if (::canvas.isInitialized) {
            canvas.detachOverlays()
            binding.cropOverlayView.cancelActiveGesture()
            binding.liquifyBrushOverlayView.cancelActiveGesture()
            binding.bodyGuideOverlayView.cancelActiveGesture()
            binding.inpaintBrushOverlayView.cancelActiveGesture()
        }
        ActivePhotoEditRegistry.release(photoId)
        if (::portraitHost.isInitialized) portraitHost.release()
        if (::workspaceController.isInitialized) workspaceController.release()
        if (::topBar.isInitialized) topBar.release()
        if (::previewSession.isInitialized && ::saveCoordinator.isInitialized) {
            // A save may still be resampling the staged source on a worker thread; recycling it
            // here would free the pixels under it. The coordinator recycles once the last reader
            // is done, and the callback posts to the main thread only when it did not run on it.
            val releasePreview = Runnable { previewSession.release() }
            saveCoordinator.releasePreviewSource {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    releasePreview.run()
                } else {
                    mainHandler.post(releasePreview)
                }
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveMode()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::workspaceController.isInitialized) workspaceController.onConfigurationChanged()
    }

    /** Matches the main gallery's edge-to-edge immersive landscape chrome. */
    private fun applyImmersiveMode() {
        val controller = WindowCompat.getInsetsController(window, binding.root)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.statusBars())
        controller.hide(WindowInsetsCompat.Type.navigationBars())
    }

    /**
     * Applies the shared "keep the screen on" preference to the whole editor window.
     *
     * The attribute is no longer hard-coded in `activity_editor.xml`; reading the `:app`-owned key
     * keeps the gallery and the editor on one switch.
     */
    private fun applyScreenOnPolicy() {
        binding.root.keepScreenOn = DisplaySettings.isKeepScreenOn(this)
    }

    override fun onEditorToolChanged(tool: EditorTool) {
        applyCanvasOverlayVisibility(panel.currentGroup, tool)
        overlaySync.sync(undoController.currentGraph)
        portraitHost.onToolChanged()
        aiTools.onToolChanged(tool)
        renderCoordinator.renderCurrentGraph(useProxy = false)
        renderCoordinator.updateHistoryButtons()
        if (::workspaceController.isInitialized) {
            workspaceController.syncPanelSelection(panel.currentGroup, tool)
        }
    }

    private fun applyCanvasOverlayVisibility(group: EditorGroup, tool: EditorTool) {
        val liquifyActive = group == EditorGroup.GEOMETRY && tool == EditorTool.LIQUIFY
        val inpaintActive = group == EditorGroup.AI && tool == EditorTool.AI_ERASE
        val canvasOwned = liquifyActive || inpaintActive
        binding.cropOverlayView.visibility =
            if (canvasOwned && !editLock.isLocked) View.GONE else View.VISIBLE
        binding.liquifyBrushOverlayView.visibility = if (liquifyActive) View.VISIBLE else View.GONE
        binding.inpaintBrushOverlayView.visibility = if (inpaintActive) View.VISIBLE else View.GONE
    }

    override fun onGraphEdited(graph: EditGraph, parameterKey: EditParameterKey) {
        if (editLock.isLocked) return
        mainHandler.removeCallbacks(settleFullQualityRunnable)
        renderCoordinator.renderCurrentGraph(useProxy = true)
        rawDenoiseCoordinator.refresh(graph)
        mainHandler.postDelayed(settleFullQualityRunnable, SETTLE_DELAY_MS)
    }

    override fun onGraphCommitted(graph: EditGraph, parameterKey: EditParameterKey) {
        if (editLock.isLocked) return
        mainHandler.removeCallbacks(settleFullQualityRunnable)
        renderCoordinator.renderCurrentGraph(useProxy = false)
        renderCoordinator.updateHistoryButtons()
        rawDenoiseCoordinator.refresh(graph)
        if (parameterKey == EditParameterKey.PRESET) {
            aiTools.ensureSubjectMaskForPreset(graph)
            aiTools.ensureSkyMaskForPreset(graph)
        }
    }

    override fun onResetAllRequested(): Boolean {
        if (editLock.isLocked) return false
        return historyCoordinator.requestResetAll()
    }

    override fun previewAspect(): Float = EditorPreviewGeometry.previewAspect(
        undoController.currentGraph,
        panel.currentTool,
        renderer.sourceAspect()
    )

    override fun onLiquifySettingsChanged(settings: LiquifyBrushSettings) {
        if (editLock.isLocked) return
        liquifySession.updateSettings { settings }
        overlaySync.syncBrush()
    }

    override fun onLiquifyResetRequested() {
        if (editLock.isLocked) return
        historyCoordinator.requestLiquifyReset()
        renderCoordinator.updateHistoryButtons()
    }

    override fun onLutImportRequested() {
        if (!editLock.isLocked) lutImporter.launch()
    }

    override fun onSubjectModeRequested(mode: SubjectBackgroundMode) {
        if (!editLock.isLocked) aiTools.requestSubjectMode(mode)
    }

    override fun onSubjectModeRequested(mode: SubjectBackgroundMode, anchor: View?) {
        if (!editLock.isLocked) aiTools.requestSubjectMode(mode, anchor)
    }

    override fun onSubjectColorRequested(argb: Int) {
        if (!editLock.isLocked) aiTools.requestSubjectColor(argb)
    }

    override fun onSubjectColorRequested(argb: Int, anchor: View?) {
        if (!editLock.isLocked) aiTools.requestSubjectColor(argb, anchor)
    }

    override fun onSkySelected(sky: SkyOps) {
        if (!editLock.isLocked) aiTools.requestSkySelected(sky)
    }

    override fun onSkyAdjusted(sky: SkyOps) {
        if (!editLock.isLocked) aiTools.requestSkyAdjusted(sky)
    }

    override fun onSkyAdjustmentStopped() {
        if (!editLock.isLocked) aiTools.endSkyAdjustment()
    }

    override fun onSkyImportRequested() {
        if (!editLock.isLocked) modelImport.launch(aiTools::importSky)
    }

    override fun onSkyDeleteRequested(sha256: String) {
        if (!editLock.isLocked) aiTools.requestSkyDelete(sha256)
    }

    override fun skyCustomAssets(): List<SkyCustomAsset> = aiTools.skyCustomAssets()

    override fun skyHasSky(): Boolean = aiTools.skyHasSky()

    override fun isCloudToolAvailable(): Boolean = aiTools.isCloudEnabled()

    override fun isLinearRawSource(): Boolean = previewSession.untouchedSource?.isLinear == true

    override fun effectiveRawDenoiseIso(): Float? =
        (previewSession.untouchedSource as? EditorSource.LinearRawSource)?.full?.effectiveIso

    override fun isRawDenoiseModelInstalled(): Boolean = aiTools.isRawDenoiseModelInstalled()

    override fun requestRawDenoiseModel(onReady: () -> Unit) = aiTools.requestRawDenoiseModel(onReady)

    override fun defaultRawDenoiseStrength(): Int = editorSettings.aiRawDenoiseStrength

    override fun onModifiedStatesChanged(states: Map<EditorGroup, Boolean>) {
        if (::workspaceController.isInitialized) {
            workspaceController.updateCategoryModifiedStates(states)
        }
    }

    override fun selectedCloudTemplateId(): String? =
        if (::aiTools.isInitialized) aiTools.selectedCloudTemplateId() else null

    override fun applyCloudTemplate(template: PromptTemplate) {
        if (::aiTools.isInitialized) aiTools.applyCloudTemplate(template)
    }

    override fun clearCloudTemplate() {
        if (::aiTools.isInitialized) aiTools.clearCloudTemplate()
    }

    override fun onPreviewDragStarted() = gestureHost.onDragStarted()
    override fun onPreviewDragFinished() = gestureHost.onDragFinished()
    override fun onLiquifyMeshChanged() = gestureHost.onLiquifyMeshChanged()
    override fun onLiquifyStrokeFinished() = gestureHost.onLiquifyStrokeFinished()
    override fun onBodyGuidesChanged(waistY: Float, hipY: Float) =
        gestureHost.onBodyGuidesChanged(waistY, hipY)

    override fun onBodyGuidesCommitted() = gestureHost.onBodyGuidesCommitted()
    override fun onCompareChanged(comparing: Boolean) {
        gestureHost.onCompareChanged(comparing)
        if (::workspaceController.isInitialized) workspaceController.setComparing(comparing)
    }

    private fun onBaseLookSelected(baseLook: BaseLook) {
        if (editLock.isLocked) return
        val current = undoController.currentGraph
        if (current.baseLook == baseLook) return
        undoController.onParameterDrag(current.copy(baseLook = baseLook), EditParameterKey.BASE_LOOK)
        undoController.onParameterRelease()
        mainHandler.removeCallbacks(settleFullQualityRunnable)
        renderCoordinator.applyHistoryGraph(undoController.currentGraph)
    }

    private fun onDoneRequested() {
        if (destroyCleanedUp || editLock.isLocked) return
        activeSaveJob = EditorFinishAction.saveAndFinish(
            scope = lifecycleScope,
            snapshot = {
                saveCoordinator.captureSnapshot(
                    graph = undoController.currentGraph,
                    liquify = liquifySession,
                    portrait = portraitHost.analysis(),
                    hasSource = previewSession.source != null
                )
            },
            save = saveCoordinator::persist,
            onSavingStarted = { topBar.setSaving(true) },
            onSaved = {
                activeSaveJob = null
                if (!destroyCleanedUp) finishWithSavedEdit()
            },
            onSaveFailed = {
                activeSaveJob = null
                topBar.setSaving(false)
                if (!destroyCleanedUp) statusSlot.show(R.string.editor_save_failed)
            }
        )
    }

    private fun finishWithSavedEdit() {
        setResult(
            Activity.RESULT_OK,
            Intent().apply {
                putExtra(EXTRA_PHOTO_ID, photoId)
                putExtra(EXTRA_SOURCE_PATH, sourcePath)
            }
        )
        finish()
    }

    private fun onExportRequested() {
        if (destroyCleanedUp || editLock.isLocked) return
        exportCoordinator.export(sourcePath, photoId, isRaw, undoController.currentGraph)
    }

    override fun onCanvasTransformChanged(transform: CanvasTransform) {
        if (::workspaceController.isInitialized) {
            workspaceController.onCanvasTransformChanged(transform)
        }
        gestureHost.onCanvasTransformChanged(transform)
    }

    private fun loadInitialPhotoAndEditState() {
        lifecycleScope.launch {
            val loaded = sessionLoader.load(sourcePath, isRaw, preferLinearSource)
            if (!loaded.hasSource) {
                abandonPendingNavigationRestore()
                statusSlot.show(R.string.editor_source_missing)
                finish()
                return@launch
            }
            historyCoordinator.resetSession(loaded.graph)
            portraitHost.onSourceLoaded()
            renderCoordinator.publishLiquifyMesh()
            renderCoordinator.renderCurrentGraph(useProxy = false)
            renderCoordinator.updateHistoryButtons()
            aiTools.restoreSubject(loaded.graph)
            aiTools.restoreSky(loaded.graph)
            rawDenoiseCoordinator.onSourceLoaded(loaded.graph)
            completePendingNavigationRestore()
        }
    }

    /**
     * Production adapter that forwards the workspace seam to the existing coordinators without
     * changing their edit, export, model-import or save semantics.
     */
    private inner class ActivityWorkspaceHost : EditorWorkspaceHost {
        override fun applyWorkspaceLayout(layout: EditorWorkspaceLayout) {
            // Shell geometry is applied by EditorWorkspaceController; later tickets forward the
            // canvas rectangle to gesture-transform continuity here (#76).
            // Back always enters the workspace handler so IME/drawer priority can consume it before
            // falling back to the existing discard/exit flow.
            workspaceBackCallback.isEnabled = true
        }

        override fun previewImageAspect(): Float = previewAspect()

        override fun onCanvasRectChangeStarted(previousRect: CanvasRect, nextRect: CanvasRect) {
            redrawGate.beginBatch()
            // Cancel in-flight canvas gestures with second-finger-preemption safety before sizes
            // change: handles stop at their last applied value, brush strokes roll back their
            // uncommitted increment, and a held compare restores After.
            binding.cropOverlayView.cancelActiveGesture()
            binding.liquifyBrushOverlayView.cancelActiveGesture()
            binding.bodyGuideOverlayView.cancelActiveGesture()
            binding.inpaintBrushOverlayView.cancelActiveGesture()
            onCompareChanged(false)
        }

        override fun applyCanvasRect(canvasRect: CanvasRect) {
            renderCoordinator.applyResizeCanvasRect(canvasRect)
        }

        override fun applyCanvasTransform(transform: CanvasTransform) {
            renderCoordinator.applyResizeCanvasTransform(transform)
        }

        override fun requestCanvasRedraw() {
            redrawGate.endBatchWithSingleRedraw()
        }

        override fun onCategorySelected(group: EditorGroup, tool: EditorTool) {
            panel.selectGroup(group)
            if (tool != EditorTool.NONE && panel.currentTool != tool) panel.selectTool(tool)
        }

        override fun onNavigationStateRestored(group: EditorGroup, tool: EditorTool) {
            panel.restoreSelection(group, tool)
        }

        override fun onToolSelected(tool: EditorTool) = panel.selectTool(tool)

        override fun onDrawerExpandedChanged(expanded: Boolean) {
            // The controller applies the push-drawer geometry in one step; later tickets add
            // drawer navigation state and scroll memory here.
        }

        override fun onUndoRequested() {
            if (!editLock.isLocked) historyCoordinator.undo()
        }

        override fun onRedoRequested() {
            if (!editLock.isLocked) historyCoordinator.redo()
        }

        override fun onCompareChanged(comparing: Boolean) =
            this@EditorActivity.onCompareChanged(comparing)

        override fun onBaseLookSelected(baseLook: BaseLook) =
            this@EditorActivity.onBaseLookSelected(baseLook)

        override fun onSaveAndFinishRequested() {
            if (!editLock.isLocked) this@EditorActivity.onDoneRequested()
        }

        override fun onExportRequested() {
            if (!editLock.isLocked) this@EditorActivity.onExportRequested()
        }

        override fun onEditLockChanged(locked: Boolean) {
            topBar.onEditLockChanged()
            applyCanvasOverlayVisibility(panel.currentGroup, panel.currentTool)
        }

        override fun launchModelImport(importer: (InputStream) -> Unit) {
            modelImport.launch(importer)
        }

        override fun onEditorDestroyed() {
            topBar.release()
        }
    }

    companion object {
        const val EXTRA_PHOTO_ID = "extra_photo_id"
        const val EXTRA_SOURCE_PATH = "extra_source_path"
        private const val EXTRA_IS_RAW = "extra_is_raw"
        private const val SETTLE_DELAY_MS = 150L
        private const val VIEW_HIERARCHY_STATE_KEY = "android:viewHierarchyState"

        fun createIntent(context: Context, args: EditorLaunchArgs): Intent =
            Intent(context, EditorActivity::class.java).apply {
                putExtra(EXTRA_PHOTO_ID, args.photoId)
                putExtra(EXTRA_SOURCE_PATH, args.sourcePath)
                putExtra(EXTRA_IS_RAW, args.isRaw)
            }
    }
}
