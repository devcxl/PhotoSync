package cn.devcxl.photosync.gphoto

import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import timber.log.Timber

import cn.devcxl.photosync.BuildConfig
import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.ptp.camera.CameraMediaKind
import cn.devcxl.photosync.ptp.camera.CameraFilePublisher
import cn.devcxl.photosync.ptp.camera.CameraImportJournal
import cn.devcxl.photosync.ptp.camera.CameraPhotoIngest
import cn.devcxl.photosync.ptp.camera.SessionSyncRecords
import cn.devcxl.photosync.ptp.camera.TRANSIENT_TASK_PREFIX
import cn.devcxl.photosync.ptp.camera.TransientImportWriter
import cn.devcxl.photosync.ptp.camera.transientTaskKey
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink
import cn.devcxl.photosync.ptp.manager.CameraSyncEnvironment

/** Event consumption is opt-in only; requireDrivers alone never enables it. */
internal object GphotoEventTestSwitch {
    /**
     * Event consumption can pre-fetch a capture, so it requires the incremental-import switch
     * as well as the event switch and the new stack. eventTest alone stays read-only.
     */
    fun enabled(eventFlag: Boolean, importFlag: Boolean, newStack: Boolean): Boolean =
        eventFlag && importFlag && newStack
}

/**
 * Explicit debug/test event adapter.
 *
 * It never infers permission from the camera model: the event switch is checked first, Canon
 * EOS still needs its own prepare permission, and an unknown model is rejected before a lease
 * or wait. The first event wait can pre-fetch a transient capture and, on Canon EOS, writes
 * remote/event mode; that is why this is a test-only path and not a plain read.
 */
internal class GphotoEventTestAdapter(
    private val runtime: GphotoSessionRuntime,
    private val environment: CameraSyncEnvironment,
    private val ioDispatcher: CoroutineDispatcher,
    private val storageSink: GphotoStorageCandidateSink? = null,
) {
    fun start(): GphotoEventSession? {
        if (!environment.newStackImportAllowed ||
            !GphotoEventTestSwitch.enabled(
                eventFlag = BuildConfig.GPHOTO2_EVENT_TEST,
                importFlag = BuildConfig.GPHOTO2_INCREMENTAL_IMPORT,
                newStack = BuildConfig.GPHOTO2_NEW_STACK,
            )
        ) {
            return null
        }
        val info = runtime.describe() ?: return null
        val ingest = environment.photoIngest ?: return null
        val directory = environment.downloadDirectory() ?: return null
        val stagingDirectory = File(directory, ".gphoto-events")
        if (!stagingDirectory.exists() && !stagingDirectory.mkdirs()) {
            diagnostic("event_staging_unavailable")
            return null
        }
        if (!stagingDirectory.isDirectory || !stagingDirectory.canWrite()) {
            diagnostic("event_staging_not_writable")
            return null
        }
        val mode = modeFor(info) ?: return null
        val policy = GphotoEventPolicy(
            allowEventChannel = true,
            mode = mode,
            // Canon's first wait may prepare remote/event mode: a separate explicit permission.
            allowCanonEosPrepare = BuildConfig.GPHOTO2_CANON_EOS_PREPARE,
            allowSonyCardlessEvents = mode == GphotoEventCameraMode.SONY_CARDLESS,
            allowTransientHandoff = true,
            // A degraded event channel must not silently re-enter the polling session or list
            // the card; the initial snapshot remains the only fallback.
            allowObjectListFallback = false,
        )
        val records = environment.syncRecords ?: return null
        val journal = environment.photoJournal ?: return null
        val handoff = JournalingTransientHandoff(
            stream = GphotoSessionEventStream(runtime),
            stagingDirectory = stagingDirectory,
            deviceKey = records.deviceKey,
            journal = journal,
            diagnosticSink = environment.diagnosticSink,
        )
        val transientIngest = IdempotentTransientIngest(
            ingest = ingest,
            journal = journal,
            deviceKey = records.deviceKey,
            libraryDirectory = { environment.downloadDirectory() },
            diagnosticSink = environment.diagnosticSink,
        )
        val candidateSink = storageSink ?: EventStorageCandidateSink(
            sessionActive = { generation -> runtime.isActiveGeneration(generation) },
            records = environment.syncRecords,
            ingest = ingest,
            journal = environment.photoJournal,
            publisher = environment.photoPublisher ?: CameraFilePublisher(),
            runner = GphotoDownloadRunner(
                runtime,
                ioDispatcher,
                environment.transferListener,
                environment.transferFinishedListener,
            ),
            downloadDirectory = environment.downloadDirectory,
            importEnabled = GphotoImportPolicy.enabled(
                importFlag = BuildConfig.GPHOTO2_INCREMENTAL_IMPORT,
                newStack = BuildConfig.GPHOTO2_NEW_STACK,
            ),
            eventEnabled = true,
            recoveredKeys = environment.recoveredKeys,
            diagnosticSink = environment.diagnosticSink,
        )
        return try {
            runtime.startEventSession(
                policy = policy,
                transientHandoff = handoff,
                transientIngest = transientIngest,
                storageSink = candidateSink,
            )
        } catch (error: GphotoEventPolicyException) {
            // Unknown model or missing Canon/Sony permission: do not call wait.
            Timber.i("gphoto2 event test not permitted: %s", error.message)
            diagnostic("event_policy_rejected")
            null
        } catch (error: IllegalStateException) {
            diagnostic("event_session_not_available")
            null
        }
    }

    private fun modeFor(info: GphotoSessionInfo): GphotoEventCameraMode? {
        val lower = info.model.lowercase(Locale.US)
        return when {
            lower.startsWith("canon eos") -> GphotoEventCameraMode.CANON_EOS_REMOTE
            lower.contains("sony") && info.storages.isEmpty() ->
                GphotoEventCameraMode.SONY_CARDLESS
            lower.contains("sony") || lower.contains("nikon") -> GphotoEventCameraMode.STORAGE
            else -> null
        }
    }

    private fun diagnostic(event: String) {
        runCatching {
            environment.diagnosticSink.record(
                tag = "gphoto2",
                event = event,
                fields = mapOf("stage" to "event_session"),
            )
        }
    }
}

