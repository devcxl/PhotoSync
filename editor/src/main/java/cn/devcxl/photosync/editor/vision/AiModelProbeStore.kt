package cn.devcxl.photosync.editor.vision

import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.SyncFailedException
import java.util.Properties

import timber.log.Timber

/** What the last real install attempt of one model concluded. */
enum class AiModelProbeOutcome {

    /** Nothing was probed yet; the model is simply not installed. */
    NOT_PROBED,

    /** At least one mirror produced the pinned bytes and the file was promoted. */
    SUCCEEDED,

    /** Every mirror failed, or the verified bytes were unusable. */
    FAILED,

    /** The user cancelled; a resumable `.part` file may still be on disk. */
    CANCELLED
}

/**
 * The persisted result of the last real probe, readable by the settings page and S2 diagnostics.
 *
 * @property outcome Terminal outcome of the attempt, or [AiModelProbeOutcome.NOT_PROBED].
 * @property failureReason Reason that ended the attempt when [outcome] is not a success.
 * @property probedAtMillis Epoch millis of the attempt; `0` when nothing was recorded yet.
 */
data class AiModelProbeResult(
    val outcome: AiModelProbeOutcome,
    val failureReason: AiModelFailureReason?,
    val probedAtMillis: Long
) {

    /** True when the last real attempt ended because every mirror returned 404/410. */
    val sourceGone: Boolean
        get() = outcome == AiModelProbeOutcome.FAILED &&
            failureReason == AiModelFailureReason.SOURCE_GONE

    /** True when a previous real attempt ended in a recoverable failure. */
    val hasFailure: Boolean
        get() = outcome == AiModelProbeOutcome.FAILED && failureReason != null
}

/**
 * Exact on-disk bytes of the probe journal before a transaction touches it.
 *
 * @property existed Whether a journal file existed at all.
 * @property bytes The raw properties bytes when [existed] is `true`.
 */
internal data class AiModelProbeSnapshot(
    val existed: Boolean,
    val bytes: ByteArray?
)

/** Restore action recorded alongside the journal phase. */
internal enum class AiModelRecoveryAction {
    RESTORE_BACKUP,
    REMOVE_FINAL,
    FINISH_COMMIT
}

/** Durable phase of the two-phase model/probe recovery journal. */
internal enum class AiModelRecoveryPhase {
    PREPARED,
    PREPARING_BACKUP,
    BACKUP_READY,
    PROMOTING,
    PROMOTED,
    PROBE_WRITING,
    PROBE_WRITTEN,
    COMMITTING
}

/**
 * Write-ahead recovery journal persisted beside the model before any model/probe/backup mutation.
 *
 * @property phase Durable transaction stage; [AiModelRecoveryPhase.COMMITTING] is the commit
 *   intent linearization point, every earlier phase must be rolled back on recovery.
 * @property finalFileName Final model file name inside the model directory (new path).
 * @property stagingFileName Unique staging file name under the models root, when still known.
 * @property backupFileName Old model backup file name inside the model directory (old path).
 * @property oldModelExisted Whether the transaction replaced an existing model.
 * @property action Explicit restore action derived from the journal phase and old model state.
 * @property probeSnapshot Probe journal to restore before clearing the journal.
 */
internal data class AiModelRecoveryState(
    val phase: AiModelRecoveryPhase,
    val finalFileName: String,
    val stagingFileName: String?,
    val backupFileName: String?,
    val oldModelExisted: Boolean,
    val action: AiModelRecoveryAction,
    val probeSnapshot: AiModelProbeSnapshot
)

/**
 * Tiny per-model probe journal stored beside the model file.
 *
 * The record is written only by an explicit download attempt, never by a background poll: this is
 * exactly the "last real probe" fact the settings page and the installer prompt render. A missing
 * or unreadable file degrades to [AiModelProbeOutcome.NOT_PROBED] instead of failing the page.
 *
 * @param modelsRootDir Directory that holds one sub-directory per model id.
 */
internal class AiModelProbeStore(private val modelsRootDir: File) {

    /** File inside the model directory that carries the last probe result. */
    fun probeFile(spec: AiModelSpec): File = File(File(modelsRootDir, spec.id), PROBE_FILE_NAME)

