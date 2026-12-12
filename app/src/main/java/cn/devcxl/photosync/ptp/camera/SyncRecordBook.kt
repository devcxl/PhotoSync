package cn.devcxl.photosync.ptp.camera

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

import cn.devcxl.photosync.data.sync.LegacySyncRecord
import cn.devcxl.photosync.data.sync.SyncIdentityEvidence
import cn.devcxl.photosync.data.sync.SyncLedger
import cn.devcxl.photosync.data.sync.SyncPendingEntry
import cn.devcxl.photosync.data.sync.SyncPendingResolution
import cn.devcxl.photosync.data.sync.SyncRecordStore
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.data.sync.SyncRecordsLoad
import cn.devcxl.photosync.data.sync.SyncRecordsUnreadableReason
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
 * Failure rules:
 * - a read that throws degrades to "unreadable": every visible object is queued and nothing
 *   is written or downloaded, so a broken database can never turn into a skip;
 * - a write that fails is thrown to the caller instead of being swallowed, because a queue
 *   that silently did not persist would be confirmed again against the wrong state;
 * - cancellation is never converted into a degraded result.
 *
 * This class never downloads, never deletes a camera original and never opens a dialog; the
 * session acts on [SyncReconcilePlan] and the batch-confirmation UI decides queue entries.
 */
internal class SyncRecordBook(
    private val store: SyncRecordStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val diagnosticSink: PtpDiagnosticSink = PtpDiagnosticSink.NoOp,
) {
    private val mutex = Mutex()

    /**
     * Loads the records and classifies the legacy snapshot before the first reconciliation.
     *
     * Called only on the path that can actually enumerate objects, so the old stack pays
     * nothing for it. It writes nothing and never throws for an unreadable store.
     *
     * @param deviceKey the legacy device identity (the `SyncDevice` key)
     * @param legacy the already-classified, read-only view of the legacy row
     * @param identityStable false when the device key is shared by units of one model; the
     *   records are then neither read nor written
     */
    suspend fun prepare(
        deviceKey: String,
        legacy: LegacySyncRecord,
        identityStable: Boolean = true,
    ): SyncRecordsPrepared = mutex.withLock {
        if (!identityStable) {
            // A shared key would mix another camera's records in; report "not checkable"
            // without reading anything.
            val prepared = SyncRecordsPrepared(legacy, queued = 0, checkable = false)
            recordPrepared(prepared)
            return@withLock prepared
        }
        val load = loadRecords(deviceKey)
        val prepared = SyncRecordsPrepared(
            legacy = legacy,
            queued = (load as? SyncRecordsLoad.Loaded)?.ledger?.pending?.size ?: 0,
            checkable = load !is SyncRecordsLoad.Unreadable,
        )
        recordPrepared(prepared)
        prepared
    }

    private fun recordPrepared(prepared: SyncRecordsPrepared) {
        diagnosticSink.record(
            tag = "sync",
            event = "records_prepared",
            fields = linkedMapOf(
                "legacy" to prepared.legacy.javaClass.simpleName,
                "queued" to prepared.queued,
                "checkable" to prepared.checkable,
            ),
        )
    }

    /**
     * Reconciles one enumeration against the records and the legacy record snapshot.
     *
     * @param identityStable false when the device key does not identify one camera; the plan
     *   then queues every object and nothing is read or written
     * @throws IllegalStateException (or the store's own failure) when the resulting rows
     *   could not be persisted
     */
    suspend fun reconcile(
        deviceKey: String,
        legacy: LegacySyncRecord,
        enumeration: CameraEnumeration,
        identityStable: Boolean = true,
    ): SyncReconcilePlan = mutex.withLock {
        val decisions = SyncRecordDecisions(now = clock())
        if (!identityStable) {
            val plan = decisions.unstable(legacy, enumeration)
            recordPlan(plan, enumeration)
            return@withLock plan
        }
        val load = loadRecords(deviceKey)
        val unreadable = load is SyncRecordsLoad.Unreadable
        val ledger = (load as? SyncRecordsLoad.Loaded)?.ledger ?: SyncLedger(deviceKey = deviceKey)
        val decision = decisions.decide(ledger, legacy, enumeration, ledgerUnreadable = unreadable)
        if (decision.ledger != ledger && !unreadable) {
            store.save(decision.ledger)
        }
        recordPlan(decision.plan, enumeration)
        decision.plan
    }

    /**
     * Records the user's outcomes for specific queued instances and removes exactly those
     * rows.
     *
     * A weak instance is only accepted while [snapshot] still shows that exact instance (the
     * same enumeration the user was looking at); a strong identifier accepts on its own. A
     * resolution that cannot be tied to a proven object changes nothing — the row stays
     * queued, so a stale confirmation can never clear a different object.
     *
     * @return the keys that were actually resolved; only those rows left the queue
     * @throws IllegalStateException (or the store's own failure) when the decisions could not
     *   be persisted
     */
    suspend fun resolvePending(
        deviceKey: String,
        resolutions: List<SyncPendingResolution>,
        snapshot: CameraEnumeration?,
        identityStable: Boolean = true,
    ): List<SyncRecordKey> = mutex.withLock {
        if (resolutions.isEmpty() || !identityStable) return@withLock emptyList()
        val load = loadRecords(deviceKey)
        if (load !is SyncRecordsLoad.Loaded) return@withLock emptyList()
        val queued = load.ledger.pending
        val snapshotKeys = snapshot?.let { occurrenceKeys(it.objects) }?.toSet()
        val applicable = resolutions.filter { resolution ->
            queued.any { it.key == resolution.entry.key } &&
                confirmationAllowed(resolution, snapshotKeys)
        }
        if (applicable.isEmpty()) return@withLock emptyList()
        store.resolvePending(deviceKey, applicable)
        applicable.map { it.entry.key }
    }

    /**
     * The queue currently persisted for [deviceKey], or an empty list when it cannot be read.
     *
     * Read-only: the pending queue is the UI's source of truth across sessions, and listing it
     * never decides anything.
     */
    suspend fun pendingEntries(
        deviceKey: String,
        identityStable: Boolean = true,
    ): List<SyncPendingEntry> = mutex.withLock {
        if (!identityStable) return@withLock emptyList()
        val load = loadRecords(deviceKey)
        (load as? SyncRecordsLoad.Loaded)?.ledger?.pending.orEmpty()
    }

    private fun confirmationAllowed(
        resolution: SyncPendingResolution,
        snapshotKeys: Set<SyncRecordKey>?,
    ): Boolean {
        if (resolution.entry.key.descriptor.evidence == SyncIdentityEvidence.STRONG) return true
        return snapshotKeys?.contains(resolution.entry.key) == true
    }

    private suspend fun loadRecords(deviceKey: String): SyncRecordsLoad = try {
        store.load(deviceKey)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.w(e, "Reading sync records failed; degrading to asking")
        SyncRecordsLoad.Unreadable(SyncRecordsUnreadableReason.CORRUPT_ROW)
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
