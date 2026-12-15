package cn.devcxl.photosync.ptp.manager

import java.util.Locale

import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.ptpHandle
import cn.devcxl.photosync.ptp.protocol.PtpStatus

/**
 * Outcome of asking the camera to delete one object.
 */
sealed interface CameraDeleteResult {
    /** The camera confirmed the object is gone. */
    data object Deleted : CameraDeleteResult

    /** There is no session, so nothing was asked. */
    data object NotConnected : CameraDeleteResult

    /** The camera does not implement `DeleteObject`. */
    data object NotSupported : CameraDeleteResult

    /** The handle is unknown in this session: already deleted, or a different card. */
    data object NotFound : CameraDeleteResult

    /** The camera marked the object write-protected. */
    data object Protected : CameraDeleteResult

    /** The card is read-only, or the camera denied access to it. */
    data object ReadOnly : CameraDeleteResult

    /**
     * Anything else.
     *
     * @param detail for the log; the UI shows one generic message because the user cannot
     *   act on a PTP response code.
     */
    data class Failed(val detail: String?) : CameraDeleteResult
}

/**
 * Why "delete on camera" is unavailable for a photo, or null when it is available.
 */
enum class CameraDeleteBlocker {
    NotConnected,
    NotSupported,
    NoHandle
}

/**
 * One user-selected local photo deletion request.
 *
 * It carries the local row identity and file facts so a camera delete can never be authorized
 * by a reused handle alone; the controller checks the row/file and the persisted import
 * metadata for the same device/session before asking the camera.
 */
data class CameraDeleteRequest(
    val photoId: Long,
    val objectHandle: Int,
    val localPath: String,
    val localName: String? = null,
    val localSizeBytes: Long? = null,
)

/** Canonical camera storage folder key for one PTP storage id. */
internal fun cameraStorageKey(storageId: Int): String =
    String.format(Locale.US, "/store_%08x", Integer.toUnsignedLong(storageId))

/**
 * Verifies that the object currently at [handle] is still the object recorded when the photo
 * was imported. Returns null when every field proves the same object; otherwise a stable
 * reason code suitable for logs (the UI keeps the local copy and shows its generic failure).
 *
 * Missing metadata or a missing/zero timestamp is treated as unproven, never as a match.
 */
internal fun cameraDeleteIdentityProblem(
    handle: Int,
    expected: SyncObjectDescriptor?,
    snapshot: CameraObjectSnapshot,
    localFileName: String? = null,
    localSizeBytes: Long? = null,
    requireLocalBinding: Boolean = false,
): String? {
    if (expected == null) return "metadata_unavailable"
    if (expected.ptpHandle != handle) return "handle_mismatch"
    val storageKey = expected.storageKey?.takeIf { it.isNotBlank() } ?: return "metadata_incomplete"
    val normalizedStorage = if (storageKey.startsWith('/')) storageKey else "/$storageKey"
    val actualStorage = cameraStorageKey(snapshot.storageId)
    if (!normalizedStorage.equals(actualStorage, ignoreCase = true)) return "storage_mismatch"
    val expectedFolder = expected.folder?.takeIf { it.isNotBlank() } ?: return "metadata_incomplete"
    val actualFolder = snapshot.folder?.takeIf { it.isNotBlank() } ?: return "metadata_incomplete"
    if (expectedFolder != actualFolder) return "folder_mismatch"
    val expectedName = expected.fileName?.takeIf { it.isNotBlank() } ?: return "metadata_incomplete"
    val actualName = snapshot.name?.takeIf { it.isNotBlank() } ?: return "metadata_incomplete"
    if (expectedName != actualName) return "name_mismatch"
    val expectedSize = expected.sizeBytes?.takeIf { it > 0L } ?: return "metadata_incomplete"
    val actualSize = snapshot.sizeBytes?.takeIf { it > 0L } ?: return "metadata_incomplete"
    if (expectedSize != actualSize) return "size_mismatch"
    val expectedMtime = expected.modifiedAtEpochSeconds?.takeIf { it > 0L } ?: return "metadata_incomplete"
    val actualMtime = snapshot.modifiedEpochSeconds?.takeIf { it > 0L } ?: return "metadata_incomplete"
    if (expectedMtime != actualMtime) return "mtime_mismatch"
    val expectedFormat = expected.objectFormat?.takeIf { it in 0..0xFFFF } ?: return "metadata_incomplete"
    val actualFormat = snapshot.objectFormat?.takeIf { it in 0..0xFFFF } ?: return "metadata_incomplete"
    if (expectedFormat != actualFormat) return "format_mismatch"
    if (requireLocalBinding) {
        val fileName = localFileName?.takeIf { it.isNotBlank() } ?: return "local_name_missing"
        if (fileName != expectedName) return "local_name_mismatch"
        val size = localSizeBytes?.takeIf { it > 0L } ?: return "local_size_missing"
        if (size != expectedSize) return "local_size_mismatch"
    }
    return null
}

/**
 * Decides whether the delete dialog may offer to delete the camera's copy.
 *
 * The checkbox is only offered when an action is possible: no session, a camera without
 * `DeleteObject`, or a row imported before handles were recorded all make the option a
 * dead end.
 *
 * @param connected Whether a session is open.
 * @param cameraSupportsDelete Whether the connected camera advertises `DeleteObject`.
 * @param hasObjectHandle Whether this photo recorded a handle when it was imported.
 */
internal fun cameraDeleteBlockedBy(
    connected: Boolean,
    cameraSupportsDelete: Boolean,
    hasObjectHandle: Boolean
): CameraDeleteBlocker? {
    return when {
        !connected -> CameraDeleteBlocker.NotConnected
        !cameraSupportsDelete -> CameraDeleteBlocker.NotSupported
        !hasObjectHandle -> CameraDeleteBlocker.NoHandle
        else -> null
    }
}

/**
 * Maps the PTP response code of `DeleteObject` onto a user-visible outcome.
 */
internal fun cameraDeleteResultOf(responseCode: Int): CameraDeleteResult {
    return when (responseCode) {
        PtpStatus.OK -> CameraDeleteResult.Deleted
        PtpStatus.OPERATION_NOT_SUPPORTED -> CameraDeleteResult.NotSupported
        PtpStatus.INVALID_OBJECT_HANDLE -> CameraDeleteResult.NotFound
        PtpStatus.OBJECT_WRITE_PROTECTED -> CameraDeleteResult.Protected
        PtpStatus.STORE_READ_ONLY,
        PtpStatus.ACCESS_DENIED -> CameraDeleteResult.ReadOnly
        PtpStatus.SESSION_NOT_OPEN -> CameraDeleteResult.NotConnected
        else -> CameraDeleteResult.Failed(PtpStatus.describe(responseCode))
    }
}
