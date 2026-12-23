package cn.devcxl.photosync.editor.ui

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.RawDenoiseOps
import cn.devcxl.photosync.editor.render.EditorSource
import cn.devcxl.photosync.editor.settings.DeviceMemoryTier
import cn.devcxl.photosync.editor.vision.RawDenoiseEngine
import cn.devcxl.photosync.editor.vision.RawDenoiseFailure
import cn.devcxl.photosync.editor.vision.RawDenoisePlan
import cn.devcxl.photosync.editor.vision.RawDenoiseResult
import cn.devcxl.photosync.editor.vision.RawDenoiseSpec
import cn.devcxl.photosync.wrapper.LinearRawBuffer

/**
 * Seam under test: [EditorRawDenoiseCoordinator] and [RawDenoiseFrameCache].
 *
 * The rules are the product of spec §8.5: one inference per `(source, model, condIso)`, strength
 * changes only re-blend, turning the switch off restores the untouched decode, and a failure keeps
 * the original instead of erroring out.
 */
class EditorRawDenoiseCoordinatorTest {

    private val sourcePath = "photo.arw"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @Test
    fun shouldRunOneInferenceAndStageTheBlend_whenTheGraphEnablesDenoise() {
        val host = FakeHost()
        val engine = FakeEngine()
        val coordinator = coordinator(host, engine)
        host.graph = EditGraph(rawDenoise = RawDenoiseOps(enabled = true, strength = 70))

        coordinator.onSourceLoaded(host.graph)

        assertEquals(1, engine.runs)
        assertTrue(coordinator.hasDenoisedFrame)
        assertEquals(1, host.appliedSources.size)
        assertTrue(host.appliedSources.single() != null)
    }

    @Test
    fun shouldOnlyReBlend_whenTheStrengthChangesAndTheKeyMatches() {
        val host = FakeHost()
        val engine = FakeEngine()
        val coordinator = coordinator(host, engine)
        host.graph = EditGraph(rawDenoise = RawDenoiseOps(enabled = true, strength = 20))

        coordinator.onSourceLoaded(host.graph)
        host.graph = host.graph.copy(rawDenoise = host.graph.rawDenoise.copy(strength = 45))
        coordinator.refresh(host.graph)
        host.graph = host.graph.copy(rawDenoise = host.graph.rawDenoise.copy(strength = 60))
        coordinator.refresh(host.graph)

        assertEquals("no new inference may run for a strength tick", 1, engine.runs)
        assertEquals(0.2f + (0.4f - 0.2f) * 0.6f, readRed(host.appliedSources.last()), 1e-3f)
    }

    @Test
    fun shouldSkipTheBlend_whenTheSameFrameAndStrengthAreAlreadyStaged() {
        val host = FakeHost()
        val engine = FakeEngine()
        val coordinator = coordinator(host, engine)
        host.graph = EditGraph(rawDenoise = RawDenoiseOps(enabled = true, strength = 70))

        coordinator.onSourceLoaded(host.graph)
        val applied = host.appliedSources.size
        coordinator.refresh(host.graph)

        assertEquals("an unrelated slider tick must not re-stage the frame", applied, host.appliedSources.size)
        assertEquals(1, engine.runs)
    }

    @Test
    fun shouldRerunAndInvalidateTheCache_whenTheIsoOverrideChanges() {
        val host = FakeHost()
        val engine = FakeEngine()
        val coordinator = coordinator(host, engine)
        host.graph = EditGraph(rawDenoise = RawDenoiseOps(enabled = true, strength = 70))

        coordinator.onSourceLoaded(host.graph)
        host.graph = host.graph.copy(rawDenoise = host.graph.rawDenoise.copy(isoOverride = 6400))
        coordinator.refresh(host.graph)
        host.graph = host.graph.copy(rawDenoise = host.graph.rawDenoise.copy(modelId = "treenet-denoise-full"))
        coordinator.refresh(host.graph)

        assertEquals(3, engine.runs)
    }

    @Test
    fun shouldRestoreTheUntouchedDecode_whenTheSwitchTurnsOff() {
        val host = FakeHost()
        val engine = FakeEngine()
        val coordinator = coordinator(host, engine)
        host.graph = EditGraph(rawDenoise = RawDenoiseOps(enabled = true, strength = 70))
        coordinator.onSourceLoaded(host.graph)

        host.graph = EditGraph()
        coordinator.refresh(host.graph)

        assertNull(host.appliedSources.last())
        assertEquals(1, engine.runs)
    }

