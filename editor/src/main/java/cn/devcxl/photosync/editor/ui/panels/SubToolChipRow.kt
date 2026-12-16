package cn.devcxl.photosync.editor.ui.panels

import android.annotation.SuppressLint
import android.content.Context
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.TextView

import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.ui.gesture.EditorTool

/**
 * Builds and repaints the tier-2 sub-tool chip row: one chip per [EditorToolSpec], a single tap
 * selects the tool and a double tap resets only that tool's parameters.
 */
internal class SubToolChipRow(
    private val context: Context,
    private val binding: ActivityEditorBinding,
    private val onSelected: (EditorToolSpec) -> Unit,
    private val onResetRequested: (EditorToolSpec) -> Unit
) {

    private val density = context.resources.displayMetrics.density
    private val chipViews = mutableMapOf<EditorTool, TextView>()
    private var lastSelectedTool: EditorTool? = null
    private var pendingSelectedTool: EditorTool? = null

    /** True while the selected chip still waits for its layout pass before being scrolled. */
    internal val hasPendingSelectedScroll: Boolean
        get() = pendingSelectedTool != null

    init {
        val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            applyPendingSelectedVisible(fromLayout = true)
        }
        binding.subToolChipScroll.addOnLayoutChangeListener(layoutListener)
        binding.subToolChipContainer.addOnLayoutChangeListener(layoutListener)
    }

    /** Rebuilds the row for [tools]. */
    fun build(tools: List<EditorToolSpec>) {
        binding.subToolChipContainer.removeAllViews()
        chipViews.clear()
        lastSelectedTool = null
        pendingSelectedTool = null
        tools.forEach { spec ->
            val chip = PanelChipFactory.create(
                context = context,
                labelRes = spec.labelRes,
                heightPx = (CHIP_HEIGHT_DP * density).toInt(),
                textSizeSp = 12.0f,
                paddingPx = (CHIP_PADDING_DP * density).toInt()
            )
            chip.setOnTouchListener(createTouchListener(spec))
            chipViews[spec.tool] = chip
            binding.subToolChipContainer.addView(chip)
        }
    }

    /** Repaints every chip for [graph], highlighting [currentTool]. */
    fun refresh(graph: EditGraph, currentTool: EditorTool) {
        chipViews.forEach { (tool, view) ->
            val spec = EditorToolCatalog.specFor(tool) ?: return@forEach
            view.setText(if (spec.isModified(graph)) spec.modifiedLabelRes else spec.labelRes)
            val selected = tool == currentTool
            PanelChipFactory.applySelection(context, view, selected)
            view.alpha = if (selected) 1.0f else 0.75f
        }
        if (currentTool != lastSelectedTool && chipViews.containsKey(currentTool)) {
            lastSelectedTool = currentTool
            pendingSelectedTool = currentTool
            scheduleEnsureSelectedVisible()
        }
    }

    private fun scheduleEnsureSelectedVisible() {
        val tool = pendingSelectedTool ?: return
        applyPendingSelectedVisible(fromLayout = false)
        if (pendingSelectedTool == tool) {
            binding.subToolChipScroll.post {
                if (pendingSelectedTool == tool) {
                    applyPendingSelectedVisible(fromLayout = false)
                }
            }
        }
    }

    private fun applyPendingSelectedVisible(fromLayout: Boolean) {
        val tool = pendingSelectedTool ?: return
        val chip = chipViews[tool] ?: run {
            pendingSelectedTool = null
            return
        }
        val scroll: HorizontalScrollView = binding.subToolChipScroll
        if (scroll.width <= 0 || scroll.height <= 0 || chip.width <= 0 || chip.height <= 0) return
        if (!fromLayout && (scroll.isLayoutRequested || chip.isLayoutRequested)) return
        val viewport = scroll.width - scroll.paddingLeft - scroll.paddingRight
        if (viewport <= 0 || chip.width <= 0) return
        val target = when {
            chip.left < scroll.scrollX -> chip.left
            chip.right > scroll.scrollX + viewport -> chip.right - viewport
            else -> scroll.scrollX
        }
        pendingSelectedTool = null
        if (target != scroll.scrollX) scroll.scrollTo(target.coerceAtLeast(0), 0)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createTouchListener(spec: EditorToolSpec): View.OnTouchListener {
        var longPressHandled = false
        val detector = GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean {
                    longPressHandled = false
                    return true
                }

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    if (!longPressHandled) onSelected(spec)
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (!longPressHandled) onResetRequested(spec)
                    return true
                }

                override fun onLongPress(e: MotionEvent) {
                    if (longPressHandled) return
                    longPressHandled = true
                    onResetRequested(spec)
                }
            }
        )
        return View.OnTouchListener { view, event ->
            detector.onTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_UP) view.performClick()
            true
        }
    }

    private companion object {
        private const val CHIP_HEIGHT_DP = 30.0f
        private const val CHIP_PADDING_DP = 13.0f
    }
}
