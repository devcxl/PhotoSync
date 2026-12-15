package cn.devcxl.photosync.ptp.manager

import java.util.ServiceConfigurationError
import java.util.ServiceLoader

import android.content.Context

import kotlinx.coroutines.CoroutineDispatcher

import cn.devcxl.photosync.BuildConfig
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink

/** Debug-only service seam that can provide the gphoto2 camera stack. */
internal interface CameraStackGatewayProvider {
    fun create(
        context: Context,
        ioDispatcher: CoroutineDispatcher,
        diagnosticSink: PtpDiagnosticSink,
    ): UsbCameraGateway
}

/**
 * Chooses the camera stack without ever silently falling back when the new stack was
 * explicitly requested. A missing or broken provider becomes a gateway whose
 * [UsbCameraGateway.openSession] fails with a clear diagnostic; enumeration and permission
 * remain usable so the UI can still say what is attached.
 */
internal fun selectCameraStack(
    useNewStack: Boolean,
    legacy: () -> UsbCameraGateway,
    newStack: () -> UsbCameraGateway?,
): UsbCameraGateway {
    if (!useNewStack) return legacy()
    val selected = try {
        newStack()
    } catch (error: ServiceConfigurationError) {
        null
    } catch (error: LinkageError) {
        null
    } catch (error: RuntimeException) {
        null
    }
    return selected ?: UnavailableNewStackGateway(
        delegate = legacy(),
        reason = "gphoto2 camera stack is not available in this build",
    )
}

internal object CameraStackGatewayFactory {
    fun create(
        context: Context,
        ioDispatcher: CoroutineDispatcher,
        diagnosticSink: PtpDiagnosticSink,
    ): UsbCameraGateway = selectCameraStack(
        useNewStack = BuildConfig.GPHOTO2_NEW_STACK,
        legacy = {
            AndroidUsbCameraGateway(context.applicationContext, ioDispatcher, diagnosticSink)
        },
        newStack = {
            ServiceLoader.load(CameraStackGatewayProvider::class.java, context.classLoader)
                .firstOrNull()
                ?.create(context.applicationContext, ioDispatcher, diagnosticSink)
        },
    )
}

private class UnavailableNewStackGateway(
    private val delegate: UsbCameraGateway,
    private val reason: String,
) : UsbCameraGateway by delegate {
    override suspend fun openSession(deviceId: UsbPtpDeviceId): CameraSession =
        throw IllegalStateException(reason)
}
