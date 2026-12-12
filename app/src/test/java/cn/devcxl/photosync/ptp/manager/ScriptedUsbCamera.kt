package cn.devcxl.photosync.ptp.manager

import java.io.File

import cn.devcxl.photosync.ptp.interfaces.FileDownloadedListener
import cn.devcxl.photosync.ptp.interfaces.FileTransferListener

/**
 * Scripted stand-in for the USB layer and camera stack.
 *
 * It records what the controller asked for and lets a test decide what the OS and camera
 * would do next: grant or deny permission, fail the connect handshake, or kill the sync
 * loop. No Android framework object is involved.
 */
internal class ScriptedUsbCameraGateway(
    private val attached: MutableList<UsbPtpDeviceId> = mutableListOf(),
) : UsbCameraGateway {
    private val granted = mutableSetOf<Int>()

    val requestedPermissions = mutableListOf<UsbPtpDeviceId>()
    val sessions = mutableListOf<ScriptedCameraSession>()
    val enumerationTriggers = mutableListOf<String>()
    val permissionOutcomes = mutableListOf<String>()

    /** When set, the next session lookups throw at the connect handshake. */
    var openFailure: Exception? = null

    /** Configures the session the next successful `openSession` returns. */
    var configureSession: (ScriptedCameraSession) -> Unit = {}

    val openCount: Int get() = sessions.size
    var openAttempts = 0
        private set
    val lastSession: ScriptedCameraSession get() = sessions.last()

    fun attach(vararg deviceIds: UsbPtpDeviceId) {
        attached += deviceIds
    }

    fun detach(deviceId: UsbPtpDeviceId) {
        attached.remove(deviceId)
    }

    fun grant(deviceId: UsbPtpDeviceId) {
        granted += deviceId.deviceId
        if (deviceId !in attached) attached += deviceId
    }

    fun revoke(deviceId: UsbPtpDeviceId) {
        granted -= deviceId.deviceId
    }

    override fun attachedCameras(): List<UsbPtpDeviceId> = attached.toList()

    override fun permissionFor(deviceId: UsbPtpDeviceId): UsbPermission = when {
        deviceId !in attached -> UsbPermission.Missing
        deviceId.deviceId in granted -> UsbPermission.Granted
        else -> UsbPermission.Denied
    }

    override suspend fun requestPermission(deviceId: UsbPtpDeviceId) {
        requestedPermissions += deviceId
    }

    override suspend fun openSession(deviceId: UsbPtpDeviceId): CameraSession {
        openAttempts += 1
        openFailure?.let { throw it }
        val openSession = sessions.firstOrNull { !it.closed }
        if (openSession != null) {
            throw IllegalStateException("a session is already open (${openSession.deviceId})")
        }
        val session = ScriptedCameraSession(deviceId).also(configureSession)
        sessions += session
        return session
    }

    override fun recordEnumeration(trigger: String) {
        enumerationTriggers += trigger
    }

    override fun recordPermissionResult(outcome: String, deviceId: UsbPtpDeviceId) {
        permissionOutcomes += outcome
    }
}

/** A camera session whose behaviour each test scripts. */
internal class ScriptedCameraSession(
    override val deviceId: UsbPtpDeviceId,
) : CameraSession {
    override var supportsObjectDeletion: Boolean = true
    override var supportsRemoteCapture: Boolean = false

    var openFailure: Exception? = null
    var closeFailure: Exception? = null

    /** Body run by [runSync]; throwing reports an untrustworthy session. */
    var syncBody: suspend (CameraSyncEnvironment) -> Unit = {}

    var openCalls = 0
    var closeCalls = 0
    var closed = false
    var syncCalls = 0

    lateinit var syncEnvironment: CameraSyncEnvironment

    override suspend fun open() {
        openCalls += 1
        openFailure?.let { throw it }
    }

    override suspend fun close() {
        closeCalls += 1
        closed = true
        closeFailure?.let { throw it }
    }

    override suspend fun remoteCapture(): Boolean = false

    override suspend fun objectSnapshot(handle: Int): CameraObjectSnapshot? = null

    override suspend fun storageAcceptsWrites(storageId: Int): Boolean = true

    override suspend fun deleteObject(handle: Int): Int = 0

    override suspend fun runSync(environment: CameraSyncEnvironment) {
        syncCalls += 1
        syncEnvironment = environment
        syncBody(environment)
    }
}

/** A recording listener so tests can prove callbacks reach the newest subscriber. */
internal class RecordingTransferListener : FileTransferListener {
    val events = mutableListOf<Triple<Int, Int, Int>>()

    override fun onFileTransfer(fileHandle: Int, totalBytes: Int, transferredBytes: Int) {
        events += Triple(fileHandle, totalBytes, transferredBytes)
    }
}

/** A recording completion listener for the same reason. */
internal class RecordingDownloadedListener : FileDownloadedListener {
    val files = mutableListOf<File>()

    override fun onFileDownloaded(fileHandle: Int, localFile: File, durationMs: Long) {
        files += localFile
    }
}

internal fun testCameraId(
    deviceId: Int = 11,
    name: String = "/dev/bus/usb/001/002",
    vendorId: Int = 0x04a9,
    productId: Int = 0x1234,
): UsbPtpDeviceId = UsbPtpDeviceId(
    deviceId = deviceId,
    deviceName = name,
    vendorId = vendorId,
    productId = productId,
)
