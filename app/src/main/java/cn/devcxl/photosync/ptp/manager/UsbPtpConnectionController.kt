package cn.devcxl.photosync.ptp.manager

import java.io.File
import java.util.Locale

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.App
import cn.devcxl.photosync.ptp.camera.CameraSyncEngine
import cn.devcxl.photosync.ptp.camera.ImportedHandleStore
import cn.devcxl.photosync.ptp.camera.PtpCamera
import cn.devcxl.photosync.ptp.detect.isSupportedCamera
import cn.devcxl.photosync.ptp.detect.toUsbDeviceTraits
import cn.devcxl.photosync.ptp.diagnostics.AndroidDiagnosticSnapshotCollector
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink
import cn.devcxl.photosync.ptp.diagnostics.recordUsbEnumeration
import cn.devcxl.photosync.ptp.interfaces.FileDownloadedListener
import cn.devcxl.photosync.ptp.interfaces.FileTransferListener
import cn.devcxl.photosync.ptp.protocol.PtpException
import cn.devcxl.photosync.ptp.protocol.PtpStorageUnavailableException

/**
 * Owns the USB PTP session: detects attached cameras, connects, disconnects, and hands the
 * delete and transfer entry points to the UI.
 *
 * The connection state is a [StateFlow] so the activity can render it without polling. A
 * session is only opened on explicit request: while it is open the camera is locked out of
 * shooting, so plugging the cable alone must not start one.
 */
