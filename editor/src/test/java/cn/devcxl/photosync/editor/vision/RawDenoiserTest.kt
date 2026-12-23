package cn.devcxl.photosync.editor.vision

import cn.devcxl.photosync.editor.settings.DeviceMemoryTier

import java.io.File
import java.nio.file.Files

import kotlin.math.abs

import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

import cn.devcxl.photosync.editor.domain.HalfFloatBits
import cn.devcxl.photosync.editor.domain.LiquifyMeshCodec
import cn.devcxl.photosync.wrapper.LinearRawBuffer

/**
 * Seam under test: [RawDenoiser] — tile scheduling, fp16 encoding, progress, cancellation and the
 * failure mapping, with the native runtime replaced by a fake session and a fake runner.
 *
 * The numeric contracts of the guard, the matrix, the weights and the plan have their own tests; this
 * one locks the engine's orchestration and the one-session rule.
 */
class RawDenoiserTest {

    private val tempDir: File = Files.createTempDirectory("raw-denoiser").toFile()
    private val modelBytes = byteArrayOf(1, 2, 3, 4)
    private val modelSpec = AiModelSpec(
        id = "test-treenet-light",
        version = "1",
        fileName = "treenet-test.onnx",
        mirrorUrls = listOf("https://mirror.example/treenet-test.onnx"),
        byteSize = modelBytes.size.toLong(),
        sha256 = LiquifyMeshCodec.sha256Hex(modelBytes),
        license = AiModelLicense("MIT", "https://example/license")
    )

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun shouldRunOneInferencePerTile_whenTheSourceUsesTheStandardSpec() = runBlocking {
        val models = installedModels()
        val factory = FakeSessionFactory()
        val runner = FakeRunner()
        val denoiser = denoiser(factory, models, runner)

        val result = denoiser.run(uniformSource(640, 640), strength = 70)

        val success = result as RawDenoiseResult.Success
        assertEquals(4, success.tiles)
        assertEquals(4, runner.runs.size)
        for (recording in runner.runs) {
            assertEquals(448, recording.width)
            assertEquals(448, recording.height)
            assertEquals(3 * 448 * 448, recording.input.size)
        }
        assertEquals(0, success.buffer.rgba16fBuffer.position())
        assertTrue("elapsed time must not be negative", success.elapsedMs >= 0L)
    }

    @Test
    fun shouldReportMonotonicProgress_whenEveryTileFinishes() = runBlocking {
        val progress = mutableListOf<Pair<Int, Int>>()
        val denoiser = denoiser(FakeSessionFactory(), installedModels(), FakeRunner())

        denoiser.run(uniformSource(640, 640), strength = 70) { completed, total ->
            progress += completed to total
        }

        assertEquals(0 to 4, progress.first())
        assertEquals(4 to 4, progress.last())
        for (index in 1 until progress.size) {
            assertEquals("progress must advance by one tile", index, progress[index].first)
            assertEquals(4, progress[index].second)
        }
    }

    @Test
    fun shouldStopAfterTheCurrentTile_whenTheCoroutineIsCancelled() = runBlocking {
        val runner = FakeRunner()
        val denoiser = denoiser(FakeSessionFactory(), installedModels(), runner)
        val source = uniformSource(640, 640)
        var job: Job? = null
        var result: RawDenoiseResult? = null

        job = launch {
            result = denoiser.run(source, strength = 100) { completed, _ ->
                if (completed == 1) job?.cancel()
            }
        }
        job.join()

        assertTrue("a cancelled run must not keep inferring", runner.runs.size <= 2)
        assertEquals(RawDenoiseFailure.CANCELLED, (result as RawDenoiseResult.Failure).reason)
    }

    @Test
    fun shouldReportOutOfMemoryAndReleaseTheSession_whenATileRunsOutOfMemory() = runBlocking {
        val factory = FakeSessionFactory()
        val runner = FakeRunner(failure = OutOfMemoryError())
        val denoiser = denoiser(factory, installedModels(), runner)

        val result = denoiser.run(uniformSource(640, 640), strength = 70)

        assertEquals(RawDenoiseFailure.OUT_OF_MEMORY, (result as RawDenoiseResult.Failure).reason)
        assertEquals(1, factory.created.size)
        assertTrue("the session must be released after an OOM", factory.created.single().closed)
    }

