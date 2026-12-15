package cn.devcxl.photosync.ptp.camera

import java.io.File

import kotlinx.coroutines.CancellationException
import timber.log.Timber

import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink

/**
 * Finishes import jobs left behind by a previous session.
 *
 * - `COMMITTED`: the photo row and marker are durable; only the identity record may be missing,
 *   so it is written here. The file is never touched.
 * - `PUBLISHING`: [CameraPublishResolver] verifies the target or republishes the staged file,
 *   then the file is registered normally.
 * - `FILE_READY`: the task is registered only when the file still matches the recorded size and
 *   digest. Missing evidence, a truncated/replaced file or a failed ingest keeps the task and
 *   the file untouched.
 * - `PENDING`: nothing committed. Only the partial file is deleted; it is never registered.
 * - `UNKNOWN`: a state this build does not understand; the row and every file are left alone.
 *
 * Returns the keys that were completed, so the loop's first poll does not download them again.
 * Runs only when the records can be written safely; failures keep the job for the next
 * connection. Diagnostics never carry raw exception messages.
 */
internal class CameraImportRecoveryRunner(
    private val journal: CameraImportJournal,
    private val records: SessionSyncRecords,
    private val ingest: CameraPhotoIngest,
    private val publisher: CameraFilePublisher = CameraFilePublisher(),
    private val diagnosticSink: PtpDiagnosticSink = PtpDiagnosticSink.NoOp,
) {
    private val publishResolver = CameraPublishResolver(journal, publisher)
    private val registrar = CameraImportRegistrar(journal, records, ingest, diagnosticSink = diagnosticSink)

    suspend fun recover(writable: Boolean): Set<SyncRecordKey> {
        if (!writable) return emptySet()
        val jobs = try {
            journal.jobs(records.deviceKey)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Reading the import journal failed")
            return emptySet()
        }
        val recovered = mutableSetOf<SyncRecordKey>()
        for (job in jobs) {
            if (job.isTransientTask()) {
                // The transient runner owns this namespace. This runner must never delete a
                // transient PENDING or write a transient task into the camera ledger.
                continue
            }
            try {
                val completed = when (job.state) {
                    CameraImportJobState.COMMITTED -> registrar.recordLedger(job, pending = null, enumeration = null)
                    CameraImportJobState.PUBLISHING -> recoverPublishing(job)
                    CameraImportJobState.FILE_READY -> recoverFile(job)
                    CameraImportJobState.PENDING -> {
                        job.partialPath?.let { File(it).delete() }
                        journal.remove(job.jobKey)
                        false
                    }
                    CameraImportJobState.UNKNOWN -> {
                        // A future/unknown state is not ours to clean up or register.
                        diagnosticSink.record(
                            "sync",
                            "import_recovery_unknown_state",
                            mapOf("state" to job.state.name),
                        )
                        false
                    }
                }
                if (completed) recovered += job.key
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Recovering an import job failed")
                diagnosticSink.record(
                    tag = "sync",
                    event = "import_recovery_failed",
                    fields = mapOf(
                        "state" to job.state.name,
                        "type" to e.javaClass.simpleName,
                    ),
                )
            }
        }
        return recovered
    }

    private suspend fun recoverPublishing(job: CameraImportJob): Boolean {
        val directory = job.photoPath?.let { File(it).parentFile }
            ?: job.partialPath?.let { File(it).parentFile?.parentFile }
        val file = publishResolver.resolve(job, directory) ?: return false
        return recoverFile(job.copy(state = CameraImportJobState.FILE_READY, photoPath = file.absolutePath))
    }

    /** @return true only when the file was registered and the ledger entry landed */
    private suspend fun recoverFile(job: CameraImportJob): Boolean {
        val file = job.photoPath?.let(::File)
        if (file == null || !file.exists()) {
            // Nothing complete on disk; do not resurrect or delete anything else.
            journal.remove(job.jobKey)
            return false
        }
        if (!publisher.matches(file, job.publishBytes, job.publishDigest)) {
            // Missing digest or changed bytes: the task and the file stay for a later look.
            diagnosticSink.record(
                "sync",
                "import_recovery_unverified",
                mapOf("state" to job.state.name),
            )
            return false
        }
        return registrar.register(job, file, pending = null, enumeration = null).recorded
    }
}
