package cn.devcxl.photosync.ptp.manager

import java.util.Locale

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink
import cn.devcxl.photosync.ptp.protocol.PtpException

/**
 * Operations that act on an already-connected session: host shutter and delete-on-camera.
 *
 * Split from the controller so that class stays about connection lifecycle (ADR 0001) while
 * these stay about per-session actions. The session is resolved through [sessionProvider]
 * on every call, so a disconnection between the UI request and the operation lands on
 * "not connected" instead of a stale handle.
 */
internal class CameraSessionActions(
    private val sessionProvider: suspend () -> CameraSession?,
    private val ioDispatcher: CoroutineDispatcher,
    private val diagnosticSink: PtpDiagnosticSink,
) {
    /**
     * Triggers one still capture on the connected camera.
     *
     * A session without remote capture support (everything except Sony PC Remote today)
     * returns false without talking to the camera.
     */
    suspend fun remoteCapture(): Boolean = withContext(ioDispatcher) {
        val session = sessionProvider() ?: return@withContext false
        if (!session.supportsRemoteCapture) {
            return@withContext false
        }
        try {
            val captured = session.remoteCapture()
            diagnosticSink.record(
                tag = "sync",
                event = "remote_capture",
                fields = mapOf("result" to if (captured) "sent" else "rejected")
            )
            captured
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Remote capture failed")
            diagnosticSink.record(
                tag = "sync",
                event = "remote_capture",
                fields = mapOf("result" to "failed"),
                error = e
            )
            false
        }
    }

    /**
     * Deletes one photo from the camera's storage.
     *
     * Runs the checks the standard ties to a successful delete before sending anything, so
     * the caller gets a specific reason instead of one generic failure.
     *
     * @param objectHandle The PTP handle recorded when the photo was imported.
     */
    suspend fun deleteOnCamera(objectHandle: Int): CameraDeleteResult = withContext(ioDispatcher) {
        val handleHex = "0x%08x".format(Locale.US, objectHandle)
        val session = sessionProvider()
            ?: return@withContext CameraDeleteResult.NotConnected.also {
                recordDeleteOutcome(handleHex, "not_connected")
            }
        if (!session.supportsObjectDeletion) {
            recordDeleteOutcome(handleHex, "not_supported")
            return@withContext CameraDeleteResult.NotSupported
        }
        try {
            val objectInfo = session.objectSnapshot(objectHandle)
                ?: return@withContext CameraDeleteResult.NotFound.also {
                    recordDeleteOutcome(handleHex, "not_found")
                }
            if (objectInfo.isFolder) {
                recordDeleteOutcome(handleHex, "folder")
                // Would take every photo in the folder with it; the app never imports one.
                return@withContext CameraDeleteResult.Failed("association_object")
            }
            if (objectInfo.isProtected) {
                recordDeleteOutcome(handleHex, "protected")
                return@withContext CameraDeleteResult.Protected
            }
            if (!session.storageAcceptsWrites(objectInfo.storageId)) {
                recordDeleteOutcome(handleHex, "read_only")
                return@withContext CameraDeleteResult.ReadOnly
            }
            cameraDeleteResultOf(session.deleteObject(objectHandle))
        } catch (e: CancellationException) {
            throw e
        } catch (e: PtpException) {
            recordDeleteOutcome(handleHex, "failed", e)
            Timber.w(e, "deleteOnCamera failed for handle %s", objectHandle)
            CameraDeleteResult.Failed(e.message)
        } catch (e: Exception) {
            recordDeleteOutcome(handleHex, "failed", e)
            Timber.e(e, "deleteOnCamera unexpected failure for handle %s", objectHandle)
            CameraDeleteResult.Failed(e.message)
        }
    }

    private fun recordDeleteOutcome(handleHex: String, result: String, error: Throwable? = null) {
        diagnosticSink.record("sync", "delete_camera", mapOf("handle" to handleHex, "result" to result), error)
    }
}
