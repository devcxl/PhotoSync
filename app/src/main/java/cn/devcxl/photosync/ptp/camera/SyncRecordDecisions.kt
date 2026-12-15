package cn.devcxl.photosync.ptp.camera

import timber.log.Timber

import cn.devcxl.photosync.data.sync.LegacySyncRecord
import cn.devcxl.photosync.data.sync.SyncIdentityEvidence
import cn.devcxl.photosync.data.sync.SyncLedger
import cn.devcxl.photosync.data.sync.SyncLedgerEntry
import cn.devcxl.photosync.data.sync.SyncPendingEntry
import cn.devcxl.photosync.data.sync.SyncPendingReason
import cn.devcxl.photosync.data.sync.SyncRecordEntryKind
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.data.sync.ptpHandle

/** One reconciliation outcome: what to do now, and the record view that reflects it. */
internal data class RecordDecision(
    val plan: SyncReconcilePlan,
    val ledger: SyncLedger,
    /** Force a write even when [ledger] equals the previous one (empty first baseline). */
    val save: Boolean = false,
)

/**
 * The decision half of the sync record book: ledger plus legacy state plus what the camera
 * shows in, a [SyncReconcilePlan] and the next ledger out.
 *
 * Only a verified identifier decides an object automatically. Everything else is queued:
 * the migration spec forbids using `folder + name + size + mtime` to skip a download, even
 * for a tuple this stack recorded itself, because a reused file name would silently drop a
 * photo. Weak objects therefore never appear in [SyncReconcilePlan.alreadyKnown] or
 * [SyncReconcilePlan.newObjects]; they ask.
 *
 * Nothing here touches the database, the camera or the legacy row.
 */
internal class SyncRecordDecisions(private val now: Long) {

    /**
     * The device key does not identify one camera, so its records cannot be shared and no
     * object may be decided automatically — not even one with a strong identifier.
     */
    fun unstable(legacy: LegacySyncRecord, enumeration: CameraEnumeration): SyncReconcilePlan {
        val pending = occurrenceKeys(enumeration.objects).map {
            SyncPendingEntry(it, SyncPendingReason.DEVICE_IDENTITY_UNSTABLE, now)
        }
        return SyncReconcilePlan(pending = pending, legacy = legacy)
    }

    /** Delegates the real-handle rules to [HandleAutoSyncDecisions]. */
    fun decideAutomatic(
        ledger: SyncLedger,
        legacy: LegacySyncRecord,
        enumeration: CameraEnumeration,
        ledgerUnreadable: Boolean,
    ): RecordDecision = HandleAutoSyncDecisions(now).decide(
        ledger = ledger,
        legacy = legacy,
        enumeration = enumeration,
        ledgerUnreadable = ledgerUnreadable,
    )

    fun decide(
        ledger: SyncLedger,
        legacy: LegacySyncRecord,
        enumeration: CameraEnumeration,
        ledgerUnreadable: Boolean,
    ): RecordDecision = when {
        !enumeration.complete ->
            partial(ledger, legacy, enumeration, ledgerUnreadable)
        ledgerUnreadable -> degrade(ledger, legacy, enumeration)
        enumeration.objects.isEmpty() -> RecordDecision(SyncReconcilePlan(legacy = legacy), ledger)
        ledger.activeEntries().isEmpty() && ledger.pending.isEmpty() && legacy == LegacySyncRecord.NoRecord ->
            baseline(ledger, legacy, enumeration)
        ledger.activeEntries().isEmpty() ->
            queueForConfirmation(ledger, legacy, enumeration, reasonFor(legacy))
        else -> reconcileRecorded(ledger, legacy, enumeration)
    }

    /**
     * A partial listing may only confirm what it saw; it never becomes a baseline, never
     * clears/extends pending, and never creates a download candidate.
     */
    private fun partial(
        ledger: SyncLedger,
        legacy: LegacySyncRecord,
        enumeration: CameraEnumeration,
        ledgerUnreadable: Boolean,
    ): RecordDecision {
        if (ledgerUnreadable) {
            return RecordDecision(
                plan = SyncReconcilePlan(legacy = legacy, ledgerUnreadable = true),
                ledger = ledger,
            )
        }
        val active = ledger.activeEntries()
        val alreadyKnown = occurrenceKeys(enumeration.objects).filter { key ->
            when (key.descriptor.evidence) {
                SyncIdentityEvidence.STRONG ->
                    active.any { strongMatches(it.key.descriptor, key.descriptor) }
                SyncIdentityEvidence.HANDLE ->
                    active.any { handleMatches(it.key.descriptor, key.descriptor) }
                else -> false
            }
        }
        return RecordDecision(
            plan = SyncReconcilePlan(alreadyKnown = alreadyKnown, legacy = legacy),
            ledger = ledger,
        )
    }