    @Test
    fun shouldReportOutOfMemory_whenTheSessionCannotBeCreated() = runBlocking {
        val factory = FakeSessionFactory().apply { failure = OutOfMemoryError() }
        val denoiser = denoiser(factory, installedModels(), FakeRunner())

        val result = denoiser.run(uniformSource(640, 640), strength = 70)

        assertEquals(RawDenoiseFailure.OUT_OF_MEMORY, (result as RawDenoiseResult.Failure).reason)
        assertEquals(0, factory.created.size)
    }

    @Test
    fun shouldRejectTheSignatureBeforeTheFirstTile_whenTheGraphIsNotThePinnedContract() = runBlocking {
        val runner = FakeRunner(signatureValid = false)
        val denoiser = denoiser(FakeSessionFactory(), installedModels(), runner)
        val progress = mutableListOf<Pair<Int, Int>>()

        val result = denoiser.run(uniformSource(640, 640), strength = 70) { completed, total ->
            progress += completed to total
        }

        assertEquals(RawDenoiseFailure.BAD_SIGNATURE, (result as RawDenoiseResult.Failure).reason)
        assertTrue("no tile may run with the wrong signature", runner.runs.isEmpty())
        assertEquals(listOf(0 to 4), progress)
    }

    @Test
    fun shouldReturnTheSourceWithoutInference_whenTheStrengthIsZero() = runBlocking {
        val factory = FakeSessionFactory()
        val runner = FakeRunner()
        val denoiser = denoiser(factory, installedModels(), runner)
        val source = uniformSource(448, 448)

        val result = denoiser.run(source, strength = 0)

        val success = result as RawDenoiseResult.Success
        assertEquals(0, success.tiles)
        assertSame("a zero strength is the identity and may reuse the source", source, success.buffer)
        assertTrue(runner.runs.isEmpty())
        assertEquals("no session may be created for a zero strength", 0, factory.created.size)
    }

    @Test
    fun shouldReportTheMissingModel_whenTheArtifactIsNotInstalled() = runBlocking {
        val factory = FakeSessionFactory()
        val denoiser = denoiser(factory, AiModelDownloadManager(tempDir), FakeRunner())

        val result = denoiser.run(uniformSource(448, 448), strength = 70)

        assertEquals(RawDenoiseFailure.MODEL_MISSING, (result as RawDenoiseResult.Failure).reason)
        assertEquals(0, factory.created.size)
    }

    @Test
    fun shouldEncodeTheSourceInLinearRec2020AndClampToUnit_whenTheSourceHasHeadroom() = runBlocking {
        val runner = FakeRunner()
        val denoiser = denoiser(FakeSessionFactory(), installedModels(), runner)
        val source = headroomSource(448, 448)

        denoiser.run(source, strength = 70, isoOverride = 6400)

        val recording = runner.runs.single()
        val red = HalfFloatBits.fromBits(recording.input[0])
        assertEquals("a super-white sample must clamp to one", 1.0f, red, FP16_TOLERANCE)
        assertEquals(
            "a negative sample must clamp to zero",
            0.0f,
            HalfFloatBits.fromBits(recording.input[1]),
            FP16_TOLERANCE
        )
        assertEquals(
            "a mid-grey sample must pass the neutral axis",
            0.18f,
            HalfFloatBits.fromBits(recording.input[2]),
            FP16_TOLERANCE
        )
    }

    @Test
    fun shouldKeepTheHeadroomPixelExactly_whenTheModelReturnsABlackFrame() = runBlocking {
        val denoiser = denoiser(FakeSessionFactory(), installedModels(), FakeRunner(returnBlack = true))
        val source = headroomSource(448, 448)

        val result = denoiser.run(source, strength = 100) as RawDenoiseResult.Success

        val headroom = FloatArray(4)
        result.buffer.readPixel(0, headroom)
        assertEquals("the linear headroom must survive unchanged", 4.0f, headroom[0], 0.0f)
        val midGrey = FloatArray(4)
        result.buffer.readPixel(2, midGrey)
        assertEquals(0.0f, midGrey[0], FP16_TOLERANCE)
    }

