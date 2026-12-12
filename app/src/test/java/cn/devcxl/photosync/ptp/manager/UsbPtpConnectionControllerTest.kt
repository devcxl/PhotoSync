package cn.devcxl.photosync.ptp.manager

import java.io.File

import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink
import cn.devcxl.photosync.ptp.protocol.PtpStorageUnavailableException

/**
 * Pins the connection behaviour ADR 0001 makes a contract, through the controller's public
 * surface and the replaceable camera boundary.
 *
 * Every test drives [UsbPtpConnectionController] exactly as the app does — attach/refresh,
 * connect, permission result, unplug — and observes only what a caller or the camera could
 * see: the connection state, which session the gateway opened, and whether it was released.
 */
class UsbPtpConnectionControllerTest {
    private val camera = testCameraId()
    private val otherCamera = testCameraId(deviceId = 12, name = "/dev/bus/usb/001/003", vendorId = 0x054c)

    private fun controller(gateway: ScriptedUsbCameraGateway) =
        UsbPtpConnectionController(gateway, Dispatchers.Unconfined, PtpDiagnosticSink.NoOp)

    @Test
    fun shouldDetectOnlyAndNotConnect_whenCameraIsAttached() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        val controller = controller(gateway)

        controller.refreshAvailableCameras()

        assertEquals(listOf(camera), controller.availableCameras.value)
        assertEquals(UsbPtpConnectionState.Idle, controller.connectionState.value)
        assertEquals(0, gateway.openCount)
    }

    @Test
    fun shouldReportNoDeviceAndStayIdle_whenConnectRequestedWithNothingAttached() {
        val gateway = ScriptedUsbCameraGateway()
        val controller = controller(gateway)

        controller.connectToAvailableCamera()

        val state = controller.connectionState.value as UsbPtpConnectionState.Disconnected
        assertEquals("no_device", state.reason)
        assertEquals(0, gateway.openCount)
    }

    @Test
    fun shouldAskForPermissionAndOpenNothing_whenConnectWithoutGrant() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.attach(camera)
        val controller = controller(gateway)

        controller.connectToAvailableCamera()

        assertTrue(controller.connectionState.value is UsbPtpConnectionState.PermissionRequested)
        assertEquals(listOf(camera), gateway.requestedPermissions)
        assertEquals(0, gateway.openCount)
    }

    @Test
    fun shouldOpenExactlyOneSession_whenUserGrantsPermission() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.attach(camera)
        val controller = controller(gateway)

        controller.connectToAvailableCamera()
        gateway.grant(camera)
        controller.onUsbPermissionResult()

        assertEquals(UsbPtpConnectionState.Connected(camera), controller.connectionState.value)
        assertEquals(1, gateway.openCount)
        assertEquals(1, gateway.lastSession.openCalls)
        assertFalse(gateway.lastSession.closed)
    }

    @Test
    fun shouldReportPermissionDeniedAndOpenNothing_whenUserRejects() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.attach(camera)
        val controller = controller(gateway)

        controller.connectToAvailableCamera()
        gateway.revoke(camera)
        controller.onUsbPermissionResult()

        val state = controller.connectionState.value as UsbPtpConnectionState.Error
        assertEquals("permission_denied", state.reason)
        assertEquals(0, gateway.openCount)
    }

    @Test
    fun shouldReportMissingDevice_whenPermissionResultArrivesAfterUnplug() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.attach(camera)
        val controller = controller(gateway)

        controller.connectToAvailableCamera()
        gateway.detach(camera)
        controller.onUsbPermissionResult()

        val state = controller.connectionState.value as UsbPtpConnectionState.Error
        assertEquals("permission_missing_device", state.reason)
        assertEquals(0, gateway.openCount)
    }

    @Test
    fun shouldKeepSingleSession_whenConnectRequestedTwice() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        val controller = controller(gateway)

        controller.connectToAvailableCamera()
        controller.connectToAvailableCamera()

        assertEquals(UsbPtpConnectionState.Connected(camera), controller.connectionState.value)
        assertEquals(1, gateway.openCount)
        assertEquals(1, gateway.lastSession.openCalls)
    }

    @Test
    fun shouldReleaseSessionImmediately_whenCableIsUnplugged() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        val controller = controller(gateway)
        controller.connectToAvailableCamera()

        gateway.detach(camera)
        controller.onCameraDetached(camera)

        val state = controller.connectionState.value as UsbPtpConnectionState.Disconnected
        assertEquals("usb_detached", state.reason)
        assertEquals(1, gateway.openCount)
        assertEquals(1, gateway.lastSession.closeCalls)
        assertTrue(gateway.lastSession.closed)
    }

    @Test
    fun shouldNotReconnectOnItsOwn_afterUnplug() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        val controller = controller(gateway)
        controller.connectToAvailableCamera()

        gateway.detach(camera)
        controller.onCameraDetached(camera)
        controller.refreshAvailableCameras()

        assertEquals(1, gateway.openCount)
        assertFalse(controller.connectionState.value is UsbPtpConnectionState.Connected)
    }

    @Test
    fun shouldNotTearDownSession_whenCamerasAreRefreshedForUiRecreation() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        val controller = controller(gateway)
        controller.connectToAvailableCamera()

        controller.refreshAvailableCameras()

        assertEquals(UsbPtpConnectionState.Connected(camera), controller.connectionState.value)
        assertEquals(1, gateway.openCount)
        assertEquals(0, gateway.lastSession.closeCalls)
    }

    @Test
    fun shouldStopAtErrorWithReason_whenConnectFails() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        gateway.openFailure = IllegalStateException("handshake refused")
        val controller = controller(gateway)

        controller.connectToAvailableCamera()

        val state = controller.connectionState.value as UsbPtpConnectionState.Error
        assertEquals("connect_failed", state.reason)
        assertFalse(controller.connectionState.value is UsbPtpConnectionState.Connected)
        assertEquals(1, gateway.openAttempts)
    }

    @Test
    fun shouldNotRetryByItself_whenConnectFailed() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        gateway.openFailure = IllegalStateException("handshake refused")
        val controller = controller(gateway)
        controller.connectToAvailableCamera()

        controller.refreshAvailableCameras()

        assertEquals(1, gateway.openAttempts)
    }

    @Test
    fun shouldConnectOnUserRetry_whenPreviousConnectFailed() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        gateway.openFailure = IllegalStateException("handshake refused")
        val controller = controller(gateway)
        controller.connectToAvailableCamera()

        gateway.openFailure = null
        controller.connectToAvailableCamera()

        assertEquals(UsbPtpConnectionState.Connected(camera), controller.connectionState.value)
        assertEquals(2, gateway.openAttempts)
        assertEquals(1, gateway.openCount)
    }

    @Test
    fun shouldTearDownSession_whenSyncLoopFails() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        gateway.configureSession = { session ->
            session.syncBody = { throw IllegalStateException("link lost") }
        }
        val controller = controller(gateway)

        controller.connectToAvailableCamera()

        assertFalse(controller.connectionState.value is UsbPtpConnectionState.Connected)
        val state = controller.connectionState.value as UsbPtpConnectionState.Disconnected
        assertEquals("sync_failed", state.reason)
        assertEquals(1, gateway.lastSession.closeCalls)
        assertEquals(1, gateway.openCount)
    }

    @Test
    fun shouldReportModeMismatch_whenSessionHasNoStorage() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        gateway.configureSession = { session ->
            session.syncBody = { throw PtpStorageUnavailableException("no storage") }
        }
        val controller = controller(gateway)

        controller.connectToAvailableCamera()

        val state = controller.connectionState.value as UsbPtpConnectionState.Error
        assertEquals("camera_storage_unavailable", state.reason)
    }

    @Test
    fun shouldRouteTransferProgressToNewestListener_whenListenerIsReplaced() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        val controller = controller(gateway)
        controller.connectToAvailableCamera()

        val first = RecordingTransferListener()
        val second = RecordingTransferListener()
        controller.setFileTransferListener(first)
        gateway.lastSession.syncEnvironment.transferListener.onFileTransfer(7, 100, 40)
        controller.setFileTransferListener(second)
        gateway.lastSession.syncEnvironment.transferListener.onFileTransfer(7, 100, 80)

        assertEquals(listOf(Triple(7, 100, 40)), first.events)
        assertEquals(listOf(Triple(7, 100, 80)), second.events)
    }

    @Test
    fun shouldRouteDownloadCompletionToNewestListener_whenListenerIsReplaced() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        val controller = controller(gateway)
        controller.connectToAvailableCamera()

        val first = RecordingDownloadedListener()
        val second = RecordingDownloadedListener()
        val firstFile = File("/tmp/first.jpg")
        val secondFile = File("/tmp/second.jpg")
        controller.setFileDownloadedListener(first)
        gateway.lastSession.syncEnvironment.downloadedListener.onFileDownloaded(1, firstFile, 5)
        controller.setFileDownloadedListener(second)
        gateway.lastSession.syncEnvironment.downloadedListener.onFileDownloaded(2, secondFile, 6)

        assertEquals(listOf(firstFile), first.files)
        assertEquals(listOf(secondFile), second.files)
    }

    @Test
    fun shouldStopDeliveringCallbacks_whenListenerIsCleared() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        val controller = controller(gateway)
        controller.connectToAvailableCamera()

        val listener = RecordingTransferListener()
        controller.setFileTransferListener(listener)
        controller.setFileTransferListener(null)
        gateway.lastSession.syncEnvironment.transferListener.onFileTransfer(7, 100, 40)

        assertTrue(listener.events.isEmpty())
    }

    @Test
    fun shouldOpenNewSessionAfterOldOneWasUnplugged_whenUserConnectsAgain() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        val controller = controller(gateway)
        controller.connectToAvailableCamera()
        gateway.detach(camera)
        controller.onCameraDetached(camera)

        gateway.grant(camera)
        controller.connectToAvailableCamera()

        assertEquals(UsbPtpConnectionState.Connected(camera), controller.connectionState.value)
        assertEquals(2, gateway.openCount)
        assertEquals(1, gateway.sessions.first().closeCalls)
    }

    @Test
    fun shouldAllowOneSessionPerProcess_whenTwoCamerasAreAttached() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        gateway.grant(otherCamera)
        val controller = controller(gateway)

        controller.connectToAvailableCamera()
        controller.connectToAvailableCamera()

        assertEquals(UsbPtpConnectionState.Connected(camera), controller.connectionState.value)
        assertEquals(1, gateway.openCount)
    }
}
