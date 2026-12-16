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
        val file = modelFile(spec)
        return spec.hasPinnedArtifact && file.isFile && file.length() == spec.byteSize
    }

    /** The last real probe recorded for [spec], or a "not probed" result. */
    fun lastProbeResult(spec: AiModelSpec): AiModelProbeResult = probes.read(spec)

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
                if (commitRunIfCurrent()) {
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
                if (commitRunIfCurrent()) {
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
                if (commitRunIfCurrent()) {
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
            seedDownloadStagingFromPart(spec, staging)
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
                val current = isRunCurrent()
                if (!current) {
                    publishOrDiscardStagingLocked(
                        spec = spec,
                        staging = staging,
                        currentRun = false,
                        verified = false
                    )
                    return@withModelFileLock abortedFailure()
                }
                publishOrDiscardStagingLocked(
                    spec = spec,
                    staging = staging,
                    currentRun = true,
                    verified = false
                )
                if (cancellation?.isCancelled == true) {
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
            if (staging.exists()) {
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
        val reportSpec = pinned.first()
        fun fail(
            reason: AiModelFailureReason,
            cause: Throwable? = null
        ): Result<File> = withModelFileLock(reportSpec) {
            if (!commitRunIfCurrent()) return@withModelFileLock abortedFailure()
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
            if (staging.exists() && !staging.delete()) {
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
        val directory = modelDir(spec)
        if (!directory.exists()) return@withModelFileLock true
        directory.deleteRecursively()
    }

    private fun verifiedFileOnDisk(
        spec: AiModelSpec,
        isRunCurrent: () -> Boolean,
        cancellation: AiModelDownloadCancellation?
    ): File? = withModelFileLock(spec) {
        if (!isRunCurrent() || cancellation?.isCancelled == true) return@withModelFileLock null
        val file = modelFile(spec)
        if (!file.isFile) return@withModelFileLock null
        if (file.length() != spec.byteSize) return@withModelFileLock null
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
            val resumeFrom = staging.takeIf { it.isFile }?.length() ?: 0L
            val canResume = resumeFrom in 1L until spec.byteSize
            if (resumeFrom > 0L && !canResume && !staging.delete()) {
                Timber.w("Could not reset an invalid staging file %s", staging.name)
            }
            val start = if (canResume) resumeFrom else 0L
            response = http.open(url, start)
            classifyHttpStatus(response.statusCode)?.let { return TransferOutcome.Failed(it) }
            val append = start > 0L && response.statusCode == HTTP_PARTIAL_CONTENT
            if (!append && staging.exists() && !staging.delete()) {
                Timber.w("Could not reset the staging file %s before a full transfer", staging.name)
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

    private fun seedDownloadStagingFromPart(spec: AiModelSpec, staging: File) {
        withModelFileLock(spec) {
            val shared = partFile(spec)
            if (!shared.isFile) return@withModelFileLock
            val length = shared.length()
            if (length <= 0L || length >= spec.byteSize) {
                if (!shared.delete()) {
                    Timber.w("Could not delete the invalid partial file %s", shared.name)
                }
                return@withModelFileLock
            }
            if (staging.exists() && !staging.delete()) {
                Timber.w("Could not reset the new staging file %s", staging.name)
                return@withModelFileLock
            }
            if (shared.renameTo(staging)) return@withModelFileLock
            try {
                shared.copyTo(staging, overwrite = true)
                if (!shared.delete()) {
                    Timber.w("Could not delete the copied partial file %s", shared.name)
                }
            } catch (e: IOException) {
                Timber.w(e, "Could not seed the download staging file from the partial file")
                if (staging.exists() && !staging.delete()) {
                    Timber.w("Could not clean the failed staging file %s", staging.name)
                }
            } catch (e: SecurityException) {
                Timber.w(e, "Could not seed the download staging file from the partial file")
                if (staging.exists() && !staging.delete()) {
                    Timber.w("Could not clean the failed staging file %s", staging.name)
                }
            }
        }
    }

    private fun verifyStagingFile(spec: AiModelSpec, staging: File): AiModelFailureReason? {
        if (!staging.isFile || staging.length() != spec.byteSize) {
            return AiModelFailureReason.SIZE_MISMATCH
        }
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
            if (staging.exists() && !staging.delete()) {
                Timber.w("Could not delete the rejected staging file %s", staging.name)
            }
        }
        fun publishOnAbort(verified: Boolean) {
            if (publishPartialOnAbort && staging.exists()) {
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
        if (outcome !is StageOutcome.Committed && staging.exists()) {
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
        fun failureProbe(): StageOutcome = if (commitRunIfCurrent()) {
            probes.record(
                probeFailureSpec,
                AiModelProbeOutcome.FAILED,
                AiModelFailureReason.STORAGE_FAILURE
            )
            StageOutcome.StorageFailed
        } else {
            StageOutcome.Aborted
        }

        val finalFile = modelFile(spec)
        var backup: File? = null
        var backupMovedOriginal = false
        var promoteAttempted = false
        var promoted = false
        var probeWriteStarted = false
        var probeDirty = false
        var probeSnapshot: AiModelProbeSnapshot? = null
        var committedFinal = false

        fun restoreProbeSnapshot() {
            if (!probeDirty) return
            probeSnapshot?.let { probes.restore(spec, it) }
            probeDirty = false
        }

        fun cleanupAfterFailure() {
            if (committedFinal) return
            restoreProbeSnapshot()
            when {
                promoted -> rollbackPromotedModel(
                    staging = staging,
                    finalFile = finalFile,
                    backup = backup,
                    backupMovedOriginal = backupMovedOriginal
                )
                backup != null -> restoreBackupLocked(
                    finalFile = finalFile,
                    backup = backup,
                    backupMovedOriginal = backupMovedOriginal,
                    finalModified = promoteAttempted
                )
                promoteAttempted -> deleteFinalFile(finalFile)
            }
        }

        fun rollbackCurrentTransaction() {
            restoreProbeSnapshot()
            rollbackPromotedModel(
                staging = staging,
                finalFile = finalFile,
                backup = backup,
                backupMovedOriginal = backupMovedOriginal
            )
        }

        try {
            ensureActive()
            if (stale()) return StageOutcome.Aborted
            beforePromoteHook?.invoke()
            ensureActive()
            if (stale()) return StageOutcome.Aborted
            val parent = finalFile.parentFile
            if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
                return failureProbe()
            }
            val snapshot = try {
                beforeProbeSnapshotHook?.invoke()
                probes.snapshot(spec).getOrThrow()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Timber.w(error, "Could not snapshot the probe journal before promotion")
                return StageOutcome.StorageFailed
            }
            probeSnapshot = snapshot
            if (finalFile.exists()) {
                val candidate = File(
                    finalFile.parentFile,
                    "${finalFile.name}.bak-${UUID.randomUUID()}"
                )
                if (finalFile.renameTo(candidate)) {
                    backup = candidate
                    backupMovedOriginal = true
                } else {
                    val copied = try {
                        finalFile.copyTo(candidate, overwrite = true).isFile
                    } catch (e: IOException) {
                        Timber.e(e, "Failed to back up the previous model file %s", finalFile.name)
                        false
                    } catch (e: SecurityException) {
                        Timber.e(e, "Failed to back up the previous model file %s", finalFile.name)
                        false
                    }
                    if (!copied) {
                        if (candidate.exists() && !candidate.delete()) {
                            Timber.w("Could not delete the failed backup %s", candidate.name)
                        }
                        return failureProbe()
                    }
                    backup = candidate
                }
            }
            ensureActive()
            if (stale()) {
                restoreBackupLocked(
                    finalFile = finalFile,
                    backup = backup,
                    backupMovedOriginal = backupMovedOriginal,
                    finalModified = false
                )
                return StageOutcome.Aborted
            }
            promoteAttempted = true
            ensureActive()
            if (!promote(staging, finalFile)) {
                restoreBackupAfterFailedPromotion(
                    finalFile = finalFile,
                    backup = backup,
                    backupMovedOriginal = backupMovedOriginal
                )
                return failureProbe()
            }
            promoted = true
            afterPromoteHook?.invoke()
            ensureActive()
            if (stale() || !commitRunIfCurrent()) {
                rollbackPromotedModel(
                    staging = staging,
                    finalFile = finalFile,
                    backup = backup,
                    backupMovedOriginal = backupMovedOriginal
                )
                return StageOutcome.Aborted
            }

            ensureActive()
            probeWriteStarted = true
            probeDirty = true
            beforeSuccessProbeRecordHook?.invoke()
            ensureActive()
            val recorded = probes.record(spec, AiModelProbeOutcome.SUCCEEDED, null)
            if (!recorded) {
                rollbackCurrentTransaction()
                return StageOutcome.StorageFailed
            }
            ensureActive()
            // State confirmation after probe persistence, still with the old backup in place.
            if (stale() || !commitRunIfCurrent()) {
                rollbackCurrentTransaction()
                return StageOutcome.Aborted
            }
            deleteStaleFilesLocked(
                spec = spec,
                keepNames = setOfNotNull(finalFile.name, backup?.name, PROBE_FILE_NAME)
            )

            val oldBackup = backup
            if (oldBackup != null) {
                ensureActive()
                beforeBackupDeleteHook?.invoke()
                val deleted = deleteBackupFile(oldBackup)
                if (!deleted && oldBackup.exists()) {
                    rollbackCurrentTransaction()
                    return StageOutcome.StorageFailed
                }
                backup = null
            }
            committedFinal = true
            afterBackupDeleteHook?.let { hook ->
                runCatching { hook() }.onFailure {
                    Timber.w(it, "After-commit backup cleanup hook failed")
                }
            }
            return StageOutcome.Committed(finalFile)
        } catch (cancelled: CancellationException) {
            cleanupAfterFailure()
            throw cancelled
        } catch (error: Throwable) {
            Timber.e(error, "Model promotion failed")
            val preserveProbe = probeWriteStarted
            cleanupAfterFailure()
            return if (preserveProbe) StageOutcome.StorageFailed else failureProbe()
        }
    }

    private fun rollbackPromotedModel(
        staging: File,
        finalFile: File,
        backup: File?,
        backupMovedOriginal: Boolean
    ) {
        // The staging path is unique to this transaction, so moving the new bytes back can never
        // touch another attempt's resumable or promoted file.
        if (finalFile.exists()) {
            if (staging.exists() && !staging.delete()) {
                Timber.w("Could not replace the rolled-back staging file %s", staging.name)
            }
            if (!finalFile.renameTo(staging)) {
                val copied = try {
                    finalFile.copyTo(staging, overwrite = true).isFile
                } catch (e: IOException) {
                    Timber.e(e, "Could not preserve the rolled-back model bytes")
                    false
                } catch (e: SecurityException) {
                    Timber.e(e, "Could not preserve the rolled-back model bytes")
                    false
                }
                if (copied) {
                    deleteFinalFile(finalFile)
                } else {
                    deleteFinalFile(finalFile)
                }
            }
        }
        restoreBackupLocked(
            finalFile = finalFile,
            backup = backup,
            backupMovedOriginal = backupMovedOriginal,
            finalModified = true
        )
    }

    private fun restoreBackupAfterFailedPromotion(
        finalFile: File,
        backup: File?,
        backupMovedOriginal: Boolean
    ) {
        if (backup != null) {
            restoreBackupLocked(
                finalFile = finalFile,
                backup = backup,
                backupMovedOriginal = backupMovedOriginal,
                finalModified = true
            )
            return
        }
        deleteFinalFile(finalFile)
    }

    private fun restoreBackupLocked(
        finalFile: File,
        backup: File?,
        backupMovedOriginal: Boolean,
        finalModified: Boolean
    ): Boolean {
        if (backup == null) return true
        if (!finalModified && !backupMovedOriginal) {
            if (backup.exists() && !backup.delete()) {
                Timber.w("Could not delete the redundant backup %s", backup.name)
            }
            return true
        }
        if (finalFile.exists() && !finalFile.delete()) {
            Timber.w("Could not remove the current model file before restoring %s", finalFile.name)
        }
        if (backup.renameTo(finalFile)) return true
        return try {
            if (backup.copyTo(finalFile, overwrite = true).isFile) {
                if (!backup.delete()) {
                    Timber.w("Could not delete the restored backup %s", backup.name)
                }
                true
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

    private fun deleteBackupFile(backup: File): Boolean = try {
        !backup.exists() || backup.delete()
    } catch (e: SecurityException) {
        Timber.w(e, "Could not delete the old model backup %s", backup.name)
        false
    }

    private fun deleteFinalFile(finalFile: File) {
        if (!finalFile.exists()) return
        try {
            if (!finalFile.delete()) {
                Timber.w("Could not remove the failed model file %s", finalFile.name)
            }
        } catch (e: SecurityException) {
            Timber.w(e, "Could not remove the failed model file %s", finalFile.name)
        }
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
            source.copyTo(finalFile, overwrite = true).isFile && source.delete()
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
        if (!staging.exists()) return
        val target = partFile(spec)
        // A stale transaction must never overwrite another run's shared resume cache, and content
        // that was not verified must not enter that cache unless the owning run is still current
        // and legitimately pausing a partial transfer.
        val allowed = currentRun || (verified && !target.exists())
        if (!allowed) {
            if (staging.length() > 0L || staging.exists()) {
                if (!staging.delete()) {
                    Timber.w("Could not discard the staging file %s", staging.name)
                }
            }
            return
        }
        if (staging.length() <= 0L) {
            if (!staging.delete()) {
                Timber.w("Could not delete the empty staging file %s", staging.name)
            }
            return
        }
        val parent = target.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
            Timber.w("Could not recreate the model directory for %s", spec.id)
            return
        }
        if (target.exists() && !target.delete()) {
            Timber.w("Could not replace the partial file %s", target.name)
        }
        if (staging.renameTo(target)) return
        try {
            staging.copyTo(target, overwrite = true)
            if (!staging.delete()) {
                Timber.w("Could not delete the published staging file %s", staging.name)
            }
        } catch (e: IOException) {
            Timber.w(e, "Could not publish the staging file as the resumable partial file")
        } catch (e: SecurityException) {
            Timber.w(e, "Could not publish the staging file as the resumable partial file")
        }
    }

    private fun deleteStaleFilesLocked(spec: AiModelSpec, keepNames: Set<String>) {
        modelDir(spec).listFiles()?.forEach { file ->
            if (file.name in keepNames) return@forEach
            val deleted = runCatching { file.deleteRecursively() }.getOrElse { error ->
                Timber.w(error, "Failed to delete a stale model file in %s", spec.id)
                false
            }
            if (!deleted) {
                Timber.w("Failed to delete a stale model file in %s", spec.id)
            }
        }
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
        private val MODEL_FILE_LOCKS = ConcurrentHashMap<String, ReentrantLock>()
    }
}
