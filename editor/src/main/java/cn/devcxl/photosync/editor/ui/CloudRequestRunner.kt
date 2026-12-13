package cn.devcxl.photosync.editor.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import timber.log.Timber

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.cloud.CloudJobStage

/**
 * The serial + job + progress shell every cloud request path shares.
 *
 * ## Why one helper
 * The main edit, the optional relight and the Ark split each carried the same three pieces: a
 * monotonically increasing serial that makes a dialog callback or a late provider completion inert,
 * one owned [Job] that the newest request and [cancelJob] tear down, and a `showProgress`/`execute`/
 * `hideProgress` wrapper that maps an unexpected throw to the caller's own failure value. Keeping
 * three copies meant a cancel could be honoured by one path and miss the other, so a sheet confirmed
 * after the user cancelled could still send or commit.
 *
 * ## Rules
 * - [begin] is the only way to make a token current, and it does so in three ordered steps: it
 *   invalidates every outstanding token, then cancels the previous job, then issues the new serial.
 *   The invalidate step is what makes the claim hold: a cancelled job resumes its own `finally`
 *   blocks (and a provider completion may observe the serial from there) *inside* `cancel()`, so
 *   without it that completion would still see itself as current.
 * - [run] never touches the graph or the outcome mapping; it only guards, wraps and reports.
 * - A `CancellationException` is rethrown, never converted into a failure: cancelling is not a
 *   provider error and must stay observable to the caller's coroutine machinery.
 * - A progress report is fired into [scope] and never awaited, and it is dropped once the token is
 *   stale: a completion must not be delayed by, or outlive, the bar it moves.
 *
 * @param scope Scope the requests run in; must be the editor's lifecycle scope.
 * @param dispatcher Dispatcher for [updateProgress]; the progress bar is a view.
 * @param showProgress Shows the shared progress bar at the initial percent.
 * @param updateProgress Moves the progress bar and its label.
 * @param hideProgress Hides the shared progress bar.
 */
internal class CloudRequestRunner(
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    private val showProgress: (labelRes: Int, initialPercent: Int) -> Unit,
    private val updateProgress: (labelRes: Int, percent: Int) -> Unit,
    private val hideProgress: () -> Unit
) {

    private var job: Job? = null
    private var serial: Long = 0L
    private var active: Long? = null

    /**
     * Starts a new serial, making every token handed out before it stale.
     *
     * The old token is invalidated **before** the old job is cancelled and before the new serial
     * exists, so code that runs from the cancellation itself sees a stale token, never itself.
     *
     * @return The token the new request must present to [run].
     */
    fun begin(): Long {
        active = null
        job?.cancel()
        serial += 1
        active = serial
        return serial
    }

    /** Makes every outstanding token stale without touching the running job. */
    fun invalidate() {
        active = null
    }

    /** True while [token] is still the newest serial and nothing invalidated it. */
    fun isCurrent(token: Long): Boolean = active == token

    /** True while a job owned by this runner is still running. */
    fun isRunning(): Boolean = job?.isActive == true

    /** Cancels the owned job without touching the serial. */
    fun cancelJob() {
        job?.cancel()
    }

    /** Launches work that is not a request (frame snapshots, a confirmation sheet) under the job. */
    fun launch(block: suspend CoroutineScope.() -> Unit) {
        job = scope.launch(block = block)
    }

    /**
     * Runs one request under [token] with the shared progress and failure handling.
     *
     * @param token Serial the caller obtained from [begin].
     * @param progressRes Label of the shared progress bar.
     * @param logLabel Timber message used when the request throws.
     * @param onFailure Builds the caller's failure value from the thrown `Throwable`.
     * @param block The request; it reports provider stages through the supplied callback.
     * @return `block`'s value, [onFailure]'s value when it threw, or `null` when [token] was already
     *   stale and no progress was shown. Callers must not report anything for `null`.
     */
    suspend fun <T> run(
        token: Long,
        progressRes: Int,
        logLabel: String,
        onFailure: (Throwable) -> T,
        block: suspend (reportStage: (CloudJobStage) -> Unit) -> T
    ): T? {
        if (!isCurrent(token)) return null
        showProgress(progressRes, INITIAL_PERCENT)
        return try {
            // Nothing awaits the progress updates: they report from a provider thread and must never
            // hold up the result, only disappear once the request is no longer the current one.
            block { stage ->
                scope.launch(dispatcher) {
                    if (isCurrent(token)) {
                        updateProgress(cloudStageLabel(stage), cloudStagePercent(stage))
                    }
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            Timber.e(error, logLabel)
            onFailure(error)
        } finally {
            hideProgress()
        }
    }

    private companion object {
        /** Percent the bar starts at while the request is still being prepared. */
        const val INITIAL_PERCENT = 0
    }
}

/** Localized progress label of one provider stage, shared by every cloud request path. */
internal fun cloudStageLabel(stage: CloudJobStage): Int = when (stage) {
    CloudJobStage.SUBMITTING -> R.string.editor_cloud_progress_submitting
    CloudJobStage.QUEUED, CloudJobStage.RUNNING -> R.string.editor_cloud_progress_generating
    CloudJobStage.DOWNLOADING -> R.string.editor_cloud_progress_downloading
}

/** Progress percent of one provider stage, shared by every cloud request path. */
internal fun cloudStagePercent(stage: CloudJobStage): Int = when (stage) {
    CloudJobStage.SUBMITTING -> 15
    CloudJobStage.QUEUED -> 30
    CloudJobStage.RUNNING -> 55
    CloudJobStage.DOWNLOADING -> 85
}
