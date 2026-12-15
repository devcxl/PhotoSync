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
 *
 * Rows are upserted, never pruned by omission: a partial enumeration must not lose queued
 * items, and an entry that stopped matching is marked stale by the caller instead of being
 * deleted. Only [resolve] removes queue rows, and only the exact rows it is handed.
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

    @Query(
        "DELETE FROM sync_record_entries WHERE device_uuid = :deviceUuid " +
            "AND storage_key = :storageKey AND strong_id = :strongId"
    )
    suspend fun deleteEntriesByStrongId(
        deviceUuid: String,
        storageKey: String,
        strongId: String,
    ): Int

    @Query(
        "DELETE FROM sync_pending_entries WHERE device_uuid = :deviceUuid " +
            "AND storage_key = :storageKey AND strong_id = :strongId"
    )
    suspend fun deletePendingByStrongId(
        deviceUuid: String,
        storageKey: String,
        strongId: String,
    ): Int

    /** Removes recorded/queued rows for one storage+handle in one transaction. */
    @Transaction
    suspend fun removeByStrongId(deviceUuid: String, storageKey: String, strongId: String): Int {
        val entries = deleteEntriesByStrongId(deviceUuid, storageKey, strongId)
        val pending = deletePendingByStrongId(deviceUuid, storageKey, strongId)
        return entries + pending
    }

    /**
     * Persists the whole view for one device in a single transaction.
     *
     * Upsert-only: a pending row or an entry that is not in [pending]/[entries] stays on
     * disk. A partial enumeration therefore cannot drop queued items, and a caller cannot
     * erase a decision by passing a shorter list.
     */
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

    /**
     * Removes exactly the resolved queue rows and records their decisions together.
     *
     * SQLite binds at most 999 host parameters per statement, so the deletion is split into
     * chunks of [MAX_BOUND_PARAMETERS] inside this one transaction: a large bulk confirmation
     * either succeeds as a whole or fails as a whole.
     */
    @Transaction
    suspend fun resolve(
        state: SyncRecordStateEntity,
        rowKeys: List<String>,
        decisions: List<SyncRecordEntryEntity>,
    ) {
        putState(state)
        rowKeys.chunked(MAX_BOUND_PARAMETERS).forEach { chunk ->
            deletePending(state.deviceUuid, chunk)
        }
        if (decisions.isNotEmpty()) putEntries(decisions)
    }

    companion object {
        /** Below SQLite's 999 bound-parameter ceiling, with headroom for the device filter. */
        const val MAX_BOUND_PARAMETERS: Int = 900
    }
}
