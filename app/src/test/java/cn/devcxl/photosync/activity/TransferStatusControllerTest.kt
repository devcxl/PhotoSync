package cn.devcxl.photosync.activity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferStatusControllerTest {

    private val scheduler = FakeTransferStatusScheduler()
    private val controller = TransferStatusController(scheduler)

    @Test
    fun shouldShow100ThenHideAfterHold_whenFastTransferRunsFrom0To100() {
        controller.onProgress(100, 0)
        assertEquals(TransferStatusUiState(visible = true, percent = 0), controller.state.value)

        controller.onProgress(100, 100)
        assertEquals(TransferStatusUiState(visible = true, percent = 100), controller.state.value)

        controller.onFinished(true)
        assertEquals(TransferStatusUiState(visible = true, percent = 100), controller.state.value)

        scheduler.advanceBy(TransferStatusController.DEFAULT_SUCCESS_DISPLAY_MS - 1)
        assertEquals(TransferStatusUiState(visible = true, percent = 100), controller.state.value)

        scheduler.advanceBy(1)
        assertEquals(TransferStatusUiState(visible = false, percent = 0), controller.state.value)
    }

    @Test
    fun shouldForce100AndHide_whenLastProgressWas99ButTransferSucceeded() {
        controller.onProgress(100, 0)
        controller.onProgress(100, 99)
        assertEquals(99, controller.state.value.percent)

        controller.onFinished(true)
        assertEquals(TransferStatusUiState(visible = true, percent = 100), controller.state.value)

        scheduler.advanceBy(TransferStatusController.DEFAULT_SUCCESS_DISPLAY_MS)
        assertEquals(TransferStatusUiState(visible = false, percent = 0), controller.state.value)
    }

    @Test
    fun shouldShow100_whenSuccessArrivesWithoutAnyProgressTick() {
        controller.onFinished(true)
        assertEquals(TransferStatusUiState(visible = true, percent = 100), controller.state.value)

        scheduler.advanceBy(TransferStatusController.DEFAULT_SUCCESS_DISPLAY_MS)
        assertEquals(TransferStatusUiState(visible = false, percent = 0), controller.state.value)
    }

    @Test
    fun shouldHideImmediatelyWithoutShowing100_whenTransferFails() {
        controller.onProgress(100, 50)
        assertEquals(TransferStatusUiState(visible = true, percent = 50), controller.state.value)

        controller.onFinished(false)
        assertEquals(TransferStatusUiState(visible = false, percent = 0), controller.state.value)
        assertEquals(0, scheduler.pendingCount())

        scheduler.advanceBy(10_000)
        assertEquals(TransferStatusUiState(visible = false, percent = 0), controller.state.value)
    }

    @Test
    fun shouldHideImmediatelyWithoutShowing100_whenTransferIsCancelled() {
        controller.onProgress(100, 40)
        assertEquals(TransferStatusUiState(visible = true, percent = 40), controller.state.value)

        controller.onFinished(false)
        assertEquals(TransferStatusUiState(visible = false, percent = 0), controller.state.value)

        scheduler.advanceBy(TransferStatusController.DEFAULT_SUCCESS_DISPLAY_MS)
        assertEquals(TransferStatusUiState(visible = false, percent = 0), controller.state.value)
    }

    @Test
    fun shouldShowCardAgainForSecondTransfer_andNotHideByFirstTimer() {
        controller.onProgress(100, 0)
        controller.onProgress(100, 100)
        controller.onFinished(true)
        assertEquals(TransferStatusUiState(visible = true, percent = 100), controller.state.value)

        scheduler.advanceBy(TransferStatusController.DEFAULT_SUCCESS_DISPLAY_MS / 2)
        controller.onProgress(100, 10)
        assertEquals(TransferStatusUiState(visible = true, percent = 10), controller.state.value)

        scheduler.advanceBy(TransferStatusController.DEFAULT_SUCCESS_DISPLAY_MS * 2)
        assertEquals(TransferStatusUiState(visible = true, percent = 10), controller.state.value)

        controller.onProgress(100, 60)
        controller.onProgress(100, 100)
        controller.onFinished(true)
        assertEquals(TransferStatusUiState(visible = true, percent = 100), controller.state.value)

        scheduler.advanceBy(TransferStatusController.DEFAULT_SUCCESS_DISPLAY_MS)
        assertEquals(TransferStatusUiState(visible = false, percent = 0), controller.state.value)
    }

    @Test
    fun shouldClearImmediately_andIgnoreLateSuccess_whenDisconnectedOrErrored() {
        controller.onProgress(100, 50)
        controller.clear()
        assertEquals(TransferStatusUiState(visible = false, percent = 0), controller.state.value)
        assertEquals(0, scheduler.pendingCount())

        controller.onFinished(true)
        scheduler.advanceBy(TransferStatusController.DEFAULT_SUCCESS_DISPLAY_MS)
        assertEquals(TransferStatusUiState(visible = false, percent = 0), controller.state.value)
    }

    @Test
    fun shouldClearCompletionHold_whenDisconnectedOrErrored() {
        controller.onProgress(100, 100)
        controller.onFinished(true)
        assertEquals(TransferStatusUiState(visible = true, percent = 100), controller.state.value)

        controller.clear()
        assertEquals(TransferStatusUiState(visible = false, percent = 0), controller.state.value)
        assertEquals(0, scheduler.pendingCount())

        scheduler.advanceBy(TransferStatusController.DEFAULT_SUCCESS_DISPLAY_MS)
        assertEquals(TransferStatusUiState(visible = false, percent = 0), controller.state.value)
    }

    @Test
    fun shouldKeepOldStackProgressAndCompleteAt100BeforeHiding() {
        controller.onProgress(100, 0)
        controller.onProgress(100, 25)
        controller.onProgress(100, 50)
        controller.onProgress(100, 100)
        assertEquals(TransferStatusUiState(visible = true, percent = 100), controller.state.value)

        // Old-stack completion arrives through the downloaded listener as a success.
        controller.onFinished(true)
        assertEquals(TransferStatusUiState(visible = true, percent = 100), controller.state.value)

        scheduler.advanceBy(TransferStatusController.DEFAULT_SUCCESS_DISPLAY_MS)
        assertEquals(TransferStatusUiState(visible = false, percent = 0), controller.state.value)
    }

    private class FakeTransferStatusScheduler : TransferStatusScheduler {
        private data class Task(
            val dueAt: Long,
            val order: Long,
            val action: () -> Unit,
        )

        private var now = 0L
        private var order = 0L
        private val tasks = mutableListOf<Task>()

        override fun dispatch(action: () -> Unit) {
            action()
        }

        override fun schedule(delayMs: Long, action: () -> Unit): TransferStatusSchedule {
            val task = Task(now + delayMs, ++order, action)
            tasks += task
            return TransferStatusSchedule { tasks.remove(task) }
        }

        fun advanceBy(ms: Long) {
            val target = now + ms
            while (true) {
                val next = tasks
                    .filter { it.dueAt <= target }
                    .minWithOrNull(compareBy<Task>({ it.dueAt }, { it.order }))
                    ?: break
                tasks.remove(next)
                now = next.dueAt
                next.action()
            }
            now = target
        }

        fun pendingCount(): Int = tasks.size
    }
}
