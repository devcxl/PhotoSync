package cn.devcxl.photosync.ptp.camera

import java.io.File

import kotlinx.coroutines.CancellationException
import timber.log.Timber

import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncPendingEntry
import cn.devcxl.photosync.data.sync.SyncPendingResolution
import cn.devcxl.photosync.data.sync.SyncRecordEntryKind
import cn.devcxl.photosync.data.sync.ptpHandle
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink

/** What one registration attempt achieved. */
internal data class CameraImportRegistration(
    val ingested: Boolean,
    val recorded: Boolean,
)

/**
 * Registers a complete file through the existing ingest transaction and writes the identity
 * record only after the photo row committed.
 *
 * Shared by the polling importer and the recovery pass, so both follow the same rule: an
 * ingest failure keeps the `FILE_READY` job and the file, and a ledger failure keeps the
 * `COMMITTED` marker (recovery writes the ledger later without downloading again).
 */
internal class CameraImportRegistrar(
    private val journal: CameraImportJournal,
    private val records: SessionSyncRecords,
    private val ingest: CameraPhotoIngest,
    private val recovery: CameraImportRecovery = CameraImportRecovery.None,
    private val diagnosticSink: PtpDiagnosticSink = PtpDiagnosticSink.NoOp,
) {
    suspend fun register(
        job: CameraImportJob,
        file: File,
        pending: SyncPendingEntry?,
        enumeration: CameraEnumeration?,
    ): CameraImportRegistration {
        var capturedPhotoId: Long? = null
        val ingested = try {
            ingest.ingestTagged(file, job.key.descriptor, job.mediaKind) { photoId ->
                capturedPhotoId = photoId
                journal.markCommitted(job.jobKey, photoId)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Committing an imported photo failed")
            false
        }
        if (!ingested) {
            diagnosticSink.record("sync", "incremental_ingest_failed", emptyMap())
            return CameraImportRegistration(ingested = false, recorded = false)
        }
        val recorded = recordLedger(
            job,
            pending,
            enumeration,
            photoId = capturedPhotoId ?: job.photoId,
        )
        return CameraImportRegistration(ingested = true, recorded = recorded)
    }

    /** @return true only when the identity record landed and the journal row was removed */
    suspend fun recordLedger(
        job: CameraImportJob,
        pending: SyncPendingEntry?,
        enumeration: CameraEnumeration?,
        photoId: Long? = job.photoId,
    ): Boolean {
        // A journal row missing complete original metadata may still be registered as a
        // photo, but it must never authorize a later camera delete: drop the photo-ledger
        // association (the descriptor itself remains incomplete as a second guard).
        val deletablePhotoId = photoId?.takeIf { job.key.descriptor.hasCompleteDeleteMetadata() }
        val recorded = try {
            val resolved = if (pending != null) {
                records.resolvePending(
                    listOf(
                        SyncPendingResolution(
                            pending,
                            SyncRecordEntryKind.IMPORTED,
                            deletablePhotoId,
                        ),
                    ),
                    enumeration,
                ).isNotEmpty()
            } else {
                false
            }
            resolved || records.recordImported(listOf(job.key), deletablePhotoId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Recording an imported object failed")
            false
        }
        if (recorded) {
            journal.remove(job.jobKey)
        } else {
            // The journal stays COMMITTED; recovery writes the ledger without re-downloading.
            job.photoPath?.let { path ->
                recovery.onIngestSucceededWithoutRecord(job.key, File(path))
            }
            diagnosticSink.record("sync", "incremental_unrecorded", emptyMap())
        }
        return recorded
    }
}

/** True only when every field required to prove the same camera object at delete time exists. */
internal fun SyncObjectDescriptor.hasCompleteDeleteMetadata(): Boolean {
    val handle = ptpHandle ?: return false
    if (handle == 0 || handle == -1) return false
    return !storageKey.isNullOrBlank() &&
        !folder.isNullOrBlank() &&
        !fileName.isNullOrBlank() &&
        sizeBytes != null && sizeBytes > 0L &&
        modifiedAtEpochSeconds != null && modifiedAtEpochSeconds > 0L &&
        objectFormat != null && objectFormat in 0..0xFFFF
}
