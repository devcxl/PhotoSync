package cn.devcxl.photosync.ptp.manager

import java.io.File

import kotlin.coroutines.CoroutineContext

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher

import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.ptp.camera.CameraEnumeration
import cn.devcxl.photosync.ptp.camera.CameraObjectSource
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink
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

    /** When set, `openSession` suspends here so a test can drive a concurrent action. */
    var openSessionGate: CompletableDeferred<Unit>? = null

    /** Configures the session the next successful `openSession` returns. */
    var configureSession: (ScriptedCameraSession) -> Unit = {}

    /** Runs once when a permission outcome is recorded; lets a test interleave a reconnect. */
    var onPermissionResult: (() -> Unit)? = null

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
        openSessionGate?.await()
        val alreadyOpen = sessions.firstOrNull { it.opened && !it.closed }
        if (alreadyOpen != null) {
            throw IllegalStateException("a session is already open (${alreadyOpen.deviceId})")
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
        onPermissionResult?.invoke()
    }
}

/** A camera session whose behaviour each test scripts. */
internal class ScriptedCameraSession(
    override val deviceId: UsbPtpDeviceId,
) : CameraSession {
    override var supportsObjectDeletion: Boolean = true
    override var supportsRemoteCapture: Boolean = false
    override var newStackImportAllowed: Boolean = true
    override var supportsHandleLedgerDeletion: Boolean = false

    var openFailure: Exception? = null
    var closeFailure: Exception? = null

    /** When set, [open] suspends here; lets a test unplug while the handshake is in flight. */
    var openGate: CompletableDeferred<Unit>? = null

    /** When set, [close] suspends here after the session is marked released. */
    var closeGate: CompletableDeferred<Unit>? = null

    /** Body run by [runSync]; throwing reports an untrustworthy session. */
    var syncBody: suspend (CameraSyncEnvironment) -> Unit = {}

    var openCalls = 0
    var closeCalls = 0
    var opened = false
    var closed = false
    var syncCalls = 0

    /** Objects this session can enumerate; null means the session has no catalogue. */
    var catalogue: CameraEnumeration? = null
    var catalogueCalls = 0

    /** Real-handle catalogue; non-null selects the automatic handle path. */
    var handleCatalogue: CameraEnumeration? = null
    var handleCatalogueCalls = 0

    /** Directory/stream source for the polling import; null keeps the old sync body path. */
    var objectSource: CameraObjectSource? = null
    var openSourceCalls = 0

    /** Whether this session can download an object on request. */
    var importSupported = false
    var importResult: Boolean = true
    var importFailure: Exception? = null

    /** Per-key outcome; falls back to [importResult]. */
    var importResults: ((SyncRecordKey) -> Boolean)? = null

    /** When set, `importObject` suspends here so a test can unplug mid-import. */
    var importGate: CompletableDeferred<Unit>? = null

    /** Test-controlled suspension point just before an import is counted as attempted. */
    var onImport: suspend (SyncRecordKey) -> Unit = {}
    val importedKeys = mutableListOf<SyncRecordKey>()

    var remoteCaptureResult: Boolean = false
    var remoteCaptureCalls = 0
    var describeInfo: CameraSessionInfo? = null
    var describeCalls = 0
    var objectSnapshotResult: CameraObjectSnapshot? = null
    var storageAcceptsWritesResult: Boolean = true
    var deleteResponse: Int = 0
    var deleteFailure: Exception? = null
    var deleteCalls = 0
    var objectSnapshotCalls = 0
    var lastDeleteSnapshot: CameraObjectSnapshot? = null

    lateinit var syncEnvironment: CameraSyncEnvironment

    override suspend fun open() {
        openCalls += 1
        openGate?.await()
        openFailure?.let { throw it }
        opened = true
    }

    override suspend fun close() {
        closeCalls += 1
        closed = true
        closeGate?.await()
        closeFailure?.let { throw it }
    }

    override suspend fun objectCatalogue(): CameraEnumeration? {
        catalogueCalls += 1
        return catalogue
    }

    override suspend fun handleObjectCatalogue(): CameraEnumeration? {
        handleCatalogueCalls += 1
        return handleCatalogue
    }

    override suspend fun openObjectSource(environment: CameraSyncEnvironment): CameraObjectSource? {
        openSourceCalls += 1
        syncEnvironment = environment
        return objectSource
    }

    override suspend fun importObject(key: SyncRecordKey, destination: File?): Boolean? {
        if (!importSupported) return null
        importGate?.await()
        onImport(key)
        importFailure?.let { throw it }
        importedKeys += key
        return importResults?.invoke(key) ?: importResult
    }

    override suspend fun describeCamera(): CameraSessionInfo? {
        describeCalls += 1
        return describeInfo
    }

    override suspend fun remoteCapture(): Boolean {
        remoteCaptureCalls += 1
        return remoteCaptureResult
    }

    override suspend fun objectSnapshot(handle: Int): CameraObjectSnapshot? {
        objectSnapshotCalls += 1
        return objectSnapshotResult
    }

    override suspend fun storageAcceptsWrites(storageId: Int): Boolean = storageAcceptsWritesResult

    override suspend fun deleteObject(handle: Int): Int {
        deleteCalls += 1
        deleteFailure?.let { throw it }
        return deleteResponse
    }

    override suspend fun deleteObject(handle: Int, snapshot: CameraObjectSnapshot): Int {
        lastDeleteSnapshot = snapshot
        return deleteObject(handle)
    }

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

/**
 * A dispatcher that only runs queued work when the test asks, so the gap between a
 * connect being installed and its sync loop starting can be driven explicitly.
 */
internal class ManualDispatcher : CoroutineDispatcher() {
    private val queue = ArrayDeque<Runnable>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        queue.addLast(block)
    }

    fun runNext() {
        check(queue.isNotEmpty()) { "no queued task" }
        queue.removeFirst().run()
    }

    /** Runs the most recently queued task first, to let a detach pre-empt a pending start. */
    fun runLast() {
        check(queue.isNotEmpty()) { "no queued task" }
        queue.removeLast().run()
    }

    fun runAll() {
        while (queue.isNotEmpty()) {
            queue.removeFirst().run()
        }
    }
}

/**
 * A diagnostic sink that runs a test hook for one event, so a reconnect can be injected
 * exactly where production code records an outcome.
 */
internal class TriggeringDiagnosticSink(
    private val onEvent: (String) -> Unit,
) : PtpDiagnosticSink {
    override val sanitizer = PtpDiagnosticSink.NoOp.sanitizer

    override fun nextSessionTag(): String = "test-session"

    override fun record(
        tag: String,
        event: String,
        fields: Map<String, Any?>,
        error: Throwable?,
    ) {
        onEvent(event)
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