class UsbPtpConnectionController(
    context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val diagnosticSink: PtpDiagnosticSink = PtpDiagnosticSink.NoOp,
) {
    private val appContext = context.applicationContext
    private val usbManager = appContext.getSystemService(Context.USB_SERVICE) as UsbManager
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val stateMutex = Mutex()
    private val _connectionState = MutableStateFlow<UsbPtpConnectionState>(UsbPtpConnectionState.Idle)
    private val _availableCameras = MutableStateFlow<List<UsbPtpDeviceId>>(emptyList())

    private var currentCamera: PtpCamera? = null
    private var currentDevice: UsbDevice? = null
    private var currentDeviceId: UsbPtpDeviceId? = null
    private var pendingPermissionDeviceId: UsbPtpDeviceId? = null
    private var syncJob: Job? = null

    @Volatile
    private var transferListener: FileTransferListener? = null

    @Volatile
    private var downloadedListener: FileDownloadedListener? = null

    @Volatile
    private var fileDownloadPath: String? = null

    /**
     * Whether the connected camera advertises `DeleteObject`.
     *
     * Cached at connect time so the UI can ask without a round trip.
     */
    @Volatile
    private var connectedCameraSupportsDeletion = false

    /**
     * Whether the connected camera can be triggered from the host.
     *
     * Cached at connect time so the UI can decide whether to show the shutter action
     * without holding the session lock.
     */
    @Volatile
    private var connectedCameraSupportsRemoteCapture = false

    val connectionState: StateFlow<UsbPtpConnectionState> = _connectionState.asStateFlow()

    /**
     * Cameras currently attached, as last seen by [refreshAvailableCameras].
     *
     * Presence only: an empty list does not mean disconnected, and a non-empty one does
     * not mean connected.
     */
    val availableCameras: StateFlow<List<UsbPtpDeviceId>> = _availableCameras.asStateFlow()

    /** Forwards progress to whichever listener is set now, not the one set at connect. */
    private val transferProxy = FileTransferListener { handle, total, transferred ->
        transferListener?.onFileTransfer(handle, total, transferred)
    }

    private val downloadedProxy = FileDownloadedListener { handle, file, duration ->
        downloadedListener?.onFileDownloaded(handle, file, duration)
    }

    /**
     * Re-reads the attached cameras. Never connects.
     */
    fun refreshAvailableCameras() {
        scope.launch {
            _availableCameras.value = attachedCameras().map { it.toUsbPtpDeviceId() }
        }
    }

    /** Connects the first attached camera, asking for USB permission when it is missing. */
    fun connectToAvailableCamera() {
        scope.launch {
            recordUsbDeviceEnumeration("connect_request")
            val device = attachedCameras().firstOrNull()
            if (device == null) {
                publishConnectionState(UsbPtpConnectionState.Disconnected(null, "no_device"))
                return@launch
            }
            tryStartConnection(device)
        }
    }

    fun onUsbDetached(device: UsbDevice?) {
        scope.launch {
            val detachedId = device?.toUsbPtpDeviceId()
            val shouldDisconnect = stateMutex.withLock {
                if (detachedId == null) {
                    currentDeviceId ?: pendingPermissionDeviceId
                } else {
                    resolveDetachedDisconnectTarget(currentDeviceId, pendingPermissionDeviceId, detachedId)
                }
            }
            if (shouldDisconnect != null) {
                disconnectInternal("usb_detached", shouldDisconnect)
            }
            _availableCameras.value = attachedCameras().map { it.toUsbPtpDeviceId() }
        }
    }

    /**
     * Handles the USB permission result.
     *
     * The granted flag is deliberately *not* read from the broadcast. The permission
     * [PendingIntent] is created with [PendingIntent.FLAG_IMMUTABLE] (a mutable one with
     * an implicit intent throws on target SDK 34+), while the system injects
     * `EXTRA_DEVICE` and `EXTRA_PERMISSION_GRANTED` at send time — exactly the extras an
     * immutable PendingIntent drops. Reading them reported a granted permission as denied.
     *
     * Instead the device tracked when the permission was requested is re-resolved, and
     * [UsbManager.hasPermission] decides. That is also immune to a forged broadcast.
     */
    fun onUsbPermissionResult() {
        scope.launch {
            val pendingDeviceId = stateMutex.withLock { pendingPermissionDeviceId }
            if (pendingDeviceId == null) {
                Timber.w("USB permission result without a pending request, ignoring")
                return@launch
            }
            val device = usbManager.deviceList.values
                .firstOrNull { it.toUsbPtpDeviceId() == pendingDeviceId }
            if (device == null) {
                stateMutex.withLock { pendingPermissionDeviceId = null }
                diagnosticSink.record("usb", "permission_result", mapOf("outcome" to "missing_device"))
                publishConnectionState(UsbPtpConnectionState.Error(pendingDeviceId, "permission_missing_device"))
                return@launch
            }
            if (!usbManager.hasPermission(device)) {
                stateMutex.withLock { pendingPermissionDeviceId = null }
                diagnosticSink.record(
                    tag = "usb",
                    event = "permission_result",
                    fields = mapOf(
                        "outcome" to "denied",
                        "bus" to diagnosticSink.sanitizer.sanitizeUsbBusName(device.deviceName)
                    )
                )
                publishConnectionState(UsbPtpConnectionState.Error(pendingDeviceId, "permission_denied"))
                return@launch
            }
            diagnosticSink.record(
                tag = "usb",
                event = "permission_result",
                fields = mapOf(
                    "outcome" to "granted",
                    "bus" to diagnosticSink.sanitizer.sanitizeUsbBusName(device.deviceName)
                )
            )
            connectInternal(device)
        }
    }

    fun disconnect(reason: String = "manual_disconnect") {
        scope.launch {
            disconnectInternal(reason, null)
        }
    }

    /** Whether the connected camera can delete objects at all. */
    fun canDeleteOnCamera(): Boolean = connectedCameraSupportsDeletion

    /** Whether the connected camera can be triggered from the host. */
    fun canRemoteCapture(): Boolean = connectedCameraSupportsRemoteCapture

    /**
     * Triggers one still capture on the connected camera.
     *
     * The vendor profile owns the shutter sequence; a profile without remote capture
     * support (everything except Sony PC Remote today) returns false without talking to
     * the camera.
     */
    suspend fun remoteCapture(): Boolean = withContext(ioDispatcher) {
        val camera = stateMutex.withLock { currentCamera } ?: return@withContext false
        if (!camera.supportsRemoteCapture) {
            return@withContext false
        }
        try {
            val captured = camera.remoteCapture()
            diagnosticSink.record(
                tag = "sync",
                event = "remote_capture",
                fields = mapOf("result" to if (captured) "sent" else "rejected")
            )
            captured
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Remote capture failed")
            diagnosticSink.record(
                tag = "sync",
                event = "remote_capture",
                fields = mapOf("result" to "failed"),
                error = e
            )
            false
        }
    }

    /**
     * Deletes one photo from the camera's storage.
     *
     * Runs the checks the standard ties to a successful delete before sending anything, so
     * the caller gets a specific reason instead of one generic failure.
     *
     * @param objectHandle The PTP handle recorded when the photo was imported.
     */
    suspend fun deleteOnCamera(objectHandle: Int): CameraDeleteResult = withContext(ioDispatcher) {
        val handleHex = "0x%08x".format(Locale.US, objectHandle)
        val camera = stateMutex.withLock { currentCamera }
            ?: return@withContext CameraDeleteResult.NotConnected.also {
                recordDeleteOutcome(handleHex, "not_connected")
            }
        if (!camera.supportsObjectDeletion) {
            recordDeleteOutcome(handleHex, "not_supported")
            return@withContext CameraDeleteResult.NotSupported
        }
        try {
            val objectInfo = camera.objectInfo(objectHandle)
                ?: return@withContext CameraDeleteResult.NotFound.also {
                    recordDeleteOutcome(handleHex, "not_found")
                }
            if (objectInfo.isFolder) {
                recordDeleteOutcome(handleHex, "folder")
                // Would take every photo in the folder with it; the app never imports one.
                return@withContext CameraDeleteResult.Failed("association_object")
            }
            if (objectInfo.isProtected) {
                recordDeleteOutcome(handleHex, "protected")
                return@withContext CameraDeleteResult.Protected
            }
            if (!camera.storageAcceptsWrites(objectInfo.storageId)) {
                recordDeleteOutcome(handleHex, "read_only")
                return@withContext CameraDeleteResult.ReadOnly
            }
            cameraDeleteResultOf(camera.deleteObject(objectHandle))
        } catch (e: PtpException) {
            recordDeleteOutcome(handleHex, "failed", e)
            Timber.w(e, "deleteOnCamera failed for handle %s", objectHandle)
            CameraDeleteResult.Failed(e.message)
        } catch (e: Exception) {
            recordDeleteOutcome(handleHex, "failed", e)
            Timber.e(e, "deleteOnCamera unexpected failure for handle %s", objectHandle)
            CameraDeleteResult.Failed(e.message)
        }
    }

    fun setFileDownloadPath(path: String?) {
        fileDownloadPath = path
    }

    fun setFileTransferListener(listener: FileTransferListener?) {
        transferListener = listener
    }

    fun setFileDownloadedListener(listener: FileDownloadedListener?) {
        downloadedListener = listener
    }

    private fun attachedCameras(): List<UsbDevice> =
        usbManager.deviceList.values.filter { isSupportedCamera(it.toUsbDeviceTraits()) }

    private suspend fun tryStartConnection(device: UsbDevice): Boolean {
        val candidateId = device.toUsbPtpDeviceId()
        val shouldSkip = stateMutex.withLock {
            val trackedDevice = currentDeviceId ?: pendingPermissionDeviceId
            shouldSkipConnect(_connectionState.value, trackedDevice, candidateId)
        }
        if (shouldSkip) {
            Timber.i("USB device already managed, skipping reconnect: %s", candidateId.deviceName)
            return true
        }
        if (!usbManager.hasPermission(device)) {
            requestPermission(device, candidateId)
            return false
        }
        return connectInternal(device)
    }

    private suspend fun requestPermission(device: UsbDevice, deviceId: UsbPtpDeviceId) {
        stateMutex.withLock {
            pendingPermissionDeviceId = deviceId
            publishConnectionState(UsbPtpConnectionState.PermissionRequested(deviceId))
        }
        val permissionIntent = PendingIntent.getBroadcast(
            appContext,
            device.deviceId,
            Intent(App.ACTION_USB_PERMISSION),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        usbManager.requestPermission(device, permissionIntent)
        diagnosticSink.record(
            tag = "usb",
            event = "permission_requested",
            fields = mapOf(
                "bus" to diagnosticSink.sanitizer.sanitizeUsbBusName(device.deviceName),
                "vid" to "0x%04x".format(Locale.US, device.vendorId),
                "pid" to "0x%04x".format(Locale.US, device.productId),
            )
        )
        Timber.d("请求相机 USB 授权: %s", device.deviceName)
    }

    private suspend fun connectInternal(device: UsbDevice): Boolean {
        val deviceId = device.toUsbPtpDeviceId()
        disconnectInternal("reconnect_before_connect", deviceId, resetStateAfterDisconnect = false)
        diagnosticSink.nextSessionTag()
        recordUsbDeviceEnumeration("connect_start")
        stateMutex.withLock {
            currentDeviceId = deviceId
            pendingPermissionDeviceId = null
        }
        publishConnectionState(UsbPtpConnectionState.Connecting(deviceId))

        var produced: PtpCamera? = null
        val camera = try {
            val created = PtpCamera.connect(usbManager, device, ioDispatcher, diagnosticSink)
            produced = created
            created.importedHandleStore = SyncDeviceHandleStore(device)
            created.openSession()
            created
        } catch (e: Exception) {
            runCatching { produced?.close() }
                .onFailure { closeErr -> Timber.w(closeErr, "Failed to close the camera after connect failure") }
            stateMutex.withLock { currentDeviceId = null }
            diagnosticSink.record(
                tag = "conn",
                event = "connect_failed",
                fields = mapOf("bus" to diagnosticSink.sanitizer.sanitizeUsbBusName(device.deviceName)),
                error = e
            )
            publishConnectionState(UsbPtpConnectionState.Error(deviceId, "connect_failed", e.message))
            Timber.e(e, "connectInternal failed")
            return false
        }

        val stillTracking = stateMutex.withLock {
            if (currentDeviceId != deviceId) {
                false
            } else {
                currentCamera = camera
                currentDevice = device
                connectedCameraSupportsDeletion = camera.supportsObjectDeletion
                connectedCameraSupportsRemoteCapture = camera.supportsRemoteCapture
                true
            }
        }
        if (!stillTracking) {
            runCatching { camera.close() }
                .onFailure { closeErr -> Timber.w(closeErr, "Failed to close superseded camera") }
            return false
        }
        // Publish the state before the loop starts, so a listener installed on Connected
        // cannot miss the first import.
        publishConnectionState(UsbPtpConnectionState.Connected(deviceId))
        startSync(camera)
        return true
    }

    /**
     * Starts the import loop for [camera].
     *
     * The engine owns the trigger decision; the controller only supplies the environment it
     * runs in. Launching it after the state is published means a listener set from the UI
     * right after `Connected` already sees the first import.
     */
    private fun startSync(camera: PtpCamera) {
        val engine = CameraSyncEngine(
            camera = camera,
            downloadDirectory = { fileDownloadPath?.let(::File) },
            transferListener = transferProxy,
            downloadedListener = downloadedProxy,
        )
        syncJob = scope.launch {
            // The camera may have been disconnected between publishing Connected and this
            // job starting; running the loop then would fight the teardown.
            if (stateMutex.withLock { currentCamera } !== camera) {
                Timber.d("Sync loop skipped, camera was released before it started")
                return@launch
            }
            var failure: Exception? = null
            try {
                engine.run()
            } catch (e: CancellationException) {
                Timber.d("Sync loop cancelled")
                throw e
            } catch (e: Exception) {
                failure = e
                Timber.e(e, "Sync loop stopped on an unexpected failure")
            }
            // The session is over either way: a loop that died leaves a camera that looks
            // connected but will never import anything, which is worse than saying so.
            failure?.let {
                diagnosticSink.record(
                    tag = "sync",
                    event = "sync_loop_failed",
                    fields = mapOf("profile" to camera.profile.name, "model" to camera.modelName),
                    error = it
                )
                releaseAfterSyncFailure(camera, it)
            }
        }
    }

    /**
     * Tears the session down after [camera]'s sync loop failed.
     *
     * Runs from the loop's own coroutine, so it must not cancel the job it is running in:
     * the cancellation would abort the USB teardown itself.
     *
     * A camera that is simply in a mode without storage (Sony PC Remote) is reported as a
     * mode mismatch instead of a generic sync failure: reconnecting cannot fix it, and the
     * UI needs to tell the user which mode switch is required.
     */
    private suspend fun releaseAfterSyncFailure(camera: PtpCamera, failure: Exception) {
        val storageUnavailable = failure as? PtpStorageUnavailableException
        disconnectInternal(
            reason = if (storageUnavailable != null) "camera_storage_unavailable" else "sync_failed",
            targetDeviceId = camera.usbDevice?.toUsbPtpDeviceId(),
            cancelSync = false,
            errorDetail = storageUnavailable?.message,
        )
    }

    private suspend fun disconnectInternal(
        reason: String,
        targetDeviceId: UsbPtpDeviceId?,
        resetStateAfterDisconnect: Boolean = true,
        cancelSync: Boolean = true,
        errorDetail: String? = null,
    ) {
        stateMutex.withLock {
            if (currentCamera == null && currentDeviceId == null && pendingPermissionDeviceId == null) {
                connectedCameraSupportsDeletion = false
                connectedCameraSupportsRemoteCapture = false
                if (resetStateAfterDisconnect && _connectionState.value !is UsbPtpConnectionState.Idle) {
                    publishConnectionState(terminalState(targetDeviceId, reason, errorDetail))
                }
                return
            }
        }
        val cameraToClose: PtpCamera?
        val jobToCancel: Job?
        val deviceToDisconnect: UsbPtpDeviceId?
        stateMutex.withLock {
            deviceToDisconnect = targetDeviceId ?: currentDeviceId ?: pendingPermissionDeviceId
            cameraToClose = currentCamera
            jobToCancel = syncJob
            if (deviceToDisconnect != null) {
                publishConnectionState(UsbPtpConnectionState.Disconnecting(deviceToDisconnect, reason))
            }
            currentCamera = null
            currentDevice = null
            currentDeviceId = null
            pendingPermissionDeviceId = null
            syncJob = null
            connectedCameraSupportsDeletion = false
            connectedCameraSupportsRemoteCapture = false
        }

        if (cancelSync) {
            jobToCancel?.cancel()
        }
        try {
            cameraToClose?.close()
        } catch (e: PtpException) {
            Timber.w(e, "disconnectInternal close failed")
        } catch (e: Exception) {
            Timber.w(e, "disconnectInternal unexpected close failure")
        }

        if (resetStateAfterDisconnect) {
            publishConnectionState(terminalState(deviceToDisconnect, reason, errorDetail))
        }
    }

    private fun terminalState(
        device: UsbPtpDeviceId?,
        reason: String,
        errorDetail: String?,
    ): UsbPtpConnectionState =
        if (errorDetail != null) {
            UsbPtpConnectionState.Error(device, reason, errorDetail)
        } else {
            UsbPtpConnectionState.Disconnected(device, reason)
        }

    private fun publishConnectionState(state: UsbPtpConnectionState) {
        _connectionState.value = state
        val fields = linkedMapOf<String, Any?>("state" to state.javaClass.simpleName)
        when (state) {
            is UsbPtpConnectionState.Disconnected -> fields["reason"] = state.reason
            is UsbPtpConnectionState.Disconnecting -> fields["reason"] = state.reason
            is UsbPtpConnectionState.Error -> {
                fields["reason"] = state.reason
                if (!state.detail.isNullOrBlank()) fields["detail"] = state.detail
            }
            else -> Unit
        }
        diagnosticSink.record(tag = "conn", event = "state", fields = fields)
    }

    private fun recordDeleteOutcome(handleHex: String, result: String, error: Throwable? = null) {
        diagnosticSink.record("sync", "delete_camera", mapOf("handle" to handleHex, "result" to result), error)
    }

    private fun recordUsbDeviceEnumeration(trigger: String) {
        val snapshots = usbManager.deviceList.values
            .sortedBy { it.deviceName }
            .map { AndroidDiagnosticSnapshotCollector.snapshotUsbDevice(usbManager, it) }
        diagnosticSink.recordUsbEnumeration(trigger, snapshots)
    }

    /**
     * Persists imported handles in the per-device sync record.
     *
     * A separate type from the PTP layer so the protocol code never depends on Room.
     */
    private class SyncDeviceHandleStore(private val device: UsbDevice) : ImportedHandleStore {
        override suspend fun load(): List<Int>? = withContext(Dispatchers.IO) {
            val manager = SyncDeviceManager(device)
            val record = manager.getSyncDevice(device)
            if (record?.syncAt == null) null else manager.getIdList(record)
        }

        override suspend fun save(handles: List<Int>) = withContext(Dispatchers.IO) {
            val manager = SyncDeviceManager(device)
            manager.updateDeviceInfo()
            manager.updateIdList(handles)
        }
    }
}