    @Test
    fun shouldNeverStageADenoisedFrame_whenTheEngineFails() {
        val host = FakeHost()
        val engine = FakeEngine(
            failure = RawDenoiseResult.Failure(RawDenoiseFailure.SESSION_UNAVAILABLE, null)
        )
        val coordinator = coordinator(host, engine)
        host.graph = EditGraph(rawDenoise = RawDenoiseOps(enabled = true, strength = 70))

        coordinator.onSourceLoaded(host.graph)

        assertEquals(1, engine.runs)
        assertTrue(host.appliedSources.isEmpty())
        assertEquals(RawDenoiseFailure.SESSION_UNAVAILABLE, host.failures.last())
    }

    @Test
    fun shouldRecordTheMeasuredTileTime_whenTheRunSucceeds() {
        val host = FakeHost()
        val engine = FakeEngine()
        val recorded = mutableListOf<Long>()
        val coordinator = coordinator(host, engine, recordTileMs = { _, _, ms -> recorded += ms })
        host.graph = EditGraph(rawDenoise = RawDenoiseOps(enabled = true, strength = 70))

        coordinator.onSourceLoaded(host.graph)

        assertEquals(listOf(100L), recorded)
    }

    @Test
    fun shouldCancelHideProgressAndIgnoreLateRefresh_whenReleasedForDestroy() {
        val localScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val host = FakeHost()
            val engine = GatedEngine()
            val coordinator = coordinator(
                host = host,
                engine = engine,
                scope = localScope,
                workDispatcher = Dispatchers.Unconfined
            )
            host.graph = EditGraph(rawDenoise = RawDenoiseOps(enabled = true, strength = 70))
            coordinator.onSourceLoaded(host.graph)
            assertTrue(engine.firstStarted.await(5, TimeUnit.SECONDS))
            val runId = host.progressRunIds.single()

            coordinator.release()
            coordinator.release()

            assertTrue(engine.firstCancelled.await(5, TimeUnit.SECONDS))
            assertTrue("owned progress must be hidden on destroy", host.hiddenRunIds.contains(runId))
            assertTrue("no denoised frame may be applied after destroy", host.appliedSources.isEmpty())
            assertTrue("cancellation must not report a failure", host.failures.isEmpty())

            coordinator.refresh(host.graph)
            assertTrue("late refresh after destroy must not start new work", host.progressRunIds.size == 1)
        } finally {
            localScope.cancel()
        }
    }

    @Test
    fun shouldNotCancelReplacementJob_whenCancelAValidatesAcrossBJobSwap() {
        val localScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val host = FakeHost()
            val engine = GatedEngine()
            val coordinator = coordinator(
                host = host,
                engine = engine,
                scope = localScope,
                workDispatcher = Dispatchers.Unconfined
            )
            host.graph = EditGraph(rawDenoise = RawDenoiseOps(enabled = true, strength = 70))
            coordinator.onSourceLoaded(host.graph)
            assertTrue(engine.firstStarted.await(5, TimeUnit.SECONDS))
            val runA = host.progressRunIds.last()

            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            coordinator.beforeCancelJobHook = {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            val cancelThread = Thread { coordinator.cancel(runA) }
            cancelThread.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))

            host.graph = host.graph.copy(
                rawDenoise = host.graph.rawDenoise.copy(isoOverride = 6400)
            )
            val startNanos = System.nanoTime()
            coordinator.refresh(host.graph)
            val refreshElapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
            assertTrue(
                "refresh must not wait for cancel's callback, took ${refreshElapsedMs}ms",
                refreshElapsedMs < 2_000L
            )
            assertTrue(engine.secondStarted.await(5, TimeUnit.SECONDS))
            val runB = host.progressRunIds.last()
            assertNotEquals(runA, runB)

            release.countDown()
            cancelThread.join(5_000)
            assertFalse(cancelThread.isAlive)
            assertTrue(engine.firstCancelled.await(5, TimeUnit.SECONDS))
            assertFalse(engine.secondCancelled.await(200, TimeUnit.MILLISECONDS))

            // A stale run-id cancel must leave the replacement job untouched.
            coordinator.beforeCancelJobHook = null
            coordinator.cancel(runA)
            assertFalse(engine.secondCancelled.await(200, TimeUnit.MILLISECONDS))

            coordinator.cancel(runB)
            assertTrue(engine.secondCancelled.await(5, TimeUnit.SECONDS))
        } finally {
            localScope.cancel()
        }
    }

    @Test
    fun shouldNotCancelReplacementJob_whenStaleApplyBlendRunsAfterJobSwap() {
        val localScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val host = FakeHost()
            val engine = GatedSecondRunEngine()
            val coordinator = coordinator(
                host = host,
                engine = engine,
                scope = localScope,
                workDispatcher = Dispatchers.Unconfined
            )
            val staleApplyEntered = CountDownLatch(1)
            val releaseStaleApply = CountDownLatch(1)
            val staleApplyDecided = CountDownLatch(1)
            coordinator.beforeApplyBlendHook = {
                staleApplyEntered.countDown()
                releaseStaleApply.await(5, TimeUnit.SECONDS)
            }
            coordinator.afterApplyBlendStateHook = { accepted ->
                if (!accepted) staleApplyDecided.countDown()
            }
            host.graph = EditGraph(rawDenoise = RawDenoiseOps(enabled = true, strength = 70))
            coordinator.onSourceLoaded(host.graph)
            assertTrue(staleApplyEntered.await(5, TimeUnit.SECONDS))

            coordinator.beforeApplyBlendHook = null
            host.graph = host.graph.copy(
                rawDenoise = host.graph.rawDenoise.copy(isoOverride = 6400)
            )
            coordinator.refresh(host.graph)
            assertTrue(engine.secondStarted.await(5, TimeUnit.SECONDS))

            releaseStaleApply.countDown()
            assertTrue(staleApplyDecided.await(5, TimeUnit.SECONDS))
            assertFalse(
                "stale applyBlend must not cancel the replacement job",
                engine.secondCancelled.get()
            )
            engine.releaseSecond.complete(Unit)
            assertTrue(host.applySignal.await(5, TimeUnit.SECONDS))
            assertFalse(engine.secondCancelled.get())
            assertTrue(host.appliedSources.last() != null)
        } finally {
            localScope.cancel()
        }
    }

    private fun coordinator(
        host: FakeHost,
        engine: RawDenoiseEngine,
        recordTileMs: (DeviceMemoryTier, String, Long) -> Unit = { _, _, _ -> },
        scope: CoroutineScope = this.scope,
        workDispatcher: CoroutineDispatcher = Dispatchers.Unconfined
    ): EditorRawDenoiseCoordinator = EditorRawDenoiseCoordinator(
        sourcePath = sourcePath,
        scope = scope,
        engine = engine,
        host = host,
        proxyMaxEdgePx = 1024,
        workDispatcher = workDispatcher,
        mainDispatcher = Dispatchers.Unconfined,
        measuredTileMs = { _, _ -> 10L },
        recordTileMs = recordTileMs
    )

    private fun readRed(source: EditorSource.LinearRawSource?): Float {
        val pixel = FloatArray(4)
        source?.full?.readPixel(0, pixel)
        return pixel[0]
    }

    private inner class FakeHost : EditorRawDenoiseCoordinator.Host {
        var graph: EditGraph = EditGraph()
        val appliedSources = mutableListOf<EditorSource.LinearRawSource?>()
        val failures = mutableListOf<RawDenoiseFailure>()
        val failureRunIds = mutableListOf<Long?>()
        val progressRunIds = mutableListOf<Long>()
        val hiddenRunIds = mutableListOf<Long>()
        val applySignal = CountDownLatch(1)
        private var nextRunId = 0L
        @Volatile
        private var activeRunId = 0L
        val source = EditorSource.LinearRawSource(
            full = uniformFrame(value = 0.2f),
            proxy = uniformFrame(value = 0.2f)
        )

        override fun linearSource(): EditorSource.LinearRawSource = source

        override fun applyDenoisedSource(source: EditorSource.LinearRawSource?, graph: EditGraph) {
            appliedSources += source
            applySignal.countDown()
        }

        override fun showProgress(label: CharSequence, percent: Int): Long {
            val runId = ++nextRunId
            activeRunId = runId
            progressRunIds += runId
            return runId
        }

        override fun updateProgress(runId: Long, label: CharSequence, percent: Int) = Unit

        override fun hideProgress(runId: Long) {
            hiddenRunIds += runId
        }

        override fun isProgressRunCurrent(runId: Long): Boolean = runId == activeRunId

        override fun progressLabel(completed: Int, total: Int, etaMillis: Long?): CharSequence =
            "$completed/$total"

        override fun onDenoiseFailed(runId: Long?, reason: RawDenoiseFailure) {
            failureRunIds += runId
            failures += reason
        }

        override fun currentGraph(): EditGraph = graph
    }

    private class GatedSecondRunEngine(
        override val denoiseSpec: RawDenoiseSpec = RawDenoiseSpec.STANDARD
    ) : RawDenoiseEngine {

        private val runs = AtomicInteger(0)
        val secondStarted = CountDownLatch(1)
        val releaseSecond = CompletableDeferred<Unit>()
        val secondCancelled = AtomicBoolean(false)

        override fun isInstalled(): Boolean = true

        override suspend fun run(
            source: LinearRawBuffer,
            strength: Int,
            isoOverride: Int?,
            plan: RawDenoisePlan?,
            onProgress: (completedTiles: Int, tileCount: Int) -> Unit
        ): RawDenoiseResult {
            if (runs.incrementAndGet() == 1) {
                onProgress(1, 1)
                return RawDenoiseResult.Success(
                    buffer = uniformFrame(source.width, source.height, 0.4f),
                    tiles = 1,
                    elapsedMs = 100L
                )
            }
            secondStarted.countDown()
            try {
                releaseSecond.await()
            } catch (cancelled: CancellationException) {
                secondCancelled.set(true)
                throw cancelled
            }
            onProgress(1, 1)
            return RawDenoiseResult.Success(
                buffer = uniformFrame(source.width, source.height, 0.6f),
                tiles = 1,
                elapsedMs = 100L
            )
        }
    }

    private class GatedEngine(
        override val denoiseSpec: RawDenoiseSpec = RawDenoiseSpec.STANDARD
    ) : RawDenoiseEngine {

        private val runs = AtomicInteger(0)
        private val firstGate = CompletableDeferred<Unit>()
        private val secondGate = CompletableDeferred<Unit>()
        val firstStarted = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val firstCancelled = CountDownLatch(1)
        val secondCancelled = CountDownLatch(1)

        override fun isInstalled(): Boolean = true

        override suspend fun run(
            source: LinearRawBuffer,
            strength: Int,
            isoOverride: Int?,
            plan: RawDenoisePlan?,
            onProgress: (completedTiles: Int, tileCount: Int) -> Unit
        ): RawDenoiseResult {
            if (runs.incrementAndGet() == 1) {
                firstStarted.countDown()
                try {
                    firstGate.await()
                } catch (cancelled: CancellationException) {
                    firstCancelled.countDown()
                    throw cancelled
                }
            } else {
                secondStarted.countDown()
                try {
                    secondGate.await()
                } catch (cancelled: CancellationException) {
                    secondCancelled.countDown()
                    throw cancelled
                }
            }
            return RawDenoiseResult.Success(
                buffer = uniformFrame(source.width, source.height, 0.4f),
                tiles = 1,
                elapsedMs = 100L
            )
        }
    }

    private class FakeEngine(
        override val denoiseSpec: RawDenoiseSpec = RawDenoiseSpec.STANDARD,
        private val failure: RawDenoiseResult? = null
    ) : RawDenoiseEngine {

        var runs: Int = 0
            private set

        override fun isInstalled(): Boolean = true

        override suspend fun run(
            source: LinearRawBuffer,
            strength: Int,
            isoOverride: Int?,
            plan: RawDenoisePlan?,
            onProgress: (completedTiles: Int, tileCount: Int) -> Unit
        ): RawDenoiseResult {
            runs++
            onProgress(1, 1)
            failure?.let { return it }
            return RawDenoiseResult.Success(
                buffer = guardedFrame(source.width, source.height),
                tiles = 1,
                elapsedMs = 100L
            )
        }

        private fun guardedFrame(width: Int, height: Int): LinearRawBuffer = uniformFrame(width, height, 0.4f)
    }

    private companion object {
        fun uniformFrame(width: Int = 320, height: Int = 200, value: Float = 0.2f): LinearRawBuffer {
            val samples = FloatArray(width * height * 4)
            for (index in 0 until width * height) {
                samples[index * 4] = value
                samples[index * 4 + 1] = value
                samples[index * 4 + 2] = value
                samples[index * 4 + 3] = 1.0f
            }
            return LinearRawBuffer.fromSamples(width, height, 1.0f, 800f, samples)
        }
    }
}
