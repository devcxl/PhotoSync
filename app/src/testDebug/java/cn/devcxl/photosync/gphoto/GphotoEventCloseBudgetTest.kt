package cn.devcxl.photosync.gphoto

import kotlinx.coroutines.runBlocking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GphotoEventCloseBudgetTest {

    @Test
    fun shouldReportDrained_whenTheInFlightStepFinishesWithinBudget() = runBlocking {
        var now = 0L
        val drained = GphotoEventCloseBudget.awaitDrained(
            running = { now < 30L },
            budgetMs = 100L,
            now = { now },
            pause = { now += it },
            pollMs = 10L,
        )

        assertTrue(drained)
        assertEquals(30L, now)
    }

    @Test
    fun shouldReportTimeout_withoutForcingAClose_whenTheStepKeepsRunning() = runBlocking {
        var now = 0L
        var running = true
        var pauses = 0
        val drained = GphotoEventCloseBudget.awaitDrained(
            running = { running },
            budgetMs = 50L,
            now = { now },
            pause = {
                pauses++
                now += it
            },
            pollMs = 10L,
        )

        assertFalse(drained)
        assertTrue(running)
        assertEquals(5, pauses)
    }
}
