package cn.devcxl.photosync.ptp.camera

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

import cn.devcxl.photosync.data.sync.LegacySyncRecord
import cn.devcxl.photosync.data.sync.PtpHandleIdentity
import cn.devcxl.photosync.data.sync.SyncIdentityEvidence
import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncLedger
import cn.devcxl.photosync.data.sync.SyncLedgerEntry
import cn.devcxl.photosync.data.sync.SyncPendingEntry
import cn.devcxl.photosync.data.sync.SyncPendingReason
import cn.devcxl.photosync.data.sync.SyncPendingResolution
import cn.devcxl.photosync.data.sync.SyncRecordEntryKind
import cn.devcxl.photosync.data.sync.SyncRecordStore
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.data.sync.SyncRecordsLoad
import cn.devcxl.photosync.data.sync.SyncRecordsUnreadableReason
import cn.devcxl.photosync.data.sync.ptpHandle
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink

/** What a connect discovered about a device's records, before any object is enumerated. */
internal data class SyncRecordsPrepared(
    val legacy: LegacySyncRecord,
    val queued: Int,
    val checkable: Boolean,
)

/**
 * Which decision rules a session uses.
 *
 * [CONFIRMATION] is the old/current path: weak objects become pending rows and the user
 * confirms them. [HANDLE_AUTOMATIC] is selected by a camera stack that reports real PTP
 * handles; it never reads or writes the pending queue and matches handles against the ledger
 * instead.
 */