/** Same-session, byte-preserving stream adapter over the existing file surface. */
private class GphotoSessionEventStream(
    private val files: GphotoFileAccess,
) : GphotoTransientObjectStream {
    override fun download(
        folder: ByteArray,
        name: ByteArray,
        stagingFile: File,
    ): GphotoTransientStreamResult {
        if (folder.isEmpty() || name.isEmpty()) {
            return GphotoTransientStreamResult.Failure(
                code = -1,
                message = "event path is empty",
                bytesWritten = 0,
                stagingFileRemoved = true,
            )
        }
        val folderText = String(folder, Charsets.UTF_8)
        val nameText = String(name, Charsets.UTF_8)
        // The file surface is String-based. Refuse anything that cannot round-trip exactly
        // rather than silently changing a camera filename or its folder.
        if (!folderText.toByteArray(Charsets.UTF_8).contentEquals(folder) ||
            !nameText.toByteArray(Charsets.UTF_8).contentEquals(name) ||
            folderText.indexOf('\u0000') >= 0 ||
            nameText.indexOf('\u0000') >= 0
        ) {
            return GphotoTransientStreamResult.Failure(
                code = -1,
                message = "event path is not byte-preserving UTF-8",
                bytesWritten = 0,
                stagingFileRemoved = true,
            )
        }
        val entry = GphotoFileEntry(
            storageIndex = null,
            storageLabel = null,
            storageBaseDirectory = null,
            folder = folderText,
            name = nameText,
            sizeBytes = null,
            modifiedEpochSeconds = null,
            mimeType = null,
            identity = GphotoObjectIdentity.Unknown(
                GphotoIdentityUnknownReason.NO_STABLE_OBJECT_IDENTIFIER,
            ),
        )
        return when (val result = files.download(GphotoDownloadRequest(entry, stagingFile))) {
            is GphotoDownloadResult.Success ->
                GphotoTransientStreamResult.Success(result.bytesWritten, result.totalBytes)
            is GphotoDownloadResult.Cancelled ->
                GphotoTransientStreamResult.Cancelled(
                    result.bytesWritten,
                    result.stagingFileRemoved,
                )
            is GphotoDownloadResult.Failure ->
                GphotoTransientStreamResult.Failure(
                    result.code,
                    result.message,
                    result.bytesWritten,
                    result.stagingFileRemoved,
                )
        }
    }
}

