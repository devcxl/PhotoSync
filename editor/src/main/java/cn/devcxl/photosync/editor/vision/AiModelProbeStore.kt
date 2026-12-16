package cn.devcxl.photosync.editor.vision

import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.Normalizer
import java.util.Locale
import java.util.Properties
import java.util.UUID

import android.icu.lang.UCharacter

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
    COMMITTING,
    COMMITTED,
    ROLLBACK_INTENT,
    LEGACY_UNVERIFIED
}

/**
 * Write-ahead recovery journal persisted beside the model before any model/probe/backup mutation.
 *
 * @property phase Durable transaction stage; [AiModelRecoveryPhase.COMMITTED] is the commit
 *   point, [AiModelRecoveryPhase.ROLLBACK_INTENT] records a durable intent before rollback edits
 *   files or probes, and every earlier non-commit phase rolls back on recovery.
 * @property finalFileName Final model file name inside the model directory (new path).
 * @property stagingFileName Unique staging file name under the models root, when still known.
 * @property backupFileName Old model backup file name inside the model directory (old path).
 * @property oldModelExisted Whether the transaction replaced an existing model.
 * @property oldModelSize Expected byte size of the old model backup, or `-1` when unknown.
 * @property oldModelDigest Expected digest of the old model backup, or `null` when unknown.
 * @property backupTempFileName Temporary file used to build/restore the backup atomically.
 * @property action Explicit restore action derived from the journal phase and old model state.
 * @property probeSnapshot Probe journal to restore before clearing the journal.
 * @property version Journal format version; 2 is the current verified-backup format with
 *   trusted old-model size/digest evidence.
 */
/** Result of attempting to write one durable journal/probe file. */
internal enum class AiModelJournalWriteOutcome {
    /** The temporary file was synced, atomically replaced the target and the directory was synced. */
    PERSISTED,

    /** The target was not replaced; the old target (if any) remains in place. */
    NOT_REPLACED,

    /** The atomic rename replaced the target, but the post-rename directory fsync failed. */
    REPLACED_NOT_DURABLE
}

internal data class AiModelRecoveryState(
    val phase: AiModelRecoveryPhase,
    val finalFileName: String,
    val stagingFileName: String?,
    val backupFileName: String?,
    val oldModelExisted: Boolean,
    val action: AiModelRecoveryAction,
    val probeSnapshot: AiModelProbeSnapshot,
    val version: Int = CURRENT_RECOVERY_VERSION,
    val oldModelSize: Long = -1L,
    val oldModelDigest: String? = null,
    val backupTempFileName: String? = null
) {
    val isLegacy: Boolean
        get() = version < CURRENT_RECOVERY_VERSION

    companion object {
        internal const val CURRENT_RECOVERY_VERSION = 2
    }
}

/** Full Unicode default case folding + NFC normalization for path-conflict checks. */
internal fun aiModelFoldCase(value: String): String {
    val normalized = Normalizer.normalize(value, Normalizer.Form.NFC)
    val folded = if (aiModelIsAndroidRuntime()) {
        UCharacter.foldCase(normalized, true)
    } else {
        // JVM fallback approximates Unicode default folding including expansions (ß -> ss, ς -> σ).
        normalized.uppercase(Locale.ROOT).lowercase(Locale.ROOT)
    }
    return Normalizer.normalize(folded, Normalizer.Form.NFC)
}

private fun aiModelIsAndroidRuntime(): Boolean {
    val vm = System.getProperty("java.vm.name") ?: return false
    return vm.contains("Dalvik", ignoreCase = true) || vm.contains("ART", ignoreCase = true)
}

