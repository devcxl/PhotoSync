package cn.devcxl.photosync.editor.ui.panels

/**
 * Drives the non-blocking AI inference bar docked at the top of the editor drawer header.
 *
 * The controller owns the hidden/running/failed state, the progress value and the cancel-once
 * contract, and talks to the view and rail indicator through [Host], so the behavior is
 * unit-testable without inflating the editor layout. Cancelling hides the bar first and invokes
 * [onCancelRequested] once; failures keep the bar visible with a dismiss action and no residual
 * progress until the user closes it or a new run starts.
 */
internal class AiInferenceBarController(
    private val host: Host,
    private val onCancelRequested: () -> Unit
) {

    /**
     * View operations the bar and its collapsed-drawer rail indicator need.
     */
    interface Host {
        /** Shows or hides the whole inference bar. */
        fun setVisible(visible: Boolean)

        /** Replaces the model/stage or failure label. */
        fun setLabel(label: CharSequence)

        /** Moves the determinate progress bar, in `0..100`. */
        fun setProgress(percent: Int)

        /**
         * Switches the bar action between cancel (running) and dismiss (failed), and hides the
         * progress bar while a failure is shown. Hosts that only track progress may ignore it.
         */
        fun setFailed(failed: Boolean) {}
    }

    /** True while the bar is shown, either running or failed. */
    var isVisible: Boolean = false
        private set

    /** True when the bar currently shows a failure with a dismiss action. */
    var isFailed: Boolean = false
        private set

    /** Last progress written to the host, in `0..100`. */
    var progress: Int = 0
        private set

    /** True after the user cancelled the current run and before the next [show]. */
    var isCancelRequested: Boolean = false
        private set

    /** True while an inference run is in progress. */
    val isRunning: Boolean
        get() = isVisible && !isFailed

    /** Shows the bar for a new inference run and resets the cancel/failure state. */
    fun show(label: CharSequence, initialProgress: Int = 0) {
        isCancelRequested = false
        isFailed = false
        isVisible = true
        progress = clamp(initialProgress)
        host.setFailed(false)
        host.setLabel(label)
        host.setProgress(progress)
        host.setVisible(true)
    }

    /** Moves the progress bar; updates while hidden or failed are ignored. */
    fun updateProgress(percent: Int) {
        if (!isRunning) return
        progress = clamp(percent)
        host.setProgress(progress)
    }

    /** Replaces the label of the running inference; ignored while hidden or failed. */
    fun updateLabel(label: CharSequence) {
        if (!isRunning) return
        host.setLabel(label)
    }

    /** Hides the bar without cancelling, for a run that finished or was explicitly closed. */
    fun dismiss() {
        if (!isVisible) return
        isVisible = false
        isFailed = false
        progress = 0
        host.setVisible(false)
        host.setProgress(0)
        host.setFailed(false)
    }

    /**
     * Shows the failure state for the current run.
     *
     * Late failures reported after the user already cancelled the same run are ignored so the bar
     * and rail state stay cleared.
     */
    fun fail(label: CharSequence) {
        if (isCancelRequested) return
        isVisible = true
        isFailed = true
        progress = 0
        host.setFailed(true)
        host.setProgress(0)
        host.setLabel(label)
        host.setVisible(true)
    }

    /** Routes the bar action button: cancel while running, dismiss while failed. */
    fun onActionClicked() {
        if (!isVisible) return
        if (isFailed) {
            dismiss()
        } else {
            cancel()
        }
    }

    /** Cancels the running inference exactly once and hides the bar immediately. */
    fun cancel() {
        if (!isRunning || isCancelRequested) return
        isCancelRequested = true
        dismiss()
        onCancelRequested()
    }

    private fun clamp(percent: Int): Int = percent.coerceIn(0, 100)
}
