package cn.devcxl.photosync.editor.vision

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.lang.reflect.InvocationTargetException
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

/**
 * Pending rollback recovery persisted beside the model until model + probe are consistent again.
 *
 * @property backupFileName Name of the retained old-model backup, or `null` when the old model did
 *   not exist.
 * @property removeFinal True when the failed transaction must remove the final file because no old
 *   model existed.
 * @property probeSnapshot Probe journal to restore before clearing the recovery marker.
 */
internal data class AiModelRecoveryState(
    val backupFileName: String?,
    val removeFinal: Boolean,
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

    /** File carrying a pending transactional recovery that must finish before the next install. */
    fun recoveryFile(spec: AiModelSpec): File =
        File(File(modelsRootDir, spec.id), RECOVERY_FILE_NAME)

    /** Reads the last recorded result, or [AiModelProbeOutcome.NOT_PROBED] when none exists. */
    @Synchronized
    fun read(spec: AiModelSpec): AiModelProbeResult {
        val file = probeFile(spec)
        if (!file.isFile) return NOT_PROBED_RESULT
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
            when (val state = probePathState(file)) {
                ProbePathState.Missing -> Result.success(
                    AiModelProbeSnapshot(existed = false, bytes = null)
                )
                is ProbePathState.Present -> {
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
                is ProbePathState.Failed -> {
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
            return when (val state = probePathState(target)) {
                ProbePathState.Missing -> true
                is ProbePathState.Failed -> {
                    Timber.w(state.error, "Could not inspect the probe journal to clear it")
                    false
                }
                is ProbePathState.Present -> {
                    if (!state.regularFile) {
                        Timber.w("Probe journal path of %s is not a regular file", spec.id)
                        false
                    } else if (!target.delete()) {
                        Timber.w("Could not remove the rolled-back probe journal of %s", spec.id)
                        false
                    } else {
                        true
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
        when (val state = probePathState(target)) {
            is ProbePathState.Failed -> {
                Timber.w(state.error, "Could not inspect the probe journal before restoring it")
                return false
            }
            is ProbePathState.Present -> if (!state.regularFile) {
                Timber.w("Probe journal path of %s is not a regular file", spec.id)
                return false
            }
            ProbePathState.Missing -> Unit
        }
        val temporary = try {
            File.createTempFile(PROBE_TEMP_PREFIX, ".tmp", directory)
        } catch (e: IOException) {
            Timber.w(e, "Could not create a probe restore file of %s", spec.id)
            return false
        } catch (e: SecurityException) {
            Timber.w(e, "Could not create a probe restore file of %s", spec.id)
            return false
        }
        return try {
            temporary.writeBytes(bytes)
            if (!temporary.renameTo(target)) {
                temporary.copyTo(target, overwrite = true)
                temporary.delete()
            }
            true
        } catch (e: IOException) {
            Timber.w(e, "Could not restore the probe journal of %s", spec.id)
            temporary.delete()
            false
        } catch (e: SecurityException) {
            Timber.w(e, "Could not restore the probe journal of %s", spec.id)
            temporary.delete()
            false
        }
    }

    /** Removes a probe journal whose content cannot be trusted; never deletes unknown paths. */
    @Synchronized
    fun clear(spec: AiModelSpec): Boolean {
        val target = probeFile(spec)
        return when (val state = probePathState(target)) {
            ProbePathState.Missing -> true
            is ProbePathState.Failed -> {
                Timber.w(state.error, "Could not inspect the probe journal to clear it")
                false
            }
            is ProbePathState.Present -> {
                if (!state.regularFile) {
                    false
                } else if (!target.delete()) {
                    Timber.w("Could not clear the probe journal of %s", spec.id)
                    false
                } else {
                    true
                }
            }
        }
    }

    /** True when a recovery marker exists, even if it later turns out to be unreadable. */
    @Synchronized
    fun hasRecoveryMarker(spec: AiModelSpec): Boolean =
        probePathState(recoveryFile(spec)) != ProbePathState.Missing

    /** Writes the pending rollback recovery marker atomically. */
    @Synchronized
    fun writeRecovery(spec: AiModelSpec, state: AiModelRecoveryState): Boolean {
        val directory = File(modelsRootDir, spec.id)
        if (!directory.isDirectory && !directory.mkdirs()) {
            Timber.w("Could not create the recovery directory of %s", spec.id)
            return false
        }
        val properties = Properties().apply {
            state.backupFileName?.let { setProperty(KEY_BACKUP_NAME, it) }
            setProperty(KEY_REMOVE_FINAL, state.removeFinal.toString())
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

    /** Reads the pending recovery marker; `null` means none exists. */
    @Synchronized
    fun readRecovery(spec: AiModelSpec): Result<AiModelRecoveryState?> {
        val file = recoveryFile(spec)
        return try {
            when (val state = probePathState(file)) {
                ProbePathState.Missing -> Result.success(null)
                is ProbePathState.Failed -> Result.failure(state.error)
                is ProbePathState.Present -> {
                    if (!state.regularFile) {
                        Result.failure(
                            IOException("Recovery marker of ${spec.id} is not a regular file")
                        )
                    } else {
                        val properties = Properties()
                        file.inputStream().use(properties::load)
                        val backupName = properties.getProperty(KEY_BACKUP_NAME)
                        val removeFinal = properties.getProperty(KEY_REMOVE_FINAL)
                            ?.toBooleanStrictOrNull()
                            ?: return Result.failure(
                                IOException("Recovery marker of ${spec.id} has no valid mode")
                            )
                        val probeExisted = properties.getProperty(KEY_PROBE_EXISTED)
                            ?.toBooleanStrictOrNull()
                            ?: return Result.failure(
                                IOException("Recovery marker of ${spec.id} has no probe state")
                            )
                        val probeBytes = properties.getProperty(KEY_PROBE_BYTES)
                            ?.let { it.hexToBytesOrNull() }
                        if (properties.getProperty(KEY_PROBE_BYTES) != null && probeBytes == null) {
                            return Result.failure(
                                IOException("Recovery marker of ${spec.id} has invalid bytes")
                            )
                        }
                        Result.success(
                            AiModelRecoveryState(
                                backupFileName = backupName,
                                removeFinal = removeFinal,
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

    /** Clears the pending recovery marker after a full rollback/recovery succeeded. */
    @Synchronized
    fun clearRecovery(spec: AiModelSpec): Boolean {
        val target = recoveryFile(spec)
        return when (val state = probePathState(target)) {
            ProbePathState.Missing -> true
            is ProbePathState.Failed -> {
                Timber.w(state.error, "Could not inspect the recovery marker of %s", spec.id)
                false
            }
            is ProbePathState.Present -> {
                if (!state.regularFile) {
                    false
                } else if (!target.delete()) {
                    Timber.w("Could not clear the recovery marker of %s", spec.id)
                    false
                } else {
                    true
                }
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
            temporary.outputStream().use { properties.store(it, null) }
            if (!temporary.renameTo(target)) {
                temporary.copyTo(target, overwrite = true)
                temporary.delete()
            }
            true
        } catch (e: IOException) {
            Timber.w(e, "Could not persist a journal file in %s", directory.name)
            temporary.delete()
            false
        } catch (e: SecurityException) {
            Timber.w(e, "Could not persist a journal file in %s", directory.name)
            temporary.delete()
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

    private sealed interface ProbePathState {
        data object Missing : ProbePathState

        data class Present(val regularFile: Boolean, val size: Long) : ProbePathState

        data class Failed(val error: Throwable) : ProbePathState
    }

    private fun probePathState(file: File): ProbePathState {
        probePathStateViaNio(file)?.let { return it }
        probePathStateViaAndroidOs(file)?.let { return it }
        return ProbePathState.Failed(
            IOException("Path ${file.name} could not be inspected safely")
        )
    }

    private fun probePathStateViaNio(file: File): ProbePathState? {
        return try {
            val path = File::class.java.getMethod("toPath").invoke(file)
            val pathClass = Class.forName("java.nio.file.Path")
            val filesClass = Class.forName("java.nio.file.Files")
            val linkOptionClass = Class.forName("java.nio.file.LinkOption")
            val options = java.lang.reflect.Array.newInstance(linkOptionClass, 0)
            val readAttributes = filesClass.getMethod(
                "readAttributes",
                pathClass,
                Class::class.java,
                options.javaClass
            )
            val attributesClass = Class.forName("java.nio.file.attribute.BasicFileAttributes")
            val attributes = readAttributes.invoke(null, path, attributesClass, options)
            val regular = attributesClass.getMethod("isRegularFile").invoke(attributes) as Boolean
            val size = attributesClass.getMethod("size").invoke(attributes) as Long
            ProbePathState.Present(regularFile = regular, size = size)
        } catch (e: InvocationTargetException) {
            val cause = e.cause ?: e
            if (isNoSuchFile(cause)) ProbePathState.Missing else ProbePathState.Failed(cause)
        } catch (e: ReflectiveOperationException) {
            null
        } catch (e: SecurityException) {
            ProbePathState.Failed(e)
        }
    }

    private fun probePathStateViaAndroidOs(file: File): ProbePathState? {
        return try {
            val osClass = Class.forName("android.system.Os")
            val structStatClass = Class.forName("android.system.StructStat")
            val constantsClass = Class.forName("android.system.OsConstants")
            val structStat = structStatClass.getConstructor().newInstance()
            osClass.getMethod("stat", String::class.java, structStatClass)
                .invoke(null, file.absolutePath, structStat)
            val mode = structStatClass.getField("st_mode").getInt(structStat)
            val formatMask = constantsClass.getField("S_IFMT").getInt(null)
            val regularMask = constantsClass.getField("S_IFREG").getInt(null)
            val size = structStatClass.getField("st_size").getLong(structStat)
            ProbePathState.Present(
                regularFile = (mode and formatMask) == regularMask,
                size = size
            )
        } catch (e: InvocationTargetException) {
            val cause = e.cause ?: e
            val errnoExceptionClass = runCatching {
                Class.forName("android.system.ErrnoException")
            }.getOrNull()
            if (errnoExceptionClass != null && errnoExceptionClass.isInstance(cause)) {
                val errno = runCatching {
                    errnoExceptionClass.getField("errno").getInt(cause)
                }.getOrNull()
                val enoent = runCatching {
                    Class.forName("android.system.OsConstants").getField("ENOENT").getInt(null)
                }.getOrNull()
                if (errno != null && enoent != null && errno == enoent) {
                    ProbePathState.Missing
                } else {
                    ProbePathState.Failed(cause)
                }
            } else {
                ProbePathState.Failed(cause)
            }
        } catch (e: ReflectiveOperationException) {
            null
        } catch (e: SecurityException) {
            ProbePathState.Failed(e)
        }
    }

    private fun isNoSuchFile(error: Throwable): Boolean {
        var current: Throwable? = error
        while (current != null) {
            if (current.javaClass.name == "java.nio.file.NoSuchFileException") return true
            current = current.cause
        }
        return false
    }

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
        const val KEY_BACKUP_NAME = "backupName"
        const val KEY_REMOVE_FINAL = "removeFinal"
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