/** Strict SHA-256 normalization: exactly 64 hex characters, uppercase folded to lowercase. */
internal fun normalizeSha256Digest(raw: String): String? {
    if (raw.length != 64) return null
    if (raw.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) return null
    return raw.lowercase(Locale.ROOT)
}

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

    /** Moves an unusable/unknown journal aside for diagnostics without blocking future installs. */
    @Synchronized
    fun quarantineRecovery(spec: AiModelSpec): Boolean {
        val source = recoveryFile(spec)
        return when (val state = AiModelPathInspector.inspect(source)) {
            AiModelPathState.Missing -> true
            is AiModelPathState.Failed -> false
            is AiModelPathState.Present -> {
                if (!state.regularFile && !state.symlink) return false
                val directory = source.parentFile ?: return false
                val target = File(
                    directory,
                    "$RECOVERY_QUARANTINE_PREFIX${UUID.randomUUID()}"
                )
                val protectedProperties = Properties()
                try {
                    if (state.regularFile) {
                        source.inputStream().use(protectedProperties::load)
                    }
                } catch (_: Exception) {
                }
                val existingAux = directory.listFiles()
                    ?.filter { candidate ->
                        val name = candidate.name
                        val candidateState = AiModelPathInspector.inspect(candidate)
                        name.startsWith("${spec.fileName}.bak") &&
                            name != PROBE_FILE_NAME &&
                            name != RECOVERY_FILE_NAME &&
                            !name.startsWith(RECOVERY_QUARANTINE_PREFIX) &&
                            candidateState is AiModelPathState.Present &&
                            candidateState.regularFile
                    }
                    ?: emptyList()
                existingAux.forEachIndexed { index, candidate ->
                    protectedProperties.setProperty("quarantineProtectedName.$index", candidate.name)
                }
                val replaced = try {
                    AiModelFileDurability.atomicReplace(source, target)
                } catch (e: Throwable) {
                    Timber.w(e, "Could not quarantine the recovery journal of %s", spec.id)
                    false
                }
                if (!replaced) return false
                if (existingAux.isNotEmpty()) {
                    val rewritten = writePropertiesAtomicallyOutcome(
                        directory = directory,
                        target = target,
                        properties = protectedProperties,
                        tempPrefix = RECOVERY_TEMP_PREFIX
                    )
                    if (rewritten != AiModelJournalWriteOutcome.PERSISTED) {
                        Timber.w("Could not annotate quarantined journal protection for %s", spec.id)
                    }
                }
                return try {
                    AiModelFileDurability.syncDirectory(directory)
                    true
                } catch (e: Throwable) {
                    Timber.w(e, "Could not fsync quarantined journal directory of %s", spec.id)
                    false
                }
            }
        }
    }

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
                        val outcome = AiModelPathInspector.deleteIfExists(target, modelsRootDir)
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
                val outcome = AiModelPathInspector.deleteIfExists(target, modelsRootDir)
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
    fun writeRecovery(spec: AiModelSpec, state: AiModelRecoveryState): Boolean =
        writeRecoveryOutcome(spec, state) == AiModelJournalWriteOutcome.PERSISTED

    /** Writes the journal and reports whether the previous journal remained untouched on failure. */
    @Synchronized
    fun writeRecoveryOutcome(
        spec: AiModelSpec,
        state: AiModelRecoveryState
    ): AiModelJournalWriteOutcome {
        val normalizedDigest = state.oldModelDigest?.let { normalizeSha256Digest(it) }
        if (state.oldModelDigest != null && normalizedDigest == null) {
            Timber.w("Refusing to write a non-SHA-256 recovery digest for %s", spec.id)
            return AiModelJournalWriteOutcome.NOT_REPLACED
        }
        val directory = File(modelsRootDir, spec.id)
        if (!directory.isDirectory && !directory.mkdirs()) {
            Timber.w("Could not create the recovery directory of %s", spec.id)
            return AiModelJournalWriteOutcome.NOT_REPLACED
        }
        val properties = Properties().apply {
            setProperty(KEY_VERSION, state.version.toString())
            setProperty(KEY_PHASE, state.phase.name)
            setProperty(KEY_FINAL_NAME, state.finalFileName)
            state.stagingFileName?.let { setProperty(KEY_STAGING_NAME, it) }
            state.backupFileName?.let { setProperty(KEY_BACKUP_NAME, it) }
            setProperty(KEY_OLD_MODEL_EXISTED, state.oldModelExisted.toString())
            setProperty(KEY_OLD_MODEL_SIZE, state.oldModelSize.toString())
            normalizedDigest?.let { setProperty(KEY_OLD_MODEL_DIGEST, it) }
            state.backupTempFileName?.let { setProperty(KEY_BACKUP_TEMP_NAME, it) }
            setProperty(KEY_ACTION, state.action.name)
            setProperty(KEY_PROBE_EXISTED, state.probeSnapshot.existed.toString())
            state.probeSnapshot.bytes?.let { setProperty(KEY_PROBE_BYTES, it.toHex()) }
        }
        return writePropertiesAtomicallyOutcome(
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
                        parseRecovery(spec, properties)
                    }
                }
            }
        } catch (e: IOException) {
            Timber.w(e, "Could not read the recovery marker of %s", spec.id)
            Result.failure(e)
        } catch (e: SecurityException) {
            Timber.w(e, "Could not read the recovery marker of %s", spec.id)
            Result.failure(e)
        } catch (e: IllegalArgumentException) {
            Timber.w(e, "Recovery marker of %s had unreadable values", spec.id)
            Result.failure(e)
        }
    }

    private fun parseRecovery(
        spec: AiModelSpec,
        properties: Properties
    ): Result<AiModelRecoveryState> {
        val versionRaw = properties.getProperty(KEY_VERSION)
        val explicitVersion = versionRaw?.toIntOrNull()
        if (versionRaw != null &&
            (explicitVersion == null || explicitVersion < 0 ||
                explicitVersion > AiModelRecoveryState.CURRENT_RECOVERY_VERSION)
        ) {
            return Result.failure(
                IOException("Unsupported recovery journal version $versionRaw for ${spec.id}")
            )
        }
        if (explicitVersion == null || explicitVersion < 2) {
            return parseLegacyRecovery(spec, properties, explicitVersion)
        }
        val version = explicitVersion
        val allowedKeys = setOf(
            KEY_VERSION,
            KEY_PHASE,
            KEY_FINAL_NAME,
            KEY_STAGING_NAME,
            KEY_BACKUP_NAME,
            KEY_OLD_MODEL_EXISTED,
            KEY_OLD_MODEL_SIZE,
            KEY_OLD_MODEL_DIGEST,
            KEY_BACKUP_TEMP_NAME,
            KEY_ACTION,
            KEY_PROBE_EXISTED,
            KEY_PROBE_BYTES
        )
        if (properties.stringPropertyNames().any { it !in allowedKeys }) {
            return Result.failure(
                IOException("Recovery marker of ${spec.id} contains unknown fields")
            )
        }
        val phase = properties.getProperty(KEY_PHASE)
            ?.let { runCatching { AiModelRecoveryPhase.valueOf(it) }.getOrNull() }
            ?: return Result.failure(
                IOException("Recovery marker of ${spec.id} has no valid phase")
            )
        if (phase == AiModelRecoveryPhase.LEGACY_UNVERIFIED) {
            return Result.failure(
                IOException("Recovery marker of ${spec.id} has an unsupported phase")
            )
        }
        val finalName = properties.getProperty(KEY_FINAL_NAME)
            ?: return Result.failure(
                IOException("Recovery marker of ${spec.id} has no final path")
            )
        validateFinalName(spec, finalName)?.let { return Result.failure(it) }
        val stagingName = properties.getProperty(KEY_STAGING_NAME)
        stagingName?.let { validateStagingName(it)?.let { error -> return Result.failure(error) } }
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
        validateAction(spec, phase, oldModelExisted, action)?.let { return Result.failure(it) }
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
        if (probeExisted && probeBytes == null) {
            return Result.failure(
                IOException("Recovery marker of ${spec.id} has no probe bytes")
            )
        }
        if (!probeExisted && probeBytes != null) {
            return Result.failure(
                IOException("Recovery marker of ${spec.id} has unexpected probe bytes")
            )
        }
        val backupNameRaw = properties.getProperty(KEY_BACKUP_NAME)
        val backupName = if (oldModelExisted) {
            backupNameRaw ?: return Result.failure(
                IOException("Recovery marker of ${spec.id} has no backup path")
            )
        } else {
            if (backupNameRaw != null) {
                return Result.failure(
                    IOException("Recovery marker of ${spec.id} has an unexpected backup path")
                )
            }
            null
        }
        backupName?.let { validateModelAuxName(spec, it)?.let { error -> return Result.failure(error) } }
        val backupTempRaw = properties.getProperty(KEY_BACKUP_TEMP_NAME)
        val backupTempName = if (oldModelExisted) {
            backupTempRaw
        } else {
            if (backupTempRaw != null) {
                return Result.failure(
                    IOException("Recovery marker of ${spec.id} has an unexpected backup temp path")
                )
            }
            null
        }
        backupTempName?.let {
            validateModelAuxName(spec, it)?.let { error -> return Result.failure(error) }
        }
        val sizeRaw = properties.getProperty(KEY_OLD_MODEL_SIZE)
        val oldModelSize = if (sizeRaw == null) {
            if (oldModelExisted) {
                return Result.failure(
                    IOException("Recovery marker of ${spec.id} has no old model size")
                )
            }
            -1L
        } else {
            val parsed = sizeRaw.toLongOrNull()
                ?: return Result.failure(
                    IOException("Recovery marker of ${spec.id} has an invalid old model size")
                )
            if (parsed < -1L || (oldModelExisted && parsed < 0L)) {
                return Result.failure(
                    IOException("Recovery marker of ${spec.id} has a negative old model size")
                )
            }
            parsed
        }
        val digestRaw = properties.getProperty(KEY_OLD_MODEL_DIGEST)
        val normalizedDigest = if (digestRaw == null) {
            if (oldModelExisted) {
                return Result.failure(
                    IOException("Recovery marker of ${spec.id} has no old model digest")
                )
            }
            null
        } else {
            normalizeSha256Digest(digestRaw)
                ?: return Result.failure(
                    IOException("Recovery marker of ${spec.id} has an invalid old model digest")
                )
        }
        validateTransactionPaths(
            spec = spec,
            finalName = finalName,
            stagingName = stagingName,
            backupName = backupName,
            backupTempName = backupTempName
        )?.let { return Result.failure(it) }
        return Result.success(
            AiModelRecoveryState(
                phase = phase,
                finalFileName = finalName,
                stagingFileName = stagingName,
                backupFileName = backupName,
                oldModelExisted = oldModelExisted,
                action = action,
                probeSnapshot = AiModelProbeSnapshot(probeExisted, probeBytes),
                version = version,
                oldModelSize = oldModelSize,
                oldModelDigest = normalizedDigest,
                backupTempFileName = backupTempName
            )
        )
    }

    private fun parseLegacyRecovery(
        spec: AiModelSpec,
        properties: Properties,
        explicitVersion: Int?
    ): Result<AiModelRecoveryState> {
        val hasPhase = properties.getProperty(KEY_PHASE) != null
        return when {
            (explicitVersion == null && !hasPhase) || explicitVersion == 0 -> {
                if (hasPhase) {
                    Result.failure(IOException("Legacy v0 journal of ${spec.id} has a phase"))
                } else {
                    parseLegacyV0Recovery(spec, properties)
                }
            }
            explicitVersion == null || explicitVersion == 1 -> {
                if (!hasPhase) {
                    Result.failure(IOException("Legacy v1 journal of ${spec.id} has no phase"))
                } else {
                    parseLegacyV1Recovery(spec, properties)
                }
            }
            else -> Result.failure(
                IOException("Unsupported recovery journal version $explicitVersion for ${spec.id}")
            )
        }
    }

    private fun parseLegacyV0Recovery(
        spec: AiModelSpec,
        properties: Properties
    ): Result<AiModelRecoveryState> {
        val allowedKeys = setOf(
            KEY_VERSION,
            KEY_REMOVE_FINAL,
            KEY_PROBE_EXISTED,
            KEY_PROBE_BYTES,
            KEY_BACKUP_NAME
        )
        if (properties.stringPropertyNames().any { it !in allowedKeys }) {
            return Result.failure(
                IOException("Legacy v0 journal of ${spec.id} contains unknown fields")
            )
        }
        val removeFinal = properties.getProperty(KEY_REMOVE_FINAL)
            ?.toBooleanStrictOrNull()
            ?: return Result.failure(
                IOException("Legacy v0 journal of ${spec.id} has no valid removeFinal")
            )
        val probeExisted = properties.getProperty(KEY_PROBE_EXISTED)
            ?.toBooleanStrictOrNull()
            ?: return Result.failure(
                IOException("Legacy v0 journal of ${spec.id} has no valid probe state")
            )
        val probeBytesRaw = properties.getProperty(KEY_PROBE_BYTES)
        val probeBytes = probeBytesRaw?.hexToBytesOrNull()
        if (probeBytesRaw != null && probeBytes == null) {
            return Result.failure(
                IOException("Legacy v0 journal of ${spec.id} has invalid bytes")
            )
        }
        if (probeExisted && probeBytes == null) {
            return Result.failure(
                IOException("Legacy v0 journal of ${spec.id} has no probe bytes")
            )
        }
        if (!probeExisted && probeBytes != null) {
            return Result.failure(
                IOException("Legacy v0 journal of ${spec.id} has unexpected probe bytes")
            )
        }
        val oldModelExisted = !removeFinal
        val backupName = properties.getProperty(KEY_BACKUP_NAME)
        if (oldModelExisted) {
            if (backupName == null) {
                return Result.failure(
                    IOException("Legacy v0 journal of ${spec.id} has no backup path")
                )
            }
            validateModelAuxName(spec, backupName)?.let { return Result.failure(it) }
        } else if (backupName != null) {
            return Result.failure(
                IOException("Legacy v0 journal of ${spec.id} has an unexpected backup path")
            )
        }
        validateTransactionPaths(
            spec = spec,
            finalName = spec.fileName,
            stagingName = null,
            backupName = backupName,
            backupTempName = null
        )?.let { return Result.failure(it) }
        return Result.success(
            AiModelRecoveryState(
                phase = AiModelRecoveryPhase.LEGACY_UNVERIFIED,
                finalFileName = spec.fileName,
                stagingFileName = null,
                backupFileName = backupName,
                oldModelExisted = oldModelExisted,
                action = if (oldModelExisted) {
                    AiModelRecoveryAction.RESTORE_BACKUP
                } else {
                    AiModelRecoveryAction.REMOVE_FINAL
                },
                probeSnapshot = AiModelProbeSnapshot(probeExisted, probeBytes),
                version = 0,
                oldModelSize = -1L,
                oldModelDigest = null,
                backupTempFileName = null
            )
        )
    }

    private fun parseLegacyV1Recovery(
        spec: AiModelSpec,
        properties: Properties
    ): Result<AiModelRecoveryState> {
        val allowedKeys = setOf(
            KEY_VERSION,
            KEY_PHASE,
            KEY_FINAL_NAME,
            KEY_STAGING_NAME,
            KEY_BACKUP_NAME,
            KEY_OLD_MODEL_EXISTED,
            KEY_OLD_MODEL_SIZE,
            KEY_OLD_MODEL_DIGEST,
            KEY_ACTION,
            KEY_PROBE_EXISTED,
            KEY_PROBE_BYTES
        )
        if (properties.stringPropertyNames().any { it !in allowedKeys }) {
            return Result.failure(
                IOException("Legacy v1 journal of ${spec.id} contains unknown fields")
            )
        }
        val phase = properties.getProperty(KEY_PHASE)
            ?.let { runCatching { AiModelRecoveryPhase.valueOf(it) }.getOrNull() }
            ?: return Result.failure(
                IOException("Legacy v1 journal of ${spec.id} has no valid phase")
            )
        if (phase == AiModelRecoveryPhase.ROLLBACK_INTENT ||
            phase == AiModelRecoveryPhase.COMMITTED ||
            phase == AiModelRecoveryPhase.LEGACY_UNVERIFIED
        ) {
            return Result.failure(
                IOException("Legacy v1 journal of ${spec.id} has an unsupported phase")
            )
        }
        val finalName = properties.getProperty(KEY_FINAL_NAME)
            ?: return Result.failure(
                IOException("Legacy v1 journal of ${spec.id} has no final path")
            )
        validateFinalName(spec, finalName)?.let { return Result.failure(it) }
        val stagingName = properties.getProperty(KEY_STAGING_NAME)
            ?: return Result.failure(
                IOException("Legacy v1 journal of ${spec.id} has no staging path")
            )
        validateStagingName(stagingName)?.let { return Result.failure(it) }
        val oldModelExisted = properties.getProperty(KEY_OLD_MODEL_EXISTED)
            ?.toBooleanStrictOrNull()
            ?: return Result.failure(
                IOException("Legacy v1 journal of ${spec.id} has no model state")
            )
        val action = properties.getProperty(KEY_ACTION)
            ?.let { runCatching { AiModelRecoveryAction.valueOf(it) }.getOrNull() }
            ?: return Result.failure(
                IOException("Legacy v1 journal of ${spec.id} has no action")
            )
        validateAction(spec, phase, oldModelExisted, action)?.let { return Result.failure(it) }
        val probeExisted = properties.getProperty(KEY_PROBE_EXISTED)
            ?.toBooleanStrictOrNull()
            ?: return Result.failure(
                IOException("Legacy v1 journal of ${spec.id} has no valid probe state")
            )
        val probeBytesRaw = properties.getProperty(KEY_PROBE_BYTES)
        val probeBytes = probeBytesRaw?.hexToBytesOrNull()
        if (probeBytesRaw != null && probeBytes == null) {
            return Result.failure(
                IOException("Legacy v1 journal of ${spec.id} has invalid bytes")
            )
        }
        if (probeExisted && probeBytes == null) {
            return Result.failure(
                IOException("Legacy v1 journal of ${spec.id} has no probe bytes")
            )
        }
        if (!probeExisted && probeBytes != null) {
            return Result.failure(
                IOException("Legacy v1 journal of ${spec.id} has unexpected probe bytes")
            )
        }
        val backupNameRaw = properties.getProperty(KEY_BACKUP_NAME)
        val backupName = if (oldModelExisted) {
            backupNameRaw ?: return Result.failure(
                IOException("Legacy v1 journal of ${spec.id} has no backup path")
            )
        } else {
            if (backupNameRaw != null) {
                return Result.failure(
                    IOException("Legacy v1 journal of ${spec.id} has an unexpected backup path")
                )
            }
            null
        }
        backupName?.let { validateModelAuxName(spec, it)?.let { error -> return Result.failure(error) } }
        val sizeRaw = properties.getProperty(KEY_OLD_MODEL_SIZE)
        val digestRaw = properties.getProperty(KEY_OLD_MODEL_DIGEST)
        val oldModelSize: Long
        val oldModelDigest: String?
        if (sizeRaw != null || digestRaw != null) {
            if (sizeRaw == null || digestRaw == null || !oldModelExisted) {
                return Result.failure(
                    IOException("Legacy v1 journal of ${spec.id} has incomplete integrity evidence")
                )
            }
            oldModelSize = sizeRaw.toLongOrNull()?.takeIf { it >= 0L }
                ?: return Result.failure(
                    IOException("Legacy v1 journal of ${spec.id} has an invalid old model size")
                )
            oldModelDigest = normalizeSha256Digest(digestRaw)
                ?: return Result.failure(
                    IOException("Legacy v1 journal of ${spec.id} has an invalid old model digest")
                )
        } else {
            oldModelSize = -1L
            oldModelDigest = null
        }
        validateTransactionPaths(
            spec = spec,
            finalName = finalName,
            stagingName = stagingName,
            backupName = backupName,
            backupTempName = null
        )?.let { return Result.failure(it) }
        return Result.success(
            AiModelRecoveryState(
                phase = phase,
                finalFileName = finalName,
                stagingFileName = stagingName,
                backupFileName = backupName,
                oldModelExisted = oldModelExisted,
                action = action,
                probeSnapshot = AiModelProbeSnapshot(probeExisted, probeBytes),
                version = 1,
                oldModelSize = oldModelSize,
                oldModelDigest = oldModelDigest,
                backupTempFileName = null
            )
        )
    }

    private fun validateFinalName(spec: AiModelSpec, name: String): IOException? {
        if (!isSimpleEntryName(name) || name != spec.fileName) {
            return IOException("Recovery journal of ${spec.id} has an invalid final path")
        }
        return null
    }

    private fun validateModelAuxName(spec: AiModelSpec, name: String): IOException? {
        if (!isSimpleEntryName(name) ||
            !name.startsWith("${spec.fileName}.") ||
            name == PROBE_FILE_NAME ||
            name == RECOVERY_FILE_NAME
        ) {
            return IOException("Recovery journal of ${spec.id} has an invalid auxiliary path")
        }
        return null
    }

    private fun validateStagingName(name: String): IOException? {
        if (!isSimpleEntryName(name) ||
            !(name.startsWith(".download-") || name.startsWith(".import-")) ||
            !name.endsWith(".part")
        ) {
            return IOException("Recovery journal has an invalid staging path")
        }
        return null
    }

    private fun validateAction(
        spec: AiModelSpec,
        phase: AiModelRecoveryPhase,
        oldModelExisted: Boolean,
        action: AiModelRecoveryAction
    ): IOException? {
        val expected = when (phase) {
            AiModelRecoveryPhase.COMMITTING,
            AiModelRecoveryPhase.COMMITTED -> AiModelRecoveryAction.FINISH_COMMIT
            else -> if (oldModelExisted) {
                AiModelRecoveryAction.RESTORE_BACKUP
            } else {
                AiModelRecoveryAction.REMOVE_FINAL
            }
        }
        if (action != expected) {
            return IOException("Recovery journal of ${spec.id} has an inconsistent action")
        }
        return null
    }

    private fun validateTransactionPaths(
        spec: AiModelSpec,
        finalName: String,
        stagingName: String?,
        backupName: String?,
        backupTempName: String?
    ): IOException? {
        val entries = buildList {
            add("final" to finalName)
            stagingName?.let { add("staging" to it) }
            backupName?.let { add("backup" to it) }
            backupTempName?.let { add("backupTemp" to it) }
            add("journal" to RECOVERY_FILE_NAME)
            add("probe" to PROBE_FILE_NAME)
        }
        val seen = HashMap<String, String>()
        for ((label, name) in entries) {
            if (!isSimpleEntryName(name)) {
                return IOException(
                    "Recovery journal of ${spec.id} has an invalid $label path"
                )
            }
            val key = normalizePathKey(name)
            val previous = seen.put(key, label)
            if (previous != null) {
                return IOException(
                    "Recovery journal of ${spec.id} has conflicting $previous/$label paths"
                )
            }
        }
        if (stagingName != null &&
            normalizePathKey(stagingName) == normalizePathKey(spec.id)
        ) {
            return IOException("Recovery journal of ${spec.id} has a conflicting staging path")
        }
        return null
    }

    private fun normalizePathKey(name: String): String = aiModelFoldCase(name)

    private fun isSimpleEntryName(name: String): Boolean =
        name.isNotBlank() &&
            name != "." &&
            name != ".." &&
            !File(name).isAbsolute &&
            name.none { it == '/' || it == '\\' || it == '\u0000' }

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
                val outcome = AiModelPathInspector.deleteIfExists(target, modelsRootDir)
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
    ): Boolean = writePropertiesAtomicallyOutcome(
        directory = directory,
        target = target,
        properties = properties,
        tempPrefix = tempPrefix
    ) == AiModelJournalWriteOutcome.PERSISTED

    private fun writePropertiesAtomicallyOutcome(
        directory: File,
        target: File,
        properties: Properties,
        tempPrefix: String
    ): AiModelJournalWriteOutcome = writeFileAtomicallyOutcome(
        directory = directory,
        target = target,
        tempPrefix = tempPrefix
    ) { stream ->
        properties.store(stream, null)
    }

    private fun writeBytesAtomically(
        directory: File,
        target: File,
        bytes: ByteArray,
        tempPrefix: String
    ): Boolean = writeFileAtomicallyOutcome(
        directory = directory,
        target = target,
        tempPrefix = tempPrefix
    ) { stream ->
        stream.write(bytes)
    } == AiModelJournalWriteOutcome.PERSISTED

    private fun writeFileAtomicallyOutcome(
        directory: File,
        target: File,
        tempPrefix: String,
        write: (FileOutputStream) -> Unit
    ): AiModelJournalWriteOutcome {
        val temporary = try {
            File.createTempFile(tempPrefix, ".tmp", directory)
        } catch (e: IOException) {
            Timber.w(e, "Could not create a temporary journal file in %s", directory.name)
            return AiModelJournalWriteOutcome.NOT_REPLACED
        } catch (e: SecurityException) {
            Timber.w(e, "Could not create a temporary journal file in %s", directory.name)
            return AiModelJournalWriteOutcome.NOT_REPLACED
        }
        try {
            FileOutputStream(temporary).use { stream ->
                write(stream)
                stream.flush()
                AiModelFileDurability.syncFile(temporary, stream)
            }
            // Persist the temp entry before the rename so a failed directory fsync preserves the
            // old target intact.
            AiModelFileDurability.syncDirectory(directory)
        } catch (e: Throwable) {
            Timber.w(e, "Could not durably write temporary journal %s", temporary.name)
            return AiModelJournalWriteOutcome.NOT_REPLACED
        }
        val replaced = try {
            AiModelFileDurability.atomicReplace(temporary, target)
        } catch (e: Throwable) {
            Timber.w(e, "Could not atomically replace %s", target.name)
            false
        }
        if (!replaced) {
            Timber.w("Atomic rename failed for %s; keeping old target and temp", target.name)
            return AiModelJournalWriteOutcome.NOT_REPLACED
        }
        return try {
            AiModelFileDurability.syncDirectory(directory)
            AiModelJournalWriteOutcome.PERSISTED
        } catch (e: Throwable) {
            Timber.w(e, "Could not fsync directory after replacing %s", target.name)
            AiModelJournalWriteOutcome.REPLACED_NOT_DURABLE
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
        const val RECOVERY_QUARANTINE_PREFIX = ".recovery.quarantine-"
        const val PROBE_TEMP_PREFIX = "probe-"
        const val RECOVERY_TEMP_PREFIX = "recovery-"
        const val KEY_VERSION = "version"
        const val KEY_OLD_MODEL_SIZE = "oldModelSize"
        const val KEY_OLD_MODEL_DIGEST = "oldModelDigest"
        const val KEY_BACKUP_TEMP_NAME = "backupTempName"
        const val KEY_OUTCOME = "outcome"
        const val KEY_REASON = "reason"
        const val KEY_PROBED_AT = "probedAt"
        const val KEY_PHASE = "phase"
        const val KEY_FINAL_NAME = "finalName"
        const val KEY_STAGING_NAME = "stagingName"
        const val KEY_BACKUP_NAME = "backupName"
        const val KEY_OLD_MODEL_EXISTED = "oldModelExisted"
        const val KEY_REMOVE_FINAL = "removeFinal"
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
