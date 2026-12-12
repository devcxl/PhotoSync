package cn.devcxl.photosync.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction

import cn.devcxl.photosync.data.entity.SyncPendingEntryEntity
import cn.devcxl.photosync.data.entity.SyncRecordEntryEntity
import cn.devcxl.photosync.data.entity.SyncRecordStateEntity

/**
 * Persistence for the new stack's per-device bookkeeping.
 *
 * Kept apart from [SyncDeviceDao], which the old stack owns: writes here never touch the
 * legacy row and vice versa. Every write that belongs together runs in one transaction, so a
 * crash cannot leave a queue row without its decision or a header without its rows.
 */
@Dao
interface SyncRecordDao {

    @Query("SELECT * FROM sync_record_state WHERE device_uuid = :deviceUuid LIMIT 1")
    suspend fun state(deviceUuid: String): SyncRecordStateEntity?

    @Query("SELECT * FROM sync_record_entries WHERE device_uuid = :deviceUuid")
    suspend fun entries(deviceUuid: String): List<SyncRecordEntryEntity>

    @Query("SELECT * FROM sync_pending_entries WHERE device_uuid = :deviceUuid")
    suspend fun pending(deviceUuid: String): List<SyncPendingEntryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putState(state: SyncRecordStateEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putEntries(entries: List<SyncRecordEntryEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putPending(entries: List<SyncPendingEntryEntity>)

    @Query("DELETE FROM sync_pending_entries WHERE device_uuid = :deviceUuid AND row_key IN (:rowKeys)")
    suspend fun deletePending(deviceUuid: String, rowKeys: List<String>)

    /** Replaces the whole view for one device in a single transaction. */
    @Transaction
    suspend fun write(
        state: SyncRecordStateEntity,
        entries: List<SyncRecordEntryEntity>,
        pending: List<SyncPendingEntryEntity>,
    ) {
        putState(state)
        if (entries.isNotEmpty()) putEntries(entries)
        if (pending.isNotEmpty()) putPending(pending)
    }

    /** Removes exactly the resolved queue rows and records their decisions together. */
    @Transaction
    suspend fun resolve(
        state: SyncRecordStateEntity,
        rowKeys: List<String>,
        decisions: List<SyncRecordEntryEntity>,
    ) {
        putState(state)
        if (rowKeys.isNotEmpty()) deletePending(state.deviceUuid, rowKeys)
        if (decisions.isNotEmpty()) putEntries(decisions)
    }
}
