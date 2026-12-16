package cn.devcxl.photosync.editor.ui.workspace

import cn.devcxl.photosync.editor.ui.panels.EditorPanelController

/**
 * Defers graph-dependent panel sub-selection restoration until the persisted EditGraph is loaded.
 *
 * Process recreation restores the navigation shell immediately (rail selection, selected tool,
 * drawer expansion and remembered scroll offsets), while the panel sub-selections stay pending.
 * Sky delete confirmations match the loaded graph signature and manual RAW ISO expansion state is
 * reconciled against the loaded graph, so applying them before the graph arrives would lose the
 * restored state. [onGraphLoaded] consumes the pending state exactly once after the graph has
 * been adopted by the undo controller and aligns the panel with it.
 *
 * @param workspaceController Workspace controller owning navigation and scroll state.
 * @param panel Drawer controller owning panel sub-selections.
 */
internal class EditorPendingNavigationRestore(
    private val workspaceController: EditorWorkspaceController,
    private val panel: EditorPanelController
) {

    private var pending: EditorSavedNavigationState? = null

    /** True while a valid snapshot is waiting for the graph-loaded callback. */
    val hasPendingState: Boolean
        get() = pending != null

    /**
     * Restores the navigation shell now and keeps the panel sub-selection restore pending.
     *
     * @param state Validated snapshot from [EditorStateStore.restore].
     * @return True when the shell was applied and the panel restore is pending.
     */
    fun restoreShell(state: EditorSavedNavigationState): Boolean {
        if (!workspaceController.restoreNavigationShell(state)) return false
        panel.restoreSelectionShell(state.group, state.tool)
        pending = state
        return true
    }

    /**
     * Consumes the pending snapshot after the persisted EditGraph has been adopted.
     *
     * Imports the saved sub-selections, restores the saved category/tool against the loaded graph
     * and queues the saved scroll offset for the following layout. Subsequent calls are no-ops.
     *
     * @return True when a pending snapshot was consumed.
     */
    fun onGraphLoaded(): Boolean {
        val state = pending ?: return false
        pending = null
        panel.importSubSelections(state.panelSubSelections)
        panel.restoreSelection(state.group, state.tool)
        workspaceController.resumeRestoredNavigationScroll()
        return true
    }

    /** Drops a pending restore when the editor is destroyed or the source failed to load. */
    fun cancel() {
        pending = null
    }
}