    /** File carrying the durable write-ahead transaction journal. */
    fun recoveryFile(spec: AiModelSpec): File =
        File(File(modelsRootDir, spec.id), RECOVERY_FILE_NAME)

    /** Reads the last recorded result, or [AiModelProbeOutcome.NOT_PROBED] when none exists. */
    @Synchronized
    fun read(spec: AiModelSpec): AiModelProbeResult {
        val file = probeFile(spec)
        val state = AiModelPathInspector.inspect(file)
        if (state !is AiModelPathState.Present || !state.regularFile) {
            return NOT_PROBED_RESULT
        }
        return try {
            val properties = Properties()
            file.inputStream().use(properties::load)
            parseResult(properties)
        } catch (e: IOException) {
            Timber.w(e, "Could not read the probe journal of %s", spec.id)
            NOT_PROBED_RESULT
        } catch (e: IllegalArgumentException) {
            Timber.w(e, "Probe journal of %s had an unreadable value", spec.id)
            NOT_PROBED_RESULT
        } catch (e: SecurityException) {
            Timber.w(e, "Probe journal of %s could not be accessed", spec.id)
            NOT_PROBED_RESULT
        }
    }

    /** Decodes the result represented by a previously captured probe snapshot. */
    fun resultFromSnapshot(snapshot: AiModelProbeSnapshot): AiModelProbeResult {
        if (!snapshot.existed) return NOT_PROBED_RESULT
        val bytes = snapshot.bytes ?: return NOT_PROBED_RESULT
        return try {
            val properties = Properties()
            ByteArrayInputStream(bytes).use(properties::load)
            parseResult(properties)
        } catch (e: IOException) {
            Timber.w(e, "Could not parse a probe journal snapshot")
            NOT_PROBED_RESULT
        } catch (e: IllegalArgumentException) {
            Timber.w(e, "Probe journal snapshot had an unreadable value")
            NOT_PROBED_RESULT
        }
    }

    /**
     * Captures the exact journal bytes so a rolled-back transaction can restore them.
     *
     * Only an explicit ENOENT/NoSuchFileException means the journal is absent. Permission, I/O and
     * file-system errors are returned as failures so a rollback never mistakes an unknown journal
     * state for "no journal" and then deletes the old file.
     */
    @Synchronized
    fun snapshot(spec: AiModelSpec): Result<AiModelProbeSnapshot> {
        val file = probeFile(spec)
        return try {
            when (val state = AiModelPathInspector.inspect(file)) {
                AiModelPathState.Missing -> Result.success(
                    AiModelProbeSnapshot(existed = false, bytes = null)
                )
                is AiModelPathState.Present -> {
                    if (!state.regularFile) {
                        Result.failure(
                            IOException("Probe journal of ${spec.id} is not a regular file")
                        )
                    } else {
                        Result.success(
                            AiModelProbeSnapshot(existed = true, bytes = file.readBytes())
                        )
                    }
                }
                is AiModelPathState.Failed -> {
                    Timber.w(state.error, "Could not inspect the probe journal of %s", spec.id)
                    Result.failure(state.error)
                }
            }
        } catch (e: IOException) {
            Timber.w(e, "Could not snapshot the probe journal of %s", spec.id)
            Result.failure(e)
        } catch (e: SecurityException) {
            Timber.w(e, "Could not snapshot the probe journal of %s", spec.id)
            Result.failure(e)
        }
    }

    /** Restores a journal captured by [snapshot]; returns false without clearing unknown state. */
    @Synchronized
    fun restore(spec: AiModelSpec, snapshot: AiModelProbeSnapshot): Boolean {
        val target = probeFile(spec)
        if (!snapshot.existed) {
            return when (val state = AiModelPathInspector.inspect(target)) {
                AiModelPathState.Missing -> true
                is AiModelPathState.Failed -> {
                    Timber.w(state.error, "Could not inspect the probe journal to clear it")
                    false
                }
                is AiModelPathState.Present -> {
                    if (!state.regularFile) {
                        Timber.w("Probe journal path of %s is not a regular file", spec.id)
                        false
                    } else {
                        val outcome = AiModelPathInspector.deleteIfExists(target)
                        if (!outcome.succeeded) {
                            Timber.w("Could not remove the rolled-back probe journal of %s", spec.id)
                        }
                        outcome.succeeded
                    }
                }
            }
        }
        val bytes = snapshot.bytes ?: return false
        val directory = target.parentFile
        if (directory != null && !directory.isDirectory && !directory.mkdirs()) {
            Timber.w("Could not recreate the probe directory of %s", spec.id)
            return false
        }
        when (val state = AiModelPathInspector.inspect(target)) {
            is AiModelPathState.Failed -> {
                Timber.w(state.error, "Could not inspect the probe journal before restoring it")
                return false
            }
            is AiModelPathState.Present -> if (!state.regularFile) {
                Timber.w("Probe journal path of %s is not a regular file", spec.id)
                return false
            }
            AiModelPathState.Missing -> Unit
        }
        val parent = directory ?: target.parentFile ?: return false
        return writeBytesAtomically(
            directory = parent,
            target = target,
            bytes = bytes,
            tempPrefix = PROBE_TEMP_PREFIX
        )
    }

