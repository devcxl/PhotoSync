package cn.devcxl.photosync.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

import cn.devcxl.photosync.data.entity.CameraImportJobEntity

/**
 * Persistence for the new stack's import journal.
 *
 * [markCommitted] is called from inside the photo-row transaction. Room's suspend transaction
 * keeps the same coroutine context, so calling it from [cn.devcxl.photosync.data.RoomTetheredPhotoCommitter]
 * joins that transaction: the photo row and the success marker commit or roll back together.
 *
 * Rows are removed only after the ledger entry is durable (or after a pending download is
 * cleaned); a committed row never causes its file to be deleted.
 */
@Dao
interface CameraImportJobDao {

    @Query("SELECT * FROM camera_import_jobs WHERE job_key = :jobKey LIMIT 1")
    suspend fun byKey(jobKey: String): CameraImportJobEntity?

    @Query("SELECT * FROM camera_import_jobs WHERE device_key = :deviceKey ORDER BY created_at ASC")
    suspend fun byDevice(deviceKey: String): List<CameraImportJobEntity>

    @Query("SELECT * FROM camera_import_jobs WHERE device_key LIKE :prefix || '%' ORDER BY created_at ASC")
    suspend fun byDevicePrefix(prefix: String): List<CameraImportJobEntity>

    /** Inserts a pending job; an existing job for the same object is never overwritten. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(job: CameraImportJobEntity): Long

    @Query(
        "UPDATE camera_import_jobs SET partial_path = :partialPath, attempts = attempts + 1, " +
            "updated_at = :now WHERE job_key = :jobKey"
    )
    suspend fun markPartial(jobKey: String, partialPath: String, now: Long): Int

    /**
     * Persists the first prepared full descriptor before the download starts. Only a PENDING
     * task may be updated; an already downloaded/committed task keeps its original metadata.
     */
    @Query(
        "UPDATE camera_import_jobs SET storage_key = :storageKey, strong_id = :strongId, " +
            "folder = :folder, file_name = :fileName, size_bytes = :sizeBytes, " +
            "modified_at = :modifiedAt, object_format = :objectFormat, updated_at = :now " +
            "WHERE job_key = :jobKey AND state = 'PENDING'"
    )
    suspend fun updateDescriptor(
        jobKey: String,
        storageKey: String?,
        strongId: String?,
        folder: String?,
        fileName: String?,
        sizeBytes: Long?,
        modifiedAt: Long?,
        objectFormat: Int?,
        now: Long,
    ): Int

    /**
     * Persists the publish intent before any file move: the exact target, the staged source
     * and the digest/size that prove the published file is ours and complete.
     */
    @Query(
        "UPDATE camera_import_jobs SET state = 'PUBLISHING', photo_path = :photoPath, " +
            "partial_path = :partialPath, publish_bytes = :bytes, publish_digest = :digest, " +
            "updated_at = :now WHERE job_key = :jobKey"
    )
    suspend fun markPublishing(
        jobKey: String,
        photoPath: String,
        partialPath: String,
        bytes: Long,
        digest: String,
        now: Long,
    ): Int

    @Query(
        "UPDATE camera_import_jobs SET state = 'FILE_READY', photo_path = :photoPath, " +
            "partial_path = NULL, updated_at = :now WHERE job_key = :jobKey"
    )
    suspend fun markFileReady(jobKey: String, photoPath: String, now: Long): Int

    @Query(
        "UPDATE camera_import_jobs SET state = 'COMMITTED', photo_id = :photoId, " +
            "updated_at = :now WHERE job_key = :jobKey"
    )
    suspend fun markCommitted(jobKey: String, photoId: Long, now: Long): Int

    @Query("DELETE FROM camera_import_jobs WHERE job_key = :jobKey")
    suspend fun delete(jobKey: String): Int
}
