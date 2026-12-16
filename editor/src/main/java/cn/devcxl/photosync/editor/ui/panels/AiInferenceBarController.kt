package cn.devcxl.photosync.editor.ui.panels

/**
 * Drives the non-blocking AI inference bar docked at the top of the editor bottom drawer.
 *
 * The controller owns the visible/progress/cancelled state and talks to the view through [Host], so
 * the progress and cancel contract is unit-testable without inflating the editor layout. Cancelling
 * hides the bar first and then invokes [onCancelRequested] once; the host coroutine sits behind that
 * callback and is cancelled there.
 */
internal class AiInferenceBarController(
    private val host: Host,
    private val onCancelRequested: () -> Unit
) {

    /** The view operations the bar needs. */
    interface Host {
        /** Shows or hides the whole inference bar. */
        fun setVisible(visible: Boolean)

        /** Replaces the model/progress label. */
        fun setLabel(label: CharSequence)

        /** Moves the determinate progress bar, in `0..100`. */
        fun setProgress(percent: Int)
    }

    /** True while the bar is shown. */
    var isVisible: Boolean = false
        private set

    /** Last progress written to the host, in `0..100`. */
    var progress: Int = 0
        private set

    /** True after the user cancelled the current run and before the next [show]. */
    var isCancelRequested: Boolean = false
        private set

    /** Monotonic identifier of the most recent [show] call for ownership-aware dismissal. */
    private var currentRunToken: Long = 0L

    /**
     * Shows the bar for a new inference run and resets the cancel state.
     *
     * @return A token identifying this run; pass it to [dismissIfCurrent] so a superseded task
     *   cannot hide another task's progress.
     */
    fun show(label: CharSequence, initialProgress: Int = 0): Long {
        isCancelRequested = false
        currentRunToken++
        progress = clamp(initialProgress)
        host.setLabel(label)
        host.setProgress(progress)
        host.setVisible(true)
        isVisible = true
        return currentRunToken
    }

    /** Moves the progress bar; updates while hidden are ignored so a stale run cannot revive it. */
    fun updateProgress(percent: Int) {
        if (!isVisible) return
        progress = clamp(percent)
        host.setProgress(progress)
    }

    /** Replaces the label of the running inference; ignored while hidden. */
    fun updateLabel(label: CharSequence) {
        if (!isVisible) return
        host.setLabel(label)
    }

    /** True when [token] still identifies the visible run. */
    fun isCurrent(token: Long): Boolean = isVisible && token == currentRunToken

    /**
     * Moves the progress bar only while [token] still owns the visible run.
     *
     * A late update from a superseded tool cannot overwrite a newer run's progress.
     *
     * @return True when the progress was applied.
     */
    fun updateProgressIfCurrent(token: Long, percent: Int): Boolean {
        if (!isCurrent(token)) return false
        progress = clamp(percent)
        host.setProgress(progress)
        return true
    }

    /**
     * Replaces the label only while [token] still owns the visible run.
     *
     * @return True when the label was applied.
     */
    fun updateLabelIfCurrent(token: Long, label: CharSequence): Boolean {
        if (!isCurrent(token)) return false
        host.setLabel(label)
        return true
    }

    /** Hides the bar without cancelling, for a run that finished or failed. */
    fun dismiss() {
        if (!isVisible) return
        isVisible = false
        host.setVisible(false)
    }

    /**
     * Hides the bar only when [token] still identifies the latest [show] call.
     *
     * A different AI task that took over the shared bar increments the token, so late cleanup from
     * the superseded task returns false and leaves the new task's progress visible.
     *
     * @return True when this call dismissed the owned bar; false when hidden or owned by another.
     */
    fun dismissIfCurrent(token: Long): Boolean {
        if (!isCurrent(token)) return false
        dismiss()
        return true
    }

    /** Cancels the running inference exactly once and hides the bar immediately. */
    fun cancel() {
        if (!isVisible || isCancelRequested) return
        isCancelRequested = true
        dismiss()
        onCancelRequested()
    }

    private fun clamp(percent: Int): Int = percent.coerceIn(0, 100)
}