    /**
     * The records themselves cannot be read, so nothing can be confirmed. Every visible
     * object is asked about rather than baselined: a fresh baseline could silently swallow
     * photos the previous records already accounted for. The unreadable rows are left
     * untouched by the caller.
     */
    private fun degrade(
        ledger: SyncLedger,
        legacy: LegacySyncRecord,
        enumeration: CameraEnumeration,
    ): RecordDecision {
        val pending = occurrenceKeys(enumeration.objects).map {
            SyncPendingEntry(it, SyncPendingReason.LEDGER_UNREADABLE, now)
        }
        return RecordDecision(
            plan = SyncReconcilePlan(pending = pending, legacy = legacy, ledgerUnreadable = true),
            ledger = ledger.copy(entries = emptyList(), pending = pending),
        )
    }

    /**
     * First connect on a device with no record: the card is what "already on it" means from
     * now on. A partial enumeration is deliberately not stored — it would make the unread
     * storage's photos look new on every later connect.
     *
     * The recorded keys still carry only weak evidence on a generic camera, so later scans
     * ask about them rather than skipping; a stable identifier turns them into automatic ones.
     */
    private fun baseline(
        ledger: SyncLedger,
        legacy: LegacySyncRecord,
        enumeration: CameraEnumeration,
    ): RecordDecision {
        val keys = occurrenceKeys(enumeration.objects)
        val entries = if (enumeration.complete) {
            mergeLedgerEntries(
                ledger.entries,
                keys.map { SyncLedgerEntry(it, SyncRecordEntryKind.BASELINE, now, "card_baseline") },
            )
        } else {
            ledger.entries
        }
        return RecordDecision(
            plan = SyncReconcilePlan(baseline = keys, legacy = legacy),
            ledger = ledger.copy(entries = entries, baselineEstablished = true),
        )
    }

    /** A legacy record exists but cannot be trusted: ask about everything, download nothing. */
    private fun queueForConfirmation(
        ledger: SyncLedger,
        legacy: LegacySyncRecord,
        enumeration: CameraEnumeration,
        reason: SyncPendingReason,
    ): RecordDecision {
        val keys = occurrenceKeys(enumeration.objects)
        val pending = keys.map { key ->
            ledger.pending.forKey(key) ?: SyncPendingEntry(key, reason, now)
        }
        return RecordDecision(
            plan = SyncReconcilePlan(pending = pending, legacy = legacy),
            ledger = ledger.copy(pending = mergeLedgerPending(ledger.pending, pending)),
        )
    }

    /** The records already know this device, so match what is visible against them. */
    private fun reconcileRecorded(
        ledger: SyncLedger,
        legacy: LegacySyncRecord,
        enumeration: CameraEnumeration,
    ): RecordDecision {
        val keys = occurrenceKeys(enumeration.objects)
        val active = ledger.activeEntries()
        val replacedStorages = replacedStorages(active, keys, enumeration.complete)
        val entries = if (replacedStorages.isEmpty()) {
            ledger.entries
        } else {
            ledger.entries.map { entry ->
                if (!entry.stale && entry.key.descriptor.storageKey in replacedStorages) {
                    entry.copy(stale = true)
                } else {
                    entry
                }
            }
        }
        if (replacedStorages.isNotEmpty()) {
            Timber.i(
                "Sync records no longer match storage(s) %s (%d recorded, %d visible); asking again",
                replacedStorages.joinToString(",") { it ?: "unnamed" },
                active.size,
                keys.size,
            )
        }
        val decided = matchVisible(ledger, keys, active, replacedStorages)
        return RecordDecision(
            plan = SyncReconcilePlan(
                alreadyKnown = decided.alreadyKnown,
                pending = decided.pending,
                newObjects = decided.newObjects,
                legacy = legacy,
                scopeChanged = replacedStorages.isNotEmpty(),
            ),
            ledger = ledger.copy(
                entries = entries,
                pending = mergeLedgerPending(ledger.pending, decided.pending),
            ),
        )
    }

