package cn.devcxl.photosync.ptp.manager

import java.util.Locale
import java.util.ServiceConfigurationError
import java.util.ServiceLoader
import java.util.concurrent.atomic.AtomicBoolean

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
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

/**
 * Optional driver-catalog probe registered by build variants that bundle a camera-driver
 * package. Debug registers an implementation; release registers nothing.
 *
 * Keeping this as a service seam means the production gateway needs no compile-time dependency
 * on the driver package and a release APK cannot accidentally carry one.
 */
internal interface CameraDriverCatalogProbe {
    /** Returns diagnostic fields for the bundled driver catalog; must not throw. */
    fun inspect(context: Context): Map<String, Any?>
}

/**
 * Loads the optional driver catalog provider through the service seam.
 *
 * Every expected failure becomes diagnostic data: a missing provider means the variant does not
 * bundle drivers, and a broken provider or native library must not break camera enumeration.
 */
private fun discoverBundledCameraDrivers(context: Context): Map<String, Any?> {
    val probes = ServiceLoader.load(CameraDriverCatalogProbe::class.java, context.classLoader)
    val probe = try {
        probes.firstOrNull()
    } catch (error: ServiceConfigurationError) {
        return mapOf(
            "status" to "load_failed",
            "detail" to "driver catalog service configuration failed: ${error.message.orEmpty()}",
        )
    }
    if (probe == null) {
        return mapOf("status" to "not_bundled")
    }
    return try {
        probe.inspect(context)
    } catch (error: LinkageError) {
        val cause = error.cause ?: error
        mapOf(
            "status" to "load_failed",
            "detail" to "driver catalog failed to link: ${cause.message ?: cause.javaClass.simpleName}",
        )
    } catch (error: RuntimeException) {
        mapOf(
            "status" to "load_failed",
            "detail" to "driver catalog probe threw ${error.javaClass.simpleName}: ${error.message.orEmpty()}",
        )
    }
}

/**
 * Production [UsbCameraGateway]: `UsbManager` for attach/permission and the current
 * `PtpCamera` stack for the session itself.
 *
 * This is the only place the controller touches Android USB or the PTP classes; swapping
 * the protocol implementation later means replacing this adapter, not the state machine.
 */
internal class AndroidUsbCameraGateway(
    context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val diagnosticSink: PtpDiagnosticSink = PtpDiagnosticSink.NoOp,
    private val driverCatalogLoader: (Context) -> Map<String, Any?> = ::discoverBundledCameraDrivers,
) : UsbCameraGateway {
    private val appContext = context.applicationContext
    private val usbManager = appContext.getSystemService(Context.USB_SERVICE) as UsbManager
    private val driverCatalogReport: Map<String, Any?> by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        driverCatalogLoader(appContext)
    }
    private val driverCatalogRecorded = AtomicBoolean(false)

    override fun attachedCameras(): List<UsbPtpDeviceId> {
        recordDriverCatalogOnce()
        return usbManager.deviceList.values
            .filter { isSupportedCamera(it.toUsbDeviceTraits()) }
            .map { it.toUsbPtpDeviceId() }
    }

    /**
     * Returns the one-shot driver catalog report.
     *
     * The lazy value is synchronized so concurrent callers share exactly one native probe;
     * debug builds that bundle libgphoto2 report the loaded version and driver counts, while
     * release builds and debug builds without staged modules report a plain status.
     */
    internal fun inspectBundledCameraDrivers(): Map<String, Any?> = driverCatalogReport

    private fun recordDriverCatalogOnce() {
        if (!driverCatalogRecorded.compareAndSet(false, true)) {
            return
        }
        diagnosticSink.record(
            tag = "gphoto2",
            event = "driver_catalog",
            fields = driverCatalogReport,
        )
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

    override suspend fun openSession(deviceId: UsbPtpDeviceId): CameraSession {
        val device = deviceFor(deviceId)
            ?: throw IllegalStateException("USB device ${deviceId.deviceName} is no longer attached")
        val camera = PtpCamera.connect(usbManager, device, ioDispatcher, diagnosticSink)
        camera.importedHandleStore = SyncDeviceHandleStore(device, ioDispatcher)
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
    ) : ImportedHandleStore {
        override suspend fun load(): List<Int>? = withContext(ioDispatcher) {
            val manager = SyncDeviceManager(device)
            val record = manager.getSyncDevice(device)
            if (record?.syncAt == null) null else manager.getIdList(record)
        }

        override suspend fun save(handles: List<Int>) = withContext(ioDispatcher) {
            val manager = SyncDeviceManager(device)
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
                name = info.filename,
                sizeBytes = info.sizeBytes,
                objectFormat = info.formatCode,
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
