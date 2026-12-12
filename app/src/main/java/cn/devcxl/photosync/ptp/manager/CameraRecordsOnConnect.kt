package cn.devcxl.photosync.ptp.manager

import cn.devcxl.photosync.ptp.camera.SessionSyncRecords

/**
 * Runs the first-connect record reconciliation for a session that can enumerate objects.
 *
 * This is the production path behind "do not re-download the card after an upgrade". A
 * session without a catalogue (the old stack) returns null from [CameraSession.objectCatalogue]
 * and nothing happens: no extra camera call, no database read, no preparation. That keeps the
 * old stack's connect behaviour exactly as it was while the new stack gets the orchestration
 * it needs.
 *
 * The plan is deliberately not acted on here — importing is the session's own loop (a later
 * issue). What this step establishes is the persisted state: baseline, known objects and the
 * pending queue, so the first import pass already knows what the card meant.
 */
internal suspend fun CameraSession.reconcileRecordsOnConnect(records: SessionSyncRecords) {
    val enumeration = objectCatalogue() ?: return
    records.prepare()
    records.reconcile(enumeration)
}
