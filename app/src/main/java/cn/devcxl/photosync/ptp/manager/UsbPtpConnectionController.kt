package cn.devcxl.photosync.ptp.manager

import java.io.File

import android.content.Context
import android.hardware.usb.UsbDevice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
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

import cn.devcxl.photosync.data.AppDatabase
import cn.devcxl.photosync.data.entity.PhotoEntity
import cn.devcxl.photosync.ptp.camera.CameraFilePublisher
import cn.devcxl.photosync.ptp.camera.CameraImportJournal
import cn.devcxl.photosync.ptp.camera.CameraImportStoppedException
import cn.devcxl.photosync.ptp.camera.CameraLinkLostException
import cn.devcxl.photosync.ptp.camera.CameraManualMode
import cn.devcxl.photosync.ptp.camera.CameraPhotoIngest
import cn.devcxl.photosync.ptp.camera.SessionSyncRecords
import cn.devcxl.photosync.ptp.camera.SyncImportMode
import cn.devcxl.photosync.ptp.camera.SyncReconcilePlan
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink
import cn.devcxl.photosync.ptp.interfaces.FileDownloadedListener
import cn.devcxl.photosync.ptp.interfaces.FileTransferFinishedListener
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
 *
 * Concurrency: every connect attempt claims an [epoch] under [stateMutex] before it opens
 * anything. A detach, teardown, or newer claim bumps the epoch, so an attempt that resumes
 * after suspension (USB handshake, permission dialog) can no longer install its session or
 * publish over the current one. No lock is held across those suspending calls.
 */
