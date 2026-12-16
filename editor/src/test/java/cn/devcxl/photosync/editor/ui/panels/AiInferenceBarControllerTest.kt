package cn.devcxl.photosync.editor.ui.panels

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Seam under test: [AiInferenceBarController] — the non-blocking inference bar's progress and
 * cancel contract.
 */
class AiInferenceBarControllerTest {

    private class FakeHost : AiInferenceBarController.Host {
        var barVisible = false
        var labelText: CharSequence = ""
        var progressValue = -1
        var visibilityChanges = 0
        var failedState = false

        override fun setVisible(visible: Boolean) {
            barVisible = visible
            visibilityChanges++
        }

        override fun setLabel(label: CharSequence) {
            labelText = label
        }

        override fun setProgress(percent: Int) {
            progressValue = percent
        }

        override fun setFailed(failed: Boolean) {
            failedState = failed
        }
    }

    @Test
    fun shouldShowLabelAndClampedProgress_whenStartingAnInference() {
        val host = FakeHost()
        val controller = AiInferenceBarController(host) { }

        val runId = controller.show("MODNet", initialProgress = 8)

        assertTrue(controller.isVisible)
        assertEquals(runId, controller.activeRunId)
        assertTrue(host.barVisible)
        assertEquals("MODNet", host.labelText.toString())
        assertEquals(8, host.progressValue)
        assertFalse(controller.isCancelRequested)
    }

    @Test
    fun shouldClampProgressIntoTheBarRange_whenUpdatingIt() {
        val host = FakeHost()
        val controller = AiInferenceBarController(host) { }
        controller.show("MODNet")

        controller.updateProgress(150)
        assertEquals(100, controller.progress)
        assertEquals(100, host.progressValue)

        controller.updateProgress(-20)
        assertEquals(0, controller.progress)
        assertEquals(0, host.progressValue)
    }

    @Test
    fun shouldIgnoreProgressUpdates_whenTheBarIsHidden() {
        val host = FakeHost()
        val controller = AiInferenceBarController(host) { }

        controller.updateProgress(55)

        assertFalse(controller.isVisible)
        assertEquals(-1, host.progressValue)
    }

    @Test
    fun shouldCancelOnceAndHide_whenTheCancelButtonIsTappedRepeatedly() {
        val host = FakeHost()
        var cancelCount = 0
        val controller = AiInferenceBarController(host) { cancelCount++ }
        controller.show("MI-GAN", initialProgress = 30)

        controller.cancel()
        controller.cancel()

        assertEquals(1, cancelCount)
        assertTrue(controller.isCancelRequested)
        assertFalse(controller.isVisible)
        assertFalse(host.barVisible)
    }

    @Test
    fun shouldResetTheCancelFlag_whenShowingTheNextRun() {
        val host = FakeHost()
        val controller = AiInferenceBarController(host) { }
        controller.show("MI-GAN")
        controller.cancel()

        controller.show("MODNet", initialProgress = 5)

        assertTrue(controller.isVisible)
        assertFalse(controller.isCancelRequested)
        assertEquals(5, host.progressValue)
    }

    @Test
    fun shouldHideWithoutCancelling_whenTheRunFinishes() {
        val host = FakeHost()
        var cancelCount = 0
        val controller = AiInferenceBarController(host) { cancelCount++ }
        controller.show("MODNet")

        controller.dismiss()

        assertEquals(0, cancelCount)
        assertFalse(controller.isVisible)
        assertFalse(controller.isFailed)
        assertFalse(host.barVisible)
        assertEquals(0, controller.progress)
        assertEquals(0, host.progressValue)
        assertFalse(host.failedState)
    }

    @Test
    fun shouldShowFailureWithZeroProgress_whenTheRunFails() {
        val host = FakeHost()
        val controller = AiInferenceBarController(host) { }
        val runId = controller.show("MODNet", initialProgress = 60)

        controller.fail(runId, "MODNet failed")

        assertTrue(controller.isVisible)
        assertTrue(controller.isFailed)
        assertFalse(controller.isRunning)
        assertEquals(0, controller.progress)
        assertEquals(0, host.progressValue)
        assertEquals("MODNet failed", host.labelText.toString())
        assertTrue(host.barVisible)
        assertTrue(host.failedState)
    }