internal enum class SyncImportMode {
    CONFIRMATION,
    HANDLE_AUTOMATIC,
}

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
     *   then queues every object (or, in [SyncImportMode.HANDLE_AUTOMATIC], does nothing) and
     *   nothing is read or written
     * @throws IllegalStateException (or the store's own failure) when the resulting rows
     *   could not be persisted
     */
    suspend fun reconcile(
        deviceKey: String,
        legacy: LegacySyncRecord,
        enumeration: CameraEnumeration,
        identityStable: Boolean = true,
        mode: SyncImportMode = SyncImportMode.CONFIRMATION,
    ): SyncReconcilePlan = mutex.withLock {
        val decisions = SyncRecordDecisions(now = clock())
        if (!identityStable) {
            // A shared device key would mix another unit's handles into this ledger. Keep the
            // legacy attribution (deviceKey and LegacySyncRecord) read-only and import nothing.
            val plan = if (mode == SyncImportMode.HANDLE_AUTOMATIC) {
                SyncReconcilePlan(legacy = legacy)
            } else {
                decisions.unstable(legacy, enumeration)
            }
            recordPlan(plan, enumeration)
            return@withLock plan
        }
        val load = loadRecords(deviceKey)
        val unreadable = load is SyncRecordsLoad.Unreadable
        val ledger = (load as? SyncRecordsLoad.Loaded)?.ledger ?: SyncLedger(deviceKey = deviceKey)
        val decision = if (mode == SyncImportMode.HANDLE_AUTOMATIC) {
            decisions.decideAutomatic(
                ledger = ledger,
                legacy = legacy,
                enumeration = enumeration,
                ledgerUnreadable = unreadable,
            )
        } else {
            decisions.decide(ledger, legacy, enumeration, ledgerUnreadable = unreadable)
        }
        if ((decision.ledger != ledger || decision.save) && !unreadable) {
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

    /**
     * Persists one weak event candidate for the user's later decision.
     *
     * This is deliberately not an import and not a strong match: path/name alone never
     * becomes identity evidence. An existing queue row for the same instance keeps its
     * original reason. An unreadable ledger refuses the write instead of creating a new one.
     */
    suspend fun queuePending(
        deviceKey: String,
        descriptor: SyncObjectDescriptor,
        reason: SyncPendingReason,
        identityStable: Boolean = true,
    ): SyncRecordKey? = mutex.withLock {
        if (!identityStable) return@withLock null
        val load = loadRecords(deviceKey)
        if (load !is SyncRecordsLoad.Loaded) return@withLock null
        val ledger = load.ledger
        val key = SyncRecordKey(descriptor)
        if (ledger.pending.any { it.key == key }) return@withLock key
        val pending = mergeLedgerPending(
            ledger.pending,
            listOf(SyncPendingEntry(key, reason, clock())),
        )
        store.save(ledger.copy(pending = pending))
        key
    }

    /**
     * Queues every visible JPEG as a user decision for the single-photo acceptance build.
     *
     * A first connect normally records the card as the baseline and decides nothing. The
     * acceptance build is explicitly user-driven, so the first visible JPEGs must be shown
     * even when no history ledger exists. Only JPEG metadata is queued; RAW/other objects are
     * never offered to this mode. The queue is idempotent and never imports or deletes.
     */
    suspend fun queueVisibleForManualDecision(
        deviceKey: String,
        enumeration: CameraEnumeration,
        identityStable: Boolean = true,
    ): List<SyncPendingEntry> = mutex.withLock {
        if (!identityStable) return@withLock emptyList()
        val load = loadRecords(deviceKey)
        if (load !is SyncRecordsLoad.Loaded) return@withLock emptyList()
        val visible = occurrenceKeys(enumeration.objects)
            .filter { CameraManualMode.isJpeg(it.descriptor.fileName) }
        if (visible.isEmpty()) return@withLock emptyList()
        val ledger = load.ledger
        val queuedKeys = ledger.pending.mapTo(mutableSetOf()) { it.key }
        val missing = visible.filterNot { it in queuedKeys }
        val pending = if (missing.isEmpty()) {
            ledger.pending
        } else {
            val merged = mergeLedgerPending(
                ledger.pending,
                missing.map { SyncPendingEntry(it, SyncPendingReason.INSUFFICIENT_EVIDENCE, clock()) },
            )
            store.save(ledger.copy(pending = merged))
            merged
        }
        val visibleSet = visible.toSet()
        pending.filter { it.key in visibleSet }
    }

    /**
     * Records objects the new stack imported in the current session.
     *
     * Called only after ingestion committed; an unreadable ledger refuses the write instead
     * of starting from an empty one. A weak entry still does not skip later sessions: the
     * evidence rules stay in [SyncRecordDecisions].
     *
     * @throws IllegalStateException (or the store's own failure) when the write did not land
     */
    suspend fun recordImported(
        deviceKey: String,
        keys: Collection<SyncRecordKey>,
        identityStable: Boolean = true,
        photoId: Long? = null,
    ): Boolean = mutex.withLock {
        if (keys.isEmpty() || !identityStable) return@withLock false
        val load = loadRecords(deviceKey)
        if (load !is SyncRecordsLoad.Loaded) return@withLock false
        val ledger = load.ledger
        val now = clock()
        val keySet = keys.toSet()
        val importedScopes = keySet.mapNotNull { key ->
            val handle = key.descriptor.ptpHandle ?: return@mapNotNull null
            normalizeStorageKey(key.descriptor.storageKey) to handle
        }.toSet()
        val entries = mergeLedgerEntries(
            ledger.entries.filterNot { entry ->
                val handle = entry.key.descriptor.ptpHandle ?: return@filterNot false
                val storage = normalizeStorageKey(entry.key.descriptor.storageKey)
                importedScopes.any { (targetStorage, targetHandle) ->
                    targetHandle == handle &&
                        (storage == null || targetStorage == null || storage == targetStorage)
                }
            },
            keySet.map {
                SyncLedgerEntry(
                    it,
                    SyncRecordEntryKind.IMPORTED,
                    now,
                    "incremental_import",
                    photoId = photoId,
                )
            },
        )
        // The import is a fact; any queue row for the same instance is answered.
        val pending = ledger.pending.filterNot { it.key in keySet }
        val updated = ledger.copy(entries = entries, pending = pending)
        if (updated == ledger) return@withLock true
        store.save(updated)
        true
    }

    /**
     * Finds the active imported record linked to exactly [photoId], or null when the link is
     * missing/ambiguous. Deletion uses this precise association so a reused handle/flipped
     * card/other device cannot authorize deleting an unrelated object.
     */
    suspend fun objectForPhoto(
        deviceKey: String,
        photoId: Long,
        identityStable: Boolean = true,
    ): SyncObjectDescriptor? = mutex.withLock {
        if (!identityStable || photoId <= 0L) return@withLock null
        val load = loadRecords(deviceKey)
        if (load !is SyncRecordsLoad.Loaded) return@withLock null
        val matches = load.ledger.activeEntries()
            .filter { it.photoId == photoId }
            .map { it.key.descriptor }
            .distinct()
        matches.singleOrNull()
    }

    /**
     * Finds the active recorded object for one storage+handle, or null when it cannot be
     * proven. A persisted descriptor is required: callers use its folder/name/size/format/
     * mtime to verify the camera still exposes the same object before deleting it. More than
     * one active entry for the storage+handle is ambiguous and refused.
     */
    suspend fun objectForHandle(
        deviceKey: String,
        handle: Int,
        storageKey: String,
        identityStable: Boolean = true,
    ): SyncObjectDescriptor? = mutex.withLock {
        if (!identityStable || PtpHandleIdentity.isReserved(handle) || storageKey.isBlank()) {
            return@withLock null
        }
        val load = loadRecords(deviceKey)
        if (load !is SyncRecordsLoad.Loaded) return@withLock null
        val targetStorage = normalizeStorageKey(storageKey)
        val matches = load.ledger.activeEntries()
            .map { it.key.descriptor }
            .filter {
                it.ptpHandle == handle &&
                    normalizeStorageKey(it.storageKey) == targetStorage
            }
            .distinct()
        matches.singleOrNull()
    }

    /**
     * Removes every ledger/queue row for one storage+handle after the camera confirmed
     * deletion. Serialized with reconciliation so a concurrent save cannot resurrect it, and
     * scoped to the storage so another card's row using the same handle stays intact.
     */
    suspend fun removeDeletedHandle(
        deviceKey: String,
        handle: Int,
        storageKey: String,
        identityStable: Boolean = true,
    ): Boolean = mutex.withLock {
        if (!identityStable || PtpHandleIdentity.isReserved(handle) || storageKey.isBlank()) {
            return@withLock false
        }
        store.removeByHandle(deviceKey, handle, storageKey) > 0
    }

    private fun normalizeStorageKey(storageKey: String?): String? {
        val value = storageKey?.takeIf { it.isNotBlank() } ?: return null
        return if (value.startsWith('/')) value else "/$value"
    }

    private fun confirmationAllowed(
        resolution: SyncPendingResolution,
        snapshotKeys: Set<SyncRecordKey>?,
    ): Boolean {
        val evidence = resolution.entry.key.descriptor.evidence
        if (evidence == SyncIdentityEvidence.STRONG || evidence == SyncIdentityEvidence.HANDLE) {
            return true
        }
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
