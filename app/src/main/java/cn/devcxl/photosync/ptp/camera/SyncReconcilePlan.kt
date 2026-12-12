package cn.devcxl.photosync.ptp.camera

import cn.devcxl.photosync.data.sync.LegacySyncRecord
import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncPendingEntry
import cn.devcxl.photosync.data.sync.SyncRecordKey

/**
 * What one enumeration of the connected camera reported.
 *
 * @param objects the file objects the camera shows right now, in camera order; folders are
 *   not part of the set
 * @param complete whether every storage answered. A partial enumeration may only ever add:
 *   an unread storage's objects are not "gone", and marking them stale would re-ask for the
 *   whole card on the next complete pass.
 */
internal data class CameraEnumeration(
    val objects: List<SyncObjectDescriptor>,
    val complete: Boolean,
)

/**
 * What a session should do with the objects it can see.
 *
 * Only [newObjects] may be downloaded, and only objects with a verified identifier ever land
 * there. [baseline] objects were already on the card when the camera was first seen,
 * [alreadyKnown] ones are recorded as handled under a verified identifier, and [pending] ones
 * need the user's decision — downloading any of those could re-import a photo the user
 * already has, and skipping them could lose a new one. Nothing in this plan can delete a
 * camera original.
 */
internal data class SyncReconcilePlan(
    val baseline: List<SyncRecordKey> = emptyList(),
    val alreadyKnown: List<SyncRecordKey> = emptyList(),
    val pending: List<SyncPendingEntry> = emptyList(),
    val newObjects: List<SyncRecordKey> = emptyList(),
    val legacy: LegacySyncRecord = LegacySyncRecord.NoRecord,
    val scopeChanged: Boolean = false,
    val ledgerUnreadable: Boolean = false,
)
