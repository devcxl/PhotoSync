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