    @Test
    fun shouldKeepTheSourceGeometry_whenTheSourceIsSmallerThanATile() = runBlocking {
        val denoiser = denoiser(FakeSessionFactory(), installedModels(), FakeRunner())
        val source = uniformSource(100, 60)

        val result = denoiser.run(source, strength = 100) as RawDenoiseResult.Success

        assertEquals(100, result.buffer.width)
        assertEquals(60, result.buffer.height)
        assertEquals(1, result.tiles)
        val pixel = FloatArray(4)
        for (index in listOf(0, 59, 100 * 60 - 1)) {
            result.buffer.readPixel(index, pixel)
            assertEquals("pixel $index must keep the source value", 0.18f, pixel[0], FP16_TOLERANCE)
        }
    }

    @Test
    fun shouldKeepEveryPixelNearTheSource_whenTheModelEchoesTheInput() = runBlocking {
        val denoiser = denoiser(FakeSessionFactory(), installedModels(), FakeRunner())
        val source = uniformSource(640, 640)

        val result = denoiser.run(source, strength = 100) as RawDenoiseResult.Success

        val sourcePixel = FloatArray(4)
        val resultPixel = FloatArray(4)
        for (index in listOf(0, 100, 448 * 640, 640 * 640 - 1)) {
            source.readPixel(index, sourcePixel)
            result.buffer.readPixel(index, resultPixel)
            assertTrue(
                "pixel $index must stay within the fp16 round trip",
                abs(resultPixel[0] - sourcePixel[0]) < FP16_ROUND_TRIP_TOLERANCE
            )
        }
    }

    @Test
    fun shouldPreserveTheMetadataAndTheSource_whenTheRunSucceeds() = runBlocking {
        val models = installedModels()
        val denoiser = denoiser(FakeSessionFactory(), models, FakeRunner())
        val source = uniformSource(448, 448, gain = 2.5f, iso = 3200f)
        val before = FloatArray(4)
        val after = FloatArray(4)
        source.readPixel(0, before)

        val result = denoiser.run(source, strength = 40) as RawDenoiseResult.Success

        assertEquals(448, result.buffer.width)
        assertEquals(448, result.buffer.height)
        assertEquals(2.5f, result.buffer.autoBrightGain, 0.0f)
        assertEquals(3200f, result.buffer.effectiveIso, 0.0f)
        source.readPixel(0, after)
        assertEquals("the caller's buffer must stay untouched", before[0], after[0], 0.0f)
    }

    @Test
    fun shouldClampTheConditioningIso_whenTheMetadataIsIllegal() {
        assertEquals(50.0f, RawDenoiseConditioning.condIso(null, Float.NaN), 0.0f)
        assertEquals(50.0f, RawDenoiseConditioning.condIso(null, 0.0f), 0.0f)
        assertEquals(50.0f, RawDenoiseConditioning.condIso(null, -800.0f), 0.0f)
        assertEquals(3200.0f, RawDenoiseConditioning.condIso(3200, 25_600.0f), 0.0f)
        assertEquals(65_535.0f, RawDenoiseConditioning.condIso(null, Float.POSITIVE_INFINITY), 0.0f)

        assertEquals(
            "ISO 6400 must map onto cond = 1",
            1.0f,
            HalfFloatBits.fromBits(RawDenoiseConditioning.encode(6400.0f)),
            FP16_TOLERANCE
        )
        assertEquals(
            "an illegal ISO must land on cond = 50/6400",
            RawDenoiseConditioning.MIN_ISO / RawDenoiseConditioning.ISO_DIVISOR,
            HalfFloatBits.fromBits(RawDenoiseConditioning.encode(Float.NaN)),
            FP16_TOLERANCE
        )
        assertEquals(
            "an excessive ISO must clamp to the formula ceiling",
            RawDenoiseConditioning.MAX_COND,
            HalfFloatBits.fromBits(RawDenoiseConditioning.encode(1_000_000.0f)),
            COND_TOLERANCE
        )
        assertTrue(
            "the encoded cond must never exceed the formula ceiling",
            HalfFloatBits.fromBits(RawDenoiseConditioning.encode(1_000_000.0f)) <=
                RawDenoiseConditioning.MAX_COND + COND_TOLERANCE
        )
    }

