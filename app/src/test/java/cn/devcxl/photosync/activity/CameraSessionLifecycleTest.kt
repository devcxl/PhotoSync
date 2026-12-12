package cn.devcxl.photosync.activity

import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink
import cn.devcxl.photosync.ptp.manager.ScriptedUsbCameraGateway
import cn.devcxl.photosync.ptp.manager.UsbPtpConnectionController
import cn.devcxl.photosync.ptp.manager.UsbPtpConnectionState
import cn.devcxl.photosync.ptp.manager.testCameraId

/**
 * Seam under test: [CameraSessionLifecycle] driving a real [UsbPtpConnectionController] over the
 * scripted camera boundary.
 *
 * These tests reproduce what an activity rebuild actually does — destroy for a configuration
 * change, then report creation, resume and a duplicate attach intent — and prove the healthy
 * session survives without opening a second one. A real exit is proven to release the camera. They
 * intentionally assert the connection state and the gateway's session bookkeeping, not the
 * boolean behind the destroy decision.
 */
class CameraSessionLifecycleTest {

    private val camera = testCameraId()
    private val gateway = ScriptedUsbCameraGateway()

    private fun connectedController(): UsbPtpConnectionController {
        gateway.grant(camera)
        return UsbPtpConnectionController(gateway, Dispatchers.Unconfined, PtpDiagnosticSink.NoOp)
            .also { it.connectToAvailableCamera() }
    }

    @Test
    fun shouldKeepSessionOpen_whenHostIsRecreatedForAConfigurationChange() {
        val controller = connectedController()
        assertEquals(UsbPtpConnectionState.Connected(camera), controller.connectionState.value)
        val oldHost = CameraSessionLifecycle(controller)

        oldHost.onHostDestroyed(isFinishing = false, isChangingConfigurations = true)
        val newHost = CameraSessionLifecycle(controller)
        newHost.onHostCreated()
        newHost.onHostResumed()

        assertEquals(UsbPtpConnectionState.Connected(camera), controller.connectionState.value)
        assertEquals(1, gateway.openCount)
        assertEquals(1, gateway.openAttempts)
        assertEquals(0, gateway.lastSession.closeCalls)
        assertFalse(gateway.lastSession.closed)
    }

    @Test
    fun shouldNotOpenASecondSession_whenAttachIntentArrivesWhileConnected() {
        val controller = connectedController()
        val host = CameraSessionLifecycle(controller)

        host.onHostReceivedAttachIntent()
        host.onHostResumed()

        assertEquals(UsbPtpConnectionState.Connected(camera), controller.connectionState.value)
        assertEquals(1, gateway.openCount)
        assertEquals(1, gateway.openAttempts)
    }

    @Test
    fun shouldReleaseCamera_whenHostReallyFinishes() {
        val controller = connectedController()
        val host = CameraSessionLifecycle(controller)

        host.onHostDestroyed(isFinishing = true, isChangingConfigurations = false)

        val state = controller.connectionState.value as UsbPtpConnectionState.Disconnected
        assertEquals("activity_finished", state.reason)
        assertEquals(camera, state.device)
        assertEquals(1, gateway.lastSession.closeCalls)
        assertTrue(gateway.lastSession.closed)
        assertEquals(1, gateway.openCount)
    }

    @Test
    fun shouldKeepSessionOpen_whenFinishCoincidesWithAConfigurationChange() {
        val controller = connectedController()
        val host = CameraSessionLifecycle(controller)

        host.onHostDestroyed(isFinishing = true, isChangingConfigurations = true)

        assertEquals(UsbPtpConnectionState.Connected(camera), controller.connectionState.value)
        assertEquals(0, gateway.lastSession.closeCalls)
    }

    @Test
    fun shouldDetectCameraWithoutOpeningSession_whenHostStarts() {
        gateway.grant(camera)
        val controller = UsbPtpConnectionController(
            gateway,
            Dispatchers.Unconfined,
            PtpDiagnosticSink.NoOp
        )

        CameraSessionLifecycle(controller).onHostCreated()

        assertEquals(listOf(camera), controller.availableCameras.value)
        assertEquals(UsbPtpConnectionState.Idle, controller.connectionState.value)
        assertEquals(0, gateway.openCount)
    }
}
