package cn.devcxl.photosync.ptp.camera

import cn.devcxl.photosync.data.sync.InMemorySyncRecordStore
import cn.devcxl.photosync.data.sync.SyncLedger
import cn.devcxl.photosync.data.sync.SyncLedgerEntry
import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncPendingEntry
import cn.devcxl.photosync.data.sync.SyncPendingReason
import cn.devcxl.photosync.data.sync.SyncRecordEntryKind
import cn.devcxl.photosync.data.sync.SyncRecordKey

/**
 * Shared scaffolding for the sync record book tests: one device, one in-memory store, and
 * camera objects the current stack can actually report.
 *
 * Every object defaults to weak evidence (name, size, timestamp) because that is what a
 * generic PTP camera exposes; tests opt into a verified identifier explicitly.
 */
abstract class SyncRecordBookFixtures {

    internal val deviceKey = "canon-eos-r5"
    internal val folder = "/store_00010001/DCIM/100CANON"
    internal val store = InMemorySyncRecordStore()

    internal fun book(now: Long = 1_000L) = SyncRecordBook(store, clock = { now })

    internal fun photo(
        name: String,
        size: Long = 1_000,
        modifiedAt: Long = 500,
        storage: String? = "store_00010001",
        strongId: String? = null,
    ) = SyncObjectDescriptor(
        storageKey = storage,
        strongId = strongId,
        folder = folder,
        fileName = name,
        sizeBytes = size,
        modifiedAtEpochSeconds = modifiedAt,
    )

    internal fun key(
        name: String,
        size: Long = 1_000,
        modifiedAt: Long = 500,
        storage: String? = "store_00010001",
        strongId: String? = null,
        occurrence: Int = 0,
    ) = SyncRecordKey(
        descriptor = photo(name, size, modifiedAt, storage, strongId),
        occurrenceIndex = occurrence,
    )

    internal fun entry(
        key: SyncRecordKey,
        kind: SyncRecordEntryKind = SyncRecordEntryKind.IMPORTED,
        stale: Boolean = false,
        source: String = "test",
    ) = SyncLedgerEntry(key = key, kind = kind, recordedAt = 10, source = source, stale = stale)

    internal fun queued(
        key: SyncRecordKey,
        reason: SyncPendingReason = SyncPendingReason.INSUFFICIENT_EVIDENCE,
    ) = SyncPendingEntry(key = key, reason = reason, queuedAt = 10)

    internal fun seed(
        entries: List<SyncLedgerEntry> = emptyList(),
        pending: List<SyncPendingEntry> = emptyList(),
        device: String = deviceKey,
    ) {
        store.seed(SyncLedger(deviceKey = device, entries = entries, pending = pending))
    }

    internal fun ledger(): SyncLedger? = store.ledger(deviceKey)

    internal fun enumerate(vararg objects: SyncObjectDescriptor, complete: Boolean = true) =
        CameraEnumeration(objects = objects.toList(), complete = complete)
}