    @Test
    fun shouldIgnoreProgressAndLabelUpdates_whenFailed() {
        val host = FakeHost()
        val controller = AiInferenceBarController(host) { }
        val runId = controller.show("MODNet", initialProgress = 40)
        controller.fail(runId, "MODNet failed")

        controller.updateProgress(runId, 90)
        controller.updateLabel(runId, "refine")

        assertEquals(0, controller.progress)
        assertEquals(0, host.progressValue)
        assertEquals("MODNet failed", host.labelText.toString())
    }

    @Test
    fun shouldDismissFailureWithoutCancelling_whenActionTapped() {
        val host = FakeHost()
        var cancelCount = 0
        val controller = AiInferenceBarController(host) { cancelCount++ }
        val runId = controller.show("MODNet")
        controller.fail(runId, "MODNet failed")

        controller.onActionClicked()
        controller.onActionClicked()

        assertEquals(0, cancelCount)
        assertFalse(controller.isVisible)
        assertFalse(controller.isFailed)
        assertFalse(host.barVisible)
        assertFalse(host.failedState)
        assertEquals(0, host.progressValue)
    }

    @Test
    fun shouldRouteActionToCancelOnce_whenActionTappedWhileRunning() {
        val host = FakeHost()
        var cancelCount = 0
        val controller = AiInferenceBarController(host) { cancelCount++ }
        controller.show("MI-GAN", initialProgress = 30)

        controller.onActionClicked()
        controller.onActionClicked()

        assertEquals(1, cancelCount)
        assertTrue(controller.isCancelRequested)
        assertFalse(controller.isVisible)
        assertFalse(host.barVisible)
    }

    @Test
    fun shouldIgnoreLateFailure_whenTheRunWasCancelled() {
        val host = FakeHost()
        val controller = AiInferenceBarController(host) { }
        val runId = controller.show("MI-GAN")
        controller.cancel()

        controller.fail(runId, "late failure")
        controller.updateProgress(runId, 80)
        controller.dismiss(runId)

        assertFalse(controller.isVisible)
        assertFalse(controller.isFailed)
        assertFalse(host.barVisible)
        assertFalse(host.failedState)
        assertEquals(0, controller.progress)
    }

    @Test
    fun shouldShowFreshFailureAfterCancel_whenNoRunIdMatchesTheCancelledRun() {
        val host = FakeHost()
        val controller = AiInferenceBarController(host) { }
        val cancelledRun = controller.show("MI-GAN")
        controller.cancel()

        controller.fail("source not ready")

        assertTrue(controller.isVisible)
        assertTrue(controller.isFailed)
        assertEquals(0, controller.progress)
        assertEquals("source not ready", host.labelText.toString())
        assertTrue(host.barVisible)
        assertTrue(host.failedState)
        val freshRun = checkNotNull(controller.activeRunId)
        assertNotEquals(cancelledRun, freshRun)
        assertFalse(controller.isRunCurrent(cancelledRun))
        assertTrue(controller.isRunCurrent(freshRun))
    }

    @Test
    fun shouldIgnoreLateCallbacksFromCancelledRun_whenNextRunStartedImmediately() {
        val host = FakeHost()
        var cancelCount = 0
        val controller = AiInferenceBarController(host) { cancelCount++ }
        val runA = controller.show("run A", initialProgress = 10)
        controller.cancel()
        val runB = controller.show("run B", initialProgress = 20)

        controller.updateProgress(runA, 90)
        controller.updateLabel(runA, "stale label")
        controller.fail(runA, "stale failure")
        controller.dismiss(runA)

        assertEquals(1, cancelCount)
        assertNotEquals(runA, runB)
        assertTrue(controller.isVisible)
        assertFalse(controller.isFailed)
        assertEquals(runB, controller.activeRunId)
        assertEquals(20, controller.progress)
        assertEquals(20, host.progressValue)
        assertEquals("run B", host.labelText.toString())
        assertTrue(host.barVisible)
        assertFalse(host.failedState)
        assertEquals(host.progressValue, 20)
    }

