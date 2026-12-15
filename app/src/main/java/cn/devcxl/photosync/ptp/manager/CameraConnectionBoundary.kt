package cn.devcxl.photosync.ptp.manager

import java.io.File

import cn.devcxl.photosync.data.sync.SyncPendingEntry
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.ptp.camera.CameraEnumeration
import cn.devcxl.photosync.ptp.camera.CameraFilePublisher
import cn.devcxl.photosync.ptp.camera.CameraImportJournal
import cn.devcxl.photosync.ptp.camera.CameraObjectSource
import cn.devcxl.photosync.ptp.camera.CameraPhotoIngest
import cn.devcxl.photosync.ptp.camera.SessionSyncRecords
import cn.devcxl.photosync.ptp.camera.SyncReconcilePlan
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink
import cn.devcxl.photosync.ptp.interfaces.FileDownloadedListener
import cn.devcxl.photosync.ptp.interfaces.FileTransferFinishedListener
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
    val name: String? = null,
    val folder: String? = null,
    val sizeBytes: Long? = null,
    val modifiedEpochSeconds: Long? = null,
    val objectFormat: Int? = null,
    /** Opaque immutable proof returned by the session and passed straight back to delete. */
    val proof: Any? = null,
)

/** One storage the connected camera exposes to the session layer. */
internal data class CameraStorageInfo(
    val label: String,
    val description: String,
    val readOnly: Boolean,
    val capacityKb: Long,
    val freeKb: Long,
)

/** Model, serial and storage information read once when a session opens. */
internal data class CameraSessionInfo(
    val model: String,
    val storages: List<CameraStorageInfo>,
    /** PTP DeviceInfo.SerialNumber from the session, or null when unavailable/blank. */
    val serialNumber: String? = null,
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
     * Ends the UI transfer state on every new-stack transfer exit, including failure and
     * cancellation. Kept separate from [downloadedListener] so the old ingest path never runs
     * twice.
     */
    val transferFinishedListener: FileTransferFinishedListener = FileTransferFinishedListener { _ -> },
    /**
     * The new stack's record handling for this device, resolved by the controller inside the
     * session's own sync job before the loop starts.
     *
     * Null for a session without an object catalogue (the old stack), which never consults
     * the records provider and keeps reading and writing the legacy `SyncDevice` row itself.
     * A new-stack session reconciles against this before importing anything.
     */
    val syncRecords: SessionSyncRecords? = null,
    /** The first-connect reconciliation the controller already ran for this session. */
    val initialPlan: SyncReconcilePlan? = null,
    /** The enumeration that reconciliation used; seeds the loop's creation evidence. */
    val initialEnumeration: CameraEnumeration? = null,
    /** Commits downloaded files; null when the app did not wire an ingest adapter. */
    val photoIngest: CameraPhotoIngest? = null,
    /** Durable import journal; null when the app did not wire recovery storage. */
    val photoJournal: CameraImportJournal? = null,
    /** Publisher that also excludes paths already owned by a photo row. */
    val photoPublisher: CameraFilePublisher? = null,
    /** Diagnostics for the loop; the old stack never reads it. */
    val diagnosticSink: PtpDiagnosticSink = PtpDiagnosticSink.NoOp,
    /**
     * True when this session selected the real-handle automatic path.
     *
     * A handle session never creates, reads or resolves the confirmation queue, including the
     * first connect and vendor events; its source must therefore list the same handle-bearing
     * descriptors the catalogue was reconciled with.
     */
    val handleAutoSync: Boolean = false,
    /** Explicit session permission for new-stack import and recovery. */
    val newStackImportAllowed: Boolean = false,
    /** Publishes a weakly identified event candidate into the live confirmation snapshot. */
    val pendingCandidateSink: (suspend (SyncPendingEntry) -> Unit)? = null,
    /** Filled by the common recovery pass before the session's chosen loop starts. */
    var recoveredKeys: Set<SyncRecordKey> = emptySet(),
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

    /**
     * True when delete must be checked against the new stack's persisted object metadata
     * and a successful delete must remove that record. The old PTP stack keeps false.
     */
    val supportsHandleLedgerDeletion: Boolean get() = false

    /**
     * Explicit permission to run the new stack's import/recovery path for this session.
     *
     * This is a session capability, not an inference from a present record: the old stack,
     * release builds and read-only debug sessions all keep it false.
     */
    val newStackImportAllowed: Boolean get() = false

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
     * Same delete bound to the immutable snapshot just verified by [objectSnapshot].
     *
     * Sessions that need native revalidation of the exact verified row override this; the
     * default keeps the legacy handle path unchanged.
     */
    suspend fun deleteObject(handle: Int, snapshot: CameraObjectSnapshot): Int =
        deleteObject(handle)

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
     * Binds the current selectable manual snapshot.
     *
     * The manual acceptance flow may import one explicitly selected JPEG from the active
     * session snapshot even when the device identity is not stable. A later publish binds a
     * new token; imports that still carry an older token are rejected.
     */
    fun bindManualSnapshot(token: String) = Unit

    /**
     * Imports one explicitly selected JPEG from the currently bound manual snapshot.
     *
     * This path is for the manual acceptance build only. It must not write the cross-session
     * identity ledger, fabricate a strong identity, or touch the camera original. A null
     * result means the session does not support this path.
     */
    suspend fun importManualSnapshotObject(
        key: SyncRecordKey,
        snapshotToken: String,
    ): Boolean? = null

    /**
     * The objects this session can enumerate, or null when it has no such capability.
     *
     * Only a new-stack session implements this. The old stack keeps its own handle-based
     * loop, so its default null means the first-connect record reconciliation does nothing
     * and costs it no extra camera call.
     */
    suspend fun objectCatalogue(): CameraEnumeration? = null

    /**
     * The real-handle catalogue, or null when this stack cannot prove object handles.
     *
     * Implementing this method is how the debug gateway **selects** the automatic path. Every
     * descriptor must carry a handle obtained from the current camera session (for example
     * with `withPtpHandle`); a folder, file name or path is never a handle. When this returns
     * a catalogue, the session must not use the confirmation queue for the first connect or
     * for events, and [openObjectSource] must list the same handle-bearing descriptors.
     *
     * The default returns null, so the old stack and the current debug integration keep their
     * existing behaviour until they are wired deliberately.
     */
    suspend fun handleObjectCatalogue(): CameraEnumeration? = null

    /**
     * The directory/stream source for the polling import, or null when this session has no
     * such capability (the old stack, or a new stack without a file adapter yet).
     *
     * A session that returns a source is driven by the incremental JPEG import loop instead
     * of [runSync]; [runSync] remains the old stack's own loop.
     *
     * The environment is passed so a new-stack adapter can report transfer progress through
     * the same listener the controller proxies to the UI, and so the adapter can keep the
     * ingest/recovery seams it was prepared with.
     */
    suspend fun openObjectSource(environment: CameraSyncEnvironment): CameraObjectSource? = null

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
