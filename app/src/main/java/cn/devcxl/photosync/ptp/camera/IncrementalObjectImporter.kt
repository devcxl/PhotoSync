package cn.devcxl.photosync.ptp.camera

import java.io.File
import java.util.Random
import java.util.UUID

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import timber.log.Timber

import cn.devcxl.photosync.data.sync.SyncPendingEntry
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink

/**
 * Takes one candidate object from "seen on the camera" to "registered photo + ledger entry".
 *
 * The journal makes every step durable:
 * 1. `PENDING` while streaming, with the partial path.
 * 2. `PUBLISHING` before anything is moved: the reserved target, the staged source and the
 *    size + SHA-256 of the complete download. A crash here is recoverable because the intent
 *    names the file and proves which bytes belong to this import.
 * 3. `FILE_READY` only after the no-overwrite publish succeeded and the published bytes were
 *    re-verified against the intent.
 * 4. `COMMITTED` only when the photo row and success marker commit together.
 *
 * A `FILE_READY` task is registered only when size + digest match; a missing digest, a
 * truncated/replaced file or an unknown state keeps the task and the file untouched. A
 * removed file is never reused through the removed job: a fresh job is created before any
 * further update. Busy attempts always get a fresh staging file and a known camera size is
 * checked before publishing. The busy budget is per session.
 */
