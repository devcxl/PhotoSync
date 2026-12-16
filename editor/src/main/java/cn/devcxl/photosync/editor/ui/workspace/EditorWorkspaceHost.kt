package cn.devcxl.photosync.editor.ui.workspace

import java.io.InputStream

import cn.devcxl.photosync.editor.domain.BaseLook
import cn.devcxl.photosync.editor.render.CanvasRect
import cn.devcxl.photosync.editor.ui.gesture.EditorGroup
import cn.devcxl.photosync.editor.ui.gesture.EditorTool

/**
 * Narrow host surface that isolates [EditorWorkspaceController] from GL/rendering, panel,
 * export, model and save implementations.
 *
 * Production wires this to the existing editor coordinators in `EditorActivity`; tests inject a
 * recording fake so workspace layout, navigation and chrome behavior can be verified without
 * creating a GL renderer, MediaPipe/ONNX session or database.
 */
interface EditorWorkspaceHost {
    /**
     * Applies a new workspace budget to the renderer, canvas overlays, panels and chrome.
     *
     * @param layout Latest computed layout budget.
     */
    fun applyWorkspaceLayout(layout: EditorWorkspaceLayout)

    /**
     * Publishes the pixel canvas rectangle derived from [EditorWorkspaceLayout.canvasRect].
     *
     * The rectangle keeps its parent/window origin offset and is empty while the canvas is hidden
     * in the single-window drawer state. Hosts can forward it to the GL viewport and gesture/transform
     * continuity (resize continuity is reserved for ticket #76).
     *
     * @param canvasRect Canvas rectangle in pixels.
     */
    fun applyCanvasRect(canvasRect: CanvasRect) {}

    /**
     * Selects a category through workspace navigation (rail/tab chrome).
     *
     * @param group Category to select.
     * @param tool Default sub-tool selected for [group].
     */
    fun onCategorySelected(group: EditorGroup, tool: EditorTool)

    /**
     * Selects a sub-tool inside the current category.
     *
     * @param tool Sub-tool to select.
     */
    fun onToolSelected(tool: EditorTool)

    /**
     * Notifies that the parameter drawer expanded or collapsed.
     *
     * @param expanded True when the drawer is now open.
     */
    fun onDrawerExpandedChanged(expanded: Boolean)

    /** The user tapped Undo. */
    fun onUndoRequested()

    /** The user tapped Redo. */
    fun onRedoRequested()

    /**
     * Press-and-hold compare started or ended.
     *
     * @param comparing True while the original is being shown.
     */
    fun onCompareChanged(comparing: Boolean)

    /**
     * The user picked a RAW `BaseLook` baseline.
     *
     * @param baseLook Selected baseline.
     */
    fun onBaseLookSelected(baseLook: BaseLook)

    /** The user tapped Done: the host owns snapshot/persist/finish semantics. */
    fun onSaveAndFinishRequested()

    /** The user tapped Export: the host owns the bake/export coordinator. */
    fun onExportRequested()

    /**
     * Opens the system document picker for an on-device model import.
     *
     * @param importer Receiver for the selected model stream.
     */
    fun launchModelImport(importer: (InputStream) -> Unit)
}