/**
 * Idempotent transient ingest backed by the transient journal.
 *
 * The journal row is the only ownership proof: the staging path must match the recorded
 * partial/photo path, and the target must match the recorded size+digest. A same-name foreign
 * file is never overwritten or claimed by path. The permanent camera ledger is not touched.
 */
internal class IdempotentTransientIngest(
    private val ingest: CameraPhotoIngest,
    private val journal: CameraImportJournal,
    private val deviceKey: String,
    private val libraryDirectory: () -> File?,
    private val diagnosticSink: PtpDiagnosticSink,
) : GphotoTransientIngest {
    override suspend fun ingest(stagingFile: File, item: GphotoTransientItem): Boolean {
        val job = try {
            journal.jobs(deviceKey).firstOrNull {
                it.partialPath == stagingFile.absolutePath ||
                    it.photoPath == stagingFile.absolutePath
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        if (job == null) {
            // No durable task row means no proof of ownership/completeness. Never register a
            // random file from .gphoto-events by name.
            diagnosticSink.record("gphoto2", "transient_ingest_unproven", emptyMap())
            return false
        }
        return TransientImportWriter(
            journal = journal,
            ingest = ingest,
            libraryDirectory = libraryDirectory,
            diagnosticSink = diagnosticSink,
        ).ingestJob(job, stagingFile)
    }
}

/**
 * Journal-first staging handoff for transient captures.
 *
 * A durable task id is written before the first byte is streamed. Vendor tokens map to a
 * stable task id; a vendor without a token gets a random UUID task id, never a generation or
 * filename. The journal keeps the partial path and later the complete staging path, so a
 * process restart can recover the exact task without claiming a same-name stranger.
 */
internal class JournalingTransientHandoff(
    private val stream: GphotoTransientObjectStream,
    private val stagingDirectory: File,
    private val deviceKey: String,
    private val journal: CameraImportJournal,
    private val diagnosticSink: PtpDiagnosticSink,
) : GphotoTransientHandoff {
    private data class TaskKey(val generation: Long, val sequence: Long)

    /** Retries copy the item with a new attempt; the handoff id stays with this event. */
    private val taskIds = ConcurrentHashMap<TaskKey, String>()

    override fun isReady(): Boolean =
        stagingDirectory.isAbsolute &&
            stagingDirectory.isDirectory &&
            stagingDirectory.canWrite()

    override fun stagingTarget(item: GphotoTransientItem): File? {
        if (!isReady()) return null
        val taskId = taskIdFor(item)
        return stagingFile(taskId, attemptOf(item), 0)
    }

    private fun attemptOf(item: GphotoTransientItem): Int = item.attempt.coerceAtLeast(0)

    /**
     * Attempt-scoped staging name. A retry of the same task gets a new path, so the previous
     * partial is never reused or deleted; the journal row remains the single task identity.
     */
    private fun stagingFile(taskId: String, attempt: Int, collision: Int): File {
        val scope = if (collision == 0) "a$attempt" else "a$attempt-r$collision"
        return File(
            stagingDirectory,
            "transient-${sha256(taskId)}-$scope${extensionOf(taskId)}",
        )
    }

    /**
     * Claims the staging file with an exclusive create (`O_EXCL` semantics via
     * [File.createNewFile]). Existing files, including this task's previous partial, are
     * never overwritten or deleted; a collision gets a fresh attempt-scoped name.
     */
    private fun claimStagingFile(
        item: GphotoTransientItem,
        taskId: String,
        requested: File,
    ): File? {
        val attempt = attemptOf(item)
        if (requested.parentFile == stagingDirectory) {
            try {
                if (requested.createNewFile()) return requested
            } catch (_: Exception) {
                // Fall through to the collision names; never delete what may be foreign.
            }
        }
        for (collision in 1..MAX_STAGING_COLLISIONS) {
            val candidate = stagingFile(taskId, attempt, collision)
            try {
                if (candidate.createNewFile()) return candidate
            } catch (_: Exception) {
                return null
            }
        }
        return null
    }

    override fun stage(
        item: GphotoTransientItem,
        stagingFile: File,
    ): GphotoTransientStageResult {
        if (!isReady() || stagingFile.parentFile != stagingDirectory) {
            return GphotoTransientStageResult.Failed(
                stagingFile = null,
                completeFileRetained = false,
                reason = "transient staging target is not ready",
            )
        }
        val taskId = taskIdFor(item)
        val job = try {
            runBlocking {
                journal.begin(
                    deviceKey,
                    transientTaskKey(taskId, taskId),
                    mediaKindForFileName(taskId),
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return GphotoTransientStageResult.Failed(
                stagingFile = null,
                completeFileRetained = false,
                reason = "transient journal could not be written",
            )
        }
        if (job.state != cn.devcxl.photosync.ptp.camera.CameraImportJobState.PENDING) {
            val complete = job.photoPath?.let(::File)?.takeIf { it.isFile }
            val proven = complete != null && (
                job.state == cn.devcxl.photosync.ptp.camera.CameraImportJobState.FILE_READY ||
                    (
                        job.publishBytes != null &&
                            job.publishDigest != null &&
                            complete.length() == job.publishBytes &&
                            fileDigest(complete) == job.publishDigest
                        )
                )
            return GphotoTransientStageResult.Failed(
                stagingFile = complete.takeIf { proven },
                completeFileRetained = proven,
                reason = "transient task already exists",
            )
        }

        // The durable task row exists before the first byte. Claim a fresh attempt-scoped file
        // with an exclusive create; a previous partial stays where it is and is never deleted
        // just because this task is retried.
        val target = claimStagingFile(item, taskId, stagingFile)
            ?: return GphotoTransientStageResult.Failed(
                stagingFile = null,
                completeFileRetained = false,
                reason = "transient staging target could not be reserved",
            )
        try {
            runBlocking { journal.markPartial(job.jobKey, target.absolutePath) }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return GphotoTransientStageResult.Failed(
                stagingFile = target.takeIf { it.exists() },
                completeFileRetained = false,
                reason = "transient journal could not record the partial",
            )
        }

        val streamed = try {
            stream.download(item.event.folderBytes, item.event.nameBytes, target)
        } catch (error: Exception) {
            return GphotoTransientStageResult.Failed(
                stagingFile = target.takeIf { it.exists() },
                completeFileRetained = false,
                reason = error.message ?: "transient stream failed",
            )
        }
        return when (streamed) {
            is GphotoTransientStreamResult.Success -> {
                try {
                    val bytes = target.length()
                    val digest = fileDigest(target)
                    if (digest == null || bytes <= 0L) {
                        return GphotoTransientStageResult.Failed(
                            stagingFile = target,
                            completeFileRetained = true,
                            reason = "transient staging proof could not be computed",
                        )
                    }
                    runBlocking {
                        journal.markPublishing(
                            job.jobKey,
                            target.absolutePath,
                            target.absolutePath,
                            bytes,
                            digest,
                        )
                        journal.markFileReady(job.jobKey, target.absolutePath)
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    return GphotoTransientStageResult.Failed(
                        stagingFile = target,
                        completeFileRetained = true,
                        reason = "transient journal could not mark the complete file",
                    )
                }
                GphotoTransientStageResult.Staged(target)
            }
            is GphotoTransientStreamResult.Cancelled -> GphotoTransientStageResult.Failed(
                stagingFile = target.takeIf { !streamed.stagingFileRemoved && it.exists() },
                completeFileRetained = false,
                reason = "transient stream was cancelled",
            )
            is GphotoTransientStreamResult.Failure -> GphotoTransientStageResult.Failed(
                stagingFile = target.takeIf { !streamed.stagingFileRemoved && it.exists() },
                completeFileRetained = false,
                reason = streamed.message,
            )
        }
    }

    private fun taskIdFor(item: GphotoTransientItem): String =
        taskIds.getOrPut(TaskKey(item.generation, item.sequence)) {
            val token = item.identityToken?.takeIf { it.isNotBlank() }
            val stem = if (token != null) {
                "$TRANSIENT_TASK_PREFIX${sha256(token)}"
            } else {
                "$TRANSIENT_TASK_PREFIX${UUID.randomUUID()}"
            }
            // The suffix is only for the media extension. The task id itself, not the camera
            // filename, is the persistent journal identity.
            stem + extensionOf(item.event.nameBytes)
        }

    private fun extensionOf(value: String): String {
        val dot = value.lastIndexOf('.')
        if (dot <= 0 || dot == value.lastIndex) return ""
        val extension = value.substring(dot + 1)
        if (extension.length > 8 || extension.any { !it.isLetterOrDigit() }) return ""
        return ".${extension.lowercase(Locale.US)}"
    }

    private fun extensionOf(nameBytes: ByteArray): String =
        extensionOf(String(nameBytes, Charsets.ISO_8859_1))

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun fileDigest(file: File): String? = try {
        val messageDigest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                messageDigest.update(buffer, 0, read)
            }
        }
        messageDigest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    } catch (_: Exception) {
        null
    }

    private companion object {
        const val MAX_STAGING_COLLISIONS = 32
    }
}

/**
 * Real storage-event handoff.
 *
 * Import is attempted only when both switches are on, the event belongs to the exact live
 * session, and the event carries a verified persistent token. Weak path/name evidence is never
 * written to the removed confirmation queue and is never imported; it is not identity, not a
 * dedupe key and not delete authorization. This class never lists, resets or reopens the
 * session.
 */
internal class EventStorageCandidateSink(
    private val sessionActive: (Long) -> Boolean,
    private val records: SessionSyncRecords?,
    private val ingest: CameraPhotoIngest,
    private val journal: cn.devcxl.photosync.ptp.camera.CameraImportJournal?,
    private val publisher: CameraFilePublisher,
    private val runner: GphotoDownloadRunner,
    private val downloadDirectory: () -> File?,
    private val importEnabled: Boolean,
    private val eventEnabled: Boolean,
    private val recoveredKeys: Set<SyncRecordKey>,
    private val diagnosticSink: PtpDiagnosticSink,
) : GphotoStorageCandidateSink {
    override suspend fun submit(candidate: GphotoStorageCandidate) {
        val event = candidate.event
        if (event.type != GphotoEventType.FILE_ADDED || event.objectScope != GphotoObjectScope.STORAGE) {
            return
        }
        val folder = String(event.folderBytes, Charsets.UTF_8)
        val name = String(event.nameBytes, Charsets.UTF_8)
        if (!folder.toByteArray(Charsets.UTF_8).contentEquals(event.folderBytes) ||
            !name.toByteArray(Charsets.UTF_8).contentEquals(event.nameBytes) ||
            folder.indexOf('\u0000') >= 0 ||
            name.indexOf('\u0000') >= 0
        ) {
            diagnosticSink.record("gphoto2", "event_storage_path_unsupported", emptyMap())
            return
        }
        val strongToken = (candidate.identity as? GphotoEventIdentity.Persistent)
            ?.token
            ?.takeIf { it.isNotBlank() }
        val descriptor = SyncObjectDescriptor(
            storageKey = null,
            strongId = strongToken,
            folder = folder,
            fileName = name,
            sizeBytes = null,
            modifiedAtEpochSeconds = null,
        )
        val key = SyncRecordKey(descriptor)
        if (!sessionActive(candidate.generation)) {
            // A stale generation is not evidence at all: do not write a pending row, a ledger
            // entry or a file for it. It belongs to a session that no longer owns the camera.
            diagnosticSink.record("gphoto2", "event_storage_stale_generation", emptyMap())
            return
        }
        if (key in recoveredKeys) {
            // The common recovery pass already registered this exact object; never download
            // it again or queue it for another decision.
            return
        }
        val directory = downloadDirectory()
        val canImport = importEnabled &&
            eventEnabled &&
            strongToken != null &&
            sessionActive(candidate.generation) &&
            directory != null &&
            records != null &&
            journal != null
        if (canImport) {
            val imported = importGphotoObject(
                key = key,
                directory = directory!!,
                runner = runner,
                records = records!!,
                ingest = ingest,
                journal = journal!!,
                publisher = publisher,
                diagnosticSink = diagnosticSink,
            )
            if (!imported) {
                // The journal/recovery owns a failed strong import; never queue it as a weak
                // path match or delete its complete file.
                diagnosticSink.record("gphoto2", "event_storage_import_deferred", emptyMap())
            }
            return
        }
        // There is no confirmation UI. A weak storage event must not create a ledger pending
        // row, a journal entry or a download; only a verified persistent token may import.
        diagnosticSink.record("gphoto2", "event_storage_candidate_dropped", emptyMap())
    }
}

/** Testable bounded wait used before close schedules a deferred drain. */
internal object GphotoEventCloseBudget {
    suspend fun awaitDrained(
        running: () -> Boolean,
        budgetMs: Long,
        now: () -> Long = System::currentTimeMillis,
        pause: suspend (Long) -> Unit = { delay(it) },
        pollMs: Long = 10L,
    ): Boolean {
        val deadline = now() + budgetMs
        while (running()) {
            if (now() >= deadline) {
                return false
            }
            pause(pollMs)
        }
        return true
    }
}

/**
 * Drives one event session without ever falling back to a wait after a stop.
 *
 * A retained or failed transient stops the loop and leaves its status on the session for an
 * explicit recovery/close step. The initial snapshot and manual queue are owned elsewhere and
 * are not touched here.
 */
internal class GphotoEventTestDriver(
    private val session: GphotoEventSession,
    private val diagnosticSink: PtpDiagnosticSink,
) {
    suspend fun run() {
        try {
            while (currentCoroutineContext().isActive) {
                when (val outcome = session.consumeNext()) {
                    is GphotoEventOutcome.Idle,
                    is GphotoEventOutcome.Ignored,
                    is GphotoEventOutcome.DuplicateSuppressed,
                    is GphotoEventOutcome.TransientStaged,
                    is GphotoEventOutcome.StorageCandidateSubmitted,
                    -> Unit
                    is GphotoEventOutcome.Busy -> delay(50)
                    is GphotoEventOutcome.TransientStagePending -> delay(50)
                    is GphotoEventOutcome.Failure -> delay(100)
                    is GphotoEventOutcome.TransientRetained -> {
                        diagnosticSink.record(
                            "gphoto2",
                            "event_transient_retained",
                            mapOf(
                                "sequence" to outcome.sequence,
                                "complete" to session.status.completeFileRetained,
                            ),
                        )
                        return
                    }
                    is GphotoEventOutcome.TransientStagingFailed -> {
                        diagnosticSink.record(
                            "gphoto2",
                            "event_transient_failed",
                            mapOf(
                                "sequence" to outcome.sequence,
                                "complete" to outcome.completeFileRetained,
                            ),
                        )
                        return
                    }
                    is GphotoEventOutcome.FallbackToPolling -> {
                        diagnosticSink.record(
                            "gphoto2",
                            "event_fallback_to_polling",
                            mapOf("failures" to outcome.consecutiveFailures),
                        )
                        return
                    }
                    is GphotoEventOutcome.Stopped -> {
                        diagnosticSink.record(
                            "gphoto2",
                            "event_session_stopped",
                            mapOf("reason" to outcome.reason.name),
                        )
                        return
                    }
                }
            }
        } finally {
            session.stop()
        }
    }
}
