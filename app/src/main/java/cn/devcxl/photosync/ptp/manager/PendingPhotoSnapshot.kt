package cn.devcxl.photosync.ptp.manager

import cn.devcxl.photosync.data.sync.SyncPendingEntry
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.data.sync.SyncRecordKeys
import cn.devcxl.photosync.ptp.camera.CameraEnumeration
import cn.devcxl.photosync.ptp.camera.SessionSyncRecords
import cn.devcxl.photosync.ptp.camera.occurrenceKeys

/** One published instance. The id is assigned when the snapshot is published. */
internal data class VisiblePending(
    val id: String,
    val entry: SyncPendingEntry,
    val writable: Boolean,
) {
    val photo: PendingPhoto = run {
        val descriptor = entry.key.descriptor
        PendingPhoto(
            id = id,
            name = descriptor.fileName.orEmpty(),
            folder = descriptor.folder.orEmpty(),
            sizeBytes = descriptor.sizeBytes,
            actionable = writable,
        )
    }
}

/**
 * The published view of one connected session.
 *
 * [items] are only the instances the enumeration showed, so rows that are no longer visible
 * are neither displayed nor counted. [token] is fixed for the snapshot, which keeps the ids
 * of items that stay pending stable while a decision removes entries.
 */
internal data class PendingSnapshot(
    val token: String,
    val session: CameraSession,
    val epoch: Long,
    val records: SessionSyncRecords,
    val catalogue: CameraEnumeration,
    val writable: Boolean,
    val items: List<VisiblePending>,
) {
    /** Instance keys the current enumeration actually shows. */
    val visibleKeys: Set<SyncRecordKey> = occurrenceKeys(catalogue.objects).toSet()
}

/** Opaque id for one queue instance inside one published snapshot. */
internal fun idOf(token: String, deviceKey: String, entry: SyncPendingEntry): String =
    "$token:${SyncRecordKeys.rowKey(deviceKey, entry.key)}"
