package cn.devcxl.photosync.editor.ui

/**
 * Coalesces preview redraw requests while a canvas resize batch is running.
 *
 * The workspace applies gesture cancellation, final shell sizes, transform/viewport updates and
 * overlay projection updates in one main-thread call stack. Callbacks fired during that window
 * (drag sealing, liquify rollback, compare restore) may request a redraw through this gate; they
 * are suppressed until [endBatchWithSingleRedraw] performs exactly one redraw for the whole
 * resize.
 *
 * @param render Performs the actual surface redraw request.
 */
internal class EditorCanvasRedrawGate(private val render: () -> Unit) {

    private var batchActive: Boolean = false
    private var pendingWhileBatched: Boolean = false

    /** True while a resize batch is suppressing intermediate redraw requests. */
    val isBatching: Boolean
        get() = batchActive

    /**
     * Requests a redraw immediately, or remembers it while a resize batch is active.
     */
    fun request() {
        if (batchActive) {
            pendingWhileBatched = true
        } else {
            render()
        }
    }

    /**
     * Starts a resize batch; intermediate [request] calls are suppressed.
     */
    fun beginBatch() {
        batchActive = true
        pendingWhileBatched = false
    }

    /**
     * Ends the resize batch with exactly one redraw request, coalescing every suppressed call.
     */
    fun endBatchWithSingleRedraw() {
        batchActive = false
        pendingWhileBatched = false
        render()
    }
}
