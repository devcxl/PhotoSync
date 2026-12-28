package cn.devcxl.photosync.activity

import kotlin.coroutines.CoroutineContext

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Seam under test: [PortraitEngineWarmup] — one background attempt per process, idempotent
 * repeated requests, and failures swallowed so lazy initialization on demand stays reachable.
 */
class PortraitEngineWarmupTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val dispatcher = ManualDispatcher()
    private var calls = 0

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun shouldRunWarmupOnceOnBackgroundDispatcher_whenRequestedRepeatedly() {
        val warmup = PortraitEngineWarmup(
            scope = scope,
            warmEngine = {
                calls++
                true
            },
            ioDispatcher = dispatcher
        )

        warmup.warmOnce()
        warmup.warmOnce()
        assertEquals("warmup must be queued, not run inline on the caller", 0, calls)
        assertEquals(1, dispatcher.pending)

        dispatcher.runAll()
        warmup.warmOnce()
        dispatcher.runAll()

        assertEquals(1, calls)
    }

    @Test
    fun shouldNotCrashOrRetry_whenWarmupReturnsFalse() {
        val warmup = PortraitEngineWarmup(
            scope = scope,
            warmEngine = {
                calls++
                false
            },
            ioDispatcher = dispatcher
        )

        warmup.warmOnce()
        dispatcher.runAll()
        warmup.warmOnce()
        dispatcher.runAll()

        assertEquals(1, calls)
    }

    @Test
    fun shouldNotCrashOrRetry_whenWarmupThrows() {
        val warmup = PortraitEngineWarmup(
            scope = scope,
            warmEngine = {
                calls++
                throw IllegalStateException("MediaPipe unavailable")
            },
            ioDispatcher = dispatcher
        )

        warmup.warmOnce()
        dispatcher.runAll()
        warmup.warmOnce()
        dispatcher.runAll()

        assertEquals(1, calls)
        assertTrue(dispatcher.isEmpty)
    }

    private class ManualDispatcher : CoroutineDispatcher() {
        private val queued = ArrayDeque<Runnable>()

        val pending: Int get() = queued.size
        val isEmpty: Boolean get() = queued.isEmpty()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queued.addLast(block)
        }

        fun runAll() {
            while (queued.isNotEmpty()) queued.removeFirst().run()
        }
    }
}
