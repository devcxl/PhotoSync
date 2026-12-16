package cn.devcxl.photosync.editor.vision

import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import timber.log.Timber

/** Deterministic crash simulation stages used by recovery journal tests. */
internal enum class AiModelPromotionStage {
    JOURNAL_PREPARED,
    BACKUP_CREATED,
    MODEL_PROMOTED,
    PROBE_RECORDED,
    COMMIT_LINEARIZED,
    BACKUP_DELETED
}

/** Test-only fatal error that simulates process termination without in-process cleanup. */
internal class SimulatedProcessCrashException : Error("Simulated process crash")

/**
 * Downloads and imports on-demand `.onnx` models with one shared integrity contract.
 *
 * ## Storage
 * Every model lives in `<modelsRoot>/<model-id>/<fileName>`. A checksum-verified transaction work
 * file is created with a unique per-attempt staging path; it is the only file that is verified and
 * promoted. The sibling `.part` file is a shared resume cache: a new attempt may seed its unique
 * staging file from it, and a cancelled, aborted or rolled-back download publishes its bytes back
 * there, but `.part` itself is never promoted. After a successful install every other file in the
 * model directory except the probe journal and the live model file is deleted, so bumping
 * [AiModelSpec.version] cannot leave orphan artifacts.
 *
 * ## Integrity
 * A file becomes visible as the model only after both the exact [AiModelSpec.byteSize] and the
 * pinned [AiModelSpec.sha256] match, the optional [AiModelVariantCompatibility] check passes, and
 * the unique staging file was atomically renamed over the final path. Verification, promotion,
 * rollback, probe persistence and stale-version cleanup run inside the per-model file transaction
 * lock; network and import stream IO never hold that lock. The same checks run for downloads and
 * for SAF imports, so a tampered local file is rejected identically.
 *
 * ## Mirrors
 * [AiModelSpec.mirrorUrls] is tried in order. HTTP status codes are classified first (404/410 →
 * [AiModelFailureReason.SOURCE_GONE], 401/403 → [AiModelFailureReason.SOURCE_DENIED]), then
 * transport and verification failures; only when no mirror yields a verifiable file does [download]
 * fail. Every terminal attempt is recorded in [AiModelProbeStore].
 *
 * ## Replacement
 * A verified installed file is never deleted before a replacement has been downloaded and verified.
 * The unique staging file is promoted over it only after the pinned bytes and SHA-256 match, and
 * callers must explicitly pass `forceRedownload = true` after their own confirmation. The previous
 * model stays as a backup until promotion, probe persistence and state confirmation all completed;
 * any failure or invalidation before that point restores the old model and its probe journal.
 *
 * Blocking work runs on [ioDispatcher]; the class itself has no Android dependency.
 */
