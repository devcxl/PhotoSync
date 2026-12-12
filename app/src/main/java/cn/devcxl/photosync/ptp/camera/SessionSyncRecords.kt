package cn.devcxl.photosync.ptp.camera

import cn.devcxl.photosync.data.sync.LegacySyncRecord
import cn.devcxl.photosync.data.sync.SyncPendingResolution

/**
 * The new stack's record handling for one connected device.
 *
 * The connection controller resolves this once per connect and hands it to the session, so
 * the session never has to know how a device key or the legacy row is found. The old stack
 * ignores it; a new-stack session calls [reconcile] on every enumeration and [resolvePending]
 * when the user decides.
 */
internal class SessionSyncRecords(
    val deviceKey: String,
    val legacyRecord: LegacySyncRecord,
    private val book: SyncRecordBook,
) {
    suspend fun prepare(): SyncRecordsPrepared = book.prepare(deviceKey, legacyRecord)

    suspend fun reconcile(enumeration: CameraEnumeration): SyncReconcilePlan =
        book.reconcile(deviceKey, legacyRecord, enumeration)

    suspend fun resolvePending(resolutions: List<SyncPendingResolution>): Int =
        book.resolvePending(deviceKey, resolutions)
}
