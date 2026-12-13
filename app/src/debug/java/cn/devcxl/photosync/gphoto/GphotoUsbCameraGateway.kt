package cn.devcxl.photosync.gphoto

import android.content.Context
import android.hardware.usb.UsbManager

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink
import cn.devcxl.photosync.ptp.manager.AndroidUsbCameraGateway
import cn.devcxl.photosync.ptp.manager.CameraObjectSnapshot
import cn.devcxl.photosync.ptp.manager.CameraSession
import cn.devcxl.photosync.ptp.manager.CameraSessionInfo
import cn.devcxl.photosync.ptp.manager.CameraStorageInfo
import cn.devcxl.photosync.ptp.manager.CameraSyncEnvironment
import cn.devcxl.photosync.ptp.manager.UsbCameraGateway
import cn.devcxl.photosync.ptp.manager.UsbPtpDeviceId
import cn.devcxl.photosync.ptp.manager.toUsbPtpDeviceId

/**
 * Debug-only gphoto2 gateway.
 *
 * Enumeration and USB permission stay on [AndroidUsbCameraGateway]; only the session open
 * changes, so Android still owns the authorization prompt and the attached-device list.
 */
internal class GphotoUsbCameraGateway(
    context: Context,
    private val ioDispatcher: CoroutineDispatcher,
    private val diagnosticSink: PtpDiagnosticSink,
) : UsbCameraGateway by AndroidUsbCameraGateway(context.applicationContext, ioDispatcher, diagnosticSink) {
    private val appContext = context.applicationContext
    private val usbManager = appContext.getSystemService(Context.USB_SERVICE) as UsbManager

    override suspend fun openSession(deviceId: UsbPtpDeviceId): CameraSession = withContext(ioDispatcher) {
        val device = usbManager.deviceList.values
            .firstOrNull { it.toUsbPtpDeviceId() == deviceId }
            ?: throw IllegalStateException("USB device is no longer attached")
        if (!usbManager.hasPermission(device)) {
            throw IllegalStateException("USB permission is missing")
        }
        val connection = usbManager.openDevice(device)
            ?: throw IllegalStateException("USB device could not be opened")
        val fd = try {
            connection.fileDescriptor
        } catch (error: RuntimeException) {
            connection.close()
            throw error
        }
        if (fd < 0) {
            connection.close()
            throw IllegalStateException("USB file descriptor is unavailable")
        }

        val fdHandle = object : GphotoFdHandle {
            override val fd: Int = fd
            override fun close() {
                connection.close()
            }
        }
        val runtime = try {
            GphotoSessionRuntime.create(
                fdHandle = fdHandle,
                camlibDirectory = appContext.applicationInfo.nativeLibraryDir,
                homeDirectory = appContext.filesDir.absolutePath,
            )
        } catch (error: LinkageError) {
            connection.close()
            throw error
        } catch (error: RuntimeException) {
            connection.close()
            throw error
        }
        GphotoCameraSession(deviceId, runtime, ioDispatcher, diagnosticSink)
    }
}

/** CameraSession over one libgphoto2 fd session; it exposes model/storage and no sync actions. */
internal class GphotoCameraSession(
    override val deviceId: UsbPtpDeviceId,
    private val runtime: GphotoSessionRuntime,
    private val ioDispatcher: CoroutineDispatcher,
    private val diagnosticSink: PtpDiagnosticSink,
) : CameraSession {
    private val lock = Mutex()
    private var closed = false
    private var info: GphotoSessionInfo? = null

    override val supportsObjectDeletion: Boolean = false
    override val supportsRemoteCapture: Boolean = false

    override suspend fun open() = lock.withLock {
        val opened = withContext(ioDispatcher) { runtime.open() }
        info = opened
        Timber.d("gphoto2 session ready: model=%s storages=%d", opened.model, opened.storages.size)
        diagnosticSink.record(
            tag = "gphoto2",
            event = "session_ready",
            fields = mapOf(
                "model" to opened.model,
                "storages" to opened.storages.size,
            ),
        )
    }

    override suspend fun close() {
        // Teardown must finish even when the caller was cancelled: native exit runs first,
        // then the Android fd is released by the runtime.
        withContext(NonCancellable) {
            lock.withLock {
                if (closed) return@withLock
                closed = true
                info = null
                val error = withContext(ioDispatcher) { runtime.close() }
                if (error != null) {
                    Timber.w("gphoto2 session close failed: %s", error)
                    diagnosticSink.record(
                        tag = "gphoto2",
                        event = "session_close_failed",
                        error = GphotoSessionException(0, error),
                    )
                    throw GphotoSessionException(0, error)
                }
            }
        }
    }

    override suspend fun describeCamera(): CameraSessionInfo? = lock.withLock {
        info?.toCameraSessionInfo()
    }

    override suspend fun remoteCapture(): Boolean = false

    override suspend fun objectSnapshot(handle: Int): CameraObjectSnapshot? = null

    override suspend fun storageAcceptsWrites(storageId: Int): Boolean = false

    override suspend fun deleteObject(handle: Int): Int =
        throw UnsupportedOperationException("gphoto2 session issue 04 does not expose deletion")

    /**
     * No import loop yet. Suspending keeps the connected session alive until the controller
     * cancels it on disconnect; cancelling never triggers a download, delete or shutter.
     */
    override suspend fun runSync(environment: CameraSyncEnvironment) {
        awaitCancellation()
    }

    private fun GphotoSessionInfo.toCameraSessionInfo(): CameraSessionInfo = CameraSessionInfo(
        model = model,
        storages = storages.map { storage ->
            CameraStorageInfo(
                label = storage.label,
                description = storage.description,
                readOnly = storage.readOnly,
                capacityKb = storage.capacityKb,
                freeKb = storage.freeKb,
            )
        },
    )
}
