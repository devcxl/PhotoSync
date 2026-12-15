package cn.devcxl.photosync.data.sync

/**
 * In-memory [SyncRecordStore] for the pure-JVM tests of the decision layer and the
 * connection controller.
 *
 * It mirrors the Room store's observable contract: per-device views, no cross-device writes,
 * and queue removal limited to the instances it is handed. [unreadable], [loadFailure] and
 * [writeFailure] stand in for rows written by another version, an unreadable file and a
 * failed transaction.
 */
internal class InMemorySyncRecordStore : SyncRecordStore {

    val ledgers = mutableMapOf<String, SyncLedger>()
    var unreadable: SyncRecordsUnreadableReason? = null
    var loadFailure: Throwable? = null
    var writeFailure: Throwable? = null
    var loadCalls = 0
    var saveCalls = 0
    var resolveCalls = 0

    fun seed(ledger: SyncLedger) {
        ledgers[ledger.deviceKey] = ledger
    }

    fun ledger(deviceKey: String): SyncLedger? = ledgers[deviceKey]

    override suspend fun load(deviceKey: String): SyncRecordsLoad {
        loadCalls += 1
        loadFailure?.let { throw it }
        unreadable?.let { return SyncRecordsLoad.Unreadable(it) }
        val ledger = ledgers[deviceKey] ?: return SyncRecordsLoad.Missing
        return SyncRecordsLoad.Loaded(ledger)
    }

    override suspend fun save(ledger: SyncLedger) {
        saveCalls += 1
        writeFailure?.let { throw it }
        ledgers[ledger.deviceKey] = ledger
    }

    override suspend fun removeByHandle(deviceKey: String, handle: Int, storageKey: String): Int {
        writeFailure?.let { throw it }
        val ledger = ledgers[deviceKey] ?: return 0
        fun matches(descriptor: SyncObjectDescriptor): Boolean =
            descriptor.ptpHandle == handle && descriptor.storageKey == storageKey
        val entries = ledger.entries.filterNot { matches(it.key.descriptor) }
        val pending = ledger.pending.filterNot { matches(it.key.descriptor) }
        val removed = (ledger.entries.size - entries.size) + (ledger.pending.size - pending.size)
        if (removed > 0) {
            ledgers[deviceKey] = ledger.copy(entries = entries, pending = pending)
        }
        return removed
    }

    override suspend fun resolvePending(deviceKey: String, resolutions: List<SyncPendingResolution>) {
        resolveCalls += 1
        writeFailure?.let { throw it }
        val ledger = ledgers[deviceKey] ?: return
        val resolvedKeys = resolutions.map { it.entry.key }.toSet()
        val decisions = resolutions.map {
            SyncLedgerEntry(
                key = it.entry.key,
                kind = it.outcome,
                recordedAt = 1_000,
                source = "pending_decision",
            )
        }
        val addedKeys = decisions.map { it.key }.toSet()
        ledgers[deviceKey] = ledger.copy(
            entries = ledger.entries.filterNot { it.key in addedKeys } + decisions,
            pending = ledger.pending.filterNot { it.key in resolvedKeys },
        )
    }
}