internal class IncrementalObjectImporter(
    private val source: CameraObjectSource,
    private val records: SessionSyncRecords,
    private val ingest: CameraPhotoIngest,
    private val journal: CameraImportJournal,
    private val publisher: CameraFilePublisher = CameraFilePublisher(),
    private val random: Random,
    private val recovery: CameraImportRecovery,
    private val diagnosticSink: PtpDiagnosticSink,
    private val busyMaxAttempts: Int,
    private val busyDelay: suspend (Long) -> Unit,
) {
    /** Objects whose busy budget was exhausted in this session; later scans skip them. */
    private val busyExhausted = mutableSetOf<SyncRecordKey>()

    private val publishResolver = CameraPublishResolver(journal, publisher, random)
    private val registrar = CameraImportRegistrar(journal, records, ingest, recovery, diagnosticSink)

    fun isExhausted(key: SyncRecordKey): Boolean = key in busyExhausted

    suspend fun import(
        key: SyncRecordKey,
        entry: CameraDirectoryEntry,
        directory: File,
        pending: SyncPendingEntry?,
        enumeration: CameraEnumeration,
    ): Boolean {
        if (key in busyExhausted) return false
        if (!directory.exists() && !directory.mkdirs()) {
            Timber.e("Unable to create the download directory")
            return false
        }
        var job = journal.begin(records.deviceKey, key, entry.mediaKind)
        when (job.state) {
            CameraImportJobState.COMMITTED -> {
                // Already registered in an earlier session; backfill only from the persisted
                // job descriptor, never from the current session's live detail.
                registrar.recordLedger(job, pending, enumeration)
                return true
            }
            CameraImportJobState.PUBLISHING -> {
                val file = publishResolver.resolve(job, directory) ?: return false
                return registrar.register(
                    job.copy(
                        state = CameraImportJobState.FILE_READY,
                        photoPath = file.absolutePath,
                    ),
                    file,
                    pending,
                    enumeration,
                ).ingested
            }
            CameraImportJobState.FILE_READY -> {
                val file = job.photoPath?.let(::File)
                when {
                    file != null && publisher.matches(file, job.publishBytes, job.publishDigest) ->
                        return registrar.register(
                            job,
                            file,
                            pending,
                            enumeration,
                        ).ingested
                    file != null && file.exists() -> {
                        // Missing digest, truncated or replaced bytes, or a foreign file: keep
                        // the task and the file; never register or delete it here.
                        diagnosticSink.record(
                            "sync",
                            "incremental_unverified",
                            mapOf("state" to job.state.name),
                        )
                        return false
                    }
                    else -> {
                        // The file is gone. The removed job must not be updated again.
                        journal.remove(job.jobKey)
                        job = journal.begin(records.deviceKey, key, entry.mediaKind)
                        if (job.state != CameraImportJobState.PENDING) return false
                    }
                }
            }
            CameraImportJobState.PENDING -> {
                // A partial from an interrupted session is never registered.
                job.partialPath?.let { File(it).delete() }
            }
            CameraImportJobState.UNKNOWN -> return false
        }

        // A PENDING task is about to download the current object. Persist its complete
        // original descriptor before any bytes arrive; retirement/recovery must reuse this
        // persisted row rather than a later session's detail.
        try {
            journal.updateDescriptor(job.jobKey, entry.descriptor)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            diagnosticSink.record("sync", "incremental_descriptor_update_failed", emptyMap())
            return false
        }
        val recordKey = SyncRecordKey(entry.descriptor, job.key.occurrenceIndex)
        job = job.copy(key = recordKey)

        val stagingDirectory = File(directory, STAGING_DIR_NAME)
        if (!stagingDirectory.exists() && !stagingDirectory.mkdirs()) {
            Timber.e("Unable to create the staging directory")
            return false
        }
        var staged = newStaged(stagingDirectory)
        var published = false
        var fileReady = false
        try {
            journal.markPartial(job.jobKey, staged.absolutePath)
            var attempt = 0
            var result: CameraDownloadResult
            while (true) {
                val attemptResult = try {
                    source.downloadObject(key, staged)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: CameraLinkLostException) {
                    throw e
                } catch (e: Exception) {
                    CameraDownloadResult.Failed(null)
                }
                if (attemptResult !is CameraDownloadResult.Busy || attempt >= busyMaxAttempts) {
                    result = attemptResult
                    break
                }
                // A busy attempt never reuses its bytes: the next try gets a fresh partial.
                staged.delete()
                staged = newStaged(stagingDirectory)
                journal.markPartial(job.jobKey, staged.absolutePath)
                val waitMs = (attemptResult.retryAfterMs ?: (BUSY_BASE_DELAY_MS shl attempt))
                    .coerceAtMost(BUSY_MAX_DELAY_MS)
                attempt++
                busyDelay(waitMs)
            }
            when (result) {
                CameraDownloadResult.Complete -> Unit
                CameraDownloadResult.LinkLost -> throw CameraLinkLostException()
                is CameraDownloadResult.Busy -> {
                    busyExhausted += key
                    journal.remove(job.jobKey)
                    diagnosticSink.record(
                        "sync",
                        "incremental_busy_exhausted",
                        mapOf("attempts" to busyMaxAttempts),
                    )
                    return false
                }
                CameraDownloadResult.Missing,
                is CameraDownloadResult.Failed,
                -> {
                    journal.remove(job.jobKey)
                    diagnosticSink.record("sync", "incremental_transfer_failed", emptyMap())
                    return false
                }
            }
            if (!staged.exists() || staged.length() <= 0L) {
                journal.remove(job.jobKey)
                return false
            }
            val expectedBytes = entry.descriptor.sizeBytes
            if (expectedBytes != null && expectedBytes > 0L && staged.length() != expectedBytes) {
                journal.remove(job.jobKey)
                diagnosticSink.record("sync", "incremental_size_mismatch", emptyMap())
                return false
            }
            val name = DownloadNaming.sanitize(entry.descriptor.fileName)
                ?: DownloadNaming.generatedName(random)
            val target = publisher.reserve(directory, name)
            if (target == null) {
                journal.remove(job.jobKey)
                return false
            }
            val bytes = staged.length()
            val digest = publisher.digest(staged)
            if (digest == null) {
                target.delete()
                journal.remove(job.jobKey)
                return false
            }
            // Persist the intent before moving anything: a crash after this point can always
            // find either the staged file or the target and prove it is this import.
            try {
                journal.markPublishing(job.jobKey, target.absolutePath, staged.absolutePath, bytes, digest)
            } catch (e: CancellationException) {
                target.delete()
                runCatching { journal.remove(job.jobKey) }
                throw e
            } catch (e: Exception) {
                target.delete()
                runCatching { journal.remove(job.jobKey) }
                return false
            }
            if (!publisher.publish(staged, target) ||
                !publisher.matches(target, bytes, digest)
            ) {
                target.delete()
                runCatching { journal.remove(job.jobKey) }
                return false
            }
            published = true
            // A failure/cancel here keeps the PUBLISHING intent and the complete target; the
            // recovery pass marks it FILE_READY and registers it without downloading again.
            journal.markFileReady(job.jobKey, target.absolutePath)
            fileReady = true
            return registrar.register(
                job.copy(
                    state = CameraImportJobState.FILE_READY,
                    photoPath = target.absolutePath,
                ),
                target,
                pending,
                enumeration,
            ).ingested
        } catch (e: CameraLinkLostException) {
            staged.delete()
            runCatching { journal.remove(job.jobKey) }
            throw e
        } catch (e: CancellationException) {
            // Cancellation is not a retry: clean only what is still a partial.
            if (!published && !fileReady) {
                staged.delete()
                runCatching { journal.remove(job.jobKey) }
            }
            throw e
        } finally {
            if (staged.exists()) {
                staged.delete()
            }
        }
    }

    private fun newStaged(stagingDirectory: File): File =
        File(stagingDirectory, "${UUID.randomUUID()}.part")

    private companion object {
        /** Partial files live here until the camera has produced the whole object. */
        const val STAGING_DIR_NAME = ".incremental"

        /** Bounded retry for a camera that reports "busy" on a safe read. */
        const val BUSY_BASE_DELAY_MS = 200L
        const val BUSY_MAX_DELAY_MS = 1_000L
    }
}
