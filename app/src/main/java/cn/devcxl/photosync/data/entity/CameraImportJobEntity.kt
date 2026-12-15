package cn.devcxl.photosync.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * One durable import job for the new stack's polling loop.
 *
 * The row is the task journal: a download starts as [STATE_PENDING] with the partial path, a
 * complete file becomes [STATE_FILE_READY], and the photo-row transaction flips it to
 * [STATE_COMMITTED] with the new photo id. Recovery uses those states to finish a job after a
 * crash without downloading the object again; no state ever authorizes deleting a committed
 * photo file.
 */
@Entity(
    tableName = "camera_import_jobs",
    indices = [
        Index(value = ["device_key"]),
        Index(value = ["state"]),
    ],
)
data class CameraImportJobEntity(
    @PrimaryKey
    @ColumnInfo(name = "job_key")
    val jobKey: String,
    @ColumnInfo(name = "device_key")
    val deviceKey: String,
    @ColumnInfo(name = "state")
    val state: String,
    @ColumnInfo(name = "media_kind")
    val mediaKind: String,
    @ColumnInfo(name = "partial_path")
    val partialPath: String?,
    @ColumnInfo(name = "photo_path")
    val photoPath: String?,
    @ColumnInfo(name = "photo_id")
    val photoId: Long?,
    @ColumnInfo(name = "publish_bytes")
    val publishBytes: Long?,
    @ColumnInfo(name = "publish_digest")
    val publishDigest: String?,
    @ColumnInfo(name = "storage_key")
    val storageKey: String?,
    @ColumnInfo(name = "strong_id")
    val strongId: String?,
    @ColumnInfo(name = "folder")
    val folder: String?,
    @ColumnInfo(name = "file_name")
    val fileName: String?,
    @ColumnInfo(name = "size_bytes")
    val sizeBytes: Long?,
    @ColumnInfo(name = "modified_at")
    val modifiedAt: Long?,
    @ColumnInfo(name = "object_format")
    val objectFormat: Int? = null,
    @ColumnInfo(name = "occurrence_index")
    val occurrenceIndex: Int,
    @ColumnInfo(name = "attempts")
    val attempts: Int,
    @ColumnInfo(name = "created_at")
    val createdAt: Long,
    @ColumnInfo(name = "updated_at")
    val updatedAt: Long,
) {
    companion object {
        const val STATE_PENDING = "PENDING"
        const val STATE_PUBLISHING = "PUBLISHING"
        const val STATE_FILE_READY = "FILE_READY"
        const val STATE_COMMITTED = "COMMITTED"
    }
}
