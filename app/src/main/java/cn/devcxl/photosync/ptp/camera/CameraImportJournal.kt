package cn.devcxl.photosync.ptp.camera

import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncRecordKey

/** Where one durable import job stands. */
internal enum class CameraImportJobState {
    /** A download was started; any file is a partial and must not be registered. */
    PENDING,

    /**
     * The final path is reserved and the content digest is recorded, but the move may not have
     * happened yet. Recovery verifies the target (or republishes from the staged file); it
     * never registers a file whose size/digest do not match.
     */
    PUBLISHING,

    /** The complete file exists but the photo row/ledger has not committed yet. */
    FILE_READY,

    /** The photo row and this success marker committed together. */
    COMMITTED,

    /** A state this build does not understand; keep the row and every file untouched. */
    UNKNOWN,
}

/** One import journal row, reconstructed for the loop and recovery. */
internal data class CameraImportJob(
    val jobKey: String,
    val deviceKey: String,
    val key: SyncRecordKey,
    val mediaKind: CameraMediaKind,
    val state: CameraImportJobState,
    val partialPath: String? = null,
    val photoPath: String? = null,
    val photoId: Long? = null,
    val publishBytes: Long? = null,
    val publishDigest: String? = null,
)

/**
 * Durable task journal for the new stack's imports.
 *
 * A job moves `PENDING -> FILE_READY -> COMMITTED`. The transition to `COMMITTED` happens
 * inside the photo-row transaction, so "photo exists" and "success marker exists" are one
 * fact. Recovery reads `PENDING` (delete the partial, never register it), `FILE_READY`
 * (register the complete file without downloading) and `COMMITTED` (write the ledger entry if
 * it is still missing, never touch the file).
 */
/**
 * Journal rows for an unstable device use this prefix and a random session suffix.
 *
 * The prefix deliberately contains no legacy `SyncDevice` key: recovery must not claim work
 * by the old device key. It only identifies locally persisted session tasks whose complete
 * file can be verified by its own digest.
 */
internal const val SESSION_ONLY_JOB_DEVICE_PREFIX = "session-only:"

internal interface CameraImportJournal {
    suspend fun begin(deviceKey: String, key: SyncRecordKey, mediaKind: CameraMediaKind): CameraImportJob
    suspend fun job(jobKey: String): CameraImportJob?
    suspend fun jobs(deviceKey: String): List<CameraImportJob>

    /**
     * Rows whose device key starts with [prefix].
     *
     * Used only for the session-only recovery namespace. The default is empty so existing
     * implementations/tests keep compiling until they opt into the query.
     */
    suspend fun jobsWithDevicePrefix(prefix: String): List<CameraImportJob> = emptyList()

    /**
     * Persists the complete original object descriptor before the first download starts.
     *
     * Recovery and retry must use this persisted row, never a later session's live detail.
     * Default no-op keeps simpler fakes compiling; durable journals override it.
     */
    suspend fun updateDescriptor(jobKey: String, descriptor: SyncObjectDescriptor) = Unit
    suspend fun markPartial(jobKey: String, path: String)
    suspend fun markPublishing(
        jobKey: String,
        photoPath: String,
        partialPath: String,
        bytes: Long,
        digest: String,
    )
    suspend fun markFileReady(jobKey: String, photoPath: String)
    suspend fun markCommitted(jobKey: String, photoId: Long)
    suspend fun remove(jobKey: String)
}
