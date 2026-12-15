package cn.devcxl.photosync.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index

/**
 * One object instance waiting for the user's decision.
 *
 * The same shape as [SyncRecordEntryEntity] plus the reason it is queued: the queue must
 * survive leaving the screen, a crash and a reconnect, and each instance stays separate even
 * when its descriptor is identical to another one's.
 */
@Entity(
    tableName = "sync_pending_entries",
    primaryKeys = ["row_key"],
    indices = [Index(value = ["device_uuid"])],
)
data class SyncPendingEntryEntity(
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
    @ColumnInfo(name = "reason")
    val reason: String,
    @ColumnInfo(name = "queued_at")
    val queuedAt: Long,
)