    /** Removes a probe journal whose content cannot be trusted; never deletes unknown paths. */
    @Synchronized
    fun clear(spec: AiModelSpec): Boolean {
        val target = probeFile(spec)
        return when (val state = AiModelPathInspector.inspect(target)) {
            AiModelPathState.Missing -> true
            is AiModelPathState.Failed -> {
                Timber.w(state.error, "Could not inspect the probe journal to clear it")
                false
            }
            is AiModelPathState.Present -> {
                if (!state.regularFile) return false
                val outcome = AiModelPathInspector.deleteIfExists(target)
                if (!outcome.succeeded) {
                    Timber.w("Could not clear the probe journal of %s", spec.id)
                }
                outcome.succeeded
            }
        }
    }

    /** True when a recovery journal exists, even if it later turns out to be unreadable. */
    @Synchronized
    fun hasRecoveryMarker(spec: AiModelSpec): Boolean =
        AiModelPathInspector.inspect(recoveryFile(spec)) != AiModelPathState.Missing

    /** Writes and fsyncs the durable recovery journal atomically. */
    @Synchronized
    fun writeRecovery(spec: AiModelSpec, state: AiModelRecoveryState): Boolean {
        val directory = File(modelsRootDir, spec.id)
        if (!directory.isDirectory && !directory.mkdirs()) {
            Timber.w("Could not create the recovery directory of %s", spec.id)
            return false
        }
        val properties = Properties().apply {
            setProperty(KEY_PHASE, state.phase.name)
            setProperty(KEY_FINAL_NAME, state.finalFileName)
            state.stagingFileName?.let { setProperty(KEY_STAGING_NAME, it) }
            state.backupFileName?.let { setProperty(KEY_BACKUP_NAME, it) }
            setProperty(KEY_OLD_MODEL_EXISTED, state.oldModelExisted.toString())
            setProperty(KEY_ACTION, state.action.name)
            setProperty(KEY_PROBE_EXISTED, state.probeSnapshot.existed.toString())
            state.probeSnapshot.bytes?.let { setProperty(KEY_PROBE_BYTES, it.toHex()) }
        }
        return writePropertiesAtomically(
            directory = directory,
            target = recoveryFile(spec),
            properties = properties,
            tempPrefix = RECOVERY_TEMP_PREFIX
        )
    }

