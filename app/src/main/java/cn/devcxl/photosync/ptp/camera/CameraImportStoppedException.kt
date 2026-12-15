package cn.devcxl.photosync.ptp.camera

/** The import journal or the ingest transaction failed; the session must stop without exposing
 *  the underlying message in diagnostics. */
internal class CameraImportStoppedException :
    IllegalStateException("camera import stopped unexpectedly")
