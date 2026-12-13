package cn.devcxl.photosync.gphoto

import android.content.Context

import kotlinx.coroutines.CoroutineDispatcher

import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink
import cn.devcxl.photosync.ptp.manager.CameraStackGatewayProvider
import cn.devcxl.photosync.ptp.manager.UsbCameraGateway

/** Debug/test provider selected only by `BuildConfig.GPHOTO2_NEW_STACK`. */
internal class GphotoCameraStackGatewayProvider : CameraStackGatewayProvider {
    override fun create(
        context: Context,
        ioDispatcher: CoroutineDispatcher,
        diagnosticSink: PtpDiagnosticSink,
    ): UsbCameraGateway = GphotoUsbCameraGateway(context, ioDispatcher, diagnosticSink)
}