    @Test
    fun shouldIgnoreStaleFailCompletionAndProgress_whenOldRunFinishesAfterNewShow() {
        val host = FakeHost()
        val controller = AiInferenceBarController(host) { }
        val runA = controller.show("run A", initialProgress = 15)
        val runB = controller.show("run B", initialProgress = 35)

        controller.updateProgress(runA, 75)
        controller.updateLabel(runA, "old progress")
        controller.fail(runA, "old failure")
        controller.dismiss(runA)

        assertTrue(controller.isVisible)
        assertFalse(controller.isFailed)
        assertEquals(runB, controller.activeRunId)
        assertEquals(35, controller.progress)
        assertEquals(35, host.progressValue)
        assertEquals("run B", host.labelText.toString())
        assertTrue(host.barVisible)
        assertFalse(host.failedState)

        controller.fail(runB, "run B failed")
        assertTrue(controller.isFailed)
        assertEquals("run B failed", host.labelText.toString())
    }

    @Test
    fun shouldIgnoreCallbacksAfterFailureClosed_whenSameRunReportsLate() {
        val host = FakeHost()
        val controller = AiInferenceBarController(host) { }
        val runId = controller.show("MODNet")
        controller.fail(runId, "MODNet failed")

        controller.onActionClicked()
        controller.fail(runId, "late failure")
        controller.updateProgress(runId, 50)
        controller.dismiss(runId)

        assertFalse(controller.isVisible)
        assertFalse(controller.isFailed)
        assertNull(controller.activeRunId)
        assertFalse(host.barVisible)
        assertEquals("MODNet failed", host.labelText.toString())
    }

    @Test
    fun shouldIgnoreUntrackedFailure_whenAnotherRunIsActive() {
        val host = FakeHost()
        val controller = AiInferenceBarController(host) { }
        controller.show("run A", initialProgress = 10)
        controller.cancel()
        val runB = controller.show("run B", initialProgress = 20)

        controller.fail("stale blend OOM")

        assertTrue(controller.isVisible)
        assertTrue(controller.isRunning)
        assertFalse(controller.isFailed)
        assertEquals(runB, controller.activeRunId)
        assertEquals("run B", host.labelText.toString())
        assertEquals(20, controller.progress)
        assertEquals(20, host.progressValue)
        assertTrue(host.barVisible)
        assertFalse(host.failedState)

        controller.fail(runB, "run B failed")
        controller.fail("another untracked failure")

        assertTrue(controller.isFailed)
        assertEquals(runB, controller.activeRunId)
        assertEquals("run B failed", host.labelText.toString())
        assertTrue(host.failedState)
    }

