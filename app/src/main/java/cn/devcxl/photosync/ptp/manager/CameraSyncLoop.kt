package cn.devcxl.photosync.ptp.manager

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import timber.log.Timber

import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink

/**
 * Runs one session's preparation and import loop, and reports a failure back to the owner.
 *
 * Everything runs inside the job the controller registered as the session's sync job, so an
 * unplug cancels preparation together with the loop. [environment] builds the loop's
 * environment and is where the controller resolves records and reconciles them against the
 * first enumeration; returning null means "the session is no longer mine", not a failure.
 *
 * [isCurrentOwner] and [onFailed] are evaluated at failure time, so a loop that dies after its
 * session was replaced neither records for the new session nor tears it down. Failures call
 * [onFailed] from inside this job, which is why the owner tears down without cancelling it.
 */
internal class CameraSyncLoop(
    private val diagnosticSink: PtpDiagnosticSink,
    private val isCurrentOwner: suspend (CameraSession, Long) -> Boolean,
    private val onFailed: suspend (CameraSession, Long, Exception) -> Unit,
) {
    fun launch(
        scope: CoroutineScope,
        session: CameraSession,
        claimedEpoch: Long,
        environment: suspend () -> CameraSyncEnvironment?,
        start: CoroutineStart = CoroutineStart.DEFAULT,
    ): Job = scope.launch(start = start) {
        // The camera may have been disconnected between publishing Connected and this job
        // starting; running the loop then would fight the teardown.
        if (!isCurrentOwner(session, claimedEpoch)) {
            Timber.d("Sync loop skipped, camera was released before it started")
            return@launch
        }
        var failure: Exception? = null
        try {
            val prepared = environment() ?: return@launch
            if (!isCurrentOwner(session, claimedEpoch)) {
                Timber.d("Sync loop skipped, camera was released while preparing")
                return@launch
            }
            session.runPreparedSync(prepared)
        } catch (e: CancellationException) {
            Timber.d("Sync loop cancelled")
            throw e
        } catch (e: Exception) {
            failure = e
            Timber.e(e, "Sync loop stopped on an unexpected failure")
        }
        // The session is over either way: a loop that died leaves a camera that looks
        // connected but will never import anything, which is worse than saying so.
        failure?.let {
            diagnosticSink.record(
                tag = "sync",
                event = "sync_loop_failed",
                fields = mapOf("device" to session.deviceId.deviceName),
                error = it
            )
            onFailed(session, claimedEpoch, it)
        }
    }
}
