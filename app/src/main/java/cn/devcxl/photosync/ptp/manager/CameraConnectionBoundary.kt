package cn.devcxl.photosync.ptp.manager

import java.io.File

import cn.devcxl.photosync.ptp.interfaces.FileDownloadedListener
import cn.devcxl.photosync.ptp.interfaces.FileTransferListener

/**
 * The replaceable seam between the connection controller and the camera stack.
 *
 * Two implementations share this contract: the production adapter that wraps Android USB and
 * `PtpCamera`, and the scripted stand-in used by the controller's behaviour tests.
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

/** A known-vendor camera attached in a non-PTP USB mode (e.g. Mass Storage or UVC). */
data class NonPtpCameraHint(
    val vendorId: Int,
    val reason: String,
)

/** The object fields the delete path reads, kept free of the PTP dataset type. */
internal data class CameraObjectSnapshot(
    val storageId: Int,
    val isFolder: Boolean,
    val isProtected: Boolean,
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
    suspend fun remoteCapture(): Boolean
    suspend fun objectSnapshot(handle: Int): CameraObjectSnapshot?
    suspend fun storageAcceptsWrites(storageId: Int): Boolean

    /** Sends `DeleteObject`; returns the raw PTP response code for the caller to map. */
    suspend fun deleteObject(handle: Int): Int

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
 * The production adapter wraps `UsbManager` and `PtpCamera`; the scripted stand-in in tests
 * implements the same methods to reproduce attach, permission, connect, failure and unplug
 * without a device.
 */
internal interface UsbCameraGateway {
    /** Attached devices that look like PTP cameras, in the order the USB layer reports them. */
    fun attachedCameras(): List<UsbPtpDeviceId>

    /** Returns the first attached known-vendor device stuck in a non-PTP USB mode, if any. */
    fun nonPtpCameraHint(): NonPtpCameraHint? = null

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