class UsbPtpConnectionController internal constructor(
    private val gateway: UsbCameraGateway,
    private val ioDispatcher: CoroutineDispatcher,
    private val diagnosticSink: PtpDiagnosticSink,
    private val deviceSyncRecords: DeviceSyncRecords? = null,
    /** Single-photo acceptance build; a test can pin the behaviour independently of BuildConfig. */
    private val manualMode: Boolean = CameraManualMode.enabled,
    /** Resolves the selected local photo row; production uses the Room DAO. */
    private val photoLookup: (suspend (Long) -> PhotoEntity?)? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val stateMutex = Mutex()
    private val _connectionState = MutableStateFlow<UsbPtpConnectionState>(UsbPtpConnectionState.Idle)
    private val _availableCameras = MutableStateFlow<List<UsbPtpDeviceId>>(emptyList())

    private var currentSession: CameraSession? = null
    private var currentDeviceId: UsbPtpDeviceId? = null
    private var pendingPermissionDeviceId: UsbPtpDeviceId? = null
    private var pendingPermissionAttempt = 0L
    private var syncJob: Job? = null

    /** Ownership generation; guarded by [stateMutex]. Bumped by every claim and teardown. */
    private var epoch = 0L

    @Volatile
    private var transferListener: FileTransferListener? = null

    @Volatile
    private var downloadedListener: FileDownloadedListener? = null

    @Volatile
    private var transferFinishedListener: FileTransferFinishedListener? = null

    @Volatile
    private var fileDownloadPath: String? = null

    /** Commits incremental imports; wired by the app, null on the old stack. */
    @Volatile
    private var photoIngest: CameraPhotoIngest? = null

    /** Durable import journal used by the polling loop and its recovery pass. */
    @Volatile
    private var photoJournal: CameraImportJournal? = null

    /** Publisher that also checks the photo table before reusing a path. */
    @Volatile
    private var photoPublisher: CameraFilePublisher? = null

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

    /** Model/storage cached from the current session; null for the legacy stack. */
    @Volatile
    private var connectedCameraInfo: CameraSessionInfo? = null

    /** Records resolved for the current session; used to verify and clear camera deletes. */
    @Volatile
    private var connectedSyncRecords: SessionSyncRecords? = null

    /**
     * Production entry point: binds the controller to Android USB and the current PTP stack.
     */
    constructor(
        context: Context,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        diagnosticSink: PtpDiagnosticSink = PtpDiagnosticSink.NoOp,
    ) : this(
        gateway = CameraStackGatewayFactory.create(context.applicationContext, ioDispatcher, diagnosticSink),
        ioDispatcher = ioDispatcher,
        diagnosticSink = diagnosticSink,
        deviceSyncRecords = AndroidDeviceSyncRecords(context.applicationContext, ioDispatcher),
        photoLookup = { photoId ->
            AppDatabase.getInstance(context.applicationContext).photoDao().getById(photoId)
        },
    )

    /** Current connection state, rendered by the UI without polling. */
    val connectionState: StateFlow<UsbPtpConnectionState> = _connectionState.asStateFlow()

    /**
     * Cameras currently attached, as last seen by [refreshAvailableCameras].
     *
     * Presence only: an empty list does not mean disconnected, and a non-empty one does
     * not mean connected.
     */
    val availableCameras: StateFlow<List<UsbPtpDeviceId>> = _availableCameras.asStateFlow()

    /**
     * Suspected photos waiting for the user's decision, empty when there are none.
     *
     * Filled from the records after the connected session's first reconciliation and cleared
     * on disconnect. Each id is only valid for the session snapshot that published it; a new
     * publish regenerates ids, so a stale screen cannot act on a different object.
     */
    val pendingPhotos: StateFlow<List<PendingPhoto>>
        get() = pendingPhotoChannel.pendingPhotos

    /** Serializes import/mark, re-reads the latest snapshot and keeps the flow in step. */
    private val pendingPhotoChannel = PendingPhotoChannel(
        ioDispatcher = ioDispatcher,
        isCurrentOwner = ::isCurrentOwner,
        downloadDirectory = { fileDownloadPath?.let(::File) },
        diagnosticSink = diagnosticSink,
        manualSingleJpeg = manualMode,
    )

    /** Forwards progress to whichever listener is set now, not the one set at connect. */
    private val transferProxy = FileTransferListener { handle, total, transferred ->
        transferListener?.onFileTransfer(handle, total, transferred)
    }

    private val downloadedProxy = FileDownloadedListener { handle, file, duration ->
        downloadedListener?.onFileDownloaded(handle, file, duration)
    }

    /** Ends UI transfer state for the new stack without re-running the old ingest listener. */
    private val transferFinishedProxy = FileTransferFinishedListener { success ->
        transferFinishedListener?.onFileTransferFinished(success)
    }

    /** Shutter and delete actions on whichever session is current at call time. */
    private val actions = CameraSessionActions(
        sessionProvider = { stateMutex.withLock { currentSession } },
        ioDispatcher = ioDispatcher,
        diagnosticSink = diagnosticSink,
    )

    /** Runs the import loop and reports failures back through [releaseAfterSyncFailure]. */
    private val syncLoop = CameraSyncLoop(
        diagnosticSink = diagnosticSink,
        isCurrentOwner = ::isCurrentOwner,
        onFailed = ::releaseAfterSyncFailure,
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

    /**
     * Handles a USB detach broadcast.
     *
     * Detaching the managed device, or one whose permission request is still pending, ends
     * that claim. Detaching an unrelated device changes nothing.
     */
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
            disconnectInternal("usb_detached", shouldDisconnect, expectedDevice = shouldDisconnect)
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
     * A result that arrives after the request was superseded or unplugged is ignored rather
     * than opening a session the user no longer asked for.
     */
    fun onUsbPermissionResult() {
        scope.launch {
            val pending = stateMutex.withLock {
                val deviceId = pendingPermissionDeviceId ?: return@withLock null
                PendingPermission(deviceId = deviceId, attempt = pendingPermissionAttempt)
            }
            if (pending == null) {
                Timber.w("USB permission result without a pending request, ignoring")
                return@launch
            }
            when (gateway.permissionFor(pending.deviceId)) {
                UsbPermission.Missing ->
                    failPendingPermission(pending, "permission_missing_device", "missing_device")
                UsbPermission.Denied ->
                    failPendingPermission(pending, "permission_denied", "denied")
                UsbPermission.Granted -> {
                    val claim = claimConnection(
                        deviceId = pending.deviceId,
                        requirePending = pending,
                    ) ?: return@launch
                    gateway.recordPermissionResult("granted", pending.deviceId)
                    dismissPrevious(claim)
                    establishSession(claim)
                }
            }
        }
    }

    /** Ends the current session explicitly; the camera is released so it can shoot again. */
    fun disconnect(reason: String = "manual_disconnect") {
        scope.launch {
            disconnectInternal(reason, null)
        }
    }

    /** Whether the connected camera can delete objects at all. */
    fun canDeleteOnCamera(): Boolean = connectedCameraSupportsDeletion

    /** Whether the connected camera can be triggered from the host. */
    fun canRemoteCapture(): Boolean = connectedCameraSupportsRemoteCapture

    /** Model and storage read from the current session, or null for the legacy stack. */
    internal fun cameraInfo(): CameraSessionInfo? = connectedCameraInfo

    /** Triggers one host-side still capture; see [CameraSessionActions.remoteCapture]. */
    suspend fun remoteCapture(): Boolean = actions.remoteCapture()

    /**
     * Deletes one photo from the camera without local photo binding.
     *
     * Kept for the old stack. The new handle stack refuses this overload because deletion
     * must be tied to a selected local photo id/file and its imported metadata.
     */
    suspend fun deleteOnCamera(objectHandle: Int): CameraDeleteResult {
        val start = stateMutex.withLock {
            val session = currentSession ?: return@withLock null
            DeleteStart(
                session = session,
                epoch = epoch,
                deviceId = currentDeviceId,
                serialNumber = connectedCameraInfo?.serialNumber,
                records = connectedSyncRecords,
            )
        } ?: return CameraDeleteResult.NotConnected
        if (start.session.supportsHandleLedgerDeletion) {
            return CameraDeleteResult.Failed("photo_binding_required")
        }
        return stateMutex.withLock {
            if (currentSession !== start.session || epoch != start.epoch) {
                return@withLock CameraDeleteResult.Failed("session_changed")
            }
            actions.deleteOnCamera(
                session = start.session,
                objectHandle = objectHandle,
            )
        }
    }

    /**
     * Deletes one user-selected local photo's camera original.
     *
     * The request is bound to photoId, the fixed current session/epoch, the selected local
     * row/file (name and size), and the persisted import metadata for that session's device
     * key and storage+handle. Verification and native delete run while holding the session
     * ownership lock so a disconnect/reconnect cannot swap the session between checks; the
     * immutable verified snapshot is passed straight to native delete.
     */
    suspend fun deleteOnCamera(request: CameraDeleteRequest): CameraDeleteResult {
        val start = stateMutex.withLock {
            val session = currentSession ?: return@withLock null
            DeleteStart(
                session = session,
                epoch = epoch,
                deviceId = currentDeviceId,
                serialNumber = connectedCameraInfo?.serialNumber,
                records = connectedSyncRecords,
            )
        } ?: return CameraDeleteResult.NotConnected
        if (!start.session.supportsHandleLedgerDeletion) {
            return stateMutex.withLock {
                if (currentSession !== start.session || epoch != start.epoch) {
                    return@withLock CameraDeleteResult.Failed("session_changed")
                }
                actions.deleteOnCamera(
                    session = start.session,
                    objectHandle = request.objectHandle,
                )
            }
        }
        val binding = bindLocalPhotoForDelete(request)
        if (binding.problem != null) {
            return CameraDeleteResult.Failed(binding.problem)
        }
        val local = requireNotNull(binding.binding)
        val records = start.records ?: resolveRecordsForDelete(start)
        return stateMutex.withLock {
            if (currentSession !== start.session || epoch != start.epoch) {
                return@withLock CameraDeleteResult.Failed("session_changed")
            }
            actions.deleteOnCamera(
                session = start.session,
                objectHandle = request.objectHandle,
                expectedProvider = {
                    records?.expectedObjectForPhoto(request.photoId)
                },
                requireMetadataMatch = true,
                localFileName = local.fileName,
                localSizeBytes = local.fileSizeBytes,
                onDeleted = { expected ->
                    val storageKey = expected.storageKey?.takeIf { it.isNotBlank() }
                        ?: return@deleteOnCamera false
                    records?.recordDeletedHandle(request.objectHandle, storageKey) == true
                },
            )
        }
    }

    private data class DeleteStart(
        val session: CameraSession,
        val epoch: Long,
        val deviceId: UsbPtpDeviceId?,
        val serialNumber: String?,
        val records: SessionSyncRecords?,
    )

    private data class LocalDeleteBinding(
        val fileName: String,
        val fileSizeBytes: Long,
    )

    private data class DeleteBindingResult(
        val binding: LocalDeleteBinding? = null,
        val problem: String? = null,
    )

    private suspend fun bindLocalPhotoForDelete(request: CameraDeleteRequest): DeleteBindingResult {
        if (request.photoId <= 0L) return DeleteBindingResult(problem = "photo_id_invalid")
        val file = File(request.localPath)
        if (!file.isAbsolute || !file.isFile) {
            return DeleteBindingResult(problem = "local_file_missing")
        }
        val actualName = file.name
        val actualSize = file.length()
        if (actualName.isBlank() || actualSize <= 0L) {
            return DeleteBindingResult(problem = "local_file_invalid")
        }
        if (!request.localName.isNullOrBlank() && request.localName != actualName) {
            return DeleteBindingResult(problem = "local_name_mismatch")
        }
        if (request.localSizeBytes != null && request.localSizeBytes != actualSize) {
            return DeleteBindingResult(problem = "local_size_mismatch")
        }
        val lookup = photoLookup ?: return DeleteBindingResult(problem = "photo_row_unavailable")
        val row = lookup(request.photoId) ?: return DeleteBindingResult(problem = "photo_row_missing")
        if (row.objectHandle != request.objectHandle) {
            return DeleteBindingResult(problem = "photo_handle_mismatch")
        }
        if (row.path != request.localPath) {
            return DeleteBindingResult(problem = "photo_path_mismatch")
        }
        if (row.name != actualName) {
            return DeleteBindingResult(problem = "photo_row_name_mismatch")
        }
        val declaredName = request.localName?.takeIf { it.isNotBlank() } ?: actualName
        if (declaredName != actualName) {
            return DeleteBindingResult(problem = "local_name_mismatch")
        }
        return DeleteBindingResult(
            binding = LocalDeleteBinding(fileName = actualName, fileSizeBytes = actualSize),
        )
    }

    /** Resolves records for the captured session snapshot without taking the state lock. */
    private suspend fun resolveRecordsForDelete(start: DeleteStart): SessionSyncRecords? {
        val provider = deviceSyncRecords ?: return null
        val deviceId = start.deviceId ?: start.session.deviceId
        val resolved = try {
            provider.forDevice(deviceId, start.serialNumber)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Unable to resolve records for camera delete")
            null
        } ?: return null
        return resolved.withMode(SyncImportMode.HANDLE_AUTOMATIC)
    }

    /**
     * Imports the selected suspected photos and removes only the ones that succeeded.
     *
     * Serialized with [markPendingPhotosHandled]: concurrent taps cannot download the same
     * instance twice. Only instances the current enumeration shows are acted on; anything
     * else stays queued. A stale id returns false without touching the camera.
     *
     * @return true only when every requested id was imported and recorded
     */
    suspend fun importPendingPhotos(ids: Set<String>): Boolean = pendingPhotoChannel.importSelected(ids)

    /**
     * Marks the selected suspected photos as handled in the current snapshot.
     *
     * Nothing is downloaded and no camera original is touched. Instances the snapshot no
     * longer shows stay queued and make this return false.
     *
     * @return true only when every requested id was visible and resolved
     */
    suspend fun markPendingPhotosHandled(ids: Set<String>): Boolean = pendingPhotoChannel.markHandled(ids)

    /** Sets where imported photos are written; resolved per import, so it may change mid-session. */
    fun setFileDownloadPath(path: String?) {
        fileDownloadPath = path
    }

    /**
     * Wires the adapter that commits an incremental download as a library photo.
     *
     * Internal because the narrow ingest port is a manager-layer seam; the app installs the
     * adapter once and every later connection sees it through the sync environment.
     */
    internal fun setPhotoIngest(ingest: CameraPhotoIngest?) {
        photoIngest = ingest
    }

    /** Wires the durable import journal used by the incremental loop and recovery. */
    internal fun setCameraImportJournal(journal: CameraImportJournal?) {
        photoJournal = journal
    }

    /** Wires the publisher that excludes paths already registered in the photo table. */
    internal fun setCameraImportPublisher(publisher: CameraFilePublisher?) {
        photoPublisher = publisher
    }

    /** Replaces the progress listener; null stops delivery. */
    fun setFileTransferListener(listener: FileTransferListener?) {
        transferListener = listener
    }

    /** Replaces the completion listener; null stops delivery. */
    fun setFileDownloadedListener(listener: FileDownloadedListener?) {
        downloadedListener = listener
    }

    /** Replaces the transfer-finished listener used by the new stack; null stops delivery. */
    fun setFileTransferFinishedListener(listener: FileTransferFinishedListener?) {
        transferFinishedListener = listener
    }

    private suspend fun tryStartConnection(deviceId: UsbPtpDeviceId) {
        val permission = stateMutex.withLock {
            val trackedDevice = currentDeviceId ?: pendingPermissionDeviceId
            if (shouldSkipConnect(_connectionState.value, trackedDevice, deviceId)) {
                return
            }
            gateway.permissionFor(deviceId)
        }
        if (permission != UsbPermission.Granted) {
            requestPermission(deviceId)
            return
        }
        val claim = claimConnection(deviceId, requirePending = null) ?: return
        dismissPrevious(claim)
        establishSession(claim)
    }

    private suspend fun requestPermission(deviceId: UsbPtpDeviceId) {
        val accepted = stateMutex.withLock {
            val trackedDevice = currentDeviceId ?: pendingPermissionDeviceId
            if (shouldSkipConnect(_connectionState.value, trackedDevice, deviceId)) {
                return
            }
            pendingPermissionDeviceId = deviceId
            pendingPermissionAttempt += 1
            publishConnectionState(UsbPtpConnectionState.PermissionRequested(deviceId))
            true
        }
        if (accepted) {
            gateway.requestPermission(deviceId)
        }
    }

    /**
     * Takes ownership for one connect attempt.
     *
     * Runs entirely under [stateMutex] and does no suspending work: it either rejects the
     * attempt or returns the claim plus the session/job it displaced (closed by the caller,
     * outside the lock). [requirePending] makes a permission result apply only to the exact
     * request it answers.
     */
    private suspend fun claimConnection(
        deviceId: UsbPtpDeviceId,
        requirePending: PendingPermission?,
    ): ConnectionClaim? {
        val claim = stateMutex.withLock {
            if (requirePending != null) {
                if (pendingPermissionDeviceId != requirePending.deviceId ||
                    pendingPermissionAttempt != requirePending.attempt
                ) {
                    return@withLock null
                }
            } else {
                val trackedDevice = currentDeviceId ?: pendingPermissionDeviceId
                if (shouldSkipConnect(_connectionState.value, trackedDevice, deviceId)) {
                    return@withLock null
                }
            }
            val previousSession = currentSession
            val previousJob = syncJob
            // Stop the old loop while still holding the lock: it is not suspending work and
            // prevents a stale failure handler from racing the new claim.
            previousJob?.cancel()
            currentSession = null
            syncJob = null
            currentDeviceId = deviceId
            pendingPermissionDeviceId = null
            connectedCameraSupportsDeletion = false
            connectedCameraSupportsRemoteCapture = false
            connectedCameraInfo = null
            connectedSyncRecords = null
            epoch += 1
            publishConnectionState(UsbPtpConnectionState.Connecting(deviceId))
            ConnectionClaim(
                deviceId = deviceId,
                epoch = epoch,
                previousSession = previousSession,
            )
        }
        claim?.previousSession?.let { previous -> pendingPhotoChannel.clear(previous) }
        return claim
    }

    /** Closes the session a claim displaced, outside the state lock. */
    private suspend fun dismissPrevious(claim: ConnectionClaim) {
        val previous = claim.previousSession ?: return
        try {
            previous.close()
        } catch (e: CancellationException) {
            throw e
        } catch (e: PtpException) {
            Timber.w(e, "Failed to close the superseded session")
        } catch (e: Exception) {
            Timber.w(e, "Unexpected failure closing the superseded session")
        }
    }

    /**
     * Opens [claim]'s session and installs it only if the claim still owns the connection.
     *
     * The handshake suspends; an unplug or newer claim during it bumps the epoch, so the
     * late completion closes its own session instead of overwriting the current owner.
     */
    private suspend fun establishSession(claim: ConnectionClaim) {
        diagnosticSink.nextSessionTag()
        gateway.recordEnumeration("connect_start")
        var produced: CameraSession? = null
        var sessionInfo: CameraSessionInfo? = null
        val session = try {
            val created = gateway.openSession(claim.deviceId)
            produced = created
            created.open()
            sessionInfo = created.describeCamera()
            created
        } catch (e: CancellationException) {
            runCatching { produced?.close() }
            throw e
        } catch (e: Exception) {
            runCatching { produced?.close() }
                .onFailure { closeErr -> Timber.w(closeErr, "Failed to close the camera after connect failure") }
            val stillOwner = stateMutex.withLock {
                if (epoch != claim.epoch) {
                    false
                } else {
                    currentDeviceId = null
                    connectedCameraSupportsDeletion = false
                    connectedCameraSupportsRemoteCapture = false
                    connectedCameraInfo = null
                    connectedSyncRecords = null
                    // Commit the failure state under the same lock as the ownership check:
                    // otherwise a detach/reconnect can land between them and be overwritten.
                    publishConnectionState(
                        UsbPtpConnectionState.Error(claim.deviceId, "connect_failed", e.message)
                    )
                    true
                }
            }
            if (stillOwner) {
                diagnosticSink.record(
                    tag = "conn",
                    event = "connect_failed",
                    fields = mapOf(
                        "bus" to diagnosticSink.sanitizer.sanitizeUsbBusName(claim.deviceId.deviceName)
                    ),
                    error = e
                )
            }
            Timber.e(e, "connectInternal failed")
            return
        }

        val jobToStart = stateMutex.withLock {
            if (epoch != claim.epoch || currentDeviceId != claim.deviceId) {
                null
            } else {
                currentSession = session
                connectedCameraSupportsDeletion = session.supportsObjectDeletion
                connectedCameraSupportsRemoteCapture = session.supportsRemoteCapture
                connectedCameraInfo = sessionInfo
                // Publish Connected and register the loop in the same commit as the install,
                // so a detach cannot slip in between and then be overwritten by Connected.
                publishConnectionState(UsbPtpConnectionState.Connected(claim.deviceId))
                val job = startSync(session, claim.deviceId, claim.epoch, sessionInfo, CoroutineStart.LAZY)
                syncJob = job
                job
            }
        }
        if (jobToStart == null) {
            runCatching { session.close() }
                .onFailure { closeErr -> Timber.w(closeErr, "Failed to close superseded camera") }
            return
        }
        // Start outside the lock. Preparation (catalogue, records, reconciliation) runs
        // inside this job, so a detach cancels it too. If a detach already cancelled the lazy
        // job, start() is a no-op and the loop never touches the released session.
        jobToStart.start()
    }

    /**
     * Builds the import loop for [session] without running it.
     *
     * The caller registers the returned job while holding the state lock and starts it
     * outside the lock; a detach that cancels the job before `start()` prevents the loop
     * from ever touching the released session.
     */
    private fun startSync(
        session: CameraSession,
        deviceId: UsbPtpDeviceId,
        claimedEpoch: Long,
        sessionInfo: CameraSessionInfo?,
        start: CoroutineStart,
    ): Job = syncLoop.launch(
        scope = scope,
        session = session,
        claimedEpoch = claimedEpoch,
        environment = { prepareEnvironment(session, deviceId, claimedEpoch, sessionInfo) },
        start = start,
    )

    /**
     * Prepares one sync loop, inside the job that owns it.
     *
     * The catalogue is checked first: the old stack returns null and the provider is never
     * consulted, so its connect path gains no database read. A session that can enumerate
     * needs its records — a missing or failing provider throws [SyncRecordsUnavailableException]
     * and the loop fails closed before anything is downloaded. Reconciliation happens here,
     * so an unplug cancels it along with the loop.
     *
     * @return null when the session stopped being the current owner; the job then exits
     *   without touching state, because the teardown that released it already published.
     */
    private suspend fun prepareEnvironment(
        session: CameraSession,
        deviceId: UsbPtpDeviceId,
        claimedEpoch: Long,
        sessionInfo: CameraSessionInfo?,
    ): CameraSyncEnvironment? {
        // A stack that can prove real handles selects the automatic path by returning a
        // handle catalogue. Only that path bypasses the confirmation queue; a stack without
        // handles keeps its existing behaviour until it is wired deliberately.
        val handleCatalogue = if (session.newStackImportAllowed) {
            session.handleObjectCatalogue()
        } else {
            null
        }
        val automatic = handleCatalogue != null
        val catalogue = handleCatalogue ?: session.objectCatalogue()
        var records: SessionSyncRecords? = null
        var plan: SyncReconcilePlan? = null
        if (catalogue != null) {
            val resolved = resolveRecordsOrFail(deviceId, sessionInfo?.serialNumber).withMode(
                if (automatic) SyncImportMode.HANDLE_AUTOMATIC else SyncImportMode.CONFIRMATION,
            )
            try {
                resolved.prepare()
                if (!isCurrentOwner(session, claimedEpoch)) return null
                var reconciled = resolved.reconcile(catalogue)
                if (!isCurrentOwner(session, claimedEpoch)) return null
                if (!automatic && manualMode && !reconciled.ledgerUnreadable) {
                    // First connect normally baselines the card. The acceptance build is
                    // user-driven, so it must show the visible JPEGs even with no history.
                    val manualPending = resolved.queueVisibleForManualDecision(catalogue)
                    if (manualPending.isNotEmpty()) {
                        reconciled = reconciled.copy(pending = manualPending)
                    }
                    diagnosticSink.record(
                        tag = "conn",
                        event = "manual_pending_published",
                        fields = mapOf("count" to manualPending.size),
                    )
                }
                plan = reconciled
                pendingPhotoChannel.publish(session, claimedEpoch, resolved, catalogue, reconciled)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SyncRecordsUnavailableException) {
                throw e
            } catch (e: Exception) {
                // A records write that did not land leaves us unable to know the card; fail
                // closed exactly like a missing provider.
                throw SyncRecordsUnavailableException(e)
            }
            if (!isCurrentOwner(session, claimedEpoch)) return null
            records = resolved
            stateMutex.withLock {
                if (currentSession === session && epoch == claimedEpoch) {
                    connectedSyncRecords = resolved
                }
            }
        }
        if (!isCurrentOwner(session, claimedEpoch)) return null
        return CameraSyncEnvironment(
            downloadDirectory = { fileDownloadPath?.let(::File) },
            transferListener = transferProxy,
            downloadedListener = downloadedProxy,
            transferFinishedListener = transferFinishedProxy,
            syncRecords = records,
            initialPlan = plan,
            initialEnumeration = catalogue,
            photoIngest = photoIngest,
            photoJournal = photoJournal,
            photoPublisher = photoPublisher,
            diagnosticSink = diagnosticSink,
            handleAutoSync = automatic,
            newStackImportAllowed = session.newStackImportAllowed,
            // An automatic handle session must not publish event candidates into a queue it
            // never reads; the event path either imports by handle or leaves the object alone.
            pendingCandidateSink = if (automatic) {
                null
            } else {
                { entry -> pendingPhotoChannel.publishAdditional(session, claimedEpoch, entry) }
            },
        )
    }

    /**
     * Resolves the new stack's records for [deviceId], or fails the session.
     *
     * A provider that is absent, returns null or throws means "we cannot know what is on the
     * card"; continuing would import blindly, so this throws instead of degrading.
     */
    private suspend fun resolveRecordsOrFail(
        deviceId: UsbPtpDeviceId,
        ptpSerial: String?,
    ): SessionSyncRecords {
        val provider = deviceSyncRecords ?: throw SyncRecordsUnavailableException()
        return try {
            provider.forDevice(deviceId, ptpSerial) ?: throw SyncRecordsUnavailableException()
        } catch (e: CancellationException) {
            throw e
        } catch (e: SyncRecordsUnavailableException) {
            throw e
        } catch (e: Exception) {
            throw SyncRecordsUnavailableException(e)
        }
    }

    private suspend fun isCurrentOwner(session: CameraSession, claimedEpoch: Long): Boolean =
        stateMutex.withLock { currentSession === session && epoch == claimedEpoch }

    /**
     * Tears the session down after [session]'s sync loop failed.
     *
     * Runs from the loop's own coroutine, so it must not cancel the job it is running in:
     * the cancellation would abort the USB teardown itself. The failure is acted on only
     * while [session] is still the owner; a teardown already in flight when a newer claim
     * installs another session does not publish over it.
     *
     * A camera that is simply in a mode without storage (Sony PC Remote) is reported as a
     * mode mismatch instead of a generic sync failure: reconnecting cannot fix it, and the
     * UI needs to tell the user which mode switch is required.
     */
    private suspend fun releaseAfterSyncFailure(
        session: CameraSession,
        claimedEpoch: Long,
        failure: Exception,
    ) {
        val storageUnavailable = failure as? PtpStorageUnavailableException
        val recordsUnavailable = failure as? SyncRecordsUnavailableException
        val ingestUnavailable = failure as? CameraIngestUnavailableException
        val handleUnavailable = failure as? CameraHandleSyncUnavailableException
        val linkLost = failure as? CameraLinkLostException
        val importStopped = failure as? CameraImportStoppedException
        disconnectInternal(
            reason = when {
                linkLost != null -> "camera_link_lost"
                importStopped != null -> "sync_import_failed"
                ingestUnavailable != null -> "sync_ingest_unavailable"
                handleUnavailable != null -> "sync_handle_unavailable"
                recordsUnavailable != null -> "sync_records_failed"
                storageUnavailable != null -> "camera_storage_unavailable"
                else -> "sync_failed"
            },
            targetDeviceId = session.deviceId,
            cancelSync = false,
            errorDetail = storageUnavailable?.message,
            expectedSession = session,
            expectedEpoch = claimedEpoch,
        )
    }

    /**
     * Ends the owned session.
     *
     * [expectedSession]/[expectedEpoch]/[expectedDevice] let a caller act only if the state
     * it read is still current, so a late detach or a stale sync failure cannot tear down a
     * newer session. The terminal state is published only while the teardown still owns the
     * epoch, so a reconnect that happens while the old session is closing keeps its state.
     */
    private suspend fun disconnectInternal(
        reason: String,
        targetDeviceId: UsbPtpDeviceId?,
        resetStateAfterDisconnect: Boolean = true,
        cancelSync: Boolean = true,
        errorDetail: String? = null,
        expectedSession: CameraSession? = null,
        expectedEpoch: Long? = null,
        expectedDevice: UsbPtpDeviceId? = null,
    ) {
        val teardown: Teardown = stateMutex.withLock {
            if (expectedSession != null &&
                (currentSession !== expectedSession || (expectedEpoch != null && epoch != expectedEpoch))
            ) {
                return
            }
            if (expectedDevice != null &&
                currentDeviceId != expectedDevice && pendingPermissionDeviceId != expectedDevice
            ) {
                return
            }
            if (currentSession == null && currentDeviceId == null && pendingPermissionDeviceId == null) {
                connectedCameraSupportsDeletion = false
                connectedCameraSupportsRemoteCapture = false
                connectedCameraInfo = null
                connectedSyncRecords = null
                if (resetStateAfterDisconnect && _connectionState.value !is UsbPtpConnectionState.Idle) {
                    publishConnectionState(terminalState(targetDeviceId, reason, errorDetail))
                }
                return
            }
            val deviceToDisconnect = targetDeviceId ?: currentDeviceId ?: pendingPermissionDeviceId
            val sessionToClose = currentSession
            val jobToCancel = syncJob
            if (deviceToDisconnect != null) {
                publishConnectionState(UsbPtpConnectionState.Disconnecting(deviceToDisconnect, reason))
            }
            currentSession = null
            currentDeviceId = null
            pendingPermissionDeviceId = null
            syncJob = null
            connectedCameraSupportsDeletion = false
            connectedCameraSupportsRemoteCapture = false
            connectedCameraInfo = null
            connectedSyncRecords = null
            epoch += 1
            Teardown(
                device = deviceToDisconnect,
                session = sessionToClose,
                job = jobToCancel,
                epoch = epoch,
            )
        }

        teardown.session?.let { released -> pendingPhotoChannel.clear(released) }
        if (cancelSync) {
            teardown.job?.cancel()
        }
        try {
            teardown.session?.close()
        } catch (e: CancellationException) {
            throw e
        } catch (e: PtpException) {
            Timber.w(e, "disconnectInternal close failed")
        } catch (e: Exception) {
            Timber.w(e, "disconnectInternal unexpected close failure")
        }

        if (resetStateAfterDisconnect) {
            stateMutex.withLock {
                if (epoch == teardown.epoch) {
                    publishConnectionState(terminalState(teardown.device, reason, errorDetail))
                }
            }
        }
    }

    private suspend fun failPendingPermission(
        pending: PendingPermission,
        reason: String,
        outcome: String,
    ) {
        val stillPending = stateMutex.withLock {
            if (pendingPermissionDeviceId != pending.deviceId ||
                pendingPermissionAttempt != pending.attempt
            ) {
                false
            } else {
                pendingPermissionDeviceId = null
                // Clear the request and publish the failure as one state commit, so a
                // detach cannot land between them and be overwritten by this error.
                publishConnectionState(UsbPtpConnectionState.Error(pending.deviceId, reason))
                true
            }
        }
        if (!stillPending) return
        gateway.recordPermissionResult(outcome, pending.deviceId)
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

    /** The permission request a result must still match to be acted on. */
    private data class PendingPermission(val deviceId: UsbPtpDeviceId, val attempt: Long)

    /** Ownership taken by one connect attempt. */
    private data class ConnectionClaim(
        val deviceId: UsbPtpDeviceId,
        val epoch: Long,
        val previousSession: CameraSession?,
    )

    /** What a teardown detached from the controller, acted on outside the lock. */
    private data class Teardown(
        val device: UsbPtpDeviceId?,
        val session: CameraSession?,
        val job: Job?,
        val epoch: Long,
    )
}
