package cn.devcxl.photosync.ptp.manager

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import timber.log.Timber

import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink

/**
 * Runs one session's import loop and reports a failure back to the owner.
 *
 * Kept out of [UsbPtpConnectionController] so the controller stays about connection
 * ownership. [isCurrentOwner] and [onFailed] are evaluated at failure time, so a loop that
 * dies after its session was replaced neither records for the new session nor tears it down.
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
        environment: CameraSyncEnvironment,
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
            session.runSync(environment)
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
