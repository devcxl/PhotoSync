package cn.devcxl.photosync.editor.ui.workspace

import android.annotation.SuppressLint
import android.view.MotionEvent

import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.ui.gesture.EditorGroup
import cn.devcxl.photosync.editor.ui.gesture.EditorTool
import cn.devcxl.photosync.editor.ui.panels.EditorToolCatalog

/**
 * High-level workspace coordinator and test seam for the landscape editor.
 *
 * It owns the layout budget state (safe content rectangle, breakpoints, drawer expansion) and the
 * navigation/chrome state (selected category, sub-tool and top bar actions), computing pure
 * [EditorWorkspaceLayout] budgets and forwarding every external dependency through the narrow
 * [EditorWorkspaceHost]. It never configures GL, starts MediaPipe/ONNX inference or touches the
 * edit store, so a Robolectric test can inflate the real landscape layout and bind a fake host.
 *
 * @param binding Inflated editor layout binding owned by the activity (or a test).
 * @param host Narrow host implementation receiving layout and interaction callbacks.
 */
class EditorWorkspaceController(
    private val binding: ActivityEditorBinding,
    private val host: EditorWorkspaceHost
) {

    /** Currently selected category; defaults to tone on first entry. */
    var selectedGroup: EditorGroup = EditorGroup.TONE
        private set

    /** Currently selected sub-tool; defaults to exposure on first entry. */
    var selectedTool: EditorTool = EditorTool.EXPOSURE
        private set

    /** Whether the parameter drawer is expanded; collapsed by default. */
    var isDrawerExpanded: Boolean = false
        private set

    /** Latest computed layout budget, or `null` before the first window measurement. */
    var currentLayout: EditorWorkspaceLayout? = null
        private set

    private var windowWidthDp = 0f
    private var windowHeightDp = 0f
    private var insetsDp = EditorWorkspaceInsets.None
    private var hasWindowMetrics = false
    private var insetsPx = EditorWorkspaceInsets.None
    private var lastViewWidthPx = -1
    private var lastViewHeightPx = -1
    private var bound = false

    /**
     * Attaches window/layout observation and top bar interaction binding.
     *
     * Calling this more than once is a no-op. The initial budget is calculated immediately from
     * the root view's current size (or display metrics before first layout) and window insets.
     */
    fun bind() {
        if (bound) return
        bound = true
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.mandatorySystemGestures()
            )
            insetsPx = EditorWorkspaceInsets(
                left = safe.left.toFloat(),
                top = safe.top.toFloat(),
                right = safe.right.toFloat(),
                bottom = safe.bottom.toFloat()
            )
            lastViewWidthPx = -1
            lastViewHeightPx = -1
            refreshFromView(view.width, view.height)
            insets
        }
        binding.root.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            val widthPx = right - left
            val heightPx = bottom - top
            if (widthPx != lastViewWidthPx || heightPx != lastViewHeightPx) {
                lastViewWidthPx = widthPx
                lastViewHeightPx = heightPx
                refreshFromView(widthPx, heightPx)
            }
        }
        bindTopBarChrome()
        refreshFromView(binding.root.width, binding.root.height)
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
        this.windowWidthDp = windowWidthDp
        this.windowHeightDp = windowHeightDp
        insetsDp = insets
        hasWindowMetrics = true
        recomputeLayout()
    }

    /**
     * Selects a category and its default sub-tool, then forwards the choice to [host].
     *
     * @param group Category to select.
     */
    fun selectCategory(group: EditorGroup) {
        selectedGroup = group
        val defaultTool = EditorToolCatalog.defaultToolFor(group)
        if (defaultTool != EditorTool.NONE) selectedTool = defaultTool
        host.onCategorySelected(group, selectedTool)
    }

    /**
     * Selects a sub-tool and keeps the selected category in sync with it.
     *
     * @param tool Sub-tool to select; unknown tools are ignored.
     */
    fun selectTool(tool: EditorTool) {
        val spec = EditorToolCatalog.specFor(tool) ?: return
        selectedGroup = spec.group
        selectedTool = tool
        host.onToolSelected(tool)
    }

    /**
     * Mirrors the legacy panel's selection into the workspace state without emitting a host
     * navigation callback, avoiding a panel -> activity -> controller -> panel loop.
     *
     * @param group Current panel category.
     * @param tool Current panel sub-tool.
     */
    fun syncPanelSelection(group: EditorGroup, tool: EditorTool) {
        selectedGroup = group
        selectedTool = tool
    }

    /** Toggles the parameter drawer and recomputes the budget. */
    fun toggleDrawer() = setDrawerExpanded(!isDrawerExpanded)

    /**
     * Sets the parameter drawer expansion, recomputes the budget and forwards the state change.
     *
     * @param expanded True to open the drawer, false to collapse it to zero width.
     */
    fun setDrawerExpanded(expanded: Boolean) {
        if (isDrawerExpanded == expanded) return
        isDrawerExpanded = expanded
        recomputeLayout()
        host.onDrawerExpandedChanged(expanded)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun bindTopBarChrome() {
        binding.btnUndo.setOnClickListener { host.onUndoRequested() }
        binding.btnRedo.setOnClickListener { host.onRedoRequested() }
        binding.btnCompare.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> host.onCompareChanged(true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> host.onCompareChanged(false)
            }
            false
        }
        binding.baseLookToggle.onLookSelected = host::onBaseLookSelected
        binding.btnDone.setOnClickListener { host.onSaveAndFinishRequested() }
        binding.btnExport.setOnClickListener { host.onExportRequested() }
    }

    private fun refreshFromView(viewWidthPx: Int, viewHeightPx: Int) {
        val metrics = binding.root.resources.displayMetrics
        val density = metrics.density.takeIf { it > 0f && it.isFinite() } ?: 1f
        val widthPx = viewWidthPx.takeIf { it > 0 } ?: metrics.widthPixels
        val heightPx = viewHeightPx.takeIf { it > 0 } ?: metrics.heightPixels
        updateWindowMetrics(
            windowWidthDp = widthPx / density,
            windowHeightDp = heightPx / density,
            insets = insetsPx.toDp(density)
        )
    }

    private fun recomputeLayout() {
        if (!hasWindowMetrics) return
        val computed = EditorWorkspaceLayoutCalculator.calculate(
            windowWidthDp = windowWidthDp,
            windowHeightDp = windowHeightDp,
            insets = insetsDp,
            drawerExpanded = isDrawerExpanded
        )
        if (computed == currentLayout) return
        currentLayout = computed
        host.applyWorkspaceLayout(computed)
    }
}
