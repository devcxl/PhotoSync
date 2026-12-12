package cn.devcxl.photosync.ptp.camera

import cn.devcxl.photosync.data.sync.SyncLedgerEntry
import cn.devcxl.photosync.data.sync.SyncPendingEntry
import cn.devcxl.photosync.data.sync.SyncRecordKey

/**
 * Adds records without ever merging two instances.
 *
 * Entries are keyed by the full [SyncRecordKey] — descriptor *and* occurrence — so a later
 * decision about one object replaces that object's row and leaves a neighbour that happens to
 * share its name, size and timestamp alone. A queue row is identified the same way, which is
 * what keeps a re-scan from appending duplicates.
 */
internal fun mergeLedgerEntries(
    existing: List<SyncLedgerEntry>,
    added: List<SyncLedgerEntry>,
): List<SyncLedgerEntry> {
    if (added.isEmpty()) return existing
    val addedKeys = added.map { it.key }.toSet()
    return existing.filterNot { it.key in addedKeys } + added
}

internal fun mergeLedgerPending(
    existing: List<SyncPendingEntry>,
    added: List<SyncPendingEntry>,
): List<SyncPendingEntry> {
    if (added.isEmpty()) return existing
    val result = existing.toMutableList()
    added.forEach { entry ->
        if (result.none { it.key == entry.key }) {
            result += entry
        }
    }
    return result
}

/** The queue row already recorded for this exact instance, if any. */
internal fun List<SyncPendingEntry>.forKey(key: SyncRecordKey): SyncPendingEntry? =
    firstOrNull { it.key == key }
