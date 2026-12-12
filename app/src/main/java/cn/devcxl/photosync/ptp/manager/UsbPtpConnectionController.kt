package cn.devcxl.photosync.ptp.manager

import java.io.File

import android.content.Context
import android.hardware.usb.UsbDevice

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
import timber.log.Timber

import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink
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
 *
 * This controller is the single process-level owner of the session (ADR 0001). A UI host
 * may be rebuilt at any time; nothing here reacts to that, and there is no automatic
 * reconnect path outside an explicit user request.
 *
 * The camera stack itself sits behind [UsbCameraGateway] / [CameraSession], so the same
 * state machine drives the production PTP stack and a scripted stand-in in tests.
 */
class UsbPtpConnectionController internal constructor(
    private val gateway: UsbCameraGateway,
    private val ioDispatcher: CoroutineDispatcher,
    private val diagnosticSink: PtpDiagnosticSink,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val stateMutex = Mutex()
    private val _connectionState = MutableStateFlow<UsbPtpConnectionState>(UsbPtpConnectionState.Idle)
    private val _availableCameras = MutableStateFlow<List<UsbPtpDeviceId>>(emptyList())

    private var currentSession: CameraSession? = null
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

    /**
     * Production entry point: binds the controller to Android USB and the current PTP stack.
     */
    constructor(
        context: Context,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        diagnosticSink: PtpDiagnosticSink = PtpDiagnosticSink.NoOp,
    ) : this(
        gateway = AndroidUsbCameraGateway(context.applicationContext, ioDispatcher, diagnosticSink),
        ioDispatcher = ioDispatcher,
        diagnosticSink = diagnosticSink,
    )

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

    /** Shutter and delete actions on whichever session is current at call time. */
    private val actions = CameraSessionActions(
        sessionProvider = { stateMutex.withLock { currentSession } },
        ioDispatcher = ioDispatcher,
        diagnosticSink = diagnosticSink,
    )

    /**
     * Re-reads the attached cameras. Never connects.
     */
    fun refreshAvailableCameras() {
        scope.launch {
            _availableCameras.value = gateway.attachedCameras()
        }
    }

    /** Connects the first attached camera, asking for USB permission when it is missing. */
    fun connectToAvailableCamera() {
        scope.launch {
            gateway.recordEnumeration("connect_request")
            val deviceId = gateway.attachedCameras().firstOrNull()
            if (deviceId == null) {
                publishConnectionState(UsbPtpConnectionState.Disconnected(null, "no_device"))
                return@launch
            }
            tryStartConnection(deviceId)
        }
    }

    fun onUsbDetached(device: UsbDevice?) {
        scope.launch {
            handleDetached(device?.toUsbPtpDeviceId())
        }
    }

    /**
     * Detach entry point by device id.
     *
     * The USB broadcast receiver resolves a [UsbDevice]; tests drive the same path without
     * constructing one.
     */
    internal fun onCameraDetached(deviceId: UsbPtpDeviceId?) {
        scope.launch {
            handleDetached(deviceId)
        }
    }

    private suspend fun handleDetached(detachedId: UsbPtpDeviceId?) {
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
        _availableCameras.value = gateway.attachedCameras()
    }

    /**
     * Handles the USB permission result.
     *
     * The granted flag is deliberately *not* read from the broadcast. The permission
     * PendingIntent is created with [android.app.PendingIntent.FLAG_IMMUTABLE] (a mutable one
     * with an implicit intent throws on target SDK 34+), while the system injects
     * `EXTRA_DEVICE` and `EXTRA_PERMISSION_GRANTED` at send time — exactly the extras an
     * immutable PendingIntent drops. Reading them reported a granted permission as denied.
     *
     * Instead the device tracked when the permission was requested is re-resolved, and the
     * gateway decides permission from the OS. That is also immune to a forged broadcast.
     */
    fun onUsbPermissionResult() {
        scope.launch {
            val pendingDeviceId = stateMutex.withLock { pendingPermissionDeviceId }
            if (pendingDeviceId == null) {
                Timber.w("USB permission result without a pending request, ignoring")
                return@launch
            }
            when (gateway.permissionFor(pendingDeviceId)) {
                UsbPermission.Missing -> {
                    stateMutex.withLock { pendingPermissionDeviceId = null }
                    gateway.recordPermissionResult("missing_device", pendingDeviceId)
                    publishConnectionState(
                        UsbPtpConnectionState.Error(pendingDeviceId, "permission_missing_device")
                    )
                }
                UsbPermission.Denied -> {
                    stateMutex.withLock { pendingPermissionDeviceId = null }
                    gateway.recordPermissionResult("denied", pendingDeviceId)
                    publishConnectionState(
                        UsbPtpConnectionState.Error(pendingDeviceId, "permission_denied")
                    )
                }
                UsbPermission.Granted -> {
                    gateway.recordPermissionResult("granted", pendingDeviceId)
                    connectInternal(pendingDeviceId)
                }
            }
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

    /** Triggers one host-side still capture; see [CameraSessionActions.remoteCapture]. */
    suspend fun remoteCapture(): Boolean = actions.remoteCapture()

    /** Deletes one photo from the camera; see [CameraSessionActions.deleteOnCamera]. */
    suspend fun deleteOnCamera(objectHandle: Int): CameraDeleteResult = actions.deleteOnCamera(objectHandle)

    fun setFileDownloadPath(path: String?) {
        fileDownloadPath = path
    }

    fun setFileTransferListener(listener: FileTransferListener?) {
        transferListener = listener
    }

    fun setFileDownloadedListener(listener: FileDownloadedListener?) {
        downloadedListener = listener
    }

    private suspend fun tryStartConnection(deviceId: UsbPtpDeviceId): Boolean {
        val shouldSkip = stateMutex.withLock {
            val trackedDevice = currentDeviceId ?: pendingPermissionDeviceId
            shouldSkipConnect(_connectionState.value, trackedDevice, deviceId)
        }
        if (shouldSkip) {
            Timber.i("USB device already managed, skipping reconnect: %s", deviceId.deviceName)
            return true
        }
        if (gateway.permissionFor(deviceId) != UsbPermission.Granted) {
            requestPermission(deviceId)
            return false
        }
        return connectInternal(deviceId)
    }

    private suspend fun requestPermission(deviceId: UsbPtpDeviceId) {
        stateMutex.withLock {
            pendingPermissionDeviceId = deviceId
            publishConnectionState(UsbPtpConnectionState.PermissionRequested(deviceId))
        }
        gateway.requestPermission(deviceId)
    }

    private suspend fun connectInternal(deviceId: UsbPtpDeviceId): Boolean {
        disconnectInternal("reconnect_before_connect", deviceId, resetStateAfterDisconnect = false)
        diagnosticSink.nextSessionTag()
        gateway.recordEnumeration("connect_start")
        stateMutex.withLock {
            currentDeviceId = deviceId
            pendingPermissionDeviceId = null
        }
        publishConnectionState(UsbPtpConnectionState.Connecting(deviceId))

        var produced: CameraSession? = null
        val session = try {
            val created = gateway.openSession(deviceId)
            produced = created
            created.open()
            created
        } catch (e: Exception) {
            runCatching { produced?.close() }
                .onFailure { closeErr -> Timber.w(closeErr, "Failed to close the camera after connect failure") }
            stateMutex.withLock { currentDeviceId = null }
            diagnosticSink.record(
                tag = "conn",
                event = "connect_failed",
                fields = mapOf("bus" to diagnosticSink.sanitizer.sanitizeUsbBusName(deviceId.deviceName)),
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
                currentSession = session
                connectedCameraSupportsDeletion = session.supportsObjectDeletion
                connectedCameraSupportsRemoteCapture = session.supportsRemoteCapture
                true
            }
        }
        if (!stillTracking) {
            runCatching { session.close() }
                .onFailure { closeErr -> Timber.w(closeErr, "Failed to close superseded camera") }
            return false
        }
        // Publish the state before the loop starts, so a listener installed on Connected
        // cannot miss the first import.
        publishConnectionState(UsbPtpConnectionState.Connected(deviceId))
        startSync(session)
        return true
    }

    /**
     * Starts the import loop for [session].
     *
     * The session owns the trigger decision; the controller only supplies the environment it
     * runs in. Launching it after the state is published means a listener set from the UI
     * right after `Connected` already sees the first import.
     */
    private fun startSync(session: CameraSession) {
        val environment = CameraSyncEnvironment(
            downloadDirectory = { fileDownloadPath?.let(::File) },
            transferListener = transferProxy,
            downloadedListener = downloadedProxy,
        )
        syncJob = scope.launch {
            // The camera may have been disconnected between publishing Connected and this
            // job starting; running the loop then would fight the teardown.
            if (stateMutex.withLock { currentSession } !== session) {
                Timber.d("Sync loop skipped, camera was released before it started")
                return@launch
            }
            var failure: Exception? = null
            try {
                session.runSync(environment)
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
                    fields = mapOf("device" to session.deviceId.deviceName),
                    error = it
                )
                releaseAfterSyncFailure(session, it)
            }
        }
    }

    /**
     * Tears the session down after [session]'s sync loop failed.
     *
     * Runs from the loop's own coroutine, so it must not cancel the job it is running in:
     * the cancellation would abort the USB teardown itself.
     *
     * A camera that is simply in a mode without storage (Sony PC Remote) is reported as a
     * mode mismatch instead of a generic sync failure: reconnecting cannot fix it, and the
     * UI needs to tell the user which mode switch is required.
     */
    private suspend fun releaseAfterSyncFailure(session: CameraSession, failure: Exception) {
        val storageUnavailable = failure as? PtpStorageUnavailableException
        disconnectInternal(
            reason = if (storageUnavailable != null) "camera_storage_unavailable" else "sync_failed",
            targetDeviceId = session.deviceId,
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
            if (currentSession == null && currentDeviceId == null && pendingPermissionDeviceId == null) {
                connectedCameraSupportsDeletion = false
                connectedCameraSupportsRemoteCapture = false
                if (resetStateAfterDisconnect && _connectionState.value !is UsbPtpConnectionState.Idle) {
                    publishConnectionState(terminalState(targetDeviceId, reason, errorDetail))
                }
                return
            }
        }
        val sessionToClose: CameraSession?
        val jobToCancel: Job?
        val deviceToDisconnect: UsbPtpDeviceId?
        stateMutex.withLock {
            deviceToDisconnect = targetDeviceId ?: currentDeviceId ?: pendingPermissionDeviceId
            sessionToClose = currentSession
            jobToCancel = syncJob
            if (deviceToDisconnect != null) {
                publishConnectionState(UsbPtpConnectionState.Disconnecting(deviceToDisconnect, reason))
            }
            currentSession = null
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
            sessionToClose?.close()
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
}