    /** Reads the durable recovery journal; `null` means none exists. */
    @Synchronized
    fun readRecovery(spec: AiModelSpec): Result<AiModelRecoveryState?> {
        val file = recoveryFile(spec)
        return try {
            when (val state = AiModelPathInspector.inspect(file)) {
                AiModelPathState.Missing -> Result.success(null)
                is AiModelPathState.Failed -> Result.failure(state.error)
                is AiModelPathState.Present -> {
                    if (!state.regularFile) {
                        Result.failure(
                            IOException("Recovery marker of ${spec.id} is not a regular file")
                        )
                    } else {
                        val properties = Properties()
                        file.inputStream().use(properties::load)
                        val phase = properties.getProperty(KEY_PHASE)
                            ?.let { runCatching { AiModelRecoveryPhase.valueOf(it) }.getOrNull() }
                            ?: return Result.failure(
                                IOException("Recovery marker of ${spec.id} has no valid phase")
                            )
                        val finalName = properties.getProperty(KEY_FINAL_NAME)
                            ?.takeIf { it.isNotBlank() }
                            ?: return Result.failure(
                                IOException("Recovery marker of ${spec.id} has no final path")
                            )
                        val oldModelExisted = properties.getProperty(KEY_OLD_MODEL_EXISTED)
                            ?.toBooleanStrictOrNull()
                            ?: return Result.failure(
                                IOException("Recovery marker of ${spec.id} has no model state")
                            )
                        val action = properties.getProperty(KEY_ACTION)
                            ?.let { runCatching { AiModelRecoveryAction.valueOf(it) }.getOrNull() }
                            ?: return Result.failure(
                                IOException("Recovery marker of ${spec.id} has no action")
                            )
                        val probeExisted = properties.getProperty(KEY_PROBE_EXISTED)
                            ?.toBooleanStrictOrNull()
                            ?: return Result.failure(
                                IOException("Recovery marker of ${spec.id} has no probe state")
                            )
                        val probeBytesRaw = properties.getProperty(KEY_PROBE_BYTES)
                        val probeBytes = probeBytesRaw?.hexToBytesOrNull()
                        if (probeBytesRaw != null && probeBytes == null) {
                            return Result.failure(
                                IOException("Recovery marker of ${spec.id} has invalid bytes")
                            )
                        }
                        Result.success(
                            AiModelRecoveryState(
                                phase = phase,
                                finalFileName = finalName,
                                stagingFileName = properties.getProperty(KEY_STAGING_NAME),
                                backupFileName = properties.getProperty(KEY_BACKUP_NAME),
                                oldModelExisted = oldModelExisted,
                                action = action,
                                probeSnapshot = AiModelProbeSnapshot(probeExisted, probeBytes)
                            )
                        )
                    }
                }
            }
        } catch (e: IOException) {
            Timber.w(e, "Could not read the recovery marker of %s", spec.id)
            Result.failure(e)
        } catch (e: SecurityException) {
            Timber.w(e, "Could not read the recovery marker of %s", spec.id)
            Result.failure(e)
        }
    }

    /** Clears the recovery journal strictly; only explicit absence or successful delete succeeds. */
    @Synchronized
    fun clearRecovery(spec: AiModelSpec): Boolean {
        val target = recoveryFile(spec)
        return when (val state = AiModelPathInspector.inspect(target)) {
            AiModelPathState.Missing -> true
            is AiModelPathState.Failed -> {
                Timber.w(state.error, "Could not inspect the recovery marker of %s", spec.id)
                false
            }
            is AiModelPathState.Present -> {
                if (!state.regularFile) return false
                val outcome = AiModelPathInspector.deleteIfExists(target)
                if (!outcome.succeeded) {
                    Timber.w("Could not clear the recovery marker of %s", spec.id)
                }
                outcome.succeeded
            }
        }
    }

    /**
     * Records one terminal attempt.
     *
     * Failures to write the journal are logged and reported as `false`: the journal is a reader
     * hint, not part of the integrity contract, but a model transaction keeps enough state to undo
     * its file promotion when the record cannot be persisted.
     */
    @Synchronized
    fun record(spec: AiModelSpec, outcome: AiModelProbeOutcome, reason: AiModelFailureReason?): Boolean {
        val directory = File(modelsRootDir, spec.id)
        if (!directory.isDirectory && !directory.mkdirs()) {
            Timber.w("Could not create the probe directory of %s", spec.id)
            return false
        }
        val properties = Properties().apply {
            setProperty(KEY_OUTCOME, outcome.name)
            reason?.let { setProperty(KEY_REASON, it.name) }
            setProperty(KEY_PROBED_AT, System.currentTimeMillis().toString())
        }
        return writePropertiesAtomically(
            directory = directory,
            target = probeFile(spec),
            properties = properties,
            tempPrefix = PROBE_TEMP_PREFIX
        )
    }

    private fun writePropertiesAtomically(
        directory: File,
        target: File,
        properties: Properties,
        tempPrefix: String
    ): Boolean {
        return writeFileAtomically(directory, target, tempPrefix) { stream ->
            properties.store(stream, null)
        }
    }

    private fun writeBytesAtomically(
        directory: File,
        target: File,
        bytes: ByteArray,
        tempPrefix: String
    ): Boolean {
        return writeFileAtomically(directory, target, tempPrefix) { stream ->
            stream.write(bytes)
        }
    }

