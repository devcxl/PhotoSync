package cn.devcxl.photosync.ptp.camera

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

import cn.devcxl.photosync.data.sync.LegacySyncRecord
import cn.devcxl.photosync.data.sync.SyncLedger
import cn.devcxl.photosync.data.sync.SyncPendingResolution
import cn.devcxl.photosync.data.sync.SyncRecordStore
import cn.devcxl.photosync.data.sync.SyncRecordsLoad
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink

/** What a connect discovered about a device's records, before any object is enumerated. */
internal data class SyncRecordsPrepared(
    val legacy: LegacySyncRecord,
    val queued: Int,
    val checkable: Boolean,
)

/**
 * Reads and writes the new stack's bookkeeping for one device.
 *
 * The legacy `SyncDevice` row is read, never written: its handles address old-stack objects
 * and cannot be translated. Three legacy states are kept apart, because they lead to
 * different safe answers:
 * - no record: a first connect, so the card becomes the baseline and nothing is downloaded;
 * - empty or corrupt record: the device did sync, so nothing may be trusted and the whole
 *   visible set waits for the user instead of re-downloading the card;
 * - a well-formed record: the same, because a handle still proves nothing about which
 *   object it named.
 *
 * After the first connect, visible objects are matched against the records by verified
 * identifier only; weak objects ask. A storage whose recorded content vanished from a
 * complete enumeration is treated as another card — its records go stale and its visible
 * objects are asked about again. Partial enumerations only ever add.
 *
 * This class never downloads, never deletes a camera original and never opens a dialog; the
 * session acts on [SyncReconcilePlan] and the batch-confirmation UI decides queue entries.
 * Unreadable or newer-format rows are never overwritten: the plan degrades to asking and the
 * rows stay on disk for inspection or a later repair.
 */
internal class SyncRecordBook(
    private val store: SyncRecordStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val diagnosticSink: PtpDiagnosticSink = PtpDiagnosticSink.NoOp,
) {
    private val mutex = Mutex()

    /**
     * Loads the records and classifies the legacy snapshot at connect time.
     *
     * Production calls this on every successful connect, so the first reconcile after an
     * upgrade already knows what the old stack left behind and whether its own rows are
     * readable. It writes nothing.
     *
     * @param deviceKey the legacy device identity (the `SyncDevice` key)
     * @param legacy the already-classified, read-only view of the legacy row
     */
    suspend fun prepare(deviceKey: String, legacy: LegacySyncRecord): SyncRecordsPrepared =
        mutex.withLock {
            val load = store.load(deviceKey)
            val prepared = SyncRecordsPrepared(
                legacy = legacy,
                queued = (load as? SyncRecordsLoad.Loaded)?.ledger?.pending?.size ?: 0,
                checkable = load !is SyncRecordsLoad.Unreadable,
            )
            diagnosticSink.record(
                tag = "sync",
                event = "records_prepared",
                fields = linkedMapOf(
                    "legacy" to legacy.javaClass.simpleName,
                    "queued" to prepared.queued,
                    "checkable" to prepared.checkable,
                ),
            )
            prepared
        }

    /** Reconciles one enumeration against the records and the legacy record snapshot. */
    suspend fun reconcile(
        deviceKey: String,
        legacy: LegacySyncRecord,
        enumeration: CameraEnumeration,
    ): SyncReconcilePlan = mutex.withLock {
        val load = store.load(deviceKey)
        val unreadable = load is SyncRecordsLoad.Unreadable
        val ledger = (load as? SyncRecordsLoad.Loaded)?.ledger ?: SyncLedger(deviceKey = deviceKey)
        val decision = SyncRecordDecisions(now = clock())
            .decide(ledger, legacy, enumeration, ledgerUnreadable = unreadable)
        if (decision.ledger != ledger && !unreadable) {
            save(decision.ledger)
        }
        recordPlan(decision.plan, enumeration)
        decision.plan
    }

    /**
     * Records the user's outcomes for specific queued instances and removes exactly those
     * rows. Returns how many queue entries were resolved.
     */
    suspend fun resolvePending(
        deviceKey: String,
        resolutions: List<SyncPendingResolution>,
    ): Int = mutex.withLock {
        if (resolutions.isEmpty()) return@withLock 0
        val load = store.load(deviceKey)
        if (load !is SyncRecordsLoad.Loaded) return@withLock 0
        val queued = load.ledger.pending
        val applicable = resolutions.filter { resolution -> queued.any { it.key == resolution.entry.key } }
        if (applicable.isEmpty()) return@withLock 0
        try {
            store.resolvePending(deviceKey, applicable)
        } catch (e: Exception) {
            Timber.w(e, "Failed to record %d pending decisions", applicable.size)
            return@withLock 0
        }
        applicable.size
    }

    private suspend fun save(ledger: SyncLedger) {
        try {
            store.save(ledger)
        } catch (e: Exception) {
            // The plan is still valid; only its persistence is lost, so the next connect asks
            // again instead of skipping anything.
            Timber.w(e, "Failed to persist sync records for a device")
        }
    }

    private fun recordPlan(plan: SyncReconcilePlan, enumeration: CameraEnumeration) {
        diagnosticSink.record(
            tag = "sync",
            event = "records_reconcile",
            fields = linkedMapOf(
                "legacy" to plan.legacy.javaClass.simpleName,
                "visible" to enumeration.objects.size,
                "complete" to enumeration.complete,
                "baseline" to plan.baseline.size,
                "known" to plan.alreadyKnown.size,
                "pending" to plan.pending.size,
                "new" to plan.newObjects.size,
                "scope_changed" to plan.scopeChanged,
                "ledger_unreadable" to plan.ledgerUnreadable,
            ),
        )
    }
}
