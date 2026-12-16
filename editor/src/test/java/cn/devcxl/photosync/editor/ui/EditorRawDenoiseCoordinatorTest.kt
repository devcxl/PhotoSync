package cn.devcxl.photosync.editor.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.RawDenoiseOps
import cn.devcxl.photosync.editor.render.EditorSource
import cn.devcxl.photosync.editor.vision.DeviceMemoryTier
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

    private fun coordinator(
        host: FakeHost,
        engine: FakeEngine,
        recordTileMs: (DeviceMemoryTier, String, Long) -> Unit = { _, _, _ -> }
    ): EditorRawDenoiseCoordinator = EditorRawDenoiseCoordinator(
        sourcePath = sourcePath,
        scope = scope,
        engine = engine,
        host = host,
        proxyMaxEdgePx = 1024,
        workDispatcher = Dispatchers.Unconfined,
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
        private var nextRunId = 0L
        private var activeRunId = 0L
        val source = EditorSource.LinearRawSource(
            full = uniformFrame(value = 0.2f),
            proxy = uniformFrame(value = 0.2f)
        )

        override fun linearSource(): EditorSource.LinearRawSource = source

        override fun applyDenoisedSource(source: EditorSource.LinearRawSource?, graph: EditGraph) {
            appliedSources += source
        }

        override fun showProgress(label: CharSequence, percent: Int): Long {
            val runId = ++nextRunId
            activeRunId = runId
            progressRunIds += runId
            return runId
        }

        override fun updateProgress(runId: Long, label: CharSequence, percent: Int) = Unit

        override fun hideProgress(runId: Long) = Unit

        override fun isProgressRunCurrent(runId: Long): Boolean = runId == activeRunId

        override fun progressLabel(completed: Int, total: Int, etaMillis: Long?): CharSequence =
            "$completed/$total"

        override fun onDenoiseFailed(runId: Long?, reason: RawDenoiseFailure) {
            failureRunIds += runId
            failures += reason
        }

        override fun currentGraph(): EditGraph = graph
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
