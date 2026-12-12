package cn.devcxl.photosync.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Per-device header of the new stack's bookkeeping.
 *
 * [formatVersion] is the row-semantics version described in
 * `data/sync/SyncLedger.kt`; a mismatch is reported instead of migrated in place. Keeping
 * this header in Room (rather than a file) is what lets a future import commit its photo row
 * and success marker in the same transaction as the record it implies.
 */
@Entity(tableName = "sync_record_state")
data class SyncRecordStateEntity(
    @PrimaryKey
    @ColumnInfo(name = "device_uuid")
    val deviceUuid: String,
    @ColumnInfo(name = "format_version")
    val formatVersion: Int,
    @ColumnInfo(name = "reconciled_at")
    val reconciledAt: Long,
)
