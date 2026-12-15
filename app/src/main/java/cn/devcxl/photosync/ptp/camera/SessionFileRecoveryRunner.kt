package cn.devcxl.photosync.ptp.camera

import java.io.File

import kotlinx.coroutines.CancellationException
import timber.log.Timber

import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink

/**
 * Finishes complete files left in the session-only journal by an earlier unstable-device
 * session.
 *
 * This is deliberately not a ledger reconciliation:
 * - it never reads the current camera ledger and never records an imported key there;
 * - it never selects work by an old `SyncDevice` key or a handle; the session-only namespace
 *   contains neither, and the only proof is the local file's recorded size + SHA-256;
 * - a `COMMITTED` row means the photo transaction already landed, so only the row is removed;
 * - a `FILE_READY` row is ingested through the same atomic marker transaction, then removed;
 * - a missing file, missing/changed digest or failed ingest keeps the row and the file.
 *
 * A different device cannot be "claimed": nothing here decides that the current camera owns
 * the object; it only completes a local import whose bytes were already journaled.
 */
internal class SessionFileRecoveryRunner(
    private val journal: CameraImportJournal,
    private val ingest: CameraPhotoIngest,
    private val publisher: CameraFilePublisher = CameraFilePublisher(),
    private val diagnosticSink: PtpDiagnosticSink = PtpDiagnosticSink.NoOp,
) {
    suspend fun recover(): Int {
        val jobs = try {
            journal.jobsWithDevicePrefix(SESSION_ONLY_JOB_DEVICE_PREFIX)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Reading the session-only import journal failed")
            return 0
        }
        var recovered = 0
        for (job in jobs) {
            // Transient captures have their own recovery/ownership rules; never consume
            // them through the camera-file repair path.
            if (job.isTransientTask()) continue
            try {
                when (job.state) {
                    CameraImportJobState.COMMITTED -> {
                        // The photo row + success marker already committed; only the local
                        // task row is left.
                        journal.remove(job.jobKey)
                        recovered += 1
                    }
                    CameraImportJobState.FILE_READY -> {
                        val file = job.photoPath?.let(::File)
                        if (file == null || !file.isFile) {
                            diagnosticSink.record(
                                "sync",
                                "session_recovery_file_missing",
                                mapOf("state" to job.state.name),
                            )
                            continue
                        }
                        if (!publisher.matches(file, job.publishBytes, job.publishDigest)) {
                            // No proof that these bytes are the journaled object; retain both.
                            diagnosticSink.record(
                                "sync",
                                "session_recovery_unverified",
                                mapOf("state" to job.state.name),
                            )
                            continue
                        }
                        val ingested = ingest.ingestTagged(file, job.key.descriptor, job.mediaKind) { photoId ->
                            journal.markCommitted(job.jobKey, photoId)
                        }
                        if (ingested) {
                            journal.remove(job.jobKey)
                            recovered += 1
                        } else {
                            diagnosticSink.record(
                                "sync",
                                "session_recovery_ingest_failed",
                                mapOf("state" to job.state.name),
                            )
                        }
                    }
                    // Not a complete local file yet. Leave the row and every byte untouched.
                    CameraImportJobState.PENDING,
                    CameraImportJobState.PUBLISHING,
                    CameraImportJobState.UNKNOWN,
                    -> diagnosticSink.record(
                        "sync",
                        "session_recovery_retained",
                        mapOf("state" to job.state.name),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Recovering a session-only import failed")
                diagnosticSink.record(
                    "sync",
                    "session_recovery_failed",
                    mapOf("state" to job.state.name, "type" to e.javaClass.simpleName),
                )
            }
        }
        return recovered
    }
}