class AiModelDownloadManager(
    private val modelsRootDir: File,
    private val http: ModelHttpSource = HttpUrlConnectionSource(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val digest: (File) -> String = AiModelTransferHelper::sha256Of,
    private val variantCompatibility: AiModelVariantCompatibility = AiModelVariantCompatibility.ANY
) {

    private val probes = AiModelProbeStore(modelsRootDir)

    /**
     * Serializes file transactions of one model (verification, promotion, rollback, cleanup and
     * probe writes) without sharing the run-state lock, so show/cancel never wait on file IO.
     */
    private fun <T> withModelFileLock(spec: AiModelSpec, block: () -> T): T {
        val lock = lockFor(spec)
        beforeFileLockAttemptHook?.invoke(spec)
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    private fun lockFor(spec: AiModelSpec): ReentrantLock {
        val key = "${modelsRootDir.absoluteFile.normalize().path}${File.separator}${spec.id}"
        return MODEL_FILE_LOCKS.computeIfAbsent(key) { ReentrantLock() }
    }

    /** True when [thread] is actually queued waiting for [spec]'s per-model file transaction lock. */
    internal fun isWaitingForModelFileLock(spec: AiModelSpec, thread: Thread): Boolean =
        lockFor(spec).hasQueuedThread(thread)

    /** Test seam observed just before a caller blocks waiting for the per-model file lock. */
    internal var beforeFileLockAttemptHook: ((AiModelSpec) -> Unit)? = null

    /** Test seam observed just before capturing the old probe journal; may throw a read failure. */
    internal var beforeProbeSnapshotHook: (() -> Unit)? = null

    /** Test seam observed just before restoring the old probe journal; may throw a write failure. */
    internal var beforeProbeRestoreHook: (() -> Unit)? = null

    /** Test seam replacing the old-model backup restore primitive to inject disk failures. */
    internal var backupRestoreOverride: ((backup: File, finalFile: File) -> Boolean)? = null

    /** Test seam observed before persisting each recovery journal phase. */
    internal var beforeRecoveryJournalWriteHook: ((AiModelRecoveryPhase) -> Unit)? = null

    /** Test seam observed at durable promotion stages to simulate process termination. */
    internal var promotionStageHook: ((AiModelPromotionStage) -> Unit)? = null

    /** Test seam observed at seedDownloadStagingFromPart entry before its model file lock. */
    internal var beforeSeedDownloadStagingHook: (() -> Unit)? = null

    /** The per-model directory under `<modelsRoot>/<model-id>/`. */
    fun modelDir(spec: AiModelSpec): File = File(modelsRootDir, spec.id)

    /** The final verified model path, whether or not it exists yet. */
    fun modelFile(spec: AiModelSpec): File = File(modelDir(spec), spec.fileName)

    /** The shared resumable partial download path; never promoted directly. */
    fun partFile(spec: AiModelSpec): File = File(modelDir(spec), spec.partFileName)

    /**
     * Cheap installed check used by the settings list: the final file exists with the pinned size.
     *
     * The SHA-256 is not recomputed here because that would hash tens of megabytes on every list
     * refresh; [download] verifies it before reusing a file.
     */
    fun isInstalled(spec: AiModelSpec): Boolean {
        if (!spec.hasPinnedArtifact) return false
        val state = AiModelPathInspector.inspect(modelFile(spec))
        return state is AiModelPathState.Present &&
            state.regularFile &&
            state.size == spec.byteSize
    }

    /** The last real probe recorded for [spec], or a "not probed" result. */
    fun lastProbeResult(spec: AiModelSpec): AiModelProbeResult {
        val recovery = probes.readRecovery(spec)
        if (recovery.isFailure) return NOT_PROBED_RESULT
        val pending = recovery.getOrNull() ?: return probes.read(spec)
        if (pending.phase == AiModelRecoveryPhase.COMMITTING) return probes.read(spec)
        return probes.resultFromSnapshot(pending.probeSnapshot)
    }

    /** True while a rolled-back transaction still has a recovery marker/backup to finish. */
    internal fun hasPendingRecovery(spec: AiModelSpec): Boolean = probes.hasRecoveryMarker(spec)

    /** Retries a pending rollback recovery; returns `true` when no recovery remains pending. */
    internal fun retryPendingRecovery(spec: AiModelSpec): Boolean =
        withModelFileLock(spec) { recoverPendingTransactionLocked(spec) ?: true }

    /** Test seam for holding the per-model file transaction lock around a controlled fixture. */
    internal fun <T> withModelFileLockForTesting(spec: AiModelSpec, block: () -> T): T =
        withModelFileLock(spec, block)

    /** Bytes currently occupied by [spec], including a partial download. */
    fun bytesOnDisk(spec: AiModelSpec): Long = AiModelTransferHelper.totalBytes(modelDir(spec))

    /**
     * Bytes occupied by every model directory under [modelsRootDir].
     *
     * Loose files at the root are ignored on purpose: the existing MediaPipe portrait model lives
     * there as a single `.tflite` file and is not managed by this catalog.
     */
    fun totalBytesOnDisk(): Long =
        modelsRootDir.listFiles()
            ?.filter { it.isDirectory }
            ?.sumOf { AiModelTransferHelper.totalBytes(it) }
            ?: 0L

    /**
     * Ensures [spec] is installed, resuming a partial transfer or falling back across mirrors.
     *
     * @param onProgress Receives the completion ratio in `[0, 1]`; called on [ioDispatcher].
     * @param forceRedownload Downloads even when a verified file is already installed. The old file
     *   stays in place until the replacement passed both checks.
     * @param cancellation Optional user-controlled pause flag; the kept `.part` makes the next call
     *   resume.
     * @param isRunCurrent Guard re-checked around verification, promotion and probe recording so a
     *   cancelled or superseded caller cannot replace the installed model or persist a result.
     * @return The verified model file, or a failure carrying [AiModelInstallException].
     */
    suspend fun download(
        spec: AiModelSpec,
        onProgress: (Float) -> Unit = {},
        forceRedownload: Boolean = false,
        cancellation: AiModelDownloadCancellation? = null,
        isRunCurrent: () -> Boolean = { true },
        runStateLock: Any? = null,
        commitRunIfCurrent: () -> Boolean = { isRunCurrent() }
    ): Result<File> = withContext(ioDispatcher) {
        val coroutineContext = currentCoroutineContext()
        val checkActive: () -> Unit = { coroutineContext.ensureActive() }
        if (!spec.isDownloadable) {
            return@withContext installFailure(AiModelFailureReason.NOT_AVAILABLE)
        }
        if (!isRunCurrent() || cancellation?.isCancelled == true) {
            return@withContext abortedFailure()
        }
        when (
            withModelFileLock(spec) {
                if (!isRunCurrent() || cancellation?.isCancelled == true) {
                    RecoveryOutcome.Aborted
                } else {
                    checkActive()
                    when (recoverPendingTransactionLocked(spec)) {
                        null -> RecoveryOutcome.None
                        true -> RecoveryOutcome.Recovered
                        false -> RecoveryOutcome.Failed
                    }
                }
            }
        ) {
            RecoveryOutcome.Aborted -> return@withContext abortedFailure()
            RecoveryOutcome.Failed -> return@withContext installFailure(
                AiModelFailureReason.STORAGE_FAILURE
            )
            RecoveryOutcome.None, RecoveryOutcome.Recovered -> Unit
        }
        if (!forceRedownload) {
            val cached = verifiedFileOnDisk(spec, isRunCurrent, cancellation)
            if (!isRunCurrent() || cancellation?.isCancelled == true) {
                return@withContext abortedFailure()
            }
            if (cached != null) {
                onProgress(1f)
                return@withContext Result.success(cached)
            }
        }
        if (!isRunCurrent() || cancellation?.isCancelled == true) {
            return@withContext abortedFailure()
        }
        if (!ensureModelDir(spec)) {
            return@withContext withModelFileLock(spec) {
                if (!isRunCurrent() || cancellation?.isCancelled == true) {
                    return@withModelFileLock abortedFailure()
                }
                if (!ensureRecoveredBeforeSideEffectLocked(spec)) {
                    return@withModelFileLock installFailure(AiModelFailureReason.STORAGE_FAILURE)
                }
                if (canRecordFailure(checkActive, isRunCurrent, cancellation, commitRunIfCurrent)) {
                    probes.record(
                        spec,
                        AiModelProbeOutcome.FAILED,
                        AiModelFailureReason.STORAGE_FAILURE
                    )
                    installFailure(AiModelFailureReason.STORAGE_FAILURE)
                } else {
                    abortedFailure()
                }
            }
        }
        val staging = try {
            createStagingFile(DOWNLOAD_STAGING_PREFIX)
        } catch (e: IOException) {
            Timber.e(e, "Could not create a download staging file")
            return@withContext withModelFileLock(spec) {
                if (!isRunCurrent() || cancellation?.isCancelled == true) {
                    return@withModelFileLock abortedFailure()
                }
                if (!ensureRecoveredBeforeSideEffectLocked(spec)) {
                    return@withModelFileLock installFailure(AiModelFailureReason.STORAGE_FAILURE, e)
                }
                if (canRecordFailure(checkActive, isRunCurrent, cancellation, commitRunIfCurrent)) {
                    probes.record(
                        spec,
                        AiModelProbeOutcome.FAILED,
                        AiModelFailureReason.STORAGE_FAILURE
                    )
                    installFailure(AiModelFailureReason.STORAGE_FAILURE, e)
                } else {
                    abortedFailure()
                }
            }
        } catch (e: SecurityException) {
            Timber.e(e, "Could not create a download staging file")
            return@withContext withModelFileLock(spec) {
                if (!isRunCurrent() || cancellation?.isCancelled == true) {
                    return@withModelFileLock abortedFailure()
                }
                if (!ensureRecoveredBeforeSideEffectLocked(spec)) {
                    return@withModelFileLock installFailure(AiModelFailureReason.STORAGE_FAILURE, e)
                }
                if (canRecordFailure(checkActive, isRunCurrent, cancellation, commitRunIfCurrent)) {
                    probes.record(
                        spec,
                        AiModelProbeOutcome.FAILED,
                        AiModelFailureReason.STORAGE_FAILURE
                    )
                    installFailure(AiModelFailureReason.STORAGE_FAILURE, e)
                } else {
                    abortedFailure()
                }
            }
        }
        try {
            seedDownloadStagingFromPart(spec, staging, isRunCurrent, cancellation)
            val failures = mutableListOf<AiModelFailureReason>()
            for (url in spec.mirrorUrls) {
                checkActive()
                if (!isRunCurrent() || cancellation?.isCancelled == true) {
                    withModelFileLock(spec) {
                        publishOrDiscardStagingLocked(
                            spec = spec,
                            staging = staging,
                            currentRun = isRunCurrent(),
                            verified = false
                        )
                    }
                    return@withContext abortedFailure()
                }
                when (val outcome = transfer(spec, url, staging, onProgress, cancellation)) {
                    TransferOutcome.SUCCESS -> {
                        when (
                            val stageOutcome = verifyAndPromoteStaging(
                                spec = spec,
                                staging = staging,
                                probeFailureSpec = spec,
                                isRunCurrent = isRunCurrent,
                                commitRunIfCurrent = commitRunIfCurrent,
                                cancellation = cancellation,
                                publishPartialOnAbort = true,
                                ensureActive = checkActive
                            )
                        ) {
                            is StageOutcome.Committed -> {
                                return@withContext Result.success(stageOutcome.file)
                            }
                            StageOutcome.Aborted -> return@withContext abortedFailure()
                            is StageOutcome.Rejected -> {
                                failures += stageOutcome.reason
                                Timber.w(
                                    "Model mirror %s produced an invalid file (%s)",
                                    url,
                                    stageOutcome.reason
                                )
                                continue
                            }
                            StageOutcome.StorageFailed -> {
                                return@withContext installFailure(
                                    AiModelFailureReason.STORAGE_FAILURE
                                )
                            }
                        }
                    }
                    TransferOutcome.CANCELLED -> {
                        withModelFileLock(spec) {
                            publishOrDiscardStagingLocked(
                                spec = spec,
                                staging = staging,
                                currentRun = isRunCurrent(),
                                verified = false
                            )
                        }
                        return@withContext installFailure(AiModelFailureReason.TRANSPORT)
                    }
                    is TransferOutcome.Failed -> failures += outcome.reason
                }
            }
            val reason = aggregateFailures(failures)
            withModelFileLock(spec) {
                checkActive()
                val current = isRunCurrent()
                if (!current || cancellation?.isCancelled == true) {
                    publishOrDiscardStagingLocked(
                        spec = spec,
                        staging = staging,
                        currentRun = current,
                        verified = false
                    )
                    return@withModelFileLock abortedFailure()
                }
                if (!commitRunIfCurrent()) {
                    publishOrDiscardStagingLocked(
                        spec = spec,
                        staging = staging,
                        currentRun = true,
                        verified = false
                    )
                    return@withModelFileLock abortedFailure()
                }
                checkActive()
                if (!isRunCurrent() || cancellation?.isCancelled == true) {
                    return@withModelFileLock abortedFailure()
                }
                if (!ensureRecoveredBeforeSideEffectLocked(spec)) {
                    return@withModelFileLock installFailure(
                        AiModelFailureReason.STORAGE_FAILURE
                    )
                }
                publishOrDiscardStagingLocked(
                    spec = spec,
                    staging = staging,
                    currentRun = true,
                    verified = false
                )
                checkActive()
                if (!isRunCurrent() || cancellation?.isCancelled == true) {
                    return@withModelFileLock abortedFailure()
                }
                if (!commitRunIfCurrent()) return@withModelFileLock abortedFailure()
                probes.record(spec, AiModelProbeOutcome.FAILED, reason)
                installFailure(reason)
            }
        } catch (e: CancellationException) {
            // The staged bytes are published as the resumable .part in finally; no probe is recorded.
            throw e
        } finally {
            // Any non-committed exit keeps received bytes resumable through the shared .part and
            // removes this transaction's unique staging path.
            if (AiModelPathInspector.inspect(staging) != AiModelPathState.Missing) {
                withModelFileLock(spec) {
                    publishOrDiscardStagingLocked(
                        spec = spec,
                        staging = staging,
                        currentRun = isRunCurrent(),
                        verified = false
                    )
                }
            }
            runCatching { http.close() }
                .onFailure { Timber.w(it, "Failed to close the model HTTP source") }
        }
    }

    /**
     * Imports a user-selected `.onnx` file through the same size and SHA-256 checks as [download].
     *
     * The SAF picker hands over an [InputStream], so this method stays free of Android `Uri`
     * handling. A rejected import leaves neither a staging file nor a final file behind; a
     * pre-existing resumable `.part` of the model is not destroyed.
     *
     * @param onProgress Receives the completion ratio in `[0, 1]`; called on [ioDispatcher].
     * @param isRunCurrent Guard re-checked around verification, promotion and probe recording.
     * @return The verified model file, or a failure carrying [AiModelInstallException].
     */
    suspend fun importLocal(
        spec: AiModelSpec,
        input: InputStream,
        onProgress: (Float) -> Unit = {},
        isRunCurrent: () -> Boolean = { true },
        runStateLock: Any? = null,
        commitRunIfCurrent: () -> Boolean = { isRunCurrent() }
    ): Result<File> =
        importLocalAny(listOf(spec), input, onProgress, isRunCurrent, runStateLock, commitRunIfCurrent)

    /**
     * Imports one file that may match any of [candidates] (preferred order).
     *
     * This is how MI-GAN keeps accepting both the pipeline export and an already-held legacy
     * generator file: the stream is staged once, then matched against the pinned length and SHA-256
     * of every supported entry. The first matching candidate wins.
     */
    suspend fun importLocalAny(
        candidates: List<AiModelSpec>,
        input: InputStream,
        onProgress: (Float) -> Unit = {},
        isRunCurrent: () -> Boolean = { true },
        runStateLock: Any? = null,
        commitRunIfCurrent: () -> Boolean = { isRunCurrent() }
    ): Result<File> = withContext(ioDispatcher) {
        val coroutineContext = currentCoroutineContext()
        val checkActive: () -> Unit = { coroutineContext.ensureActive() }
        val pinned = candidates.filter { it.hasPinnedArtifact }
        if (pinned.isEmpty()) {
            return@withContext installFailure(AiModelFailureReason.NOT_AVAILABLE)
        }
        if (!isRunCurrent()) return@withContext abortedFailure()
        for (candidate in pinned) {
            val outcome = withModelFileLock(candidate) {
                if (!isRunCurrent()) {
                    RecoveryOutcome.Aborted
                } else {
                    checkActive()
                    when (recoverPendingTransactionLocked(candidate)) {
                        null -> RecoveryOutcome.None
                        true -> RecoveryOutcome.Recovered
                        false -> RecoveryOutcome.Failed
                    }
                }
            }
            when (outcome) {
                RecoveryOutcome.Aborted -> return@withContext abortedFailure()
                RecoveryOutcome.Failed -> return@withContext installFailure(
                    AiModelFailureReason.STORAGE_FAILURE
                )
                RecoveryOutcome.None, RecoveryOutcome.Recovered -> Unit
            }
        }
        val reportSpec = pinned.first()
        fun fail(
            reason: AiModelFailureReason,
            cause: Throwable? = null
        ): Result<File> = withModelFileLock(reportSpec) {
            if (!isRunCurrent()) return@withModelFileLock abortedFailure()
            if (!ensureRecoveredBeforeSideEffectLocked(reportSpec)) {
                return@withModelFileLock installFailure(
                    AiModelFailureReason.STORAGE_FAILURE,
                    cause
                )
            }
            if (!canRecordFailure(checkActive, isRunCurrent, null, commitRunIfCurrent)) {
                return@withModelFileLock abortedFailure()
            }
            probes.record(reportSpec, AiModelProbeOutcome.FAILED, reason)
            installFailure(reason, cause)
        }
        if (!ensureModelsRoot()) {
            return@withContext fail(AiModelFailureReason.STORAGE_FAILURE)
        }
        val staging = try {
            createStagingFile(IMPORT_STAGING_PREFIX)
        } catch (e: IOException) {
            Timber.e(e, "Could not create an import staging file")
            return@withContext fail(AiModelFailureReason.STORAGE_FAILURE, e)
        } catch (e: SecurityException) {
            Timber.e(e, "Could not create an import staging file")
            return@withContext fail(AiModelFailureReason.STORAGE_FAILURE, e)
        }
        try {
            val bound = pinned.maxByOrNull { it.byteSize } ?: pinned.first()
            FileOutputStream(staging).use { output ->
                AiModelTransferHelper.copyBounded(bound, input, output, onProgress)?.let { failure ->
                    if (!isRunCurrent()) return@withContext abortedFailure()
                    return@withContext fail(failure)
                }
            }
            currentCoroutineContext().ensureActive()
            if (!isRunCurrent()) return@withContext abortedFailure()
            val length = staging.length()
            val candidatesOfSize = pinned.filter { it.byteSize == length }
            if (candidatesOfSize.isEmpty()) {
                return@withContext fail(AiModelFailureReason.SIZE_MISMATCH)
            }
            val matched = if (candidatesOfSize.size == 1) {
                candidatesOfSize.first()
            } else {
                val digestHex = digest(staging)
                currentCoroutineContext().ensureActive()
                if (!isRunCurrent()) return@withContext abortedFailure()
                candidatesOfSize.firstOrNull {
                    it.sha256.equals(digestHex, ignoreCase = true)
                } ?: return@withContext fail(AiModelFailureReason.CHECKSUM_MISMATCH)
            }
            when (
                val stageOutcome = verifyAndPromoteStaging(
                    spec = matched,
                    staging = staging,
                    probeFailureSpec = reportSpec,
                    isRunCurrent = isRunCurrent,
                    commitRunIfCurrent = commitRunIfCurrent,
                    cancellation = null,
                    publishPartialOnAbort = false,
                    ensureActive = checkActive
                )
            ) {
                is StageOutcome.Committed -> Result.success(stageOutcome.file)
                StageOutcome.Aborted -> abortedFailure()
                is StageOutcome.Rejected -> fail(stageOutcome.reason)
                StageOutcome.StorageFailed -> installFailure(AiModelFailureReason.STORAGE_FAILURE)
            }
        } catch (e: IOException) {
            Timber.e(e, "Failed to copy the selected ONNX file into the model directory")
            fail(AiModelFailureReason.STORAGE_FAILURE, e)
        } finally {
            val cleanup = AiModelPathInspector.deleteIfExists(staging)
            if (!cleanup.succeeded) {
                Timber.w("Could not delete the import staging file %s", staging.name)
            }
        }
    }

    /**
     * Deletes one model directory, including a partial download and its probe journal.
     *
     * Saved edit records are independent of this directory, so deleting a model never invalidates
     * them; the model is simply downloaded again the next time its tool is used.
     *
     * @return `true` when the directory is gone afterwards.
     */
    fun delete(spec: AiModelSpec): Boolean = withModelFileLock(spec) {
        AiModelPathInspector.deleteRecursivelyIfExists(modelDir(spec)).succeeded
    }

    private fun verifiedFileOnDisk(
        spec: AiModelSpec,
        isRunCurrent: () -> Boolean,
        cancellation: AiModelDownloadCancellation?
    ): File? = withModelFileLock(spec) {
        if (!isRunCurrent() || cancellation?.isCancelled == true) return@withModelFileLock null
        val file = modelFile(spec)
        val state = AiModelPathInspector.inspect(file)
        if (state !is AiModelPathState.Present || !state.regularFile) {
            return@withModelFileLock null
        }
        if (state.size != spec.byteSize) return@withModelFileLock null
        if (!digest(file).equals(spec.sha256, ignoreCase = true)) return@withModelFileLock null
        file
    }

    private suspend fun transfer(
        spec: AiModelSpec,
        url: String,
        staging: File,
        onProgress: (Float) -> Unit,
        cancellation: AiModelDownloadCancellation?
    ): TransferOutcome {
        var response: ModelHttpResponse? = null
        return try {
            val stagingState = AiModelPathInspector.inspect(staging)
            val resumeFrom = when (stagingState) {
                AiModelPathState.Missing -> 0L
                is AiModelPathState.Failed -> {
                    Timber.w(stagingState.error, "Could not inspect staging file %s", staging.name)
                    return TransferOutcome.Failed(AiModelFailureReason.STORAGE_FAILURE)
                }
                is AiModelPathState.Present -> {
                    if (!stagingState.regularFile) {
                        return TransferOutcome.Failed(AiModelFailureReason.STORAGE_FAILURE)
                    }
                    stagingState.size
                }
            }
            val canResume = resumeFrom in 1L until spec.byteSize
            if (resumeFrom > 0L && !canResume) {
                val reset = AiModelPathInspector.deleteIfExists(staging)
                if (!reset.succeeded) {
                    return TransferOutcome.Failed(AiModelFailureReason.STORAGE_FAILURE)
                }
            }
            val start = if (canResume) resumeFrom else 0L
            response = http.open(url, start)
            classifyHttpStatus(response.statusCode)?.let { return TransferOutcome.Failed(it) }
            val append = start > 0L && response.statusCode == HTTP_PARTIAL_CONTENT
            if (!append) {
                val reset = AiModelPathInspector.deleteIfExists(staging)
                if (!reset.succeeded) {
                    return TransferOutcome.Failed(AiModelFailureReason.STORAGE_FAILURE)
                }
            }
            when (
                AiModelTransferHelper.writeBody(
                    spec = spec,
                    partFile = staging,
                    body = response.body,
                    alreadyWritten = if (append) start else 0L,
                    onProgress = onProgress,
                    cancellation = cancellation
                )
            ) {
                AiModelTransferHelper.WriteOutcome.COMPLETE -> TransferOutcome.SUCCESS
                AiModelTransferHelper.WriteOutcome.CANCELLED -> TransferOutcome.CANCELLED
            }
        } catch (e: FileNotFoundException) {
            Timber.e(e, "The model directory became unwritable during the transfer")
            TransferOutcome.Failed(AiModelFailureReason.STORAGE_FAILURE)
        } catch (e: IOException) {
            Timber.w(e, "Model mirror failed; keeping the partial file for the next source")
            TransferOutcome.Failed(AiModelFailureReason.TRANSPORT)
        } catch (e: SecurityException) {
            Timber.w(e, "Model download was denied by the platform")
            TransferOutcome.Failed(AiModelFailureReason.TRANSPORT)
        } finally {
            runCatching { response?.body?.close() }
                .onFailure { Timber.w(it, "Failed to close a model response body") }
        }
    }

    private fun seedDownloadStagingFromPart(
        spec: AiModelSpec,
        staging: File,
        isRunCurrent: () -> Boolean,
        cancellation: AiModelDownloadCancellation?
    ) {
        beforeSeedDownloadStagingHook?.invoke()
        if (!isRunCurrent() || cancellation?.isCancelled == true) return
        withModelFileLock(spec) {
            if (!isRunCurrent() || cancellation?.isCancelled == true) return@withModelFileLock
            val shared = partFile(spec)
            val sharedState = AiModelPathInspector.inspect(shared)
            when (sharedState) {
                AiModelPathState.Missing -> return@withModelFileLock
                is AiModelPathState.Failed -> {
                    Timber.w(sharedState.error, "Could not inspect the shared partial file")
                    return@withModelFileLock
                }
                is AiModelPathState.Present -> {
                    if (!sharedState.regularFile) {
                        Timber.w("Shared partial path %s is not a regular file", shared.name)
                        return@withModelFileLock
                    }
                    if (sharedState.size <= 0L || sharedState.size >= spec.byteSize) {
                        val deleted = AiModelPathInspector.deleteIfExists(shared)
                        if (!deleted.succeeded) {
                            Timber.w("Could not delete the invalid partial file %s", shared.name)
                        }
                        return@withModelFileLock
                    }
                }
            }
            val stagingState = AiModelPathInspector.inspect(staging)
            when (stagingState) {
                is AiModelPathState.Failed -> {
                    Timber.w(stagingState.error, "Could not inspect the staging file %s", staging.name)
                    return@withModelFileLock
                }
                is AiModelPathState.Present -> {
                    if (!stagingState.regularFile) return@withModelFileLock
                    val deleted = AiModelPathInspector.deleteIfExists(staging)
                    if (!deleted.succeeded) {
                        Timber.w("Could not reset the new staging file %s", staging.name)
                        return@withModelFileLock
                    }
                }
                AiModelPathState.Missing -> Unit
            }
            if (shared.renameTo(staging)) return@withModelFileLock
            try {
                shared.copyTo(staging, overwrite = true)
                val deleted = AiModelPathInspector.deleteIfExists(shared)
                if (!deleted.succeeded) {
                    Timber.w("Could not delete the copied partial file %s", shared.name)
                }
            } catch (e: IOException) {
                Timber.w(e, "Could not seed the download staging file from the partial file")
                AiModelPathInspector.deleteIfExists(staging)
            } catch (e: SecurityException) {
                Timber.w(e, "Could not seed the download staging file from the partial file")
                AiModelPathInspector.deleteIfExists(staging)
            }
        }
    }

    private fun verifyStagingFile(spec: AiModelSpec, staging: File): AiModelFailureReason? {
        val state = AiModelPathInspector.inspect(staging)
        if (state is AiModelPathState.Failed) return AiModelFailureReason.STORAGE_FAILURE
        if (state !is AiModelPathState.Present || !state.regularFile) {
            return AiModelFailureReason.SIZE_MISMATCH
        }
        if (state.size != spec.byteSize) return AiModelFailureReason.SIZE_MISMATCH
        if (!digest(staging).equals(spec.sha256, ignoreCase = true)) {
            return AiModelFailureReason.CHECKSUM_MISMATCH
        }
        return null
    }

    /** Test seam observed just before the promotion file swap (only the model file lock is held). */
    internal var beforePromoteHook: (() -> Unit)? = null

    /** Test seam observed after the promotion file swap and before commit linearization. */
    internal var afterPromoteHook: (() -> Unit)? = null

    /** Test seam observed before the success probe is written (backup is still retained). */
    internal var beforeSuccessProbeRecordHook: (() -> Unit)? = null

    /** Test seam observed before the old-model backup is removed after a successful transaction. */
    internal var beforeBackupDeleteHook: (() -> Unit)? = null

    /** Test seam observed after the old-model backup was removed; exceptions cannot roll back. */
    internal var afterBackupDeleteHook: (() -> Unit)? = null

    /** Test seam replacing the file swap primitive to inject promotion failures. */
    internal var promoteFileOverride: ((source: File, target: File) -> Boolean)? = null

    private sealed interface StageOutcome {
        data class Committed(val file: File) : StageOutcome

        data class Rejected(val reason: AiModelFailureReason) : StageOutcome

        data object Aborted : StageOutcome

        data object StorageFailed : StageOutcome
    }

    private enum class RecoveryOutcome {
        None,
        Recovered,
        Failed,
        Aborted
    }

    /**
     * Verifies the unique [staging] file and promotes it inside the per-model file transaction.
     *
     * The staging path belongs to this attempt only, so no competing transaction can rewrite bytes
     * between verification and promotion. The old model stays as a backup until promotion, probe
     * persistence and the final run-state confirmation all succeeded; on rejection the candidate is
     * removed, while aborted/rolled-back downloads leave the staging file for [download]'s finally
     * to publish back to the shared resumable `.part`.
     */
    private fun verifyAndPromoteStaging(
        spec: AiModelSpec,
        staging: File,
        probeFailureSpec: AiModelSpec,
        isRunCurrent: () -> Boolean,
        commitRunIfCurrent: () -> Boolean,
        cancellation: AiModelDownloadCancellation?,
        publishPartialOnAbort: Boolean,
        ensureActive: () -> Unit
    ): StageOutcome = withModelFileLock(spec) {
        fun stale(): Boolean = !isRunCurrent() || cancellation?.isCancelled == true
        fun discardStaging() {
            val deleted = AiModelPathInspector.deleteIfExists(staging)
            if (!deleted.succeeded) {
                Timber.w("Could not delete the rejected staging file %s", staging.name)
            }
        }
        fun publishOnAbort(verified: Boolean) {
            if (publishPartialOnAbort && AiModelPathInspector.inspect(staging) != AiModelPathState.Missing) {
                publishOrDiscardStagingLocked(
                    spec = spec,
                    staging = staging,
                    currentRun = isRunCurrent(),
                    verified = verified
                )
            }
        }

        ensureActive()
        if (stale()) {
            publishOnAbort(verified = false)
            return@withModelFileLock StageOutcome.Aborted
        }
        if (!ensureRecoveredBeforeSideEffectLocked(spec)) {
            return@withModelFileLock StageOutcome.StorageFailed
        }
        val failure = verifyStagingFile(spec, staging)
        if (failure != null) {
            discardStaging()
            ensureActive()
            if (stale()) return@withModelFileLock StageOutcome.Aborted
            return@withModelFileLock StageOutcome.Rejected(failure)
        }
        ensureActive()
        if (stale()) {
            publishOnAbort(verified = true)
            return@withModelFileLock StageOutcome.Aborted
        }
        val compatible = variantCompatibility.accepts(staging, spec.variantHint)
        ensureActive()
        if (!compatible) {
            if (stale()) {
                publishOnAbort(verified = true)
                return@withModelFileLock StageOutcome.Aborted
            }
            discardStaging()
            return@withModelFileLock StageOutcome.Rejected(AiModelFailureReason.INCOMPATIBLE)
        }
        if (stale()) {
            publishOnAbort(verified = true)
            return@withModelFileLock StageOutcome.Aborted
        }
        val outcome = promoteVerifiedFileLocked(
            spec = spec,
            staging = staging,
            probeFailureSpec = probeFailureSpec,
            isRunCurrent = isRunCurrent,
            commitRunIfCurrent = commitRunIfCurrent,
            cancellation = cancellation,
            ensureActive = ensureActive
        )
        if (outcome !is StageOutcome.Committed) {
            publishOnAbort(verified = true)
        }
        outcome
    }

    private fun promoteVerifiedFileLocked(
        spec: AiModelSpec,
        staging: File,
        probeFailureSpec: AiModelSpec,
        isRunCurrent: () -> Boolean,
        commitRunIfCurrent: () -> Boolean,
        cancellation: AiModelDownloadCancellation?,
        ensureActive: () -> Unit
    ): StageOutcome {
        fun stale(): Boolean = !isRunCurrent() || cancellation?.isCancelled == true
        fun failureProbe(): StageOutcome {
            val active = try {
                ensureActive()
                true
            } catch (cancelled: CancellationException) {
                Timber.i(cancelled, "Skipping failure probe for a cancelled transaction")
                false
            }
            if (!active || stale() || !commitRunIfCurrent()) return StageOutcome.Aborted
            probes.record(
                probeFailureSpec,
                AiModelProbeOutcome.FAILED,
                AiModelFailureReason.STORAGE_FAILURE
            )
            return StageOutcome.StorageFailed
        }

        val finalFile = modelFile(spec)
        var snapshot: AiModelProbeSnapshot? = null
        var oldModelExisted = false
        var backupFile: File? = null
        var backupMovedOriginal = false
        var promoteAttempted = false
        var promoted = false
        var probeWriteStarted = false
        var committedFinal = false

        fun writeJournal(phase: AiModelRecoveryPhase): Boolean {
            val journalSnapshot = snapshot ?: return false
            val action = when {
                phase == AiModelRecoveryPhase.COMMITTING -> AiModelRecoveryAction.FINISH_COMMIT
                oldModelExisted -> AiModelRecoveryAction.RESTORE_BACKUP
                else -> AiModelRecoveryAction.REMOVE_FINAL
            }
            val state = AiModelRecoveryState(
                phase = phase,
                finalFileName = finalFile.name,
                stagingFileName = staging.name,
                backupFileName = backupFile?.name,
                oldModelExisted = oldModelExisted,
                action = action,
                probeSnapshot = journalSnapshot
            )
            return try {
                beforeRecoveryJournalWriteHook?.invoke(phase)
                probes.writeRecovery(spec, state)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                if (error is SimulatedProcessCrashException) throw error
                Timber.w(error, "Could not persist recovery journal phase %s", phase)
                false
            }
        }

        fun performRollbackLocked(): Boolean {
            if (committedFinal) return true
            val journalSnapshot = snapshot ?: return false
            if (promoted) moveFinalBackToStagingLocked(staging, finalFile)
            var modelRestored = true
            if (oldModelExisted) {
                val backup = backupFile
                val backupState = if (backup == null) {
                    AiModelPathState.Missing
                } else {
                    AiModelPathInspector.inspect(backup)
                }
                modelRestored = when (backupState) {
                    AiModelPathState.Missing -> {
                        val finalState = AiModelPathInspector.inspect(finalFile)
                        finalState is AiModelPathState.Present && finalState.regularFile
                    }
                    is AiModelPathState.Failed -> false
                    is AiModelPathState.Present -> {
                        if (!backupState.regularFile || backup == null) {
                            false
                        } else {
                            restoreOldModelLocked(
                                finalFile = finalFile,
                                backup = backup,
                                backupMovedOriginal = backupMovedOriginal,
                                finalModified = promoted || promoteAttempted,
                                keepBackup = true
                            )
                        }
                    }
                }
            } else if (promoted || promoteAttempted) {
                modelRestored = deleteFinalFile(finalFile)
            }
            if (!modelRestored) {
                if (probeWriteStarted) probes.clear(spec)
                return false
            }
            val probeRestored = if (!probeWriteStarted) {
                true
            } else {
                restoreProbeSnapshotResult(spec, journalSnapshot)
            }
            if (!probeRestored) {
                probes.clear(spec)
                return false
            }
            if (oldModelExisted && backupFile != null) {
                val cleanup = AiModelPathInspector.deleteIfExists(backupFile!!)
                if (!cleanup.succeeded) return false
            }
            if (!probes.clearRecovery(spec)) return false
            backupFile = null
            return true
        }

        fun rollbackOutcome(onSuccess: StageOutcome): StageOutcome =
            if (performRollbackLocked()) onSuccess else StageOutcome.StorageFailed

        try {
            ensureActive()
            if (stale()) return StageOutcome.Aborted
            if (!ensureRecoveredBeforeSideEffectLocked(spec)) {
                return StageOutcome.StorageFailed
            }
            beforePromoteHook?.invoke()
            ensureActive()
            if (stale()) return StageOutcome.Aborted
            val parent = finalFile.parentFile
            if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
                return failureProbe()
            }
            val captured = try {
                beforeProbeSnapshotHook?.invoke()
                probes.snapshot(spec).getOrThrow()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Timber.w(error, "Could not snapshot the probe journal before promotion")
                return StageOutcome.StorageFailed
            }
            snapshot = captured
            val finalState = AiModelPathInspector.inspect(finalFile)
            when (finalState) {
                is AiModelPathState.Failed -> {
                    Timber.w(finalState.error, "Could not inspect the model path before promotion")
                    return StageOutcome.StorageFailed
                }
                is AiModelPathState.Present -> if (!finalState.regularFile) {
                    Timber.w("Model path %s is not a regular file", finalFile.name)
                    return StageOutcome.StorageFailed
                }
                AiModelPathState.Missing -> Unit
            }
            oldModelExisted = finalState is AiModelPathState.Present
            backupFile = if (oldModelExisted) {
                File(finalFile.parentFile, "${finalFile.name}.bak-${UUID.randomUUID()}")
            } else {
                null
            }
            val initialWritten = try {
                writeJournal(AiModelRecoveryPhase.PREPARED)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                if (error is SimulatedProcessCrashException) throw error
                Timber.w(error, "Could not persist the recovery journal")
                false
            }
            if (!initialWritten) return StageOutcome.StorageFailed
            promotionStageHook?.invoke(AiModelPromotionStage.JOURNAL_PREPARED)
            if (!writeJournal(AiModelRecoveryPhase.PREPARING_BACKUP)) {
                probes.clearRecovery(spec)
                return StageOutcome.StorageFailed
            }
            val backup = backupFile
            if (oldModelExisted && backup != null) {
                if (finalFile.renameTo(backup)) {
                    backupMovedOriginal = true
                } else {
                    val copied = try {
                        finalFile.copyTo(backup, overwrite = true)
                        isRegularFileStrict(backup)
                    } catch (e: IOException) {
                        Timber.e(e, "Failed to back up the previous model file %s", finalFile.name)
                        false
                    } catch (e: SecurityException) {
                        Timber.e(e, "Failed to back up the previous model file %s", finalFile.name)
                        false
                    }
                    if (!copied) {
                        AiModelPathInspector.deleteIfExists(backup)
                        if (!performRollbackLocked()) return StageOutcome.StorageFailed
                        return failureProbe()
                    }
                }
            }
            if (!writeJournal(AiModelRecoveryPhase.BACKUP_READY)) {
                return rollbackOutcome(StageOutcome.StorageFailed)
            }
            promotionStageHook?.invoke(AiModelPromotionStage.BACKUP_CREATED)
            ensureActive()
            if (stale()) return rollbackOutcome(StageOutcome.Aborted)
            if (!writeJournal(AiModelRecoveryPhase.PROMOTING)) {
                return rollbackOutcome(StageOutcome.StorageFailed)
            }
            promoteAttempted = true
            ensureActive()
            if (!promote(staging, finalFile)) {
                if (!performRollbackLocked()) return StageOutcome.StorageFailed
                return failureProbe()
            }
            promoted = true
            if (!writeJournal(AiModelRecoveryPhase.PROMOTED)) {
                return rollbackOutcome(StageOutcome.StorageFailed)
            }
            promotionStageHook?.invoke(AiModelPromotionStage.MODEL_PROMOTED)
            afterPromoteHook?.invoke()
            ensureActive()
            if (stale() || !commitRunIfCurrent()) return rollbackOutcome(StageOutcome.Aborted)

            ensureActive()
            if (stale() || !commitRunIfCurrent()) return rollbackOutcome(StageOutcome.Aborted)
            if (!writeJournal(AiModelRecoveryPhase.PROBE_WRITING)) {
                return rollbackOutcome(StageOutcome.StorageFailed)
            }
            probeWriteStarted = true
            beforeSuccessProbeRecordHook?.invoke()
            ensureActive()
            if (stale() || !commitRunIfCurrent()) return rollbackOutcome(StageOutcome.Aborted)
            val recorded = probes.record(spec, AiModelProbeOutcome.SUCCEEDED, null)
            if (!recorded) {
                return rollbackOutcome(StageOutcome.StorageFailed)
            }
            if (!writeJournal(AiModelRecoveryPhase.PROBE_WRITTEN)) {
                return rollbackOutcome(StageOutcome.StorageFailed)
            }
            promotionStageHook?.invoke(AiModelPromotionStage.PROBE_RECORDED)
            ensureActive()
            if (stale() || !commitRunIfCurrent()) return rollbackOutcome(StageOutcome.Aborted)
            ensureActive()
            if (stale() || !commitRunIfCurrent()) return rollbackOutcome(StageOutcome.Aborted)

            val staleCleanup = deleteStaleFilesLocked(
                spec = spec,
                keepNames = setOfNotNull(
                    finalFile.name,
                    backupFile?.name,
                    PROBE_FILE_NAME,
                    RECOVERY_FILE_NAME
                )
            )
            if (!staleCleanup) return rollbackOutcome(StageOutcome.StorageFailed)
            ensureActive()
            if (stale() || !commitRunIfCurrent()) return rollbackOutcome(StageOutcome.Aborted)

            ensureActive()
            if (stale() || !commitRunIfCurrent()) return rollbackOutcome(StageOutcome.Aborted)
            beforeBackupDeleteHook?.invoke()
            ensureActive()
            if (stale() || !commitRunIfCurrent()) return rollbackOutcome(StageOutcome.Aborted)
            if (!writeJournal(AiModelRecoveryPhase.COMMITTING)) {
                return rollbackOutcome(StageOutcome.StorageFailed)
            }
            promotionStageHook?.invoke(AiModelPromotionStage.COMMIT_LINEARIZED)
            val backupToDelete = backupFile
            if (oldModelExisted && backupToDelete != null) {
                val deleted = AiModelPathInspector.deleteIfExists(backupToDelete)
                if (!deleted.succeeded) {
                    return StageOutcome.StorageFailed
                }
                backupFile = null
            }
            promotionStageHook?.invoke(AiModelPromotionStage.BACKUP_DELETED)
            if (!probes.clearRecovery(spec)) return StageOutcome.StorageFailed
            committedFinal = true
            afterBackupDeleteHook?.let { hook ->
                runCatching { hook() }.onFailure {
                    Timber.w(it, "After-commit backup cleanup hook failed")
                }
            }
            return StageOutcome.Committed(finalFile)
        } catch (cancelled: CancellationException) {
            if (!committedFinal) performRollbackLocked()
            throw cancelled
        } catch (error: Throwable) {
            if (error is SimulatedProcessCrashException) throw error
            if (committedFinal) {
                Timber.w(error, "After-commit cleanup failed after the backup was removed")
                return StageOutcome.Committed(finalFile)
            }
            Timber.e(error, "Model promotion failed")
            val preserveProbe = probeWriteStarted
            if (!performRollbackLocked()) return StageOutcome.StorageFailed
            return if (preserveProbe) StageOutcome.StorageFailed else failureProbe()
        }
    }

    private fun ensureRecoveredBeforeSideEffectLocked(spec: AiModelSpec): Boolean {
        return try {
            recoverPendingTransactionLocked(spec) != false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            Timber.w(error, "Pending recovery for %s could not be checked", spec.id)
            false
        }
    }

    private fun moveFinalBackToStagingLocked(staging: File, finalFile: File) {
        val finalState = AiModelPathInspector.inspect(finalFile)
        if (finalState !is AiModelPathState.Present || !finalState.regularFile) return
        val stagingState = AiModelPathInspector.inspect(staging)
        if (stagingState is AiModelPathState.Present) {
            val deleted = AiModelPathInspector.deleteIfExists(staging)
            if (!deleted.succeeded) {
                Timber.w("Could not replace the rolled-back staging file %s", staging.name)
            }
        }
        if (finalFile.renameTo(staging)) return
        try {
            finalFile.copyTo(staging, overwrite = true)
        } catch (e: IOException) {
            Timber.e(e, "Could not preserve the rolled-back model bytes")
        } catch (e: SecurityException) {
            Timber.e(e, "Could not preserve the rolled-back model bytes")
        }
        deleteFinalFile(finalFile)
    }

    private fun restoreProbeSnapshotResult(spec: AiModelSpec, snapshot: AiModelProbeSnapshot): Boolean {
        return try {
            beforeProbeRestoreHook?.invoke()
            probes.restore(spec, snapshot)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            Timber.w(error, "Could not restore the probe journal of %s", spec.id)
            false
        }
    }

    private fun restoreOldModelLocked(
        finalFile: File,
        backup: File?,
        backupMovedOriginal: Boolean,
        finalModified: Boolean,
        keepBackup: Boolean
    ): Boolean {
        if (backup == null) return true
        if (!finalModified && !backupMovedOriginal) {
            if (keepBackup) return true
            return deleteBackupFile(backup)
        }
        backupRestoreOverride?.let { override ->
            val restored = try {
                override(backup, finalFile)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Timber.w(error, "Backup restore override failed for %s", finalFile.name)
                false
            }
            if (!restored) return false
            if (keepBackup) {
                val state = AiModelPathInspector.inspect(finalFile)
                return state is AiModelPathState.Present && state.regularFile
            }
            return deleteBackupFile(backup)
        }
        if (keepBackup) {
            return try {
                backup.copyTo(finalFile, overwrite = true)
                isRegularFileStrict(finalFile)
            } catch (e: IOException) {
                Timber.e(e, "Could not restore the previous model file %s", finalFile.name)
                false
            } catch (e: SecurityException) {
                Timber.e(e, "Could not restore the previous model file %s", finalFile.name)
                false
            }
        }
        if (!deleteFinalFile(finalFile)) {
            Timber.w("Could not remove the current model file before restoring %s", finalFile.name)
            return false
        }
        if (backup.renameTo(finalFile)) return true
        return try {
            backup.copyTo(finalFile, overwrite = true)
            if (isRegularFileStrict(finalFile)) {
                deleteBackupFile(backup)
            } else {
                Timber.e("Could not restore the previous model file %s", finalFile.name)
                false
            }
        } catch (e: IOException) {
            Timber.e(e, "Could not restore the previous model file %s", finalFile.name)
            false
        } catch (e: SecurityException) {
            Timber.e(e, "Could not restore the previous model file %s", finalFile.name)
            false
        }
    }

    private fun recoverPendingTransactionLocked(spec: AiModelSpec): Boolean? {
        val read = probes.readRecovery(spec)
        if (read.isFailure) {
            Timber.w(
                read.exceptionOrNull(),
                "Pending recovery journal of %s could not be read",
                spec.id
            )
            return false
        }
        val state = read.getOrNull() ?: return null
        val finalFile = File(modelDir(spec), state.finalFileName)
        val stagingFile = state.stagingFileName?.let { File(modelsRootDir, it) }
        val backupFile = state.backupFileName?.let { File(modelDir(spec), it) }
        if (state.phase == AiModelRecoveryPhase.COMMITTING) {
            val finalState = AiModelPathInspector.inspect(finalFile)
            if (finalState !is AiModelPathState.Present || !finalState.regularFile) {
                Timber.w("Committed model %s is missing during recovery", finalFile.name)
                return false
            }
            if (backupFile != null) {
                val deleted = AiModelPathInspector.deleteIfExists(backupFile)
                if (!deleted.succeeded) return false
            }
            if (stagingFile != null) {
                val stagingState = AiModelPathInspector.inspect(stagingFile)
                if (stagingState !is AiModelPathState.Missing) {
                    val deleted = AiModelPathInspector.deleteIfExists(stagingFile)
                    if (!deleted.succeeded) return false
                }
            }
            return probes.clearRecovery(spec)
        }
        var modelRestored = true
        if (state.oldModelExisted) {
            val backupState = if (backupFile == null) {
                AiModelPathState.Missing
            } else {
                AiModelPathInspector.inspect(backupFile)
            }
            modelRestored = when (backupState) {
                AiModelPathState.Missing -> {
                    val finalState = AiModelPathInspector.inspect(finalFile)
                    finalState is AiModelPathState.Present && finalState.regularFile
                }
                is AiModelPathState.Failed -> false
                is AiModelPathState.Present -> {
                    if (!backupState.regularFile || backupFile == null) {
                        false
                    } else {
                        restoreOldModelLocked(
                            finalFile = finalFile,
                            backup = backupFile,
                            backupMovedOriginal = true,
                            finalModified = true,
                            keepBackup = true
                        )
                    }
                }
            }
        } else {
            modelRestored = deleteFinalFile(finalFile)
        }
        val probeWasTouched = when (state.phase) {
            AiModelRecoveryPhase.PROBE_WRITING,
            AiModelRecoveryPhase.PROBE_WRITTEN,
            AiModelRecoveryPhase.COMMITTING -> true
            else -> false
        }
        if (!modelRestored) {
            if (probeWasTouched) probes.clear(spec)
            return false
        }
        val probeRestored = if (!probeWasTouched) {
            true
        } else {
            restoreProbeSnapshotResult(spec, state.probeSnapshot)
        }
        if (!probeRestored) {
            probes.clear(spec)
            return false
        }
        if (stagingFile != null) {
            val stagingState = AiModelPathInspector.inspect(stagingFile)
            if (stagingState !is AiModelPathState.Missing) {
                val deleted = AiModelPathInspector.deleteIfExists(stagingFile)
                if (!deleted.succeeded) return false
            }
        }
        if (state.oldModelExisted && backupFile != null) {
            val deleted = AiModelPathInspector.deleteIfExists(backupFile)
            if (!deleted.succeeded) return false
        }
        return probes.clearRecovery(spec)
    }

    private fun isRegularFileStrict(file: File): Boolean {
        val state = AiModelPathInspector.inspect(file)
        return state is AiModelPathState.Present && state.regularFile
    }

    private fun deleteBackupFile(backup: File): Boolean {
        val outcome = AiModelPathInspector.deleteIfExists(backup)
        if (!outcome.succeeded) {
            Timber.w("Could not delete the old model backup %s", backup.name)
        }
        return outcome.succeeded
    }

    private fun deleteFinalFile(finalFile: File): Boolean {
        val outcome = AiModelPathInspector.deleteIfExists(finalFile)
        if (!outcome.succeeded) {
            Timber.w("Could not remove the failed model file %s", finalFile.name)
        }
        return outcome.succeeded
    }

    private fun promote(source: File, finalFile: File): Boolean {
        promoteFileOverride?.let { override -> return override(source, finalFile) }
        val parent = finalFile.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
            Timber.e("Could not create the model directory for %s", finalFile.name)
            return false
        }
        if (source.renameTo(finalFile)) return true
        return try {
            source.copyTo(finalFile, overwrite = true)
            isRegularFileStrict(finalFile) &&
                AiModelPathInspector.deleteIfExists(source).succeeded
        } catch (e: IOException) {
            Timber.e(e, "Failed to move the verified model into place")
            false
        } catch (e: SecurityException) {
            Timber.e(e, "Failed to move the verified model into place")
            false
        }
    }

    private fun publishOrDiscardStagingLocked(
        spec: AiModelSpec,
        staging: File,
        currentRun: Boolean,
        verified: Boolean
    ) {
        val stagingState = AiModelPathInspector.inspect(staging)
        when (stagingState) {
            AiModelPathState.Missing -> return
            is AiModelPathState.Failed -> {
                Timber.w(stagingState.error, "Could not inspect staging file %s", staging.name)
                return
            }
            is AiModelPathState.Present -> if (!stagingState.regularFile) {
                Timber.w("Staging path %s is not a regular file", staging.name)
                return
            }
        }
        val presentStaging = stagingState as AiModelPathState.Present
        val target = partFile(spec)
        val targetState = AiModelPathInspector.inspect(target)
        if (targetState is AiModelPathState.Failed) {
            Timber.w(targetState.error, "Could not inspect the shared partial file")
            AiModelPathInspector.deleteIfExists(staging)
            return
        }
        val length = presentStaging.size
        // Only verified content may back the reusable cache. While unverified, a current run may
        // publish only a legitimate short prefix (strictly smaller than the pinned model) for
        // Range resume; an unverified full-length or unprovable file is discarded. A stale run
        // never overwrites another run's shared cache and only publishes verified bytes when no
        // competing partial file exists.
        val targetMissing = targetState is AiModelPathState.Missing
        val allowed = if (verified) {
            currentRun || targetMissing
        } else {
            currentRun && length in 1L until spec.byteSize
        }
        if (!allowed || length <= 0L) {
            val cleanup = AiModelPathInspector.deleteIfExists(staging)
            if (!cleanup.succeeded) {
                Timber.w("Could not discard the staging file %s", staging.name)
            }
            return
        }
        val parent = target.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
            Timber.w("Could not recreate the model directory for %s", spec.id)
            return
        }
        if (targetState is AiModelPathState.Present) {
            val deleted = AiModelPathInspector.deleteIfExists(target)
            if (!deleted.succeeded) {
                Timber.w("Could not replace the partial file %s", target.name)
                AiModelPathInspector.deleteIfExists(staging)
                return
            }
        }
        if (staging.renameTo(target)) return
        try {
            staging.copyTo(target, overwrite = true)
            val cleanup = AiModelPathInspector.deleteIfExists(staging)
            if (!cleanup.succeeded) {
                Timber.w("Could not delete the published staging file %s", staging.name)
            }
        } catch (e: IOException) {
            Timber.w(e, "Could not publish the staging file as the resumable partial file")
        } catch (e: SecurityException) {
            Timber.w(e, "Could not publish the staging file as the resumable partial file")
        }
    }

    private fun deleteStaleFilesLocked(spec: AiModelSpec, keepNames: Set<String>): Boolean {
        var success = true
        modelDir(spec).listFiles()?.forEach { file ->
            if (file.name in keepNames) return@forEach
            val deleted = AiModelPathInspector.deleteRecursivelyIfExists(file)
            if (!deleted.succeeded) {
                Timber.w("Failed to delete a stale model file in %s", spec.id)
                success = false
            }
        }
        return success
    }

    private fun ensureModelDir(spec: AiModelSpec): Boolean {
        if (modelDir(spec).isDirectory) return true
        val created = modelDir(spec).mkdirs()
        if (!created) Timber.e("Model directory could not be created for %s", spec.id)
        return created || modelDir(spec).isDirectory
    }

    private fun ensureModelsRoot(): Boolean {
        if (modelsRootDir.isDirectory) return true
        val created = modelsRootDir.mkdirs()
        if (!created) Timber.e("Model root could not be created")
        return created || modelsRootDir.isDirectory
    }

    private fun createStagingFile(prefix: String): File =
        File.createTempFile(prefix, ".part", modelsRootDir)

    /**
     * Chooses the user-facing reason from the per-mirror outcomes.
     *
     * Verification failures win over transport noise because they prove bytes arrived; permanent
     * access failures only become the headline when every mirror agreed on them.
     */
    private fun aggregateFailures(failures: List<AiModelFailureReason>): AiModelFailureReason {
        if (failures.isEmpty()) return AiModelFailureReason.TRANSPORT
        val verification = failures.firstOrNull {
            it == AiModelFailureReason.CHECKSUM_MISMATCH ||
                it == AiModelFailureReason.SIZE_MISMATCH ||
                it == AiModelFailureReason.INCOMPATIBLE
        }
        if (verification != null) return verification
        if (failures.any { it == AiModelFailureReason.STORAGE_FAILURE }) {
            return AiModelFailureReason.STORAGE_FAILURE
        }
        if (failures.all { it == AiModelFailureReason.SOURCE_GONE }) {
            return AiModelFailureReason.SOURCE_GONE
        }
        if (failures.all { it == AiModelFailureReason.SOURCE_DENIED }) {
            return AiModelFailureReason.SOURCE_DENIED
        }
        return AiModelFailureReason.TRANSPORT
    }

    private fun classifyHttpStatus(statusCode: Int): AiModelFailureReason? = when {
        statusCode in 200..299 -> null
        statusCode == 401 || statusCode == 403 -> AiModelFailureReason.SOURCE_DENIED
        statusCode == 404 || statusCode == 410 -> AiModelFailureReason.SOURCE_GONE
        else -> AiModelFailureReason.TRANSPORT
    }

    private fun canRecordFailure(
        ensureActive: () -> Unit,
        isRunCurrent: () -> Boolean,
        cancellation: AiModelDownloadCancellation?,
        commitRunIfCurrent: () -> Boolean
    ): Boolean {
        val active = try {
            ensureActive()
            true
        } catch (cancelled: CancellationException) {
            Timber.i(cancelled, "Skipping failure probe for a cancelled transaction")
            false
        }
        if (!active || cancellation?.isCancelled == true || !isRunCurrent()) return false
        return commitRunIfCurrent()
    }

    private fun installFailure(
        reason: AiModelFailureReason,
        cause: Throwable? = null
    ): Result<File> = Result.failure(
        AiModelInstallException(reason, "AI model install failed: $reason", cause)
    )

    /** Aborted because the caller run was cancelled or superseded; no probe/file side effects. */
    private fun abortedFailure(): Result<File> =
        installFailure(AiModelFailureReason.TRANSPORT)

    private sealed interface TransferOutcome {

        data object SUCCESS : TransferOutcome

        data object CANCELLED : TransferOutcome

        data class Failed(val reason: AiModelFailureReason) : TransferOutcome
    }

    private companion object {
        private const val HTTP_PARTIAL_CONTENT = 206
        private const val DOWNLOAD_STAGING_PREFIX = ".download-"
        private const val IMPORT_STAGING_PREFIX = ".import-"
        private const val PROBE_FILE_NAME = ".probe.properties"
        private const val RECOVERY_FILE_NAME = ".recovery.properties"
        private val MODEL_FILE_LOCKS = ConcurrentHashMap<String, ReentrantLock>()
        private val NOT_PROBED_RESULT = AiModelProbeResult(
            outcome = AiModelProbeOutcome.NOT_PROBED,
            failureReason = null,
            probedAtMillis = 0L
        )
    }
}
