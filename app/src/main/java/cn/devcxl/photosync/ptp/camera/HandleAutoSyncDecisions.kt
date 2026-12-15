package cn.devcxl.photosync.ptp.camera

import cn.devcxl.photosync.data.sync.LegacySyncRecord
import cn.devcxl.photosync.data.sync.PtpHandleIdentity
import cn.devcxl.photosync.data.sync.SyncLedger
import cn.devcxl.photosync.data.sync.SyncLedgerEntry
import cn.devcxl.photosync.data.sync.SyncRecordEntryKind
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.data.sync.ptpHandle

/**
 * Decision rules for real-handle automatic sync.
 *
 * The persistent side is used for a stable device only. It records an explicit baseline even
 * when the first complete card is empty, so a later first photo is new rather than becoming
 * the baseline. Partial scans never migrate, clear pending, save a baseline or produce a
 * download candidate. Handles that are reserved/placeholder values or appear on more than one
 * object inside the same storage scope are not decisions.
 *
 * A canonical handle descriptor carries `(storageKey, handle)`, so two cards exposing the same
 * numeric handle are distinct objects. Legacy ledger rows that only carry a handle (no storage
 * scope) remain readable as a compatible fallback.
 */
internal class HandleAutoSyncDecisions(private val now: Long) {

    private data class ScopeReplacement(
        val all: Boolean,
        val storages: Set<String>,
    )

    fun decide(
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
        if (!enumeration.complete) {
            // No migration, no pending clear, no baseline write and no download candidate.
            return RecordDecision(SyncReconcilePlan(legacy = legacy), ledger)
        }
        // The confirmation queue is not part of this mode. Only a complete scan may clear it;
        // a partial scan above returns before this point.
        val readable = ledger.copy(pending = emptyList())
        val keys = occurrenceKeys(enumeration.objects)
        val usable = keys.filter { CameraHandlePolicy.isUsable(it.descriptor.ptpHandle) }
        val conflicts = CameraHandlePolicy.conflictingScopes(usable)
        val candidates = usable.filter { CameraHandlePolicy.scopeOf(it) !in conflicts }
        val visibleByHandle = candidates.groupBy(
            { requireNotNull(it.descriptor.ptpHandle) },
            { it },
        )
        val migrated = migrateLegacyHandles(readable, legacy, visibleByHandle)
        val active = migrated.activeEntries()
        val recordedScopesByHandle = active.mapNotNull { entry ->
            val descriptor = entry.key.descriptor
            val handle = descriptor.ptpHandle?.takeIf(CameraHandlePolicy::isUsable)
                ?: return@mapNotNull null
            handle to descriptor.storageKey
        }.groupBy({ it.first }, { it.second })

        if (usable.isEmpty()) {
            // A complete scan with no usable handle is not evidence that the card changed.
            // Keep every existing baseline row; this is what makes empty -> original card
            // reinsertion a zero-download path. A truly empty first scan still records the
            // explicit empty baseline.
            val updated = if (enumeration.objects.isEmpty()) {
                migrated.copy(baselineEstablished = true)
            } else {
                migrated
            }
            return RecordDecision(
                plan = SyncReconcilePlan(legacy = legacy),
                ledger = updated,
                save = updated != ledger,
            )
        }
        if (!migrated.baselineEstablished && recordedScopesByHandle.isEmpty()) {
            // First complete scan, including an empty-but-usable-less/conflict-only one:
            // record every usable handle as the baseline. Conflicting handles are included
            // so that a later unique appearance never turns into a download.
            val source = baselineSource(legacy)
            return RecordDecision(
                plan = SyncReconcilePlan(baseline = usable, legacy = legacy),
                ledger = migrated.copy(
                    entries = baselineEntries(migrated.entries, usable, source),
                    baselineEstablished = true,
                ),
                save = true,
            )
        }
        val replacement = replacedHandleScopes(active, usable)
        val entries = migrated.entries.map { entry ->
            val descriptor = entry.key.descriptor
            val handle = descriptor.ptpHandle?.takeIf(CameraHandlePolicy::isUsable)
            val inReplacedScope = handle != null &&
                (replacement.all ||
                    (descriptor.storageKey != null && descriptor.storageKey in replacement.storages))
            if (!entry.stale && inReplacedScope) {
                entry.copy(stale = true)
            } else {
                entry
            }
        }
        val alreadyKnown = mutableListOf<SyncRecordKey>()
        val newObjects = mutableListOf<SyncRecordKey>()
        val baseline = mutableListOf<SyncRecordKey>()
        for (key in usable) {
            val descriptor = key.descriptor
            val scope = CameraHandlePolicy.scopeOf(key)
            val inReplacedScope = replacement.all ||
                (descriptor.storageKey != null && descriptor.storageKey in replacement.storages)
            val known = isHandleRecorded(recordedScopesByHandle, descriptor)
            when {
                // A storage whose recorded handles all vanished is another card: baseline
                // what is visible instead of downloading the whole card again.
                inReplacedScope -> baseline += key
                scope in conflicts -> {
                    // Never download an ambiguous handle. If it is already recorded it is
                    // known; if it is new it becomes a baseline entry so a later unique
                    // appearance cannot turn into a download either.
                    if (known) alreadyKnown += key else baseline += key
                }
                known -> alreadyKnown += key
                else -> newObjects += key
            }
        }
        return RecordDecision(
            plan = SyncReconcilePlan(
                baseline = baseline,
                alreadyKnown = alreadyKnown,
                newObjects = newObjects,
                legacy = legacy,
                scopeChanged = replacement.all || replacement.storages.isNotEmpty(),
            ),
            ledger = migrated.copy(
                entries = baselineEntries(entries, baseline, "handle_baseline"),
                baselineEstablished = true,
            ),
        )
    }

