package cn.devcxl.photosync.editor.ui.workspace

import java.io.InputStream

import cn.devcxl.photosync.editor.domain.BaseLook
import cn.devcxl.photosync.editor.render.CanvasRect
import cn.devcxl.photosync.editor.ui.gesture.CanvasTransform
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
     * Returns the width/height ratio of the frame currently rendered by the preview canvas.
     *
     * Used during a canvas resize to preserve the normalized image-space viewport centre. Hosts
     * without a loaded preview can keep the neutral default of `1`.
     */
    fun previewImageAspect(): Float = 1f

    /**
     * Called on the main thread before a canvas resize applies its final sizes.
     *
     * Hosts cancel any in-flight canvas gestures, handle drags, uncommitted liquify/inpaint strokes
     * and long-press compare with the same safety as second-finger preemption, without mutating the
     * edit graph or undo history.
     *
     * @param previousRect Canvas rectangle before the resize.
     * @param nextRect Canvas rectangle that is about to be applied.
     */
    fun onCanvasRectChangeStarted(previousRect: CanvasRect, nextRect: CanvasRect) {}

    /**
     * Publishes the pixel canvas rectangle derived from [EditorWorkspaceLayout.canvasRect].
     *
     * The rectangle keeps its parent/window origin offset and is empty while the canvas is hidden
     * in the single-window drawer state. Hosts forward it to the GL viewport and letterbox.
     *
     * @param canvasRect Canvas rectangle in pixels.
     */
    fun applyCanvasRect(canvasRect: CanvasRect) {}

    /**
     * Applies the resize-adapted canvas transform to the renderer viewport transform.
     *
     * The four overlays are updated separately by the workspace controller with this same
     * transform so Before/After and every handle/brush projection stay aligned.
     *
     * @param transform Transform for the new canvas rectangle.
     */
    fun applyCanvasTransform(transform: CanvasTransform) {}

    /**
     * Requests the single redraw once every canvas/overlay geometry state is aligned.
     */
    fun requestCanvasRedraw() {}

    /**
     * Selects a category through workspace navigation (rail/tab chrome).
     *
     * @param group Category to select.
     * @param tool Default sub-tool selected for [group].
     */
    fun onCategorySelected(group: EditorGroup, tool: EditorTool)

    /**
     * Applies a category/tool selection read back from process-recreation saved state.
     *
     * Production hosts restore the exact sub-tool without treating it as a user tap; the default
     * forwards to [onCategorySelected] for hosts that need no special restore path.
     *
     * @param group Saved category.
     * @param tool Saved sub-tool.
     */
    fun onNavigationStateRestored(group: EditorGroup, tool: EditorTool) =
        onCategorySelected(group, tool)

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
     * The central non-modal edit lock entered or left the export-locked state.
     *
     * Hosts forward this to the panel/gesture coordinators so mutations and canvas edit gestures
     * stay blocked while browsing, zoom/pan, compare and drawer navigation remain available.
     *
     * @param locked True while editing must be rejected.
     */
    fun onEditLockChanged(locked: Boolean) {}

    /**
     * Opens the system document picker for an on-device model import.
     *
     * @param importer Receiver for the selected model stream.
     */
    fun launchModelImport(importer: (InputStream) -> Unit)

    /**
     * Called once when the editor workspace is released for real activity destruction.
     *
     * Hosts reset coordinator-owned chrome that is not part of the workspace layout, such as the
     * Done save spinner. Configuration changes never call this hook.
     */
    fun onEditorDestroyed() {}

    companion object {
        /**
         * Optional replacement for the editor workspace host.
         *
         * Production leaves this `null`, so `EditorActivity` assembles its coordinator-backed host
         * adapter. Tests may install a fake [EditorWorkspaceHost] here and must restore the previous
         * value when finished.
         */
        @Volatile
        var hostOverride: EditorWorkspaceHost? = null
    }
}
