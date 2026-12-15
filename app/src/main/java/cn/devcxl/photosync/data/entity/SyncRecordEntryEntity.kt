package cn.devcxl.photosync.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * One decision the new stack recorded for a camera object.
 *
 * The row key is a digest of device, storage, identity and occurrence, so the same camera
 * object updates one row and two objects sharing a weak tuple stay apart. Rows are never
 * deleted when they stop matching: they go [stale] instead, which keeps the history needed
 * for reconciliation and makes "absent from the card" distinguishable from "never seen".
 */
@Entity(
    tableName = "sync_record_entries",
    indices = [Index(value = ["device_uuid"])],
)
data class SyncRecordEntryEntity(
    @PrimaryKey
    @ColumnInfo(name = "row_key")
    val rowKey: String,
    @ColumnInfo(name = "device_uuid")
    val deviceUuid: String,
    @ColumnInfo(name = "format_version")
    val formatVersion: Int,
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
    @ColumnInfo(name = "kind")
    val kind: String,
    @ColumnInfo(name = "recorded_at")
    val recordedAt: Long,
    @ColumnInfo(name = "source")
    val source: String,
    @ColumnInfo(name = "stale")
    val stale: Boolean,
    @ColumnInfo(name = "photo_id")
    val photoId: Long? = null,
)
