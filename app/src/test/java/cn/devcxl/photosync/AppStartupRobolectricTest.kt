package cn.devcxl.photosync

import cn.devcxl.photosync.editor.vision.OrtSessionHost

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

import cn.devcxl.photosync.editor.contract.EditorHostRegistry
import cn.devcxl.photosync.ptp.manager.UsbPtpConnectionState

/**
 * Regression for degraded application startup.
 *
 * The x86_64 emulator test APK ships without the ARM-only LibRaw/libjpeg-turbo native libraries.
 * `App.onCreate` must survive the resulting `LinkageError`, keep the non-native host wiring usable
 * and only fail individual RAW/Bake operations that need the missing libraries.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = App::class)
class AppStartupRobolectricTest {

    @Test
    fun shouldStartAndWireHosts_whenNativeRawLibraryIsUnavailable() {
        val app = App.get()

        assertNotNull("edit store must be wired at startup", EditorHostRegistry.editStore)
        assertNotNull("gallery sink must be wired at startup", EditorHostRegistry.gallerySink)
        assertNotNull("ORT session owner must be wired at startup", OrtSessionHost.sessionManager)
        assertEquals(
            "controller construction must not require native libraries",
            UsbPtpConnectionState.Idle,
            app.usbPtpConnectionController.connectionState.value
        )
    }
}
