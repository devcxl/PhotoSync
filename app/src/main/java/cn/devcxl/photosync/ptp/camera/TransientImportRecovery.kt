package cn.devcxl.photosync.ptp.camera

import java.io.File
import java.security.MessageDigest

import kotlinx.coroutines.CancellationException
import timber.log.Timber

import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink

/** Journal descriptors for transient captures use this strong-id namespace, never the camera ledger. */
internal const val TRANSIENT_TASK_PREFIX = "transient:"

internal fun CameraImportJob.isTransientTask(): Boolean =
    key.descriptor.strongId?.startsWith(TRANSIENT_TASK_PREFIX) == true

internal fun transientTaskKey(taskId: String, fileName: String): cn.devcxl.photosync.data.sync.SyncRecordKey =
    cn.devcxl.photosync.data.sync.SyncRecordKey(
        SyncObjectDescriptor(
            storageKey = null,
            strongId = taskId,
            folder = "/",
            fileName = fileName,
            sizeBytes = null,
            modifiedAtEpochSeconds = null,
        ),
    )

/**
 * Completes one durable transient import into the photo library.
 *
 * The journal row (task id, PENDING/PUBLISHING/FILE_READY/COMMITTED, size+digest) is the proof
 * that a staging file belongs to this capture. The writer never uses folder/name or a
 * generation/sequence as identity, never writes the permanent camera ledger and never deletes
 * a camera object. A target that does not match the recorded bytes is left untouched.
 */
internal class TransientImportWriter(
    private val journal: CameraImportJournal,
    private val ingest: CameraPhotoIngest,
    private val publisher: CameraFilePublisher = CameraFilePublisher(),
    private val libraryDirectory: () -> File?,
    private val diagnosticSink: PtpDiagnosticSink = PtpDiagnosticSink.NoOp,
) {
    suspend fun ingestJob(job: CameraImportJob, source: File): Boolean {
        val directory = libraryDirectory() ?: return false
        if (!directory.exists() && !directory.mkdirs()) {
            return false
        }
        if (!source.isFile || source.length() <= 0L) {
            return false
        }
        val sourceDigest = publisher.digest(source) ?: return false
        val recordedBytes = job.publishBytes
        val recordedDigest = job.publishDigest
        if (recordedDigest == null && job.photoPath == source.absolutePath) {
            // A complete target without a recorded digest has no ownership proof.
            diagnosticSink.record("gphoto2", "transient_recovery_evidence_missing", emptyMap())
            return false
        }
        val proofBytes = recordedBytes ?: source.length()
        val proofDigest = recordedDigest ?: sourceDigest
        if (!publisher.matches(source, proofBytes, proofDigest)) {
            // The staging/partial bytes do not match this task's recorded proof.
            diagnosticSink.record("gphoto2", "transient_source_conflict", emptyMap())
            return false
        }
        val target = libraryTarget(directory, job)
            ?: return false
        val targetExisted = target.exists()
        if (targetExisted) {
            if (!publisher.matches(target, proofBytes, proofDigest)) {
                // A same-name foreign/other capture is never overwritten or claimed by path.
                diagnosticSink.record("gphoto2", "transient_target_conflict", emptyMap())
                return false
            }
            // The complete target already exists and matches; keep it as the canonical file.
        } else {
            val reserved = try {
                target.createNewFile()
            } catch (_: Exception) {
                false
            }
            if (!reserved) {
                // A racing writer created the target after our check. Trust only exact proof.
                if (!publisher.matches(target, proofBytes, proofDigest)) {
                    diagnosticSink.record("gphoto2", "transient_target_conflict", emptyMap())
                    return false
                }
            } else {
                try {
                    journal.markPublishing(
                        job.jobKey,
                        target.absolutePath,
                        source.absolutePath,
                        proofBytes,
                        proofDigest,
                    )
                } catch (error: CancellationException) {
                    target.delete()
                    throw error
                } catch (_: Exception) {
                    target.delete()
                    return false
                }
                val published = publisher.publish(source, target) &&
                    publisher.matches(target, proofBytes, proofDigest)
                if (!published) {
                    target.delete()
                    return false
                }
                journal.markFileReady(job.jobKey, target.absolutePath)
            }
        }
        val accepted = try {
            ingest.ingestTagged(
                target,
                SyncObjectDescriptor(
                    storageKey = null,
                    strongId = null,
                    folder = "/",
                    fileName = target.name,
                    sizeBytes = target.length(),
                    modifiedAtEpochSeconds = null,
                ),
                job.mediaKind,
            ) { photoId -> journal.markCommitted(job.jobKey, photoId) }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            false
        }
        if (!accepted) {
            // Keep the complete target and journal so a later recovery can retry without
            // re-downloading; never register an unproven result.
            return false
        }
        journal.remove(job.jobKey)
        job.partialPath?.let { File(it).takeIf(File::exists)?.delete() }
        if (source.absolutePath != target.absolutePath) {
            source.delete()
        }
        return true
    }

    private fun libraryTarget(directory: File, job: CameraImportJob): File? {
        val taskId = job.key.descriptor.strongId
            ?.takeIf { it.startsWith(TRANSIENT_TASK_PREFIX) }
            ?: return null
        val extension = extensionOf(job.key.descriptor.fileName.orEmpty())
        return File(directory, "capture-" + sha256(taskId) + extension)
    }

    private fun extensionOf(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot == fileName.lastIndex) return ""
        val extension = fileName.substring(dot + 1)
        if (extension.length > 8 || extension.any { !it.isLetterOrDigit() }) return ""
        return ".${extension.lowercase()}"
    }

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}

