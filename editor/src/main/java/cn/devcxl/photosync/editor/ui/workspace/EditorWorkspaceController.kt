package cn.devcxl.photosync.editor.ui.workspace

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.graphics.Rect
import android.graphics.Typeface
import android.view.Gravity
import android.view.MotionEvent
import android.view.TouchDelegate
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView

import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.render.CanvasRect
import cn.devcxl.photosync.editor.ui.AndroidEditorModalPresenter
import cn.devcxl.photosync.editor.ui.EditorEditLock
import cn.devcxl.photosync.editor.ui.gesture.CanvasTransform
import cn.devcxl.photosync.editor.ui.gesture.EditorGroup
import cn.devcxl.photosync.editor.ui.gesture.EditorTool
import cn.devcxl.photosync.editor.ui.panels.AiInferenceBarController
import cn.devcxl.photosync.editor.ui.panels.EditorPanelKey
import cn.devcxl.photosync.editor.ui.panels.EditorPanelSubSelection
import cn.devcxl.photosync.editor.ui.panels.EditorToolCatalog
import cn.devcxl.photosync.editor.ui.widgets.CurveCanvasView
import cn.devcxl.photosync.editor.ui.widgets.DialSeekBar

/**
 * High-level workspace coordinator and test seam for the landscape editor.
 *
 * It owns the layout budget state (safe content rectangle, breakpoints, drawer expansion) and the
 * navigation/chrome state (selected category, sub-tool and top bar actions), computes pure
 * [EditorWorkspaceLayout] budgets, applies the shell geometry to the views and forwards every
 * external dependency through the narrow [EditorWorkspaceHost]. It never configures GL, starts
 * MediaPipe/ONNX inference or touches the edit store, so a Robolectric test can inflate the real
 * landscape layout and bind a fake host.
 *
 * @param binding Inflated editor layout binding owned by the activity (or a test).
 * @param host Narrow host implementation receiving layout and interaction callbacks.
 */
