package cn.devcxl.photosync.export

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

import android.app.Application
import android.net.Uri

import androidx.exifinterface.media.ExifInterface

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

import cn.devcxl.photosync.editor.contract.ExifTagWriter
import cn.devcxl.photosync.editor.contract.GallerySink
import cn.devcxl.photosync.editor.settings.RawDenoiseExportMode
import cn.devcxl.photosync.editor.settings.RawDenoiseIsoThreshold
import cn.devcxl.photosync.editor.settings.DeviceMemoryTier
import cn.devcxl.photosync.editor.vision.RawDenoiseFailure
import cn.devcxl.photosync.editor.vision.RawDenoiseResult
import cn.devcxl.photosync.editor.vision.RawDenoiseSpec
import cn.devcxl.photosync.wrapper.LinearRawBuffer
import cn.devcxl.photosync.wrapper.RawExifMetadata

/**
 * Seam under test: [DenoiseRawExportPipeline] — the RAW export decision, the streaming write and the
 * fallback branches of spec §7.2–§7.3.
 *
 * Every collaborator is a fake, so the tests never touch LibRaw, ONNX Runtime, MediaStore or the
 * filesystem. Robolectric only provides `android.net.Uri` for the saved-entry result.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DenoiseRawExportPipelineTest {

    private val progress = mutableListOf<Int>()
    private var decodeCount = 0
    private var denoiseCount = 0
    private var saveCount = 0
    private var lastExifBlock: ((ExifTagWriter) -> Unit)? = null

    @Test
    fun shouldSkipTheLinearDecode_whenTheModeIsOff() {
        val outcome = export(mode = RawDenoiseExportMode.OFF)

        assertEquals(0, decodeCount)
        assertEquals(0, denoiseCount)
        assertTrue(outcome is RawExportOutcome.Legacy)
        assertFalse((outcome as RawExportOutcome.Legacy).showModelHint)
    }

    @Test
    fun shouldSkipTheLinearDecode_whenTheStrengthIsZero() {
        val outcome = export(strength = 0)

        assertEquals(0, decodeCount)
        assertEquals(0, denoiseCount)
        assertEquals(RawExportOutcome.Legacy(showModelHint = false), outcome)
    }

    @Test
    fun shouldKeepTheStrengthZeroRuleAheadOfTheMissingModel_whenBothApply() {
        val outcome = export(strength = 0, installed = false)

        assertEquals(
            "a zero strength is an identity even without the model, so it stays silent",
            RawExportOutcome.Legacy(showModelHint = false),
            outcome
        )
        assertEquals(0, decodeCount)
    }

    @Test
    fun shouldFallBackWithTheInstallHint_whenTheModelIsMissing() {
        val outcome = export(mode = RawDenoiseExportMode.ALWAYS, installed = false)

        assertEquals(RawExportOutcome.Legacy(showModelHint = true), outcome)
        assertEquals(0, decodeCount)
        assertEquals(0, denoiseCount)
    }

    @Test
    fun shouldSkipTheDenoiser_whenAutoHighIsoIsBelowTheThreshold() {
        val outcome = export(iso = 800f)

        assertEquals(1, decodeCount)
        assertEquals(0, denoiseCount)
        assertSaved(outcome, denoised = false)
    }

    @Test
    fun shouldRunTheDenoiser_whenAutoHighIsoReachesTheThreshold() {
        val outcome = export(iso = 3200f)

        assertEquals(1, decodeCount)
        assertEquals(1, denoiseCount)
        assertSaved(outcome, denoised = true)
    }

    @Test
    fun shouldRunTheDenoiserInAlwaysMode_whenTheIsoIsLow() {
        val outcome = export(mode = RawDenoiseExportMode.ALWAYS, iso = 100f)

        assertEquals(1, decodeCount)
        assertEquals(1, denoiseCount)
        assertSaved(outcome, denoised = true)
    }

    @Test
    fun shouldReportMonotonicProgressFromDecodeToEncode_whenTheDenoiserRuns() {
        export(iso = 3200f)

        assertTrue("progress must start at zero", progress.first() == 0)
        assertTrue("progress must end at one hundred", progress.last() == 100)
        assertEquals("progress must be monotonic", progress.sorted(), progress)
        assertTrue("the decode phase must be reported", progress.contains(10))
        assertTrue("the encode phase must be reported", progress.contains(90))
        assertTrue(progress.all { it in 0..100 })
    }

    @Test
    fun shouldPropagateCancellation_whenTheDenoiserThrows() {
        assertThrows(CancellationException::class.java) {
            export(
                iso = 6400f,
                denoiseResult = null,
                denoiseThrows = CancellationException("user cancelled")
            )
        }

        assertEquals("a cancelled run must not publish a gallery entry", 0, saveCount)
    }

    @Test
    fun shouldPropagateCancellation_whenTheDenoiserReportsACancelledFailure() {
        assertThrows(CancellationException::class.java) {
            export(
                iso = 6400f,
                denoiseResult = RawDenoiseResult.Failure(
                    RawDenoiseFailure.CANCELLED,
                    CancellationException("user cancelled")
                )
            )
        }

        assertEquals(0, saveCount)
    }

    @Test
    fun shouldReuseTheLinearBuffer_whenTheDenoiserRunsOutOfMemory() {
        val outcome = export(
            iso = 6400f,
            denoiseResult = RawDenoiseResult.Failure(RawDenoiseFailure.OUT_OF_MEMORY, null)
        )

        assertEquals("an OOM must never decode the frame a second time", 1, decodeCount)
        assertSaved(outcome, denoised = false)
        assertEquals(1, saveCount)
    }

    @Test
    fun shouldReuseTheLinearBuffer_whenTheDenoiserFails() {
        val outcome = export(
            iso = 6400f,
            denoiseResult = RawDenoiseResult.Failure(RawDenoiseFailure.SESSION_UNAVAILABLE, null)
        )

        assertEquals(1, decodeCount)
        assertSaved(outcome, denoised = false)
    }

    @Test
    fun shouldFallBackToLegacy_whenTheEncoderFails() {
        val outcome = export(iso = 3200f, encodeError = IOException("broken output"))

        assertEquals("the fallback must not decode again", 1, decodeCount)
        assertEquals(RawExportOutcome.Legacy(showModelHint = false), outcome)
    }

    @Test
    fun shouldFallBackToLegacy_whenTheLinearDecodeFails() {
        val outcome = export(iso = 3200f, decodeFails = true)

        assertEquals(0, denoiseCount)
        assertEquals(0, saveCount)
        assertEquals(RawExportOutcome.Legacy(showModelHint = false), outcome)
    }

    @Test
    fun shouldFallBackToLegacy_whenTheLinearDecodeRunsOutOfMemory() {
        val outcome = export(iso = 3200f, decodeThrows = OutOfMemoryError("linear decode"))

        assertEquals(0, denoiseCount)
        assertEquals(0, saveCount)
        assertEquals(RawExportOutcome.Legacy(showModelHint = false), outcome)
    }

    @Test
    fun shouldFallBackToLegacy_whenTheGalleryReturnsNothing() {
        val outcome = export(iso = 3200f, galleryReturnsNull = true)

        assertEquals(1, decodeCount)
        assertEquals(RawExportOutcome.Legacy(showModelHint = false), outcome)
    }

    @Test
    fun shouldWriteTheOutputSizeOntoTheExifBlock() {
        export(iso = 3200f, width = 6, height = 2)

        val block = checkNotNull(lastExifBlock) { "the export must carry EXIF onto the JPEG" }
        val writer = RecordingExifWriter()
        block(writer)
        assertEquals("6", writer.tags[ExifInterface.TAG_IMAGE_WIDTH])
        assertEquals("2", writer.tags[ExifInterface.TAG_IMAGE_LENGTH])
        assertEquals(ExifInterface.ORIENTATION_NORMAL.toString(), writer.tags[ExifInterface.TAG_ORIENTATION])
    }

    private fun export(
        mode: RawDenoiseExportMode = RawDenoiseExportMode.AUTO_HIGH_ISO,
        strength: Int = 70,
        installed: Boolean = true,
        iso: Float = 1600f,
        width: Int = 4,
        height: Int = 4,
        decodeFails: Boolean = false,
        decodeThrows: Throwable? = null,
        denoiseResult: RawDenoiseResult? = RawDenoiseResult.Success(
            buffer = linear(width, height, iso),
            tiles = 2,
            elapsedMs = 40L
        ),
        denoiseThrows: Throwable? = null,
        encodeError: Throwable? = null,
        galleryReturnsNull: Boolean = false
    ): RawExportOutcome {
        progress.clear()
        decodeCount = 0
        denoiseCount = 0
        saveCount = 0
        lastExifBlock = null
        val pipeline = DenoiseRawExportPipeline(
            gallery = fakeGallery(galleryReturnsNull),
            decodeLinear = { path ->
                decodeCount++
                if (decodeThrows != null) throw decodeThrows
                if (decodeFails) null else linear(width, height, iso)
            },
            denoise = denoise@{ source, _, spec, onProgress ->
                denoiseCount++
                if (denoiseThrows != null) throw denoiseThrows
                onProgress(1, TILE_COUNT)
                onProgress(TILE_COUNT, TILE_COUNT)
                val result = checkNotNull(denoiseResult) { "denoiseResult must not be null" }
                if (result is RawDenoiseResult.Success) result.copy(buffer = source)
                else result
            },
            encoder = LinearJpegEncoder { source, output, _, onRowsEncoded ->
                if (encodeError != null) throw encodeError
                output.write(ByteArray(3) { 1 })
                onRowsEncoded(source.height / 2, source.height)
                onRowsEncoded(source.height, source.height)
            },
            exifMetadata = { RawExifMetadata(make = "Test", model = "Fake") },
            ioDispatcher = Dispatchers.Unconfined
        )
        return runBlocking {
            pipeline.export(
                request = RawExportRequest(
                    path = "/tmp/photo.dng",
                    displayName = "photo_export.jpg",
                    settings = RawExportDenoiseSettings(
                        mode = mode,
                        isoThreshold = RawDenoiseIsoThreshold.ISO_1600,
                        strength = strength,
                        jpegQuality = 95
                    ),
                    modelInstalled = installed,
                    deviceTier = DeviceMemoryTier.STANDARD
                ),
                onProgress = { progress += it }
            )
        }
    }

    private fun fakeGallery(returnsNull: Boolean): GallerySink = object : GallerySink {
        override fun save(
            displayName: String,
            mime: String,
            write: (OutputStream) -> Unit,
            writeExif: ((ExifTagWriter) -> Unit)?
        ): Uri? {
            saveCount++
            lastExifBlock = writeExif
            val bytes = ByteArrayOutputStream()
            write(bytes)
            return if (returnsNull) null else Uri.parse("content://test/$displayName")
        }
    }

    private fun linear(width: Int, height: Int, iso: Float): LinearRawBuffer {
        val samples = FloatArray(width * height * 4) { 0.5f }
        return LinearRawBuffer.fromSamples(width, height, 1.0f, iso, samples)
    }

    private fun assertSaved(outcome: RawExportOutcome, denoised: Boolean) {
        assertTrue("expected a saved entry, got $outcome", outcome is RawExportOutcome.Saved)
        assertEquals(denoised, (outcome as RawExportOutcome.Saved).denoised)
    }

    private class RecordingExifWriter : ExifTagWriter {

        val tags = mutableMapOf<String, String?>()

        override fun setAttribute(tag: String, value: String?) {
            tags[tag] = value
        }

        override fun setLatLong(latitude: Double, longitude: Double) = Unit

        override fun setAltitude(altitude: Double) = Unit
    }

    private companion object {

        /** Tile count the fake denoiser reports. */
        const val TILE_COUNT = 2
    }
}
