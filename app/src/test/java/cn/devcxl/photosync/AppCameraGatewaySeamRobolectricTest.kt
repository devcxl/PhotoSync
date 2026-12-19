package cn.devcxl.photosync

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

import cn.devcxl.photosync.ptp.manager.ScriptedUsbCameraGateway
import cn.devcxl.photosync.ptp.manager.UsbPtpConnectionState
import cn.devcxl.photosync.ptp.manager.testCameraId

/**
 * Probe for the debug/androidTest camera-gateway seam.
 *
 * The process-wide controller is built lazily so an instrumentation test can install a scripted
 * gateway after `App.onCreate` and before `MainActivity` asks for the controller.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = App::class)
class AppCameraGatewaySeamRobolectricTest {

    @Test
    fun shouldDriveConnectionStateWithInstalledGateway_whenFactoryIsOverridden() {
        runBlocking {
            val app = RuntimeEnvironment.getApplication() as App
            val gateway = ScriptedUsbCameraGateway()
            val camera = testCameraId()
            gateway.grant(camera)
            app.installTestCameraGatewayFactory { gateway }

            val controller = app.usbPtpConnectionController
            controller.connectToAvailableCamera()

            val state = withTimeout(5_000L) {
                controller.connectionState.first { it is UsbPtpConnectionState.Connected }
            }
            assertEquals(UsbPtpConnectionState.Connected(camera), state)
            assertEquals(1, gateway.openCount)
            assertTrue(gateway.lastSession.opened)

            assertThrows(IllegalStateException::class.java) {
                app.installTestCameraGatewayFactory { ScriptedUsbCameraGateway() }
            }
        }
    }
}
