package cn.devcxl.photosync.ptp.manager

import java.util.Locale

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.ptp.camera.CameraSyncEngine
import cn.devcxl.photosync.ptp.camera.ImportedHandleStore
import cn.devcxl.photosync.ptp.camera.PtpCamera
import cn.devcxl.photosync.ptp.detect.isSupportedCamera
import cn.devcxl.photosync.ptp.detect.nonPtpRejectionReason
import cn.devcxl.photosync.ptp.detect.toUsbDeviceTraits
import cn.devcxl.photosync.ptp.diagnostics.AndroidDiagnosticSnapshotCollector
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink
import cn.devcxl.photosync.ptp.diagnostics.recordUsbEnumeration

/**
 * Production [UsbCameraGateway]: `UsbManager` for attach/permission and the `PtpCamera`
 * stack for the session itself.
 *
 * This is the only place the controller touches Android USB or the PTP classes.
 */
internal class AndroidUsbCameraGateway(
    context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val diagnosticSink: PtpDiagnosticSink = PtpDiagnosticSink.NoOp,
) : UsbCameraGateway {
    private val appContext = context.applicationContext
    private val usbManager = appContext.getSystemService(Context.USB_SERVICE) as UsbManager

    override fun attachedCameras(): List<UsbPtpDeviceId> =
        usbManager.deviceList.values
            .filter { isSupportedCamera(it.toUsbDeviceTraits()) }
            .map { it.toUsbPtpDeviceId() }

    override fun nonPtpCameraHint(): NonPtpCameraHint? {
        for (device in usbManager.deviceList.values) {
            val reason = nonPtpRejectionReason(device.toUsbDeviceTraits())
            if (reason != null) {
                return NonPtpCameraHint(vendorId = device.vendorId, reason = reason)
            }
        }
        return null
    }

    override fun permissionFor(deviceId: UsbPtpDeviceId): UsbPermission {
        val device = deviceFor(deviceId) ?: return UsbPermission.Missing
        return if (usbManager.hasPermission(device)) UsbPermission.Granted else UsbPermission.Denied
    }

    override suspend fun requestPermission(deviceId: UsbPtpDeviceId) {
        val device = deviceFor(deviceId)
        if (device == null) {
            Timber.w("USB permission requested for a device that is no longer attached")
            return
        }
        val permissionIntent = PendingIntent.getBroadcast(
            appContext,
            device.deviceId,
            Intent(ACTION_USB_PERMISSION),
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

    override suspend fun openSession(deviceId: UsbPtpDeviceId): CameraSession {
        val device = deviceFor(deviceId)
            ?: throw IllegalStateException("USB device ${deviceId.deviceName} is no longer attached")
        val camera = PtpCamera.connect(usbManager, device, ioDispatcher, diagnosticSink)
        camera.importedHandleStore = SyncDeviceHandleStore(device, ioDispatcher, appContext)
        return PtpCameraSession(camera, deviceId)
    }

    override fun recordEnumeration(trigger: String) {
        val snapshots = usbManager.deviceList.values
            .sortedBy { it.deviceName }
            .map { AndroidDiagnosticSnapshotCollector.snapshotUsbDevice(usbManager, it) }
        diagnosticSink.recordUsbEnumeration(trigger, snapshots)
    }

    override fun recordPermissionResult(outcome: String, deviceId: UsbPtpDeviceId) {
        val device = deviceFor(deviceId)
        diagnosticSink.record(
            tag = "usb",
            event = "permission_result",
            fields = mapOf(
                "outcome" to outcome,
                "bus" to device?.let { diagnosticSink.sanitizer.sanitizeUsbBusName(it.deviceName) },
            )
        )
    }

    private fun deviceFor(deviceId: UsbPtpDeviceId): UsbDevice? =
        usbManager.deviceList.values.firstOrNull { it.toUsbPtpDeviceId() == deviceId }

    /**
     * Persists imported handles in the per-device sync record.
     *
     * A separate type from the PTP layer so the protocol code never depends on Room.
     */
    private class SyncDeviceHandleStore(
        private val device: UsbDevice,
        private val ioDispatcher: CoroutineDispatcher,
        private val context: Context,
    ) : ImportedHandleStore {
        override suspend fun load(): List<Int>? = withContext(ioDispatcher) {
            val manager = SyncDeviceManager(device, context)
            val record = manager.getSyncDevice(device)
            if (record?.syncAt == null) null else manager.getIdList(record)
        }

        override suspend fun save(handles: List<Int>) = withContext(ioDispatcher) {
            val manager = SyncDeviceManager(device, context)
            manager.updateDeviceInfo()
            manager.updateIdList(handles)
        }
    }
}

/**
 * [CameraSession] over the current `PtpCamera` stack.
 *
 * The sync engine is created here rather than in the controller so the controller never
 * names a concrete protocol type.
 */
internal class PtpCameraSession(
    private val camera: PtpCamera,
    override val deviceId: UsbPtpDeviceId,
) : CameraSession {
    override val supportsObjectDeletion: Boolean
        get() = camera.supportsObjectDeletion

    override val supportsRemoteCapture: Boolean
        get() = camera.supportsRemoteCapture

    override suspend fun open() = camera.openSession()

    override suspend fun close() = camera.close()

    override suspend fun remoteCapture(): Boolean = camera.remoteCapture()

    override suspend fun objectSnapshot(handle: Int): CameraObjectSnapshot? =
        camera.objectInfo(handle)?.let { info ->
            CameraObjectSnapshot(
                storageId = info.storageId,
                isFolder = info.isFolder,
                isProtected = info.isProtected,
            )
        }

    override suspend fun storageAcceptsWrites(storageId: Int): Boolean =
        camera.storageAcceptsWrites(storageId)

    override suspend fun deleteObject(handle: Int): Int = camera.deleteObject(handle)

    override suspend fun runSync(environment: CameraSyncEnvironment) {
        CameraSyncEngine(
            camera = camera,
            downloadDirectory = environment.downloadDirectory,
            transferListener = environment.transferListener,
            downloadedListener = environment.downloadedListener,
        ).run()
    }
}