class EditorWorkspaceController(
    private val binding: ActivityEditorBinding,
    private val host: EditorWorkspaceHost,
    private val imeController: EditorImeController = AndroidEditorImeController(binding.root),
    val statusSlot: EditorStatusSlot = EditorStatusSlot(binding),
    private val modalPresenter: EditorModalPresenter =
        AndroidEditorModalPresenter(binding.root.context),
    val modalRestorationPolicy: EditorModalRestorationPolicy =
        EditorModalRestorationPolicy.NeverRestore,
    val editLock: EditorEditLock = EditorEditLock()
) {

    private val modalArbiter = EditorModalArbiter(
        presenter = modalPresenter,
        host = object : EditorModalHost {
            override fun onModalWillShow(kind: EditorModalKind, trigger: View?) =
                handleModalWillShow(kind, trigger)

            override fun onModalDismissed(kind: EditorModalKind, trigger: View?) =
                handleModalDismissed(kind, trigger)
        }
    )

    /** Active approved application modal kind, or `null` when the editor accepts input. */
    val activeModalKind: EditorModalKind?
        get() = modalArbiter.activeKind

    /** True while an approved application modal owns input and the single modal slot. */
    val isModalActive: Boolean
        get() = modalArbiter.isModalActive

    /** Currently selected category; defaults to tone on first entry. */
    var selectedGroup: EditorGroup = EditorGroup.TONE
        private set

    /** Currently selected sub-tool; defaults to exposure on first entry. */
    var selectedTool: EditorTool = EditorTool.EXPOSURE
        private set

    /** Whether the parameter drawer is expanded; collapsed by default. */
    var isDrawerExpanded: Boolean = false
        private set

    /** True while a full-resolution export is running and editing is locked. */
    var isExporting: Boolean = false
        private set

    /** True while the shared central edit lock rejects graph-mutating actions. */
    val isEditLocked: Boolean
        get() = editLock.isLocked

    /** Latest computed layout budget, or `null` before the first window measurement. */
    var currentLayout: EditorWorkspaceLayout? = null
        private set

    /**
     * Latest canvas rectangle in pixels, including its parent/window origin offset.
     *
     * Empty while the canvas is hidden in the single-window drawer state, so overlays and touch
     * dispatch are disabled instead of projecting against a stale rectangle.
     */
    var canvasRectPx: CanvasRect = CanvasRect.Empty
        private set

    /**
     * Current canvas zoom/pan transform, kept in sync with gestures and adapted across resizes.
     *
     * Resize preserves relative fit zoom and the normalized image-space viewport centre, clamped for
     * the new rectangle; an empty canvas or unchanged rectangle never divides by zero or resets it.
     */
    var canvasTransform: CanvasTransform = CanvasTransform()
        private set

    private val railItems: Map<EditorGroup, View> by lazy {
        mapOf(
            EditorGroup.PRESET to binding.railPreset,
            EditorGroup.GEOMETRY to binding.railGeometry,
            EditorGroup.TONE to binding.railTone,
            EditorGroup.COLOR to binding.railColor,
            EditorGroup.DETAIL to binding.railDetail,
            EditorGroup.PORTRAIT to binding.railPortrait,
            EditorGroup.AI to binding.railAi
        )
    }

    private val railDots: Map<EditorGroup, View> by lazy {
        mapOf(
            EditorGroup.PRESET to binding.railPresetDot,
            EditorGroup.GEOMETRY to binding.railGeometryDot,
            EditorGroup.TONE to binding.railToneDot,
            EditorGroup.COLOR to binding.railColorDot,
            EditorGroup.DETAIL to binding.railDetailDot,
            EditorGroup.PORTRAIT to binding.railPortraitDot,
            EditorGroup.AI to binding.railAiDot
        )
    }

    private val categoryModifiedStates = mutableMapOf<EditorGroup, Boolean>()
    private val scrollPositions = mutableMapOf<EditorPanelKey, Int>()
    private var pendingScrollY: Int? = null

    private var windowWidthDp = 0f
    private var windowHeightDp = 0f
    private var insetsDp = EditorWorkspaceInsets.None
    private var hasWindowMetrics = false
    private var insetsPx = EditorWorkspaceInsets.None
    private var lastViewWidthPx = -1
    private var lastViewHeightPx = -1
    private var bound = false
    private var drawerHeaderVisible = false
    private var aiBarActive = false
    private var aiBarFailed = false
    private var aiBarProgress = 0
    private var aiBarCreated = false
    private var aiInferenceBar: AiInferenceBarController? = null
    private var lastNonEmptyCanvasRect: CanvasRect? = null
    private var pendingLayoutWhileModal = false
    private var released = false
    private var deferredScrollRestore = false
    private var pendingFocusAnchor: View? = null
    private val lockedTopBarViews = mutableMapOf<View, Pair<Boolean, Float>>()
    private val lockedControls = mutableMapOf<View, Boolean>()
    private val touchTargetListeners = mutableListOf<Pair<View, View.OnLayoutChangeListener>>()
    private val rootLayoutListener = View.OnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
        val widthPx = right - left
        val heightPx = bottom - top
        if (widthPx != lastViewWidthPx || heightPx != lastViewHeightPx) {
            lastViewWidthPx = widthPx
            lastViewHeightPx = heightPx
            refreshFromView(widthPx, heightPx)
        }
    }
    private val scrollRestoreListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        applyPendingScrollAfterLayout()
    }

    /** True once [release] has run for editor destruction. */
    val isReleased: Boolean
        get() = released

    /** True while an active presenter handle is still registered with the modal arbiter. */
    internal val hasActiveModalHandle: Boolean
        get() = modalArbiter.hasActiveHandle

    /** True when a modal-close focus restore is queued for the next main-loop turn. */
    internal val isFocusRestorePending: Boolean
        get() = pendingFocusAnchor != null

    private val focusRestoreRunnable = Runnable {
        if (released || isModalActive) {
            pendingFocusAnchor = null
            return@Runnable
        }
        val anchor = pendingFocusAnchor
        pendingFocusAnchor = null
        EditorModalFocusAnchors.focusAnchor(binding, anchor)
    }

    init {
        editLock.addListener(::applyEditLockState)
    }

    /**
     * Attaches window/layout observation, top bar interaction binding and rail navigation.
     *
     * Calling this more than once is a no-op. The initial budget is calculated immediately from
     * the root view's current size (or display metrics before first layout) and window insets.
     */
    fun bind() {
        if (bound) return
        bound = true
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            // Use visible systemBars() + displayCutout() only: in immersive landscape fullscreen
            // statusBars() are hidden, whereas mandatorySystemGestures().top still reports a
            // ~24-30dp pull-down zone that would otherwise create a blank band above the top bar.
            insetsPx = extractWorkspaceInsetsPx(insets)
            lastViewWidthPx = -1
            lastViewHeightPx = -1
            refreshFromView(view.width, view.height)
            insets
        }
        binding.root.addOnLayoutChangeListener(rootLayoutListener)
        bindTopBarChrome()
        bindRail()
        bindDrawerCloseControl()
        installTopBarTouchTargets()
        updateRailSelection()
        updateRailDots()
        installScrollRestoreObservers()
        refreshFromView(binding.root.width, binding.root.height)
    }

    /** Re-measures the window after the activity handled a configuration change without recreating. */
    fun onConfigurationChanged() {
        if (released) return
        // Configuration and window changes keep every in-flight task, lock, feedback and modal.
        lastViewWidthPx = -1
        lastViewHeightPx = -1
        if (isModalActive) {
            // Keep the modal frame stable until it closes; still refresh insets so the deferred
            // layout pass after dismissal uses the final window metrics.
            pendingLayoutWhileModal = true
            ViewCompat.requestApplyInsets(binding.root)
            return
        }
        ViewCompat.requestApplyInsets(binding.root)
        refreshFromView(binding.root.width, binding.root.height)
    }

    /**
     * Creates the shared AI inference bar controller wired to the fixed drawer header, its action
     * button and the AI category rail indicator.
     *
     * The caller owns the cancellation side behind [onCancelRequested]; tapping the action while a
     * task runs invokes it at most once per run, while a failure state dismisses without cancelling.
     *
     * @param onCancelRequested Cancels every task sharing the inference bar.
     */
    internal fun createAiInferenceBar(
        onCancelRequested: () -> Unit
    ): AiInferenceBarController {
        check(!aiBarCreated) { "The AI inference bar controller is created once per workspace" }
        aiBarCreated = true
        lateinit var inferenceBar: AiInferenceBarController
        val host = object : AiInferenceBarController.Host {
            override fun setVisible(visible: Boolean) {
                aiBarActive = visible
                updateAiInferenceChrome()
            }

            override fun setLabel(label: CharSequence) {
                binding.aiInferenceLabel.text = label
            }

            override fun setProgress(percent: Int) {
                aiBarProgress = percent.coerceIn(0, 100)
                binding.aiInferenceProgress.progress = aiBarProgress
                binding.railAiProgress.progress = aiBarProgress
            }

            override fun setFailed(failed: Boolean) {
                aiBarFailed = failed
                if (failed) binding.aiInferenceProgress.progress = 0
                binding.aiInferenceCancel.setText(
                    if (failed) {
                        R.string.editor_ai_inference_close
                    } else {
                        R.string.editor_ai_inference_cancel
                    }
                )
                updateAiInferenceChrome()
            }
        }
        inferenceBar = AiInferenceBarController(host, onCancelRequested)
        aiInferenceBar = inferenceBar
        binding.aiInferenceCancel.setOnClickListener { inferenceBar.onActionClicked() }
        updateAiInferenceChrome()
        return inferenceBar
    }

    private fun updateAiInferenceChrome() {
        val barVisible = aiBarActive && drawerHeaderVisible
        binding.aiInferenceBar.visibility = if (barVisible) View.VISIBLE else View.GONE
        binding.aiInferenceProgress.visibility =
            if (aiBarActive && !aiBarFailed) View.VISIBLE else View.GONE
        binding.railAiProgress.progress = aiBarProgress
        binding.railAiProgress.visibility =
            if (aiBarActive && !aiBarFailed) View.VISIBLE else View.GONE
        binding.railAiFailure.visibility =
            if (aiBarActive && aiBarFailed) View.VISIBLE else View.GONE
    }

    /**
     * Requests one of the four approved application modals through the single-slot arbiter.
     *
     * When another application modal is already active the request is ignored without queueing or
     * stacking. Before the modal shows, in-flight canvas gestures compare state are safely cancelled
     * and the scrim blocks editor input without recomputing layout.
     *
     * @param request Approved modal request carrying its business callbacks.
     * @param trigger Fallback trigger control to focus again after the modal closes.
     * @return True when the modal was shown; false when ignored because another modal is active.
     */
    fun requestModal(request: EditorModalRequest, trigger: View? = null): Boolean {
        if (released) return false
        val anchor = EditorModalFocusAnchors.resolve(binding, request.trigger, trigger)
        return modalArbiter.request(request, anchor)
    }

    /**
     * Closes the active approved application modal as a Back/cancel action.
     *
     * @return True when a modal was active and closed, false otherwise.
     */
    fun dismissActiveModal(): Boolean = modalArbiter.dismissActive()

    /**
     * Releases modal ownership when the editor activity is destroyed.
     *
     * Clears the arbiter slot and active handle, silently dismisses the presenter's active dialog
     * window, and removes any queued focus-restore callback. Idempotent; after release modal
     * requests and late dismissal callbacks are ignored.
     */
    fun release() {
        if (released) return
        // Cancel in-flight canvas gestures and roll back only uncommitted strokes, just as resize
        // and modal opening do. Release itself additionally cancels every async task through the
        // activity's scope; this gesture step never starts or cancels an export/AI task.
        binding.cropOverlayView.cancelActiveGesture()
        binding.liquifyBrushOverlayView.cancelActiveGesture()
        binding.bodyGuideOverlayView.cancelActiveGesture()
        binding.inpaintBrushOverlayView.cancelActiveGesture()
        resetTransientStateForDestroy()
        host.onEditorDestroyed()
        pendingScrollY = null
        deferredScrollRestore = false
        pendingLayoutWhileModal = false
        binding.root.removeCallbacks(focusRestoreRunnable)
        pendingFocusAnchor = null
        modalArbiter.release()
        modalPresenter.release()
        // Hide the scrim without letting the framework auto-focus a background control (such as
        // the previous trigger) during destruction.
        val previousFocusability = binding.root.descendantFocusability
        binding.root.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        binding.editorModalScrim.visibility = View.GONE
        binding.editorModalScrim.clearFocus()
        binding.root.descendantFocusability = previousFocusability
        unbindViewListeners()
        released = true
    }

    private fun resetTransientStateForDestroy() {
        isExporting = false
        editLock.resetSilently()
        applyOverlayEditLock(false)
        unlockLockedViews()
        applyExportVisualState(false)
        binding.btnDoneSpinner.visibility = View.GONE
        binding.btnDone.setImageDrawable(
            ContextCompat.getDrawable(binding.btnDone.context, R.drawable.ic_editor_done_24)
        )
        binding.btnDone.isEnabled = true
        statusSlot.clearProgress()
        statusSlot.release()
        aiBarActive = false
        aiBarFailed = false
        aiBarProgress = 0
        aiInferenceBar?.dismiss()
        updateAiInferenceChrome()
    }

    private fun unbindViewListeners() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root, null)
        binding.root.removeOnLayoutChangeListener(rootLayoutListener)
        binding.drawerScroll.removeOnLayoutChangeListener(scrollRestoreListener)
        binding.drawerContent.removeOnLayoutChangeListener(scrollRestoreListener)
        touchTargetListeners.forEach { (view, listener) ->
            view.removeOnLayoutChangeListener(listener)
        }
        touchTargetListeners.clear()
        binding.btnUndo.setOnClickListener(null)
        binding.btnRedo.setOnClickListener(null)
        binding.btnDone.setOnClickListener(null)
        binding.btnExport.setOnClickListener(null)
        binding.btnCompare.setOnTouchListener(null)
        binding.btnDrawerClose.setOnClickListener(null)
        binding.aiInferenceCancel.setOnClickListener(null)
        railItems.values.forEach { it.setOnClickListener(null) }
    }

    /**
     * Mirrors a two-finger canvas gesture transform into the resize-continuity state.
     *
     * Called by the host whenever the renderer transform changes so a following resize can
     * preserve the current relative zoom and image-space viewport centre.
     *
     * @param transform Latest gesture transform.
     */
    fun onCanvasTransformChanged(transform: CanvasTransform) {
        if (released || isModalActive) return
        canvasTransform = transform
    }

    /**
     * Updates the layout budget from dp window metrics and insets.
     *
     * This is the deterministic entry used by tests and by the activity's window observer.
     *
     * @param windowWidthDp Full window width in dp.
     * @param windowHeightDp Full window height in dp.
     * @param insets Safe-area insets in dp.
     */
    fun updateWindowMetrics(
        windowWidthDp: Float,
        windowHeightDp: Float,
        insets: EditorWorkspaceInsets = EditorWorkspaceInsets.None
    ) {
        if (released) return
        this.windowWidthDp = windowWidthDp
        this.windowHeightDp = windowHeightDp
        insetsDp = insets
        // Keep the raw pixel insets in sync so a following layout callback cannot clobber them
        // with the default zero insets before the window dispatches its next insets update.
        val density = density()
        insetsPx = EditorWorkspaceInsets(
            left = insets.left * density,
            top = insets.top * density,
            right = insets.right * density,
            bottom = insets.bottom * density
        )
        hasWindowMetrics = true
        recomputeLayout()
    }

    /**
     * Selects a category and its default sub-tool, then forwards the choice to [host].
     *
     * Scroll memory is keyed by `(category, tool)`: the previous position is stored before the
     * switch and the target position (or the top for a first visit) is restored after the panel
     * content updates.
     *
     * @param group Category to select.
     */
    fun selectCategory(group: EditorGroup) {
        if (released || isModalActive) return
        val defaultTool = EditorToolCatalog.defaultToolFor(group)
        val nextTool = if (defaultTool != EditorTool.NONE) defaultTool else selectedTool
        val changed = group != selectedGroup || nextTool != selectedTool
        if (changed) rememberCurrentScroll()
        selectedGroup = group
        selectedTool = nextTool
        updateRailSelection()
        host.onCategorySelected(group, selectedTool)
        if (changed) restoreScrollForCurrentSelection()
    }

    /**
     * Selects a sub-tool and keeps the selected category in sync with it.
     *
     * @param tool Sub-tool to select; unknown tools are ignored.
     */
    fun selectTool(tool: EditorTool) {
        if (released || isModalActive) return
        val spec = EditorToolCatalog.specFor(tool) ?: return
        val changed = spec.group != selectedGroup || tool != selectedTool
        if (changed) rememberCurrentScroll()
        selectedGroup = spec.group
        selectedTool = tool
        updateRailSelection()
        host.onToolSelected(tool)
        if (changed) restoreScrollForCurrentSelection()
    }

    /**
     * Mirrors the legacy panel's selection into the workspace state without emitting a host
     * navigation callback, avoiding a panel -> activity -> controller -> panel loop.
     *
     * @param group Current panel category.
     * @param tool Current panel sub-tool.
     */
    fun syncPanelSelection(group: EditorGroup, tool: EditorTool) {
        if (released) return
        val changed = group != selectedGroup || tool != selectedTool
        if (changed) rememberCurrentScroll()
        selectedGroup = group
        selectedTool = tool
        updateRailSelection()
        if (changed) restoreScrollForCurrentSelection()
    }

    /**
     * Updates the category modification dots from the current edit graph.
     *
     * Each category dot is visible only while at least one of its tools reports `isModified`.
     *
     * @param states Current modified flag per category.
     */
    fun updateCategoryModifiedStates(states: Map<EditorGroup, Boolean>) {
        if (released) return
        states.forEach { (group, modified) -> categoryModifiedStates[group] = modified }
        updateRailDots()
    }

    /**
     * Returns the remembered drawer scroll offset for [group] and [tool], if visited.
     */
    fun rememberedScrollY(group: EditorGroup, tool: EditorTool): Int? =
        scrollPositions[EditorPanelKey(group, tool)]

    /**
     * Captures the lightweight navigation state saved across process recreation.
     *
     * Only the selected category/tool, drawer expansion, per-tool scroll offsets and the supplied
     * panel sub-selections are included. Export, save, compare, feedback, gestures, modals, drafts,
     * the edit graph and undo history are intentionally absent.
     *
     * @param photoId Photo the editor session belongs to, or `null` when unknown.
     * @param panelSubSelections Per-tool inline panel selections captured by the panel controller.
     */
    internal fun snapshotNavigationState(
        photoId: Long? = null,
        panelSubSelections: Map<EditorPanelKey, EditorPanelSubSelection> = emptyMap()
    ): EditorSavedNavigationState {
        if (bound && isDrawerExpanded && !deferredScrollRestore) rememberCurrentScroll()
        return EditorSavedNavigationState(
            photoId = photoId,
            group = selectedGroup,
            tool = selectedTool,
            drawerExpanded = isDrawerExpanded,
            scrollPositions = scrollPositions.toMap(),
            panelSubSelections = panelSubSelections
        )
    }

    /**
     * Restores navigation state after process recreation.
     *
     * Invalid or mismatched category/tool state is rejected without changing the current defaults.
     * On success the host/panel selection is aligned first, the restored drawer geometry is applied
     * once, and the saved per-tool scroll target is queued until the drawer content has been laid
     * out. Transient UI states (export lock, compare, feedback, modal) are never restored.
     *
     * @param state Saved navigation snapshot.
     * @return True when the state was valid and applied.
     */
    internal fun restoreNavigationState(state: EditorSavedNavigationState): Boolean {
        if (released || isModalActive) return false
        if (!applyRestoredSelection(state)) return false
        host.onNavigationStateRestored(state.group, state.tool)
        host.onDrawerExpandedChanged(isDrawerExpanded)
        if (isDrawerExpanded) {
            pendingScrollY = (scrollPositions[currentKey()] ?: 0).coerceAtLeast(0)
        }
        recomputeLayout()
        if (isDrawerExpanded) restoreScrollForCurrentSelection()
        return true
    }

    /**
     * Restores only the navigation shell before the persisted EditGraph has loaded.
     *
     * Rail selection, selected category/tool, drawer expansion and remembered scroll offsets are
     * applied immediately, but the saved scroll target is not queued until the graph-dependent
     * panel sub-selections have been restored by the caller via
     * [resumeRestoredNavigationScroll]. This prevents an early layout from consuming or clamping
     * the marker against unloaded panel content.
     *
     * @param state Saved navigation snapshot.
     * @return True when the state was valid and applied.
     */
    internal fun restoreNavigationShell(state: EditorSavedNavigationState): Boolean {
        if (released || isModalActive) return false
        if (!applyRestoredSelection(state)) return false
        // Keep the restored scroll offsets authoritative until the graph-dependent panel restore
        // has completed and the pending scroll has actually been applied to the drawer view.
        deferredScrollRestore = true
        recomputeLayout()
        host.onDrawerExpandedChanged(isDrawerExpanded)
        return true
    }

    /**
     * Queues the remembered scroll target for the restored selection once panel sub-selections
     * have been aligned with the loaded graph.
     *
     * @return True when the drawer is expanded and a scroll restore is pending.
     */
    internal fun resumeRestoredNavigationScroll(): Boolean {
        if (released) return false
        if (!isDrawerExpanded) {
            deferredScrollRestore = false
            return false
        }
        restoreScrollForCurrentSelection()
        return true
    }

    private fun applyRestoredSelection(state: EditorSavedNavigationState): Boolean {
        val spec = EditorToolCatalog.specFor(state.tool) ?: return false
        if (spec.group != state.group || state.tool == EditorTool.NONE) return false
        val restoredScrolls = state.scrollPositions.filter { (key, offset) ->
            offset >= 0 &&
                key.tool != EditorTool.NONE &&
                EditorToolCatalog.specFor(key.tool)?.group == key.group
        }
        selectedGroup = state.group
        selectedTool = state.tool
        isDrawerExpanded = state.drawerExpanded
        scrollPositions.clear()
        scrollPositions.putAll(restoredScrolls)
        pendingScrollY = null
        deferredScrollRestore = false
        updateRailSelection()
        return true
    }

    /** Target of a pending scroll restore that has not yet been applied after layout. */
    internal val pendingScrollTarget: Int?
        get() = pendingScrollY

    /**
     * Returns whether the rail dot of [group] is currently marked modified.
     */
    fun isCategoryMarkedModified(group: EditorGroup): Boolean =
        categoryModifiedStates[group] == true

    /** Toggles the parameter drawer and recomputes the budget. */
    fun toggleDrawer() {
        if (released || isModalActive) return
        setDrawerExpanded(!isDrawerExpanded)
    }

    /**
     * Sets the parameter drawer expansion, recomputes the budget and forwards the state change.
     *
     * @param expanded True to open the drawer, false to collapse it to zero width.
     */
    fun setDrawerExpanded(expanded: Boolean) {
        if (released || isModalActive) return
        if (isDrawerExpanded == expanded) return
        if (!expanded) rememberCurrentScroll()
        isDrawerExpanded = expanded
        recomputeLayout()
        host.onDrawerExpandedChanged(expanded)
        if (expanded) restoreScrollForCurrentSelection()
    }

    /**
     * Closes the parameter drawer when it is currently open.
     *
     * In single-window mode this returns from the mutually exclusive drawer state to the canvas
     * state; in normal/degraded mode it collapses the drawer beside the rail.
     *
     * @return True when a drawer was open and has now been closed.
     */
    fun closeDrawer(): Boolean {
        if (released || isModalActive) return false
        if (!isDrawerExpanded) return false
        setDrawerExpanded(false)
        return true
    }

    /**
     * Handles a system Back press in priority order: visible IME first, then an open drawer,
     * otherwise leave the event to the activity's discard/exit flow.
     *
     * In the single-window drawer state closing the drawer returns to the canvas state instead of
     * exiting the editor, matching the normal/degraded collapse behavior.
     *
     * @return True when Back was consumed, false when the activity should handle it.
     */
    fun handleBackPressed(): Boolean {
        if (released) return false
        if (imeController.isImeVisible()) {
            imeController.hideIme()
            return true
        }
        if (isModalActive) return modalArbiter.dismissActive()
        if (isDrawerExpanded) return closeDrawer()
        return false
    }

    /**
     * Mirrors the press-and-hold compare state into the status slot.
     *
     * The activity forwards canvas long-press compare through this entry, while the top bar button
     * updates it directly; [EditorWorkspaceHost.onCompareChanged] is still emitted separately by
     * the action that initiated the compare.
     *
     * @param comparing True while the original should be shown.
     */
    fun setComparing(comparing: Boolean) {
        if (released) return
        if (isModalActive && comparing) return
        statusSlot.setComparing(comparing)
    }

    /** Shows inline status-slot feedback from the resource string [messageRes]. */
    fun showFeedback(messageRes: Int) {
        if (released) return
        statusSlot.show(messageRes)
    }

    /** Shows inline status-slot feedback with an already localized [message]. */
    fun showFeedback(message: CharSequence) {
        if (released) return
        statusSlot.show(message)
    }

    /**
     * Starts or ends the non-blocking export state.
     *
     * While exporting the Export button shows its spinner and rejects duplicate taps, the status
     * slot shows sticky progress text (never a fabricated percentage), and the central [editLock]
     * rejects every EditGraph-mutating panel action, canvas edit gesture, Undo/Redo, Done and
     * repeat export. Browsing, zoom/pan, compare and category/tool/drawer navigation stay enabled.
     * No full-screen overlay or modal is shown.
     *
     * @param exporting True when the bake starts, false when it finishes, fails or is cancelled.
     */
    fun setExporting(exporting: Boolean) {
        if (released || isExporting == exporting) return
        isExporting = exporting
        if (exporting) {
            editLock.setLocked(true)
            applyExportVisualState(true)
            statusSlot.setProgress(R.string.editor_exporting)
        } else {
            editLock.setLocked(false)
            applyExportVisualState(false)
            statusSlot.clearProgress()
        }
    }

    /**
     * Re-applies the export edit lock to newly created or refreshed drawer controls.
     *
     * Called after navigation switches tools while locked, so dynamically rebuilt panel controls
     * stay disabled until the export ends or fails.
     */
    fun refreshEditLockViews() {
        if (released || !editLock.isLocked) return
        lockInteractiveControls(binding.drawerContent)
        lockInteractiveControls(binding.aspectChipScroll)
        lockInteractiveControls(binding.baseLookToggle)
        topBarLockViews().forEach { view ->
            view.isEnabled = false
            view.alpha = DISABLED_ALPHA
        }
    }

    /** Records one synced photo for the status-slot chip. */
    fun recordSyncedPhoto() {
        if (released) return
        statusSlot.recordSyncedPhoto()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun bindTopBarChrome() {
        binding.btnUndo.setOnClickListener {
            if (!isModalActive && !editLock.isLocked) host.onUndoRequested()
        }
        binding.btnRedo.setOnClickListener {
            if (!isModalActive && !editLock.isLocked) host.onRedoRequested()
        }
        binding.btnCompare.setOnTouchListener { _, event ->
            if (isModalActive) return@setOnTouchListener true
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    statusSlot.setComparing(true)
                    host.onCompareChanged(true)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    statusSlot.setComparing(false)
                    host.onCompareChanged(false)
                }
            }
            false
        }
        binding.baseLookToggle.onLookSelected = { baseLook ->
            if (!isModalActive && !editLock.isLocked) host.onBaseLookSelected(baseLook)
        }
        binding.btnDone.setOnClickListener {
            if (!isModalActive && !editLock.isLocked) host.onSaveAndFinishRequested()
        }
        binding.btnExport.setOnClickListener {
            if (!isModalActive && !editLock.isLocked && !isExporting) host.onExportRequested()
        }
    }

    private fun installTopBarTouchTargets() {
        installTouchTarget(binding.btnDoneSlot, binding.btnDone)
        installTouchTarget(binding.btnUndoSlot, binding.btnUndo)
        installTouchTarget(binding.btnRedoSlot, binding.btnRedo)
        installTouchTarget(binding.btnExportSlot, binding.btnExport)
        installTouchTarget(binding.btnCompareSlot, binding.btnCompare)
    }

    private fun installTouchTarget(slot: View, target: View) {
        val fallbackSize = dpToPx(EditorWorkspaceLayoutCalculator.TOP_BAR_HEIGHT_DP)
        slot.touchDelegate = TouchDelegate(Rect(0, 0, fallbackSize, fallbackSize), target)
        val listener = View.OnLayoutChangeListener { view, left, top, right, bottom, _, _, _, _ ->
            val width = right - left
            val height = bottom - top
            if (width > 0 && height > 0) {
                view.touchDelegate = TouchDelegate(Rect(0, 0, width, height), target)
            }
        }
        slot.addOnLayoutChangeListener(listener)
        touchTargetListeners += slot to listener
    }

    private fun bindRail() {
        railItems.forEach { (group, view) ->
            view.setOnClickListener {
                if (isModalActive) return@setOnClickListener
                if (selectedGroup == group) {
                    toggleDrawer()
                } else {
                    selectCategory(group)
                    setDrawerExpanded(true)
                }
            }
        }
    }

    private fun bindDrawerCloseControl() {
        binding.btnDrawerClose.setOnClickListener {
            if (!isModalActive) closeDrawer()
        }
    }

    private fun installScrollRestoreObservers() {
        binding.drawerScroll.addOnLayoutChangeListener(scrollRestoreListener)
        binding.drawerContent.addOnLayoutChangeListener(scrollRestoreListener)
    }

    private fun currentKey(): EditorPanelKey = EditorPanelKey(selectedGroup, selectedTool)

    private fun rememberCurrentScroll() {
        if (deferredScrollRestore) return
        scrollPositions[currentKey()] = binding.drawerScroll.scrollY
    }

    private fun restoreScrollForCurrentSelection() {
        pendingScrollY = (scrollPositions[currentKey()] ?: 0).coerceAtLeast(0)
        binding.drawerContent.requestLayout()
    }

    private fun applyPendingScrollAfterLayout() {
        val pending = pendingScrollY ?: return
        val scroll = binding.drawerScroll
        val content = binding.drawerContent
        if (scroll.width <= 0 || scroll.height <= 0) return
        if (content.width <= 0 || content.height <= 0) return
        val maxScroll = (content.height - scroll.height).coerceAtLeast(0)
        scroll.scrollTo(0, pending.coerceIn(0, maxScroll))
        pendingScrollY = null
        deferredScrollRestore = false
    }

    private fun updateRailSelection() {
        val context = binding.root.context
        val selectedIconTint = ColorStateList.valueOf(
            ContextCompat.getColor(context, R.color.editor_accent_blue)
        )
        val unselectedIconTint = ColorStateList.valueOf(
            ContextCompat.getColor(context, R.color.editor_text_secondary)
        )
        val selectedTextColor = ContextCompat.getColor(context, R.color.editor_text_primary)
        val unselectedTextColor = ContextCompat.getColor(context, R.color.editor_text_muted)
        railItems.forEach { (group, view) ->
            val selected = group == selectedGroup
            view.isSelected = selected
            val row = view as? ViewGroup ?: return@forEach
            val icon = row.getChildAt(0) as? ImageView ?: return@forEach
            val label = row.getChildAt(1) as? TextView ?: return@forEach
            icon.imageTintList = if (selected) selectedIconTint else unselectedIconTint
            label.setTextColor(if (selected) selectedTextColor else unselectedTextColor)
            label.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        }
        updateDrawerTitle()
    }

    private fun updateDrawerTitle() {
        binding.drawerCategoryTitle.setText(groupLabelRes(selectedGroup))
    }

    private fun groupLabelRes(group: EditorGroup): Int = when (group) {
        EditorGroup.PRESET -> R.string.editor_tab_preset
        EditorGroup.GEOMETRY -> R.string.editor_tab_geometry
        EditorGroup.TONE -> R.string.editor_tab_tone
        EditorGroup.COLOR -> R.string.editor_tab_color
        EditorGroup.DETAIL -> R.string.editor_tab_detail
        EditorGroup.PORTRAIT -> R.string.editor_tab_portrait
        EditorGroup.AI -> R.string.editor_tab_ai
    }

    private fun updateRailDots() {
        railDots.forEach { (group, dot) ->
            dot.visibility =
                if (categoryModifiedStates[group] == true) View.VISIBLE else View.GONE
        }
    }

    private fun refreshFromView(viewWidthPx: Int, viewHeightPx: Int) {
        val metrics = binding.root.resources.displayMetrics
        val density = density()
        val widthPx = viewWidthPx.takeIf { it > 0 } ?: metrics.widthPixels
        val heightPx = viewHeightPx.takeIf { it > 0 } ?: metrics.heightPixels
        updateWindowMetrics(
            windowWidthDp = widthPx / density,
            windowHeightDp = heightPx / density,
            insets = insetsPx.toDp(density)
        )
    }

    private fun recomputeLayout() {
        if (released || !hasWindowMetrics) return
        if (isModalActive) {
            pendingLayoutWhileModal = true
            return
        }
        val computed = EditorWorkspaceLayoutCalculator.calculate(
            windowWidthDp = windowWidthDp,
            windowHeightDp = windowHeightDp,
            insets = insetsDp,
            drawerExpanded = isDrawerExpanded
        )
        if (computed == currentLayout) return
        val preserveScroll = currentLayout != null && isDrawerExpanded &&
            pendingScrollY == null && !deferredScrollRestore
        if (preserveScroll) {
            val actual = binding.drawerScroll.scrollY.coerceAtLeast(0)
            scrollPositions[currentKey()] = actual
            pendingScrollY = actual
        }
        val previousCanvasRect = canvasRectPx
        val nextCanvasRect = computeCanvasRectPx(computed)
        val rectChanged = nextCanvasRect != previousCanvasRect
        // Stage 1: cancel in-flight gestures before any final size is applied.
        if (rectChanged) {
            host.onCanvasRectChangeStarted(previousCanvasRect, nextCanvasRect)
        }
        // Stage 2: apply the final rail/drawer/canvas sizes once and read the new canvas rect.
        currentLayout = computed
        applyLayoutToViews(computed)
        canvasRectPx = nextCanvasRect
        host.applyWorkspaceLayout(computed)
        if (rectChanged) {
            // Stage 3: update CanvasTransform and GL viewport/letterbox/preview geometry.
            val nextTransform = resizeTransform(previousCanvasRect, nextCanvasRect)
            canvasTransform = nextTransform
            if (!nextCanvasRect.isEmpty) lastNonEmptyCanvasRect = nextCanvasRect
            host.applyCanvasRect(nextCanvasRect)
            host.applyCanvasTransform(nextTransform)
            // Stage 4: update all four overlays' layout rect, canvasRect, projection and transform.
            applyCanvasGeometryToOverlays(nextCanvasRect, nextTransform)
            // Stage 5: request one redraw only after every surface/overlay state is aligned.
            host.requestCanvasRedraw()
        }
        if (preserveScroll) {
            binding.drawerContent.requestLayout()
        }
    }

    private fun computeCanvasRectPx(layout: EditorWorkspaceLayout): CanvasRect {
        val density = density()
        fun px(valueDp: Float): Int = Math.round(valueDp * density)
        val left = px(layout.canvasRect.x)
        val top = px(layout.canvasRect.y)
        val width = if (layout.canvasVisible) px(layout.canvasRect.width) else 0
        val height = px(layout.canvasRect.height)
        return if (layout.canvasVisible && width > 0) {
            CanvasRect(left.toFloat(), top.toFloat(), width.toFloat(), height.toFloat())
        } else {
            CanvasRect(left.toFloat(), top.toFloat(), 0f, height.toFloat())
        }
    }

    private fun resizeTransform(
        previousCanvasRect: CanvasRect,
        nextCanvasRect: CanvasRect
    ): CanvasTransform {
        if (nextCanvasRect.isEmpty) return canvasTransform
        val reference = if (previousCanvasRect.isEmpty) {
            lastNonEmptyCanvasRect
        } else {
            previousCanvasRect
        }
        if (reference == null || reference.isEmpty) return canvasTransform.clamped()
        return canvasTransform.resized(
            oldCanvasRect = reference,
            newCanvasRect = nextCanvasRect,
            imageAspect = host.previewImageAspect()
        )
    }

    private fun applyLayoutToViews(layout: EditorWorkspaceLayout) {
        val density = density()
        fun px(valueDp: Float): Int = Math.round(valueDp * density)

        setBounds(
            binding.editorTopBarBackground,
            0,
            0,
            px(windowWidthDp),
            px(layout.topBarRect.bottom)
        )
        setBounds(
            binding.editorTopBar,
            px(layout.topBarRect.x),
            px(layout.topBarRect.y),
            px(layout.topBarRect.width),
            px(layout.topBarRect.height)
        )
        val canvasLeft = px(layout.canvasRect.x)
        val canvasTop = px(layout.canvasRect.y)
        val canvasWidth = if (layout.canvasVisible) px(layout.canvasRect.width) else 0
        val canvasHeight = px(layout.canvasRect.height)
        setBounds(
            binding.canvasContainer,
            canvasLeft,
            canvasTop,
            canvasWidth,
            canvasHeight
        )
        setBounds(
            binding.bottomPanel,
            px(layout.drawerRect.x),
            px(layout.drawerRect.y),
            px(layout.drawerRect.width),
            px(layout.drawerRect.height)
        )
        setBounds(
            binding.categoryRail,
            px(layout.railRect.x),
            px(layout.railRect.y),
            px(layout.railRect.width),
            px(layout.railRect.height)
        )
        binding.canvasContainer.visibility =
            if (layout.canvasVisible) View.VISIBLE else View.GONE
        binding.bottomPanel.visibility =
            if (layout.drawerVisible && layout.drawerWidth > 0f) View.VISIBLE else View.GONE
        binding.categoryRail.visibility =
            if (layout.railVisible && layout.railWidth > 0f) View.VISIBLE else View.GONE
        val headerVisible = layout.drawerVisible && layout.drawerWidth > 0f
        drawerHeaderVisible = headerVisible
        binding.drawerHeader.visibility = if (headerVisible) View.VISIBLE else View.GONE
        binding.drawerCloseRow.visibility = if (headerVisible) View.VISIBLE else View.GONE
        updateAiInferenceChrome()
    }

    /**
     * Gives all four tool overlays the exact same canvas rectangle and transform as the GL surface.
     *
     * In the single-window drawer state the rectangle has zero width, which disables projection and
     * touch dispatch until the canvas state returns.
     */
    private fun applyCanvasGeometryToOverlays(
        canvasRect: CanvasRect,
        transform: CanvasTransform
    ) {
        binding.cropOverlayView.applyCanvasGeometry(canvasRect, transform)
        binding.liquifyBrushOverlayView.applyCanvasGeometry(canvasRect, transform)
        binding.bodyGuideOverlayView.applyCanvasGeometry(canvasRect, transform)
        binding.inpaintBrushOverlayView.applyCanvasGeometry(canvasRect, transform)
    }

    private fun applyEditLockState(locked: Boolean) {
        applyOverlayEditLock(locked)
        if (locked) {
            lockTopBarViews()
            refreshEditLockViews()
        } else {
            unlockLockedViews()
        }
        host.onEditLockChanged(locked)
    }

    private fun applyOverlayEditLock(locked: Boolean) {
        binding.cropOverlayView.editLocked = locked
        binding.liquifyBrushOverlayView.editLocked = locked
        binding.bodyGuideOverlayView.editLocked = locked
        binding.inpaintBrushOverlayView.editLocked = locked
    }

    private fun applyExportVisualState(exporting: Boolean) {
        val icon = if (exporting) {
            null
        } else {
            ContextCompat.getDrawable(binding.btnExport.context, R.drawable.ic_editor_export_24)
        }
        binding.btnExport.setImageDrawable(icon)
        binding.btnExportSpinner.visibility = if (exporting) View.VISIBLE else View.GONE
        binding.btnExport.isEnabled = !exporting
    }

    private fun topBarLockViews(): List<View> = listOf(
        binding.btnUndo,
        binding.btnRedo,
        binding.btnDone,
        binding.btnExport,
        binding.baseLookToggle
    )

    private fun lockTopBarViews() {
        topBarLockViews().forEach { view ->
            if (!lockedTopBarViews.containsKey(view)) {
                lockedTopBarViews[view] = view.isEnabled to view.alpha
            }
            view.isEnabled = false
            view.alpha = DISABLED_ALPHA
        }
        lockInteractiveControls(binding.baseLookToggle)
    }

    private fun lockInteractiveControls(root: View) {
        if (isLockableControl(root)) {
            if (!lockedControls.containsKey(root)) lockedControls[root] = root.isEnabled
            root.isEnabled = false
        }
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                lockInteractiveControls(root.getChildAt(index))
            }
        }
    }

    private fun isLockableControl(view: View): Boolean {
        when (view) {
            is DialSeekBar, is SeekBar, is CompoundButton, is EditText,
            is CurveCanvasView -> return true
        }
        return view.isClickable || view.isLongClickable
    }

    private fun unlockLockedViews() {
        lockedControls.forEach { (view, enabled) -> view.isEnabled = enabled }
        lockedControls.clear()
        lockedTopBarViews.forEach { (view, state) ->
            view.isEnabled = state.first
            view.alpha = state.second
        }
        lockedTopBarViews.clear()
    }

    private fun density(): Float =
        binding.root.resources.displayMetrics.density.takeIf { it > 0f && it.isFinite() } ?: 1f

    private fun setBounds(view: View, xPx: Int, yPx: Int, widthPx: Int, heightPx: Int) {
        val existing = view.layoutParams
        val params = existing as? FrameLayout.LayoutParams
            ?: FrameLayout.LayoutParams(widthPx, heightPx)
        val gravity = Gravity.TOP or Gravity.LEFT
        val unchanged = existing is FrameLayout.LayoutParams &&
            params.width == widthPx &&
            params.height == heightPx &&
            params.leftMargin == xPx &&
            params.topMargin == yPx &&
            params.gravity == gravity
        if (unchanged) return
        params.width = widthPx
        params.height = heightPx
        params.leftMargin = xPx
        params.topMargin = yPx
        params.gravity = gravity
        if (existing !== params) {
            view.layoutParams = params
        } else {
            view.requestLayout()
        }
    }

    private fun handleModalWillShow(kind: EditorModalKind, trigger: View?) {
        if (released) return
        // Same safe cancellation semantics as second-finger preemption / resize: handles stop at
        // their last applied value, uncommitted liquify/inpaint strokes roll back, and a held
        // compare restores After without touching EditGraph, undo, drawer, selection or scroll.
        binding.cropOverlayView.cancelActiveGesture()
        binding.liquifyBrushOverlayView.cancelActiveGesture()
        binding.bodyGuideOverlayView.cancelActiveGesture()
        binding.inpaintBrushOverlayView.cancelActiveGesture()
        statusSlot.setComparing(false)
        host.onCompareChanged(false)
        binding.root.findFocus()?.clearFocus()
        binding.editorModalScrim.visibility = View.VISIBLE
        binding.editorModalScrim.requestFocus()
    }

    private fun handleModalDismissed(kind: EditorModalKind, trigger: View?) {
        if (released) return
        binding.editorModalScrim.visibility = View.GONE
        val anchor = EditorModalFocusAnchors.resolve(binding, trigger)
        if (anchor != null && anchor !== binding.root) {
            EditorModalFocusAnchors.focusAnchor(binding, anchor)
            // A real dialog window can still own window focus while its dismissal is pending;
            // retry after that turn unless a new modal or activity destruction took over.
            pendingFocusAnchor = anchor
            binding.root.removeCallbacks(focusRestoreRunnable)
            binding.root.post(focusRestoreRunnable)
        }
        if (pendingLayoutWhileModal) {
            pendingLayoutWhileModal = false
            recomputeLayout()
        }
    }

    private fun dpToPx(valueDp: Float): Int = Math.round(valueDp * density())

    internal companion object {
        private const val DISABLED_ALPHA = 0.4f

        /**
         * Extracts safe workspace insets in pixels from [insets].
         *
         * Only visible [WindowInsetsCompat.Type.systemBars] and hardware
         * [WindowInsetsCompat.Type.displayCutout] are applied so hidden immersive system bars do
         * not leak `mandatorySystemGestures().top` as empty chrome above the top bar.
         */
        internal fun extractWorkspaceInsetsPx(insets: WindowInsetsCompat): EditorWorkspaceInsets {
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            return EditorWorkspaceInsets(
                left = safe.left.toFloat(),
                top = safe.top.toFloat(),
                right = safe.right.toFloat(),
                bottom = safe.bottom.toFloat()
            )
        }
    }
}
