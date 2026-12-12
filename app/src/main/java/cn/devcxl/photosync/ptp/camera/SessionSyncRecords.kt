package cn.devcxl.photosync.ptp.camera

import cn.devcxl.photosync.data.sync.LegacySyncRecord
import cn.devcxl.photosync.data.sync.SyncDeviceIdentity
import cn.devcxl.photosync.data.sync.SyncPendingEntry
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
 */
internal class SessionSyncRecords(
    val identity: SyncDeviceIdentity,
    val legacyRecord: LegacySyncRecord,
    private val book: SyncRecordBook,
) {
    val deviceKey: String get() = identity.deviceKey

    val identityStable: Boolean get() = identity.stable

    suspend fun prepare(): SyncRecordsPrepared = book.prepare(deviceKey, legacyRecord, identityStable)

    suspend fun reconcile(enumeration: CameraEnumeration): SyncReconcilePlan =
        book.reconcile(deviceKey, legacyRecord, enumeration, identityStable)

    /**
     * Resolves queue entries with the enumeration they were shown in, so a stale
     * confirmation cannot clear an object it can no longer be tied to.
     */
    suspend fun resolvePending(
        resolutions: List<SyncPendingResolution>,
        snapshot: CameraEnumeration?,
    ): List<SyncRecordKey> = book.resolvePending(deviceKey, resolutions, snapshot, identityStable)

    /** The persisted pending queue for this device; listing it never decides anything. */
    suspend fun pendingEntries(): List<SyncPendingEntry> = book.pendingEntries(deviceKey, identityStable)
}