    private fun isHandleRecorded(
        recordedScopesByHandle: Map<Int, List<String?>>,
        descriptor: cn.devcxl.photosync.data.sync.SyncObjectDescriptor,
    ): Boolean {
        val handle = descriptor.ptpHandle?.takeIf(CameraHandlePolicy::isUsable) ?: return false
        val recordedScopes = recordedScopesByHandle[handle] ?: return false
        return recordedScopes.any { recordedStorage ->
            scopesCompatible(recordedStorage, descriptor.storageKey)
        }
    }

    private fun scopesCompatible(recordedStorage: String?, visibleStorage: String?): Boolean =
        // A legacy handle-only row has no storage scope; keep it compatible with any visible
        // storage while exact canonical rows require the storage to match.
        recordedStorage == null || visibleStorage == null || recordedStorage == visibleStorage

    private fun baselineSource(legacy: LegacySyncRecord): String = when (legacy) {
        LegacySyncRecord.NoRecord -> "card_baseline"
        LegacySyncRecord.Empty -> "legacy_empty_baseline"
        is LegacySyncRecord.Corrupt -> "legacy_corrupt_baseline"
        is LegacySyncRecord.Present -> "legacy_handle_baseline"
    }

    private fun migrateLegacyHandles(
        ledger: SyncLedger,
        legacy: LegacySyncRecord,
        visibleByHandle: Map<Int, List<SyncRecordKey>>,
    ): SyncLedger {
        if (legacy !is LegacySyncRecord.Present) return ledger
        val recorded = ledger.entries.mapNotNull { it.key.descriptor.ptpHandle }.toSet()
        val missing = legacy.handles
            .filter(CameraHandlePolicy::isUsable)
            .filterNot { it in recorded }
            .distinct()
        if (missing.isEmpty()) return ledger.copy(baselineEstablished = true)
        val added = missing.flatMap { handle ->
            val visible = visibleByHandle[handle].orEmpty()
            val keys = if (visible.isNotEmpty()) {
                visible
            } else {
                listOf(SyncRecordKey(PtpHandleIdentity.descriptor(handle)))
            }
            keys.map { key ->
                SyncLedgerEntry(
                    key = key,
                    kind = SyncRecordEntryKind.BASELINE,
                    recordedAt = now,
                    source = "legacy_handle_migration",
                )
            }
        }
        return ledger.copy(
            baselineEstablished = true,
            entries = mergeByHandle(ledger.entries, added),
        )
    }

