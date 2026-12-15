package cn.devcxl.photosync.activity

import java.util.concurrent.TimeUnit

import android.app.Application
import android.os.Looper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TransferStatusControllerRobolectricTest {

    @Test
    fun shouldApplyProgressThenCompletionBeforeHiding_onMainLooperScheduler() {
        val controller = TransferStatusController(MainLooperTransferStatusScheduler())

        // Enqueue both events before the main looper drains, mirroring a fast IO transfer.
        controller.onProgress(100, 0)
        controller.onFinished(true)

        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(TransferStatusUiState(visible = true, percent = 100), controller.state.value)

        shadowOf(Looper.getMainLooper()).idleFor(
            TransferStatusController.DEFAULT_SUCCESS_DISPLAY_MS - 1,
            TimeUnit.MILLISECONDS,
        )
        assertTrue(controller.state.value.visible)
        assertEquals(100, controller.state.value.percent)

        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.MILLISECONDS)
        assertFalse(controller.state.value.visible)
        assertEquals(0, controller.state.value.percent)
    }

    @Test
    fun shouldHideImmediately_onFailureWithMainLooperScheduler() {
        val controller = TransferStatusController(MainLooperTransferStatusScheduler())

        controller.onProgress(100, 50)
        controller.onFinished(false)

        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(TransferStatusUiState(visible = false, percent = 0), controller.state.value)
    }
}