    private fun denoiser(
        factory: FakeSessionFactory,
        models: AiModelDownloadManager,
        runner: RawDenoiseRunner
    ): RawDenoiser = RawDenoiser(
        sessionManager = OrtSessionManager(
            tier = DeviceMemoryTier.LOW,
            sessionFactory = factory,
            scheduler = NoopIdleScheduler
        ),
        models = models,
        modelSpec = modelSpec,
        runner = runner,
        clock = { 0L }
    )

    private fun installedModels(): AiModelDownloadManager {
        val models = AiModelDownloadManager(tempDir)
        val file = models.modelFile(modelSpec)
        file.parentFile?.mkdirs()
        file.writeBytes(modelBytes)
        return models
    }

    private fun uniformSource(
        width: Int,
        height: Int,
        gain: Float = 1.0f,
        iso: Float = 6400f
    ): LinearRawBuffer {
        val samples = FloatArray(width * height * PIXEL_SAMPLES)
        for (index in 0 until width * height) {
            samples[index * PIXEL_SAMPLES] = MID_GREY
            samples[index * PIXEL_SAMPLES + 1] = MID_GREY
            samples[index * PIXEL_SAMPLES + 2] = MID_GREY
            samples[index * PIXEL_SAMPLES + 3] = 1.0f
        }
        return LinearRawBuffer.fromSamples(width, height, gain, iso, samples)
    }

    /** Pixel 0 is super-white, pixel 1 is slightly negative and pixel 2 is mid-grey. */
    private fun headroomSource(width: Int, height: Int): LinearRawBuffer {
        val samples = FloatArray(width * height * PIXEL_SAMPLES)
        for (index in 0 until width * height) {
            val value = when (index) {
                0 -> 4.0f
                1 -> -0.05f
                2 -> MID_GREY
                else -> 0.0f
            }
            samples[index * PIXEL_SAMPLES] = value
            samples[index * PIXEL_SAMPLES + 1] = value
            samples[index * PIXEL_SAMPLES + 2] = value
            samples[index * PIXEL_SAMPLES + 3] = 1.0f
        }
        return LinearRawBuffer.fromSamples(width, height, 1.0f, 6400f, samples)
    }

    private data class Recording(
        val input: ShortArray,
        val cond: Short,
        val width: Int,
        val height: Int
    )

    private class FakeRunner(
        val signatureValid: Boolean = true,
        private val failure: Throwable? = null,
        private val returnBlack: Boolean = false
    ) : RawDenoiseRunner {

        val runs = mutableListOf<Recording>()

        override fun hasExpectedSignature(handle: OrtSessionHandle): Boolean = signatureValid

        override fun run(
            handle: OrtSessionHandle,
            input: ShortArray,
            cond: Short,
            width: Int,
            height: Int
        ): ShortArray {
            runs += Recording(input.copyOf(), cond, width, height)
            failure?.let { throw it }
            return if (returnBlack) ShortArray(input.size) else input
        }
    }

    private class FakeSessionFactory : OrtSessionFactory {

        val created = mutableListOf<FakeSessionHandle>()
        var failure: Throwable? = null

        override fun create(modelFile: File, intraOpThreads: Int): OrtSessionHandle {
            failure?.let { throw it }
            return FakeSessionHandle(modelFile.absolutePath).also { created += it }
        }
    }

    private class FakeSessionHandle(override val modelPath: String) : OrtSessionHandle {

        var closed: Boolean = false
            private set

        override fun close() {
            closed = true
        }
    }

    private object NoopIdleScheduler : IdleReleaseScheduler {

        override fun schedule(delayMillis: Long, task: Runnable) {}

        override fun cancel() {}
    }

    private companion object {
        const val PIXEL_SAMPLES = 4
        const val MID_GREY = 0.18f
        const val FP16_TOLERANCE = 1e-3f
        const val FP16_ROUND_TRIP_TOLERANCE = 2e-3f
        const val COND_TOLERANCE = 2e-2f
    }
}
