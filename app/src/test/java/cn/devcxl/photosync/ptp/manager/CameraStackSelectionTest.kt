package cn.devcxl.photosync.ptp.manager

import java.util.ServiceConfigurationError

import kotlinx.coroutines.runBlocking

import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the stack selection boundary: only an explicit driver/test build may select the
 * gphoto2 gateway, and a requested-but-unavailable new stack must fail closed instead of
 * silently falling back to the legacy stack.
 */
class CameraStackSelectionTest {
    private val camera = testCameraId()

    @Test
    fun shouldUseLegacyGateway_whenNewStackIsNotEnabled() {
        val legacy = ScriptedUsbCameraGateway()

        val selected = selectCameraStack(
            useNewStack = false,
            legacy = { legacy },
            newStack = { error("new stack must not be consulted") },
        )

        assertSame(legacy, selected)
    }

    @Test
    fun shouldUseNewGateway_whenNewStackIsEnabledAndAvailable() {
        val legacy = ScriptedUsbCameraGateway()
        val gphoto = ScriptedUsbCameraGateway()

        val selected = selectCameraStack(
            useNewStack = true,
            legacy = { legacy },
            newStack = { gphoto },
        )

        assertSame(gphoto, selected)
    }

    @Test
    fun shouldFailClosed_whenNewStackIsRequestedButProviderIsMissing() {
        val legacy = ScriptedUsbCameraGateway()

        val selected = selectCameraStack(
            useNewStack = true,
            legacy = { legacy },
            newStack = { null },
        )

        assertTrue(selected !== legacy)
        val error = assertThrows(IllegalStateException::class.java) {
            runBlocking { selected.openSession(camera) }
        }
        assertTrue(error.message.orEmpty().contains("gphoto2"))
        assertTrue(error.message.orEmpty().contains("not available"))
    }

    @Test
    fun shouldFailClosed_whenProviderThrowsInsteadOfFallingBack() {
        val legacy = ScriptedUsbCameraGateway()

        val selected = selectCameraStack(
            useNewStack = true,
            legacy = { legacy },
            newStack = { throw ServiceConfigurationError("broken provider") },
        )

        assertTrue(selected !== legacy)
        assertThrows(IllegalStateException::class.java) {
            runBlocking { selected.openSession(camera) }
        }
    }
}
