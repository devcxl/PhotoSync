package cn.devcxl.photosync.ptp.camera

import java.util.UUID

import cn.devcxl.photosync.data.sync.LegacySyncRecord
import cn.devcxl.photosync.data.sync.SyncDeviceIdentity
import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncPendingEntry
import cn.devcxl.photosync.data.sync.SyncPendingReason
import cn.devcxl.photosync.data.sync.SyncPendingResolution
import cn.devcxl.photosync.data.sync.SyncRecordKey

/**
 * The new stack's record handling for one connected device.
 *
 * The connection controller resolves this once per connect and hands it to the session, so
 * the session never has to know how a device key or the legacy row is found, and the old
 * stack ignores it. A new-stack session calls [reconcile] on every enumeration and
 * [resolvePending] when the user decides; [prepare] is only meaningful on a session that can
 * enumerate, which is why the connect orchestration calls it there.
 *
 * Two automatic modes exist:
 * - a stable device writes the independent persistent ledger;
 * - an unstable device (shared USB key, e.g. an R100 with no serial) uses only
 *   [SessionHandleBaseline] and a session-scoped [deviceKey], so it cannot reuse or write a
 *   ledger shared with another unit. Both are discarded with this object on disconnect.
 */
internal class SessionSyncRecords(
    val identity: SyncDeviceIdentity,
    val legacyRecord: LegacySyncRecord,
    private val book: SyncRecordBook,
    private val mode: SyncImportMode = SyncImportMode.CONFIRMATION,
) {
    /**
     * Session-only handle state. Present only for an unstable device (for example an R100
     * without a serial) on the automatic path; such a device must never share the persistent
     * ledger with another unit.
     */
    private val sessionBaseline: SessionHandleBaseline? =
        if (mode == SyncImportMode.HANDLE_AUTOMATIC && !identity.stable) {
            SessionHandleBaseline()
        } else {
            null
        }

    /**
     * The key used for the import journal, pending rows and the ledger.
     *
     * For an unstable device it is a `session-only:<uuid>` key with **no legacy device key
     * inside**, so recovery can never claim work by the old key or handle. The old
     * attribution remains [attributionKey] for diagnostics.
     */
    val deviceKey: String = if (sessionBaseline != null) {
        "$SESSION_ONLY_JOB_DEVICE_PREFIX${UUID.randomUUID()}"
    } else {
        identity.deviceKey
    }

    /** The legacy `SyncDevice` attribution; never replaced by the session-scoped key. */
    val attributionKey: String get() = identity.deviceKey

    val identityStable: Boolean get() = identity.stable

    /** True when this session uses real handles and must not touch the confirmation queue. */
    val handleAutomatic: Boolean get() = mode == SyncImportMode.HANDLE_AUTOMATIC

    /** True when an unstable device has a session-only handle baseline. */
    val sessionHandleAutomatic: Boolean get() = sessionBaseline != null

    /**
     * Whether imports may be written at all.
     *
     * The stable path needs a stable device key; the unstable path is allowed only through
     * its session-only baseline, which never writes the persistent ledger.
     */
    val importAllowed: Boolean get() = identityStable || sessionBaseline != null

    /** Same device records, but with the decision rules selected by the camera stack. */
    fun withMode(mode: SyncImportMode): SessionSyncRecords =
        if (mode == this.mode) this else SessionSyncRecords(identity, legacyRecord, book, mode)

    suspend fun prepare(): SyncRecordsPrepared {
        if (sessionBaseline != null) {
            return SyncRecordsPrepared(legacyRecord, queued = 0, checkable = true)
        }
        return book.prepare(deviceKey, legacyRecord, identityStable)
    }

    suspend fun reconcile(enumeration: CameraEnumeration): SyncReconcilePlan {
        val baseline = sessionBaseline
        if (baseline != null) {
            // No persistent read: a shared device key would mix another unit's rows. The
            // legacy record is attached for diagnostics only; it never seeds the baseline.
            return baseline.reconcile(enumeration).copy(legacy = legacyRecord)
        }
        return book.reconcile(deviceKey, legacyRecord, enumeration, identityStable, mode)
    }

    /**
     * Resolves queue entries with the enumeration they were shown in, so a stale
     * confirmation cannot clear an object it can no longer be tied to.
     */
    suspend fun resolvePending(
        resolutions: List<SyncPendingResolution>,
        snapshot: CameraEnumeration?,
    ): List<SyncRecordKey> = if (handleAutomatic) {
        emptyList()
    } else {
        book.resolvePending(deviceKey, resolutions, snapshot, identityStable)
    }

    /** The persisted pending queue for this device; listing it never decides anything. */
    suspend fun pendingEntries(): List<SyncPendingEntry> = if (handleAutomatic) {
        emptyList()
    } else {
        book.pendingEntries(deviceKey, identityStable)
    }

    /**
     * Adds a weak event candidate to the persistent confirmation queue.
     *
     * No camera object is downloaded, skipped or deleted by this call; only the user's later
     * decision can act on it.
     */
    suspend fun queuePending(
        descriptor: SyncObjectDescriptor,
        reason: SyncPendingReason = SyncPendingReason.INSUFFICIENT_EVIDENCE,
    ): SyncRecordKey? = if (handleAutomatic) {
        // The event path shares this object. In automatic handle mode an event candidate
        // must never create a pending row; it is either imported by handle or ignored.
        null
    } else {
        book.queuePending(deviceKey, descriptor, reason, identityStable)
    }

    /** Single-photo acceptance build: show first-connect JPEGs as user decisions. */
    suspend fun queueVisibleForManualDecision(
        enumeration: CameraEnumeration,
    ): List<SyncPendingEntry> = if (handleAutomatic) {
        emptyList()
    } else {
        book.queueVisibleForManualDecision(deviceKey, enumeration, identityStable)
    }

    /**
     * The persisted object metadata for one imported PTP handle, or null when it cannot be
     * proven (unstable session-only device or missing/ambiguous ledger row).
     */
    suspend fun expectedObjectForHandle(handle: Int, storageKey: String): SyncObjectDescriptor? {
        if (sessionBaseline != null) return null
        return book.objectForHandle(deviceKey, handle, storageKey, identityStable)
    }

    /** The persisted imported object linked to [photoId], for device/storage/handle checks. */
    suspend fun expectedObjectForPhoto(photoId: Long): SyncObjectDescriptor? {
        if (sessionBaseline != null) return null
        return book.objectForPhoto(deviceKey, photoId, identityStable)
    }

    /**
     * Removes the persisted record for an object whose camera copy was deleted.
     *
     * For the session-only baseline the in-memory handle state is forgotten so a reused
     * handle in the same session is treated as a new object again.
     */
    suspend fun recordDeletedHandle(handle: Int, storageKey: String): Boolean {
        val baseline = sessionBaseline
        if (baseline != null) {
            baseline.forgetHandle(handle, storageKey)
            return true
        }
        return book.removeDeletedHandle(deviceKey, handle, storageKey, identityStable)
    }

    /** Records objects imported this session, only after ingestion succeeded. */
    suspend fun recordImported(keys: Collection<SyncRecordKey>, photoId: Long? = null): Boolean {
        val baseline = sessionBaseline
        if (baseline != null) {
            // Success is an in-memory fact for this session. The persistent ledger and the
            // legacy row must not be written for a shared, unstable device key.
            baseline.recordImported(keys)
            return true
        }
        return book.recordImported(deviceKey, keys, identityStable, photoId)
    }
}
