package cn.devcxl.photosync.editor.ui

/**
 * Central non-modal gate that locks every operation which could mutate the
 * [cn.devcxl.photosync.editor.domain.EditGraph] while a long-running export is in progress.
 *
 * The lock itself is pure state; the workspace controller, panel binders, canvas overlays, history
 * coordinator host and [cn.devcxl.photosync.editor.domain.EditorUndoController] each consult the
 * same instance. It never renders a scrim or modal and never blocks browsing, zoom/pan, compare or
 * drawer navigation.
 */
class EditorEditLock {
    /** True while edits must be rejected; defaults to unlocked. */
    var isLocked: Boolean = false
        private set

    private val listeners = mutableListOf<(Boolean) -> Unit>()

    /**
     * Registers a listener invoked with the new state whenever the lock changes.
     *
     * @param listener Called synchronously on the state change.
     */
    fun addListener(listener: (Boolean) -> Unit) {
        listeners += listener
    }

    /**
     * Updates the lock state and notifies listeners on an actual transition.
     *
     * @param locked True to reject edits, false to restore normal editing.
     */
    fun setLocked(locked: Boolean) {
        if (isLocked == locked) return
        isLocked = locked
        listeners.toList().forEach { it(locked) }
    }

    /** Returns true when editing is currently allowed. */
    fun allowsEdits(): Boolean = !isLocked
}
