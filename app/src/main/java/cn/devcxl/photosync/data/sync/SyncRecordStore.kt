package cn.devcxl.photosync.data.sync

/** Why the new records for one device cannot be trusted. */
internal enum class SyncRecordsUnreadableReason {
    /** Rows were written for another row-semantics version; never rewritten in place. */
    UNSUPPORTED_FORMAT,

    /** The header or one row does not parse; the rows are left untouched for inspection. */
    CORRUPT_ROW,
}

/** What one read of the new records found. */
internal sealed interface SyncRecordsLoad {
    /** No rows for this device yet; not the same thing as an empty record. */
    data object Missing : SyncRecordsLoad

    data class Loaded(val ledger: SyncLedger) : SyncRecordsLoad

    /** Rows exist but cannot be trusted; the caller must degrade, never silently reset. */
    data class Unreadable(val reason: SyncRecordsUnreadableReason) : SyncRecordsLoad
}

/** A decision the user (or ingestion) made about one queued instance. */
internal data class SyncPendingResolution(
    val entry: SyncPendingEntry,
    val outcome: SyncRecordEntryKind,
)

/**
 * Persistence seam for the new stack's records.
 *
 * The store is transactional and per device. It never deletes entries, and only
 * [resolvePending] removes queue rows — and only the rows it is handed, so deciding one
 * object cannot clear another one that happens to share its name, size and timestamp.
 */
internal interface SyncRecordStore {
    suspend fun load(deviceKey: String): SyncRecordsLoad

    /** Writes the whole view for [SyncLedger.deviceKey]; rows of other devices are untouched. */
    suspend fun save(ledger: SyncLedger)

    /** Removes exactly these queued instances and records their outcomes in one transaction. */
    suspend fun resolvePending(deviceKey: String, resolutions: List<SyncPendingResolution>)
}
