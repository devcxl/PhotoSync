package cn.devcxl.photosync.ptp.manager

import cn.devcxl.photosync.ptp.camera.CameraFilePublisher
import cn.devcxl.photosync.ptp.camera.CameraImportRecoveryRunner
import cn.devcxl.photosync.ptp.camera.IncrementalJpegImportLoop
import cn.devcxl.photosync.ptp.camera.SessionFileRecoveryRunner
import cn.devcxl.photosync.ptp.camera.TransientImportRecoveryRunner

/** A session that can list objects needs an ingest adapter; without one it must fail closed. */
internal class CameraIngestUnavailableException :
    IllegalStateException("no photo ingest adapter is wired for an enumerating camera session")

/**
 * The session selected the real-handle path but cannot provide a handle-bearing listing.
 *
 * Falling back to the confirmation queue would silently undo the selection; falling back to
 * the legacy loop would import without the records. The session therefore fails closed.
 */
internal class CameraHandleSyncUnavailableException :
    IllegalStateException("no handle-bearing object source is wired for the automatic import path")

/**
 * Runs the prepared session.
 *
 * A session with a directory source gets the incremental JPEG import loop; one without keeps
 * its own `runSync` (the old stack). Missing records/ingest for an enumerating session is a
 * wiring failure, not a reason to silently skip every photo on the card.
 */
internal suspend fun CameraSession.runPreparedSync(environment: CameraSyncEnvironment) {
    val records = environment.syncRecords
    val ingest = environment.photoIngest
    val journal = environment.photoJournal
    val publisher = environment.photoPublisher ?: CameraFilePublisher()
    // Common initialization: finish the previous session's durable jobs before choosing
    // polling or the event channel. Event mode used to return null from openObjectSource and
    // skip this pass entirely.
    val writable = environment.newStackImportAllowed &&
        records != null &&
        ingest != null &&
        journal != null &&
        // An unstable device is writable only through its session-only handle baseline;
        // that path never writes the shared ledger or legacy row.
        records.importAllowed &&
        environment.initialPlan != null &&
        environment.initialPlan.ledgerUnreadable != true
    val recovered = if (writable) {
        // An unstable device cannot prove which unit created an old session-only task, so
        // this pass never reads/writes the camera ledger and never claims by key or handle.
        // It only finishes local files whose own recorded digest still matches.
        if (records!!.sessionHandleAutomatic) {
            SessionFileRecoveryRunner(
                journal = journal!!,
                ingest = ingest!!,
                publisher = publisher,
                diagnosticSink = environment.diagnosticSink,
            ).recover()
        }
        CameraImportRecoveryRunner(
            journal = journal!!,
            records = records!!,
            ingest = ingest!!,
            publisher = publisher,
            diagnosticSink = environment.diagnosticSink,
        ).recover(true)
    } else {
        emptySet()
    }
    environment.recoveredKeys = recovered

    // Transient captures have their own journal namespace and never enter the camera ledger,
    // but they share the same gate: an old-stack/read-only session, an unstable device key or
    // an unreadable ledger must not write the transient journal or the photo library either.
    if (writable) {
        TransientImportRecoveryRunner(
            journal = journal!!,
            ingest = ingest!!,
            publisher = publisher,
            libraryDirectory = environment.downloadDirectory,
            diagnosticSink = environment.diagnosticSink,
        ).recover(records!!.deviceKey)
    }

    val source = openObjectSource(environment)
    if (source == null) {
        if (environment.handleAutoSync) {
            // The session promised real handles and then offered no listing. Never fall back
            // to the confirmation/event path: that would import without the handle ledger.
            throw CameraHandleSyncUnavailableException()
        }
        // Event mode or the old stack. Recovery already ran above; runSync must not re-run it.
        runSync(environment)
        return
    }
    if (records == null || ingest == null || journal == null) {
        throw CameraIngestUnavailableException()
    }
    val loop = IncrementalJpegImportLoop(
        source = source,
        records = records,
        ingest = ingest,
        journal = journal,
        publisher = publisher,
        downloadDirectory = environment.downloadDirectory,
        diagnosticSink = environment.diagnosticSink,
    )
    loop.seed(environment.initialEnumeration, environment.initialPlan)
    // Tell the first poll what recovery completed so it cannot download those objects again.
    loop.markRecovered(recovered)
    loop.run()
}
