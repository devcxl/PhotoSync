package cn.devcxl.photosync.editor.ui.panels

import android.view.View

import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.domain.CurveOps
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditParameterKey
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.HslOps
import cn.devcxl.photosync.editor.domain.SplitToningOps
import cn.devcxl.photosync.editor.ui.widgets.CurveEditorView
import cn.devcxl.photosync.editor.ui.widgets.HslPanelView
import cn.devcxl.photosync.editor.ui.widgets.SplitToningPanelView

/**
 * Binds the three Tier-1 Pass B2 color panels (`CurveEditorView`, `HslPanelView` and
 * `SplitToningPanelView`) to [EditorUndoController] so [EditorPanelController] stays concise.
 */
internal class ColorPanelsBinder(
    binding: ActivityEditorBinding,
    undoController: EditorUndoController,
    onEdited: (EditGraph, EditParameterKey) -> Unit,
    onCommitted: (EditGraph, EditParameterKey) -> Unit,
    isEditLocked: () -> Boolean = { false }
) {

    private val panels = binding.colorPanels
    private val dispatcher = PanelEditDispatcher(undoController, onEdited, onCommitted, isEditLocked)

    init {
        panels.curveEditorView.listener = object : CurveEditorView.Listener {
            override fun onCurveChanged(curve: CurveOps) =
                dispatcher.pushChange(EditParameterKey.COLOR_CURVE) {
                    it.copy(color = it.color.copy(curve = curve))
                }

            override fun onStopTrackingTouch() = dispatcher.commitRelease(EditParameterKey.COLOR_CURVE)
        }
        panels.hslPanelView.listener = object : HslPanelView.Listener {
            override fun onHslChanged(hsl: HslOps) =
                dispatcher.pushChange(EditParameterKey.COLOR_HSL) {
                    it.copy(color = it.color.copy(hsl = hsl))
                }

            override fun onStopTrackingTouch() = dispatcher.commitRelease(EditParameterKey.COLOR_HSL)
        }
        panels.splitToningPanelView.listener = object : SplitToningPanelView.Listener {
            override fun onSplitToningChanged(split: SplitToningOps) =
                dispatcher.pushChange(EditParameterKey.COLOR_SPLIT_TONING) {
                    it.copy(color = it.color.copy(split = split))
                }

            override fun onStopTrackingTouch() =
                dispatcher.commitRelease(EditParameterKey.COLOR_SPLIT_TONING)
        }
    }

    /** Shows the color panel matching [style] and hides the rest. */
    fun showFor(style: EditorControlStyle?) {
        val showCurve = style == EditorControlStyle.CURVE
        val showHsl = style == EditorControlStyle.HSL
        val showSplit = style == EditorControlStyle.SPLIT_TONING
        panels.colorPanelsRoot.visibility =
            if (showCurve || showHsl || showSplit) View.VISIBLE else View.GONE
        panels.curveEditorView.visibility = if (showCurve) View.VISIBLE else View.GONE
        panels.hslPanelView.visibility = if (showHsl) View.VISIBLE else View.GONE
        panels.splitToningPanelView.visibility = if (showSplit) View.VISIBLE else View.GONE
    }

    /** Syncs the three panels with [graph]. */
    fun refresh(graph: EditGraph) {
        panels.curveEditorView.setCurveOps(graph.color.curve)
        panels.hslPanelView.setHslOps(graph.color.hsl)
        panels.splitToningPanelView.setSplitToningOps(graph.color.split)
    }
}