/**
 * Recovers transient jobs after a process/session restart.
 *
 * Only the journal task id + recorded size/digest can prove ownership. PENDING partials are
 * deleted and never registered. FILE_READY/PUBLISHING complete files are re-ingested
 * idempotently. COMMITTED jobs are only cleaned up. Foreign same-name files, missing files and
 * unknown states are left alone. No permanent camera ledger and no camera delete is touched.
 */
internal class TransientImportRecoveryRunner(
    private val journal: CameraImportJournal,
    private val ingest: CameraPhotoIngest,
    private val publisher: CameraFilePublisher = CameraFilePublisher(),
    private val libraryDirectory: () -> File?,
    private val diagnosticSink: PtpDiagnosticSink = PtpDiagnosticSink.NoOp,
) {
    private val writer = TransientImportWriter(
        journal = journal,
        ingest = ingest,
        publisher = publisher,
        libraryDirectory = libraryDirectory,
        diagnosticSink = diagnosticSink,
    )

    suspend fun recover(deviceKey: String) {
        val jobs = try {
            journal.jobs(deviceKey)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Timber.w(error, "Reading the transient import journal failed")
            return
        }
        for (job in jobs) {
            if (!job.isTransientTask()) {
                continue
            }
            try {
                when (job.state) {
                    CameraImportJobState.COMMITTED -> {
                        job.partialPath?.let { File(it).takeIf(File::exists)?.delete() }
                        journal.remove(job.jobKey)
                    }
                    CameraImportJobState.PENDING -> {
                        // A half-written file has no completeness proof. Leave both the file
                        // and the journal row for an explicit decision; never register or
                        // delete it automatically.
                        diagnosticSink.record(
                            "gphoto2",
                            "transient_recovery_incomplete_left",
                            mapOf("state" to job.state.name),
                        )
                    }
                    CameraImportJobState.PUBLISHING,
                    CameraImportJobState.FILE_READY,
                    -> {
                        val source = job.photoPath?.let(::File)
                            ?: job.partialPath?.let(::File)
                        if (source == null || !source.isFile) {
                            // Do not resurrect or delete a file without journal evidence.
                            diagnosticSink.record(
                                "gphoto2",
                                "transient_recovery_evidence_missing",
                                mapOf("state" to job.state.name),
                            )
                            continue
                        }
                        writer.ingestJob(job, source)
                    }
                    CameraImportJobState.UNKNOWN -> {
                        diagnosticSink.record(
                            "gphoto2",
                            "transient_recovery_unknown_state",
                            mapOf("state" to job.state.name),
                        )
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Timber.w(error, "Recovering a transient import failed")
                diagnosticSink.record(
                    "gphoto2",
                    "transient_recovery_failed",
                    mapOf("state" to job.state.name, "type" to error.javaClass.simpleName),
                )
            }
        }
    }
}
