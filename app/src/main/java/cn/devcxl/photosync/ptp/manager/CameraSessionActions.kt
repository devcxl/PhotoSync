package cn.devcxl.photosync.ptp.manager

import java.util.Locale

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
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
     * Deletes one photo from the camera's storage using a session resolved at call time.
     *
     * Kept for the old stack and direct callers; the controller binds new-stack deletion to
     * one fixed session and the selected local photo via the fixed-session overload below.
     */
    suspend fun deleteOnCamera(
        objectHandle: Int,
        expected: SyncObjectDescriptor? = null,
        requireMetadataMatch: Boolean = false,
        onDeleted: suspend () -> Boolean = { true },
    ): CameraDeleteResult {
        val session = sessionProvider() ?: return CameraDeleteResult.NotConnected
        return deleteOnCameraOnSession(
            session = session,
            objectHandle = objectHandle,
            expected = expected,
            requireMetadataMatch = requireMetadataMatch,
            onDeleted = { onDeleted() },
        )
    }

    /**
     * Deletes one photo from the camera's storage on exactly [session].
     *
     * Runs every standard check before sending anything. On the new handle stack the
     * expected descriptor is resolved from the verified snapshot (so storage+handle target
     * the right record), local row/file facts are cross-checked, and the immutable snapshot
     * itself is passed to the delete call instead of re-looking up mutable state.
     */
    suspend fun deleteOnCamera(
        session: CameraSession,
        objectHandle: Int,
        expectedProvider: suspend (CameraObjectSnapshot) -> SyncObjectDescriptor? = { null },
        expected: SyncObjectDescriptor? = null,
        requireMetadataMatch: Boolean = false,
        localFileName: String? = null,
        localSizeBytes: Long? = null,
        onDeleted: suspend (SyncObjectDescriptor) -> Boolean = { true },
    ): CameraDeleteResult = withContext(ioDispatcher) {
        val handleHex = "0x%08x".format(Locale.US, objectHandle)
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
            var verifiedExpected: SyncObjectDescriptor? = null
            if (requireMetadataMatch) {
                val resolved = expectedProvider(objectInfo) ?: expected
                val problem = cameraDeleteIdentityProblem(
                    handle = objectHandle,
                    expected = resolved,
                    snapshot = objectInfo,
                    localFileName = localFileName,
                    localSizeBytes = localSizeBytes,
                    requireLocalBinding = true,
                )
                if (problem != null) {
                    recordDeleteOutcome(handleHex, problem)
                    Timber.w("deleteOnCamera identity check refused: %s", problem)
                    return@withContext CameraDeleteResult.Failed(problem)
                }
                verifiedExpected = resolved
            }
            val result = cameraDeleteResultOf(session.deleteObject(objectHandle, objectInfo))
            if (result == CameraDeleteResult.Deleted && requireMetadataMatch) {
                val target = verifiedExpected
                val removed = try {
                    onDeleted(target ?: return@withContext CameraDeleteResult.Failed("metadata_unavailable"))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    recordDeleteOutcome(handleHex, "ledger_update_failed", e)
                    Timber.w(e, "deleteOnCamera ledger update failed after camera delete")
                    return@withContext CameraDeleteResult.Failed("ledger_update_failed")
                }
                if (!removed) {
                    recordDeleteOutcome(handleHex, "ledger_update_failed")
                    return@withContext CameraDeleteResult.Failed("ledger_update_failed")
                }
            }
            result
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

    /** Legacy no-binding path used by [deleteOnCamera]'s provider-based overload. */
    private suspend fun deleteOnCameraOnSession(
        session: CameraSession,
        objectHandle: Int,
        expected: SyncObjectDescriptor?,
        requireMetadataMatch: Boolean,
        onDeleted: suspend () -> Boolean,
    ): CameraDeleteResult = withContext(ioDispatcher) {
        val handleHex = "0x%08x".format(Locale.US, objectHandle)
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
            if (requireMetadataMatch) {
                val problem = cameraDeleteIdentityProblem(objectHandle, expected, objectInfo)
                if (problem != null) {
                    recordDeleteOutcome(handleHex, problem)
                    return@withContext CameraDeleteResult.Failed(problem)
                }
            }
            val result = cameraDeleteResultOf(session.deleteObject(objectHandle, objectInfo))
            if (result == CameraDeleteResult.Deleted) {
                val removed = try {
                    onDeleted()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    recordDeleteOutcome(handleHex, "ledger_update_failed", e)
                    return@withContext CameraDeleteResult.Failed("ledger_update_failed")
                }
                if (!removed) {
                    recordDeleteOutcome(handleHex, "ledger_update_failed")
                    return@withContext CameraDeleteResult.Failed("ledger_update_failed")
                }
            }
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: PtpException) {
            recordDeleteOutcome(handleHex, "failed", e)
            CameraDeleteResult.Failed(e.message)
        } catch (e: Exception) {
            recordDeleteOutcome(handleHex, "failed", e)
            CameraDeleteResult.Failed(e.message)
        }
    }

    private fun recordDeleteOutcome(handleHex: String, result: String, error: Throwable? = null) {
        diagnosticSink.record("sync", "delete_camera", mapOf("handle" to handleHex, "result" to result), error)
    }
}
