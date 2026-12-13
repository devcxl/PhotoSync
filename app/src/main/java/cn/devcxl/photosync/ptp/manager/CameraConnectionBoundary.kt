package cn.devcxl.photosync.ptp.manager

import java.io.File

import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.ptp.camera.CameraEnumeration
import cn.devcxl.photosync.ptp.camera.SessionSyncRecords
import cn.devcxl.photosync.ptp.interfaces.FileDownloadedListener
import cn.devcxl.photosync.ptp.interfaces.FileTransferListener

/**
 * The replaceable seam between the connection controller and whichever stack actually
 * talks to the camera.
 *
 * Two implementations share this contract: the production adapter that wraps the current
 * USB/PTP stack, and the scripted stand-in used by the controller's behaviour tests. The
 * controller only ever depends on these types, so the stack underneath can change without
 * touching the state machine that ADR 0001 pins down.
 *
 * Everything here is deliberately narrow: device enumeration, USB permission, and a
 * single-session handle. Sync policy, retry decisions and user-facing wording stay in the
 * controller or above it.
 */

/** Permission state the OS holds for one attached device. */
internal enum class UsbPermission {
    /** The device is no longer attached, or the controller's id no longer resolves. */
    Missing,

    /** The device is attached but the user has not granted this app access. */
    Denied,

    /** The app may open the device. */
    Granted,
}

/** The object fields the delete path reads, kept free of the PTP dataset type. */
internal data class CameraObjectSnapshot(
    val storageId: Int,
    val isFolder: Boolean,
    val isProtected: Boolean,
)

/** One storage the connected camera exposes to the session layer. */
internal data class CameraStorageInfo(
    val label: String,
    val description: String,
    val readOnly: Boolean,
    val capacityKb: Long,
    val freeKb: Long,
)

/** Model and storage information read once when a session opens. */
internal data class CameraSessionInfo(
    val model: String,
    val storages: List<CameraStorageInfo>,
)

/**
 * The environment handed to a session's sync loop.
 *
 * The directory and listeners are resolved lazily through the controller's proxies so a
 * value chosen after the session opened still takes effect without reconnecting.
 */
internal class CameraSyncEnvironment(
    val downloadDirectory: () -> File?,
    val transferListener: FileTransferListener,
    val downloadedListener: FileDownloadedListener,
    /**
     * The new stack's record handling for this device, resolved by the controller inside the
     * session's own sync job before the loop starts.
     *
     * Null for a session without an object catalogue (the old stack), which never consults
     * the records provider and keeps reading and writing the legacy `SyncDevice` row itself.
     * A new-stack session reconciles against this before importing anything.
     */
    val syncRecords: SessionSyncRecords? = null,
)

/**
 * One connected camera, reduced to the operations the controller drives.
 *
 * @property deviceId the USB identity this session was opened against; used to target the
 *   teardown when a session dies, without asking the underlying stack.
 */
internal interface CameraSession {
    val deviceId: UsbPtpDeviceId
    val supportsObjectDeletion: Boolean
    val supportsRemoteCapture: Boolean

    suspend fun open()
    suspend fun close()

    /**
     * Reads the connected camera's model and storages once.
     *
     * The legacy stack returns null without making an extra camera call; the gphoto2
     * session implements it from the descriptor it already refreshed during [open].
     */
    suspend fun describeCamera(): CameraSessionInfo? = null

    suspend fun remoteCapture(): Boolean
    suspend fun objectSnapshot(handle: Int): CameraObjectSnapshot?
    suspend fun storageAcceptsWrites(storageId: Int): Boolean

    /** Sends `DeleteObject`; returns the raw PTP response code for the caller to map. */
    suspend fun deleteObject(handle: Int): Int

    /**
     * Downloads one object this session's catalogue exposed.
     *
     * Returns null when the session has no import capability. The old stack keeps its own
     * handle-based loop and returns null; the new driver will implement this later. A false
     * result means the object could not be imported and its pending row must stay queued.
     *
     * @param key the instance key from the catalogue this session produced
     * @param destination where to write the object, or null when no directory is configured
     */
    suspend fun importObject(key: SyncRecordKey, destination: File?): Boolean? = null

    /**
     * The objects this session can enumerate, or null when it has no such capability.
     *
     * Only a new-stack session implements this. The old stack keeps its own handle-based
     * loop, so its default null means the first-connect record reconciliation does nothing
     * and costs it no extra camera call.
     */
    suspend fun objectCatalogue(): CameraEnumeration? = null

    /**
     * Runs the import loop until it is cancelled or the session fails.
     *
     * Throwing is how a session reports it is no longer trustworthy; the controller owns
     * the resulting teardown and never retries on its own.
     */
    suspend fun runSync(environment: CameraSyncEnvironment)
}

/**
 * Everything the controller needs from the USB layer and the camera stack.
 *
 * The production adapter wraps `UsbManager` and the current `PtpCamera`; the scripted
 * stand-in in tests implements the same methods to reproduce attach, permission, connect,
 * failure and unplug without a device.
 */
internal interface UsbCameraGateway {
    /** Attached devices that look like PTP cameras, in the order the USB layer reports them. */
    fun attachedCameras(): List<UsbPtpDeviceId>

    /** Current OS permission for [deviceId]. */
    fun permissionFor(deviceId: UsbPtpDeviceId): UsbPermission

    /** Asks the OS for access, surfacing a user prompt where the platform requires one. */
    suspend fun requestPermission(deviceId: UsbPtpDeviceId)

    /** Opens a session against [deviceId]; throwing means the connect attempt failed. */
    suspend fun openSession(deviceId: UsbPtpDeviceId): CameraSession

    /** Records the attached-device topology for diagnostics; never affects connection state. */
    fun recordEnumeration(trigger: String)

    /** Records the outcome of a permission result for diagnostics. */
    fun recordPermissionResult(outcome: String, deviceId: UsbPtpDeviceId)
}
