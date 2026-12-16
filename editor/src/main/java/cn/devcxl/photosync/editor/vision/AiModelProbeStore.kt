package cn.devcxl.photosync.editor.vision

import java.io.File
import java.io.IOException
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

    /** Reads the last recorded result, or [AiModelProbeOutcome.NOT_PROBED] when none exists. */
    @Synchronized
    fun read(spec: AiModelSpec): AiModelProbeResult {
        val file = probeFile(spec)
        if (!file.isFile) return NOT_PROBED_RESULT
        return try {
            val properties = Properties()
            file.inputStream().use(properties::load)
            val outcome = parseOutcome(properties.getProperty(KEY_OUTCOME))
            val reason = parseReason(properties.getProperty(KEY_REASON))
            val at = properties.getProperty(KEY_PROBED_AT)?.toLongOrNull() ?: 0L
            AiModelProbeResult(outcome, reason, at)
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

    /**
     * Captures the exact journal bytes so a rolled-back transaction can restore them.
     *
     * A failed read is returned as a failure instead of an absent snapshot: treating an unreadable
     * existing journal as absent would make a later rollback delete it.
     */
    @Synchronized
    fun snapshot(spec: AiModelSpec): Result<AiModelProbeSnapshot> {
        val file = probeFile(spec)
        return try {
            when {
                !file.exists() -> Result.success(AiModelProbeSnapshot(existed = false, bytes = null))
                !file.isFile -> Result.failure(
                    IOException("Probe journal of ${spec.id} is not a regular file")
                )
                else -> Result.success(AiModelProbeSnapshot(existed = true, bytes = file.readBytes()))
            }
        } catch (e: IOException) {
            Timber.w(e, "Could not snapshot the probe journal of %s", spec.id)
            Result.failure(e)
        } catch (e: SecurityException) {
            Timber.w(e, "Could not snapshot the probe journal of %s", spec.id)
            Result.failure(e)
        }
    }

    /** Restores a journal captured by [snapshot], deleting it when no journal existed before. */
    @Synchronized
    fun restore(spec: AiModelSpec, snapshot: AiModelProbeSnapshot) {
        val target = probeFile(spec)
        if (!snapshot.existed) {
            if (target.exists() && !target.delete()) {
                Timber.w("Could not remove the rolled-back probe journal of %s", spec.id)
            }
            return
        }
        val bytes = snapshot.bytes ?: return
        val directory = target.parentFile
        if (directory != null && !directory.isDirectory && !directory.mkdirs()) {
            Timber.w("Could not recreate the probe directory of %s", spec.id)
            return
        }
        val temporary = try {
            File.createTempFile(PROBE_TEMP_PREFIX, ".tmp", directory)
        } catch (e: IOException) {
            Timber.w(e, "Could not create a probe restore file of %s", spec.id)
            return
        }
        try {
            temporary.writeBytes(bytes)
            if (!temporary.renameTo(target)) {
                temporary.copyTo(target, overwrite = true)
                temporary.delete()
            }
        } catch (e: IOException) {
            Timber.w(e, "Could not restore the probe journal of %s", spec.id)
            temporary.delete()
        } catch (e: SecurityException) {
            Timber.w(e, "Could not restore the probe journal of %s", spec.id)
            temporary.delete()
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
        val target = probeFile(spec)
        val temporary = try {
            File.createTempFile(PROBE_TEMP_PREFIX, ".tmp", directory)
        } catch (e: IOException) {
            Timber.w(e, "Could not create the probe journal of %s", spec.id)
            return false
        } catch (e: SecurityException) {
            Timber.w(e, "Could not create the probe journal of %s", spec.id)
            return false
        }
        try {
            temporary.outputStream().use { properties.store(it, null) }
            if (!temporary.renameTo(target)) {
                temporary.copyTo(target, overwrite = true)
                temporary.delete()
            }
            return true
        } catch (e: IOException) {
            Timber.w(e, "Could not persist the probe journal of %s", spec.id)
            temporary.delete()
            return false
        } catch (e: SecurityException) {
            Timber.w(e, "Could not persist the probe journal of %s", spec.id)
            temporary.delete()
            return false
        }
    }

    private fun parseOutcome(raw: String?): AiModelProbeOutcome =
        raw?.let { runCatching { AiModelProbeOutcome.valueOf(it) }.getOrNull() }
            ?: AiModelProbeOutcome.NOT_PROBED

    private fun parseReason(raw: String?): AiModelFailureReason? =
        raw?.let { runCatching { AiModelFailureReason.valueOf(it) }.getOrNull() }

    private companion object {
        const val PROBE_FILE_NAME = ".probe.properties"
        const val PROBE_TEMP_PREFIX = "probe-"
        const val KEY_OUTCOME = "outcome"
        const val KEY_REASON = "reason"
        const val KEY_PROBED_AT = "probedAt"

        val NOT_PROBED_RESULT = AiModelProbeResult(
            outcome = AiModelProbeOutcome.NOT_PROBED,
            failureReason = null,
            probedAtMillis = 0L
        )
    }
}
