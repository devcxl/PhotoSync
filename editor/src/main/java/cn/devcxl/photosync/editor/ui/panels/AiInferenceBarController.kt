package cn.devcxl.photosync.editor.ui.panels

/**
 * Drives the non-blocking AI inference bar docked at the top of the editor drawer header.
 *
 * Every [show] creates a distinct run id. Progress, label, cancel, completion, failure and dismiss
 * callbacks must carry that id so late callbacks from a cancelled or superseded run can never write
 * to, close or replace the currently active run. A failure can also be raised without a run id
 * after a cancellation when no run is active (for example a new attempt that fails before its bar
 * starts); that creates its own visible failure state. Failures remain visible with a dismiss
 * action and no residual progress until the user closes them or a new run starts.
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
    @Volatile
    var isVisible: Boolean = false
        private set

    /** True when the bar currently shows a failure with a dismiss action. */
    @Volatile
    var isFailed: Boolean = false
        private set

    /** Last progress written to the host, in `0..100`. */
    @Volatile
    var progress: Int = 0
        private set

    /** True after the user cancelled the active run and before the next [show]. */
    @Volatile
    var isCancelRequested: Boolean = false
        private set

    /** Identifier of the run currently owning the bar, or `null` when hidden. */
    @Volatile
    var activeRunId: Long? = null
        private set

    /** True while an inference run is in progress. */
    val isRunning: Boolean
        get() = isVisible && !isFailed

    private val lock = Any()

    private var lastIssuedRunId = 0L
    private var latestRunId = 0L
    private var cancelledRunId: Long? = null
    private var closedRunId: Long? = null
    private var activeCancelHandler: (() -> Unit)? = null

    /** Optional run-id-aware fallback invoked when the cancelled run registered no handler. */
    internal var onRunCancelRequested: ((Long) -> Unit)? = null

    /** Test seam observed after capturing a cancellation and before invoking its bound handler. */
    internal var beforeCancelDispatchHook: (() -> Unit)? = null

    /** Lock shared with atomic commit sections so run invalidation cannot interleave. */
    internal val runStateLock: Any
        get() = lock

    /** Runs [block] while holding the run-state lock; used for atomic commit/rollback guards. */
    internal fun <T> withRunStateLock(block: () -> T): T = synchronized(lock, block)

    /** True when [runId] is still the latest, neither cancelled nor explicitly closed run. */
    fun isRunCurrent(runId: Long): Boolean = synchronized(lock) { accepts(runId) }

    /**
     * Atomically verifies [runId] is still current and returns `true` as the commit linearization
     * point for a short final side effect (model promotion/probe); no lock is held afterwards.
     */
    fun commitRunIfCurrent(runId: Long): Boolean = synchronized(lock) {
        accepts(runId) && isVisible && !isFailed
    }

    /**
     * Binds [handler] to [runId] so cancelling this run only cancels its own task and cannot
     * affect a newer run that starts before the handler executes.
     */
    fun setCancelHandler(runId: Long, handler: () -> Unit) {
        synchronized(lock) {
            if (runId == activeRunId && accepts(runId)) {
                activeCancelHandler = handler
            }
        }
    }

    /** True while a run currently owns the bar, either running or showing a failure. */
    fun hasActiveRun(): Boolean = synchronized(lock) { isVisible && activeRunId != null }

    /**
     * Shows the bar for a new inference run and returns its run id.
     *
     * The id must be passed to every later callback of that run.
     */
    fun show(label: CharSequence, initialProgress: Int = 0): Long {
        return synchronized(lock) {
            val runId = ++lastIssuedRunId
            latestRunId = runId
            cancelledRunId = null
            closedRunId = null
            activeRunId = runId
            activeCancelHandler = null
            isCancelRequested = false
            isFailed = false
            isVisible = true
            progress = clamp(initialProgress)
            host.setFailed(false)
            host.setLabel(label)
            host.setProgress(progress)
            host.setVisible(true)
            runId
        }
    }

    /** Moves the progress bar; updates while hidden, failed or for a stale run are ignored. */
    fun updateProgress(runId: Long, percent: Int) {
        synchronized(lock) {
            if (!accepts(runId) || !isRunning) return
            progress = clamp(percent)
            host.setProgress(progress)
        }
    }

    /** Moves the progress of the active run; kept for callers without an explicit run id. */
    fun updateProgress(percent: Int) {
        synchronized(lock) {
            val runId = activeRunId ?: return
            updateProgress(runId, percent)
        }
    }

    /** Replaces the label of the running inference; ignored when stale, hidden or failed. */
    fun updateLabel(runId: Long, label: CharSequence) {
        synchronized(lock) {
            if (!accepts(runId) || !isRunning) return
            host.setLabel(label)
        }
    }

    /** Replaces the label of the active run; kept for callers without an explicit run id. */
    fun updateLabel(label: CharSequence) {
        synchronized(lock) {
            val runId = activeRunId ?: return
            updateLabel(runId, label)
        }
    }

    /**
     * Hides the bar for the completed [runId] without cancelling.
     *
     * Stale run ids are ignored so an old task cannot close the new run. A failed state is left for
     * the user to dismiss rather than being cleared by a late completion callback.
     */
    fun dismiss(runId: Long) {
        synchronized(lock) {
            if (!accepts(runId) || !isVisible || isFailed) return
            closeVisible()
        }
    }

    /** Hides the current bar without cancelling and ignores any later callback of that run. */
    fun dismiss() {
        synchronized(lock) {
            if (!isVisible) return
            closedRunId = activeRunId ?: latestRunId
            closeVisible()
        }
    }

    /**
     * Shows the failure state for [runId].
     *
     * A callback from a cancelled or superseded run is ignored.
     */
    fun fail(runId: Long, label: CharSequence) {
        synchronized(lock) {
            if (!accepts(runId)) return
            showFailureFor(runId, label)
        }
    }

    /**
     * Shows a failure not tied to an existing active run, for example a fresh attempt that failed
     * before starting its bar. When another run is active this untracked failure is ignored so an
     * old caller (such as a stale blend OOM) cannot replace the current bar/rail; when no run is
     * active it creates its own visible failure state.
     */
    fun fail(label: CharSequence) {
        synchronized(lock) {
            if (isVisible && activeRunId != null) return
            val runId = ++lastIssuedRunId
            latestRunId = runId
            cancelledRunId = null
            closedRunId = null
            activeCancelHandler = null
            isCancelRequested = false
            showFailureFor(runId, label)
        }
    }

    /** Routes the bar action button: cancel while running, dismiss while failed. */
    fun onActionClicked() {
        val cancellation = synchronized(lock) {
            if (!isVisible) return
            if (isFailed) {
                closedRunId = activeRunId ?: latestRunId
                closeVisible()
                null
            } else {
                captureCancellationLocked()
            }
        } ?: return
        dispatchCancellation(cancellation)
    }

    /** Cancels the running inference exactly once and hides the bar immediately. */
    fun cancel() {
        val cancellation = synchronized(lock) {
            captureCancellationLocked() ?: return
        }
        dispatchCancellation(cancellation)
    }

    /** Atomically consumes the active run's cancel slot; repeated callers observe no run. */
    private fun captureCancellationLocked(): Pair<(() -> Unit)?, Long>? {
        val runId = activeRunId ?: return null
        if (!isRunning || isCancelRequested) return null
        val handler = activeCancelHandler
        activeCancelHandler = null
        isCancelRequested = true
        cancelledRunId = runId
        closeVisible()
        return handler to runId
    }

    private fun dispatchCancellation(cancellation: Pair<(() -> Unit)?, Long>) {
        beforeCancelDispatchHook?.invoke()
        val (handler, runId) = cancellation
        when {
            handler != null -> handler.invoke()
            onRunCancelRequested != null -> onRunCancelRequested?.invoke(runId)
            else -> onCancelRequested()
        }
    }

    private fun accepts(runId: Long): Boolean =
        runId != 0L &&
            runId == latestRunId &&
            runId != cancelledRunId &&
            runId != closedRunId

    private fun showFailureFor(runId: Long, label: CharSequence) {
        activeCancelHandler = null
        activeRunId = runId
        isVisible = true
        isFailed = true
        progress = 0
        host.setFailed(true)
        host.setProgress(0)
        host.setLabel(label)
        host.setVisible(true)
    }

    private fun closeVisible() {
        activeCancelHandler = null
        activeRunId = null
        isVisible = false
        isFailed = false
        progress = 0
        host.setVisible(false)
        host.setProgress(0)
        host.setFailed(false)
    }

    /** True when [token] still identifies the visible, non-failed run. */
    fun isCurrent(token: Long): Boolean = synchronized(lock) {
        accepts(token) && isVisible && !isFailed
    }

    /** Moves progress only while [token] owns the visible run. */
    fun updateProgressIfCurrent(token: Long, percent: Int): Boolean = synchronized(lock) {
        if (!isCurrent(token)) return false
        updateProgress(token, percent)
        true
    }

    /** Replaces the label only while [token] owns the visible run. */
    fun updateLabelIfCurrent(token: Long, label: CharSequence): Boolean = synchronized(lock) {
        if (!isCurrent(token)) return false
        updateLabel(token, label)
        true
    }

    /** Hides the bar only while [token] still owns the visible run. */
    fun dismissIfCurrent(token: Long): Boolean = synchronized(lock) {
        if (!accepts(token) || !isVisible || isFailed) return false
        closeVisible()
        true
    }

    private fun clamp(percent: Int): Int = percent.coerceIn(0, 100)
}
