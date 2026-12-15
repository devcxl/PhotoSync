package cn.devcxl.photosync.ptp.camera

import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.data.sync.ptpHandle

/**
 * The in-memory handle baseline for a device whose USB identity is not stable (for example a
 * Canon R100 without a readable serial).
 *
 * The shared `deviceKey` cannot identify one physical unit, so this state deliberately never
 * reads or writes the persistent ledger. It exists only for the active session:
 * - the first **complete** real-handle snapshot becomes the baseline;
 * - later complete snapshots report only handles that were not in that baseline and have not
 *   already been imported in this session;
 * - a partial snapshot makes no decision at all (the partial-enumeration gate is not relaxed);
 * - the instance is discarded when the `SessionSyncRecords` that owns it is discarded, so a
 *   reconnect starts a new baseline and cannot complete another unit's work.
 *
 * Only real handles participate. A `strongId`, a path, a file name or an old pending row is
 * never converted into a handle or used to seed the baseline.
 */
internal class SessionHandleBaseline {

    /** The event and polling paths may both reach this state on the same session. */
    private val lock = Any()

    private var baseline: Set<HandleScope>? = null
    private val importedScopes = mutableSetOf<HandleScope>()

    val established: Boolean get() = synchronized(lock) { baseline != null }

    val imported: Set<Int>
        get() = synchronized(lock) { importedScopes.mapTo(mutableSetOf()) { it.handle } }

    /** @return a plan describing baseline/known/new handle objects for this snapshot */
    fun reconcile(enumeration: CameraEnumeration): SyncReconcilePlan = synchronized(lock) {
        if (!enumeration.complete) {
            // A partial listing may have missed handles. It must not become a baseline and
            // must not make its visible objects look new either.
            return SyncReconcilePlan()
        }
        val keys = occurrenceKeys(enumeration.objects)
        val usable = keys.filter { CameraHandlePolicy.isUsable(it.descriptor.ptpHandle) }
        val conflicts = CameraHandlePolicy.conflictingScopes(usable)
        val conflictKeys = usable.filter { CameraHandlePolicy.scopeOf(it) in conflicts }
        val decisionKeys = usable.filter { CameraHandlePolicy.scopeOf(it) !in conflicts }
        val current = baseline
        if (current == null) {
            // First complete snapshot: every usable scoped handle, including a conflicting
            // one, becomes the baseline. A conflict is therefore never downloaded and a later
            // unique appearance cannot turn into a download either.
            baseline = usable.mapNotNullTo(mutableSetOf()) { CameraHandlePolicy.scopeOf(it) }
            return SyncReconcilePlan(baseline = usable)
        }
        val newConflictScopes = conflicts.filter { scope ->
            scope !in current && scope !in importedScopes
        }
        if (newConflictScopes.isNotEmpty()) {
            baseline = current + newConflictScopes
        }
        val protected = current + newConflictScopes
        val known = mutableListOf<SyncRecordKey>()
        val newObjects = mutableListOf<SyncRecordKey>()
        for (key in decisionKeys) {
            val scope = requireNotNull(CameraHandlePolicy.scopeOf(key))
            if (scope in protected || scope in importedScopes) {
                known += key
            } else {
                newObjects += key
            }
        }
        // A conflicting scope is always reported as known/protected, never as new.
        known += conflictKeys
        return SyncReconcilePlan(
            baseline = conflictKeys.filter {
                CameraHandlePolicy.scopeOf(it) in newConflictScopes
            },
            alreadyKnown = known,
            newObjects = newObjects,
        )
    }

    /** Records one successful import so this session never offers the same scope again. */
    fun recordImported(keys: Collection<SyncRecordKey>) {
        synchronized(lock) {
            keys.forEach { key -> CameraHandlePolicy.scopeOf(key)?.let(importedScopes::add) }
        }
    }

    /** Forgets one storage+handle after its camera object was deleted, so reuse imports again. */
    fun forgetHandle(handle: Int, storageKey: String) {
        val normalized = if (storageKey.startsWith('/')) storageKey else "/$storageKey"
        synchronized(lock) {
            baseline = baseline?.filterNot {
                it.handle == handle && normalizeScope(it.storageKey) == normalized
            }?.toSet()
            importedScopes.removeAll {
                it.handle == handle && normalizeScope(it.storageKey) == normalized
            }
        }
    }

    private fun normalizeScope(storageKey: String?): String? {
        val value = storageKey?.takeIf { it.isNotBlank() } ?: return null
        return if (value.startsWith('/')) value else "/$value"
    }

    /** Drops every decision; a later reconcile must establish a fresh baseline. */
    fun clear() {
        synchronized(lock) {
            baseline = null
            importedScopes.clear()
        }
    }
}