    @Test
    fun shouldNotBlockNewShowAndCancelOnlyCapturedRun_whenOldCancelHandlerIsSlow() {
        val host = FakeHost()
        val fallbackCalls = AtomicInteger(0)
        val controller = AiInferenceBarController(host) { fallbackCalls.incrementAndGet() }
        val runA = controller.show("run A", initialProgress = 10)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val handlerA = AtomicInteger(0)
        val handlerB = AtomicInteger(0)
        controller.setCancelHandler(runA) {
            handlerA.incrementAndGet()
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        val cancelThread = Thread { controller.cancel() }
        cancelThread.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        val startNanos = System.nanoTime()
        val runB = controller.show("run B", initialProgress = 20)
        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L

        assertTrue(
            "new show must not wait for the old cancel handler, took ${elapsedMs}ms",
            elapsedMs < 2_000L
        )
        assertEquals(runB, controller.activeRunId)
        assertTrue(controller.isVisible)
        assertTrue(controller.isRunning)
        assertEquals("run B", host.labelText.toString())
        assertEquals(20, host.progressValue)

        release.countDown()
        cancelThread.join(5_000)
        assertFalse(cancelThread.isAlive)
        assertEquals(1, handlerA.get())
        assertEquals(0, handlerB.get())
        assertEquals(0, fallbackCalls.get())
        assertEquals(runB, controller.activeRunId)
        assertTrue(controller.isVisible)
        assertTrue(controller.isRunning)
        assertEquals("run B", host.labelText.toString())
        assertEquals(20, host.progressValue)

        controller.setCancelHandler(runB) { handlerB.incrementAndGet() }
        controller.cancel()
        assertEquals(1, handlerB.get())
        assertEquals(1, handlerA.get())
        assertFalse(controller.isVisible)
        assertFalse(host.barVisible)
    }

    @Test
    fun shouldCancelOnlyCapturedRun_whenNewShowStartsBetweenActionAndCallback() {
        val host = FakeHost()
        val fallbackCalls = AtomicInteger(0)
        val controller = AiInferenceBarController(host) { fallbackCalls.incrementAndGet() }
        val runA = controller.show("run A", initialProgress = 10)
        val handlerA = AtomicInteger(0)
        val handlerB = AtomicInteger(0)
        controller.setCancelHandler(runA) { handlerA.incrementAndGet() }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        controller.beforeCancelDispatchHook = {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        val clickThread = Thread { controller.onActionClicked() }
        clickThread.start()
        assertTrue(entered.await(5_000, TimeUnit.MILLISECONDS))
        // A already consumed the action; another click while the callback is blocked is a no-op.
        controller.onActionClicked()

        val startNanos = System.nanoTime()
        val runB = controller.show("run B", initialProgress = 20)
        val showElapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
        controller.setCancelHandler(runB) { handlerB.incrementAndGet() }

        assertTrue("show must not wait for the old action callback, took ${showElapsedMs}ms", showElapsedMs < 2_000L)
        release.countDown()
        clickThread.join(5_000)
        assertFalse(clickThread.isAlive)
        assertEquals(1, handlerA.get())
        assertEquals(0, handlerB.get())
        assertEquals(0, fallbackCalls.get())
        assertEquals(runB, controller.activeRunId)
        assertTrue(controller.isVisible)
        assertTrue(controller.isRunning)
        assertEquals("run B", host.labelText.toString())
        assertEquals(20, host.progressValue)

        controller.beforeCancelDispatchHook = null
        controller.onActionClicked()
        controller.onActionClicked()
        assertEquals(1, handlerB.get())
        assertEquals(1, handlerA.get())
        assertFalse(controller.isVisible)
    }

    @Test
    fun shouldKeepFailureVisible_whenSameRunCompletionArrivesAfterFailure() {
        val host = FakeHost()
        val controller = AiInferenceBarController(host) { }
        val runId = controller.show("MODNet")
        controller.fail(runId, "MODNet failed")

        controller.dismiss(runId)

        assertTrue(controller.isVisible)
        assertTrue(controller.isFailed)
        assertEquals("MODNet failed", host.labelText.toString())
        assertTrue(host.failedState)
    }

    @Test
    fun shouldIgnoreTokenScopedProgressAndLabelUpdatesAfterAnotherRunTakesOver() {
        val host = FakeHost()
        val controller = AiInferenceBarController(host) { }
        val first = controller.show("sky segmentation", initialProgress = 20)
        val second = controller.show("RAW denoise", initialProgress = 40)

        assertFalse(controller.updateProgressIfCurrent(first, 90))
        assertFalse(controller.updateLabelIfCurrent(first, "stale"))
        assertEquals(40, controller.progress)
        assertEquals(40, host.progressValue)
        assertEquals("RAW denoise", host.labelText.toString())
        assertFalse(controller.isCurrent(first))

        assertTrue(controller.isCurrent(second))
        assertTrue(controller.updateLabelIfCurrent(second, "RAW denoise 2/4"))
        assertTrue(controller.updateProgressIfCurrent(second, 65))
        assertEquals(65, controller.progress)
        assertEquals(65, host.progressValue)
        assertEquals("RAW denoise 2/4", host.labelText.toString())
    }

    @Test
    fun shouldDismissOnlyWhenTheRunTokenIsStillCurrent() {
        val host = FakeHost()
        val controller = AiInferenceBarController(host) { }
        val skyToken = controller.show("sky segmentation", initialProgress = 20)

        controller.show("RAW denoise", initialProgress = 40)
        assertFalse(controller.dismissIfCurrent(skyToken))
        assertTrue(controller.isVisible)
        assertTrue(host.barVisible)
        assertEquals("RAW denoise", host.labelText.toString())
        assertEquals(40, host.progressValue)

        assertTrue(controller.dismissIfCurrent(controller.show("sky segmentation")))
        assertFalse(controller.isVisible)
        assertFalse(host.barVisible)
    }
}