    private data class Decided(
        val alreadyKnown: List<SyncRecordKey> = emptyList(),
        val pending: List<SyncPendingEntry> = emptyList(),
        val newObjects: List<SyncRecordKey> = emptyList(),
    )

    private fun matchVisible(
        ledger: SyncLedger,
        keys: List<SyncRecordKey>,
        active: List<SyncLedgerEntry>,
        replacedStorages: Set<String?>,
    ): Decided {
        val conflictingHandles = CameraHandlePolicy.conflictingHandles(keys)
        val alreadyKnown = mutableListOf<SyncRecordKey>()
        val pending = mutableListOf<SyncPendingEntry>()
        val newObjects = mutableListOf<SyncRecordKey>()
        for (key in keys) {
            val queued = ledger.pending.forKey(key)
            if (queued != null) {
                // An unresolved object stays unresolved and keeps its original reason.
                pending += queued
                continue
            }
            if (key.descriptor.storageKey in replacedStorages) {
                pending += SyncPendingEntry(key, SyncPendingReason.SCOPE_CHANGED, now)
                continue
            }
            when (key.descriptor.evidence) {
                SyncIdentityEvidence.STRONG -> {
                    val known = active.any { strongMatches(it.key.descriptor, key.descriptor) }
                    when {
                        known -> alreadyKnown += key
                        hasWeakPredecessor(active, key) ->
                            pending += SyncPendingEntry(key, SyncPendingReason.INSUFFICIENT_EVIDENCE, now)
                        else -> newObjects += key
                    }
                }
                SyncIdentityEvidence.HANDLE -> {
                    val handle = key.descriptor.ptpHandle
                    when {
                        !CameraHandlePolicy.isUsable(handle) ||
                            handle in conflictingHandles ->
                            pending += SyncPendingEntry(
                                key,
                                SyncPendingReason.INSUFFICIENT_EVIDENCE,
                                now,
                            )
                        active.any { handleMatches(it.key.descriptor, key.descriptor) } ->
                            alreadyKnown += key
                        else -> newObjects += key
                    }
                }
                SyncIdentityEvidence.WEAK,
                SyncIdentityEvidence.PARTIAL,
                -> pending += SyncPendingEntry(key, SyncPendingReason.INSUFFICIENT_EVIDENCE, now)
            }
        }
        return Decided(alreadyKnown = alreadyKnown, pending = pending, newObjects = newObjects)
    }

    /**
     * A record only ever held the weak tuple for an object that now exposes an identifier.
     * Matching the tuple is not proof, but treating it as new could download a photo the user
     * already has, so it asks.
     */
    private fun hasWeakPredecessor(active: List<SyncLedgerEntry>, key: SyncRecordKey): Boolean =
        active.any { weakTupleMatchesIgnoringStrongId(it.key.descriptor, key.descriptor) }

    /**
     * Storages whose recorded objects are entirely absent from a *complete* enumeration.
     *
     * Per storage, not per device: one card removed while another storage still answers must
     * not invalidate the record of the storage that is still there. Without a card
     * fingerprint this cannot distinguish "another card" from "every recorded photo was
     * deleted", so it asks instead of guessing.
     */
    private fun replacedStorages(
        active: List<SyncLedgerEntry>,
        keys: List<SyncRecordKey>,
        complete: Boolean,
    ): Set<String?> {
        if (!complete || active.isEmpty()) return emptySet()
        val visibleByStorage = keys.groupBy { it.descriptor.storageKey }
        return active
            .groupBy { it.key.descriptor.storageKey }
            .mapNotNull { (storage, recorded) ->
                val visible = visibleByStorage[storage].orEmpty()
                val anyOverlap = recorded.any { entry ->
                    visible.any { couldBeTheSameObject(entry.key.descriptor, it.descriptor) }
                }
                if (anyOverlap) null else storage
            }
            .toSet()
    }

    private fun reasonFor(legacy: LegacySyncRecord): SyncPendingReason = when (legacy) {
        LegacySyncRecord.Empty -> SyncPendingReason.LEGACY_RECORD_EMPTY
        is LegacySyncRecord.Corrupt -> SyncPendingReason.LEGACY_RECORD_CORRUPT
        is LegacySyncRecord.Present -> SyncPendingReason.LEGACY_RECORD_PRESENT
        LegacySyncRecord.NoRecord -> SyncPendingReason.QUEUE_REMAINS
    }
}