    private fun writeFileAtomically(
        directory: File,
        target: File,
        tempPrefix: String,
        write: (FileOutputStream) -> Unit
    ): Boolean {
        val temporary = try {
            File.createTempFile(tempPrefix, ".tmp", directory)
        } catch (e: IOException) {
            Timber.w(e, "Could not create a temporary journal file in %s", directory.name)
            return false
        } catch (e: SecurityException) {
            Timber.w(e, "Could not create a temporary journal file in %s", directory.name)
            return false
        }
        return try {
            FileOutputStream(temporary).use { stream ->
                write(stream)
                stream.flush()
                try {
                    stream.fd.sync()
                } catch (e: SyncFailedException) {
                    Timber.w(e, "fsync is unavailable for %s", temporary.name)
                }
            }
            if (!temporary.renameTo(target)) {
                temporary.copyTo(target, overwrite = true)
                val cleanup = AiModelPathInspector.deleteIfExists(temporary)
                if (!cleanup.succeeded) {
                    Timber.w("Could not delete the temporary journal %s", temporary.name)
                    return false
                }
            }
            AiModelPathInspector.syncDirectory(directory)
            true
        } catch (e: IOException) {
            Timber.w(e, "Could not persist a journal file in %s", directory.name)
            AiModelPathInspector.deleteIfExists(temporary)
            false
        } catch (e: SecurityException) {
            Timber.w(e, "Could not persist a journal file in %s", directory.name)
            AiModelPathInspector.deleteIfExists(temporary)
            false
        }
    }

    private fun parseResult(properties: Properties): AiModelProbeResult {
        val outcome = parseOutcome(properties.getProperty(KEY_OUTCOME))
        val reason = parseReason(properties.getProperty(KEY_REASON))
        val at = properties.getProperty(KEY_PROBED_AT)?.toLongOrNull() ?: 0L
        return AiModelProbeResult(outcome, reason, at)
    }

    private fun parseOutcome(raw: String?): AiModelProbeOutcome =
        raw?.let { runCatching { AiModelProbeOutcome.valueOf(it) }.getOrNull() }
            ?: AiModelProbeOutcome.NOT_PROBED

    private fun parseReason(raw: String?): AiModelFailureReason? =
        raw?.let { runCatching { AiModelFailureReason.valueOf(it) }.getOrNull() }

    private fun ByteArray.toHex(): String = buildString(size * 2) {
        for (byte in this@toHex) {
            val value = byte.toInt() and 0xFF
            append(HEX_CHARS[value ushr 4])
            append(HEX_CHARS[value and 0x0F])
        }
    }

    private fun String.hexToBytesOrNull(): ByteArray? {
        if (length % 2 != 0) return null
        val out = ByteArray(length / 2)
        for (index in out.indices) {
            val high = HEX_CHARS.indexOf(this[index * 2])
            val low = HEX_CHARS.indexOf(this[index * 2 + 1])
            if (high < 0 || low < 0) return null
            out[index] = ((high shl 4) or low).toByte()
        }
        return out
    }

    private companion object {
        const val PROBE_FILE_NAME = ".probe.properties"
        const val RECOVERY_FILE_NAME = ".recovery.properties"
        const val PROBE_TEMP_PREFIX = "probe-"
        const val RECOVERY_TEMP_PREFIX = "recovery-"
        const val KEY_OUTCOME = "outcome"
        const val KEY_REASON = "reason"
        const val KEY_PROBED_AT = "probedAt"
        const val KEY_PHASE = "phase"
        const val KEY_FINAL_NAME = "finalName"
        const val KEY_STAGING_NAME = "stagingName"
        const val KEY_BACKUP_NAME = "backupName"
        const val KEY_OLD_MODEL_EXISTED = "oldModelExisted"
        const val KEY_ACTION = "action"
        const val KEY_PROBE_EXISTED = "probeExisted"
        const val KEY_PROBE_BYTES = "probeBytesHex"
        const val HEX_CHARS = "0123456789abcdef"

        val NOT_PROBED_RESULT = AiModelProbeResult(
            outcome = AiModelProbeOutcome.NOT_PROBED,
            failureReason = null,
            probedAtMillis = 0L
        )
    }
}