    private fun baselineEntries(
        existing: List<SyncLedgerEntry>,
        baseline: List<SyncRecordKey>,
        source: String,
    ): List<SyncLedgerEntry> = mergeByHandle(
        existing,
        baseline.map { key ->
            SyncLedgerEntry(key, SyncRecordEntryKind.BASELINE, now, source)
        },
    )

    /**
     * Replaces any previous row for the same scoped handle, not just the same full descriptor.
     *
     * Rows for the same handle number in a different storage are distinct and stay intact.
     * A legacy row with no storage scope is treated as compatible and replaced by the scoped
     * row when it is rewritten.
     */
    private fun mergeByHandle(
        existing: List<SyncLedgerEntry>,
        added: List<SyncLedgerEntry>,
    ): List<SyncLedgerEntry> {
        val kept = existing.filterNot { entry ->
            val entryHandle = entry.key.descriptor.ptpHandle ?: return@filterNot false
            added.any { candidate ->
                val addedHandle = candidate.key.descriptor.ptpHandle ?: return@any false
                entryHandle == addedHandle &&
                    scopesCompatible(
                        entry.key.descriptor.storageKey,
                        candidate.key.descriptor.storageKey,
                    )
            }
        }
        return mergeLedgerEntries(kept, added)
    }

    private fun replacedHandleScopes(
        active: List<SyncLedgerEntry>,
        visible: List<SyncRecordKey>,
    ): ScopeReplacement {
        if (visible.isEmpty()) return ScopeReplacement(all = false, storages = emptySet())
        // Legacy snapshots with no storage scope at all fall back to one device-wide set.
        if (visible.all { it.descriptor.storageKey == null }) {
            val recorded = active.mapNotNull { entry ->
                entry.key.descriptor.ptpHandle?.takeIf(CameraHandlePolicy::isUsable)
            }.toSet()
            val visibleHandles = visible.mapNotNull {
                it.descriptor.ptpHandle?.takeIf(CameraHandlePolicy::isUsable)
            }
            val replaced = recorded.isNotEmpty() && visibleHandles.none { it in recorded }
            return ScopeReplacement(all = replaced, storages = emptySet())
        }

        val recordedByStorage = mutableMapOf<String, MutableSet<Int>>()
        val legacyHandles = mutableSetOf<Int>()
        for (entry in active) {
            val descriptor = entry.key.descriptor
            val handle = descriptor.ptpHandle?.takeIf(CameraHandlePolicy::isUsable) ?: continue
            val storage = descriptor.storageKey
            if (storage == null) {
                legacyHandles += handle
            } else {
                recordedByStorage.getOrPut(storage) { mutableSetOf() }.add(handle)
            }
        }
        val visibleByStorage = visible.groupBy(
            { it.descriptor.storageKey },
            { it.descriptor.ptpHandle },
        )
        val replaced = mutableSetOf<String>()
        for ((storage, recorded) in recordedByStorage) {
            val visibleHandles = visibleByStorage[storage].orEmpty().filterNotNull()
            if (visibleHandles.none { it in recorded }) {
                replaced += storage
            }
        }
        if (recordedByStorage.isEmpty() && legacyHandles.isNotEmpty()) {
            val anyVisibleMatches = visible.any { key ->
                val handle = key.descriptor.ptpHandle?.takeIf(CameraHandlePolicy::isUsable)
                    ?: return@any false
                handle in legacyHandles
            }
            if (!anyVisibleMatches) {
                return ScopeReplacement(all = true, storages = emptySet())
            }
        }
        return ScopeReplacement(all = false, storages = replaced)
    }
}
