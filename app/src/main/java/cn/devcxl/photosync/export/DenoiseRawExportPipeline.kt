package cn.devcxl.photosync.export

import java.io.IOException

import android.net.Uri

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.editor.contract.GallerySink
import cn.devcxl.photosync.editor.export.ExifCopier
import cn.devcxl.photosync.editor.vision.RawDenoiseFailure
import cn.devcxl.photosync.editor.vision.RawDenoiseResult
import cn.devcxl.photosync.editor.vision.RawDenoiseSpec
import cn.devcxl.photosync.editor.vision.RawExportDenoiseDecision
import cn.devcxl.photosync.editor.vision.decideRawExportDenoise
import cn.devcxl.photosync.wrapper.LinearRawBuffer
import cn.devcxl.photosync.wrapper.RawExifMetadata

/**
 * Direct RAW → JPEG export with the TreeNet Light denoiser (spec §7.2–§7.4).
 *
 * ## Decision order
 * The eight-bit decoder is the expensive step, so the pipeline first answers the three short-circuit
 * rules of `AutoHighIsoGate` **without decoding**: `OFF`, `strength == 0` and "model missing" are
 * final. Only `mode != OFF && strength > 0 && installed` decodes one full-resolution linear frame;
 * its `effectiveIso` then decides between [RawExportDenoiseDecision.DENOISE] and a plain
 * camera-default encode of the already decoded buffer. A high-ISO threshold miss therefore costs the
 * decode that `TD-3` already records, but never a second one.
 *
 * ## Write path
 * ```
 * linear RGBA16F → (RawDenoiser) → row strips → CameraDefaultLookMath → JpegStreamWriter → EXIF
 * ```
 * The buffer is never converted into a full 8-bit bitmap: the encoder consumes 512-row strips, so
 * the extra peak is one strip (about 12 MB at 24 MP) on top of the linear frame. The legacy
 * `raw_postprocess.cpp` denoiser does not run on this path, so an AI-denoised export cannot be
 * smoothed a second time by the YCbCr filter.
 *
 * ## Failure and cancellation
 * * User cancellation propagates as [CancellationException]; queued gallery work is removed by the
 *   sink's existing pending-entry cleanup, and the pipeline re-checks the coroutine after every
 *   strip and after the sink returns so a late cancel cannot report success.
 * * `OutOfMemoryError`, an `OrtException` surfaced by `RawDenoiser` and any other non-cancellation
 *   denoise failure fall back to the **same** linear buffer without inference — never a second
 *   decode. Only when that encode also fails does the caller get [RawExportOutcome.Legacy] and run
 *   the old eight-bit path, which is the last resort.
 *
 * Callers own the dispatcher ([ioDispatcher] defaults to `Dispatchers.IO`); the denoiser itself must
 * be invoked on `Dispatchers.Default` by the injected lambda.
 *
 * @param gallery Destination gallery seam.
 * @param decodeLinear Full-resolution linear decode of a RAW path; `null` when the file is unreadable.
 * @param denoise Denoiser seam; production wraps `RawDenoiser` on `Dispatchers.Default`.
 * @param encoder Streaming JPEG encoder of linear strips.
 * @param exifMetadata Shooting EXIF reader; the result is copied onto the exported JPEG.
 * @param ioDispatcher Dispatcher of the decode and encode phases.
 */
class DenoiseRawExportPipeline(
    private val gallery: GallerySink,
    private val decodeLinear: (path: String) -> LinearRawBuffer?,
    private val denoise: suspend (
        source: LinearRawBuffer,
        strength: Int,
        spec: RawDenoiseSpec,
        onProgress: (completedTiles: Int, tileCount: Int) -> Unit
    ) -> RawDenoiseResult,
    private val encoder: LinearJpegEncoder,
    private val exifMetadata: (path: String) -> RawExifMetadata?,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {

    /**
     * Exports [request], reporting monotonic progress in `0..100`.
     *
     * Progress semantics: decode `0–10`, denoise `10–90` (per tile), encode `90–100`.
     *
     * @param request Frozen request snapshot.
     * @param onProgress Receives the completion percentage; called on [ioDispatcher].
     * @return [RawExportOutcome.Saved] after a published gallery entry, or [RawExportOutcome.Legacy]
     *   when the caller must run the old eight-bit export.
     * @throws CancellationException when the calling coroutine is cancelled.
     */
    suspend fun export(
        request: RawExportRequest,
        onProgress: (percent: Int) -> Unit = {}
    ): RawExportOutcome = withContext(ioDispatcher) {
        val preflight = preflightDecision(request)
        if (preflight != RawExportDenoiseDecision.DENOISE) {
            return@withContext RawExportOutcome.Legacy(
                showModelHint = preflight == RawExportDenoiseDecision.LEGACY_INSTALL_HINT
            )
        }
        onProgress(DECODE_PROGRESS_START)
        val linear = try {
            decodeLinear(request.path)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (outOfMemory: OutOfMemoryError) {
            Timber.e(outOfMemory, "RAW linear decode ran out of memory; falling back to the 8-bit export")
            null
        } catch (error: RuntimeException) {
            Timber.w(error, "RAW linear decode failed; falling back to the 8-bit export")
            null
        }
        if (linear == null) {
            Timber.w("RAW linear decode unavailable; falling back to the 8-bit export")
            return@withContext RawExportOutcome.Legacy(showModelHint = false)
        }
        currentCoroutineContext().ensureActive()
        onProgress(DECODE_PROGRESS_END)
        val decision = decideRawExportDenoise(
            mode = request.settings.mode,
            strength = request.settings.strength,
            effectiveIso = linear.effectiveIso,
            threshold = request.settings.isoThreshold,
            modelInstalled = true
        )
        if (decision == RawExportDenoiseDecision.DENOISE) {
            exportDenoised(request, linear, onProgress)
        } else {
            Timber.i(
                "RAW denoise skipped at ISO %.0f (threshold %d)",
                linear.effectiveIso,
                request.settings.isoThreshold.iso
            )
            encode(request, linear, denoised = false, onProgress)
        }
    }

    /**
     * Answers the pre-decode short circuits of spec §7.2.
     *
     * `effectiveIso` is not known before the decode, so the gate is asked with an infinite ISO: every
     * short-circuit rule still answers `LEGACY_*`, and `DENOISE` then means "the ISO must be read from
     * a linear decode", never "inference already confirmed".
     */
    private fun preflightDecision(request: RawExportRequest): RawExportDenoiseDecision =
        decideRawExportDenoise(
            mode = request.settings.mode,
            strength = request.settings.strength,
            effectiveIso = PREFLIGHT_ISO,
            threshold = request.settings.isoThreshold,
            modelInstalled = request.modelInstalled
        )

    /** Runs the denoiser and falls back to the unmodified linear buffer on any non-cancel failure. */
    private suspend fun exportDenoised(
        request: RawExportRequest,
        linear: LinearRawBuffer,
        onProgress: (percent: Int) -> Unit
    ): RawExportOutcome {
        val spec = RawDenoiseSpec.of(request.deviceTier)
        onProgress(DENOISE_PROGRESS_START)
        val result = runDenoise(request, linear, spec, onProgress)
        return when (result) {
            is RawDenoiseResult.Success -> encode(request, result.buffer, denoised = true, onProgress)
            is RawDenoiseResult.Failure -> {
                if (result.reason == RawDenoiseFailure.CANCELLED) throw cancelled(result.cause)
                Timber.w(result.cause, "RAW denoise failed (%s); reusing the linear buffer", result.reason)
                encode(request, linear, denoised = false, onProgress)
            }
        }
    }

    /** Calls the injected denoiser, translating thrown errors into a [RawDenoiseResult.Failure]. */
    private suspend fun runDenoise(
        request: RawExportRequest,
        linear: LinearRawBuffer,
        spec: RawDenoiseSpec,
        onProgress: (percent: Int) -> Unit
    ): RawDenoiseResult {
        val strength = request.settings.strength.coerceIn(0, MAX_STRENGTH)
        return try {
            denoise(linear, strength, spec) { completed, total ->
                onProgress(denoiseProgress(completed, total))
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (outOfMemory: OutOfMemoryError) {
            Timber.e(outOfMemory, "RAW denoise ran out of memory; reusing the linear buffer")
            RawDenoiseResult.Failure(RawDenoiseFailure.OUT_OF_MEMORY, outOfMemory)
        } catch (error: Exception) {
            Timber.e(error, "RAW denoise threw; reusing the linear buffer")
            RawDenoiseResult.Failure(RawDenoiseFailure.SESSION_UNAVAILABLE, error)
        }
    }

    /** Streams the linear buffer into the gallery with EXIF and the strip progress. */
    private suspend fun encode(
        request: RawExportRequest,
        buffer: LinearRawBuffer,
        denoised: Boolean,
        onProgress: (percent: Int) -> Unit
    ): RawExportOutcome {
        val context = currentCoroutineContext()
        onProgress(ENCODE_PROGRESS_START)
        val metadata = readMetadata(request.path)
        val uri = try {
            gallery.save(
                displayName = request.displayName,
                mime = GallerySink.JPEG_MIME,
                write = { output ->
                    encoder.encode(buffer, output, request.settings.jpegQuality) { rows, total ->
                        context.ensureActive()
                        onProgress(encodeProgress(rows, total))
                    }
                },
                writeExif = metadata?.let { raw ->
                    { writer ->
                        ExifCopier.applyFromRawMetadata(raw, writer, buffer.width, buffer.height)
                    }
                }
            )
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (outOfMemory: OutOfMemoryError) {
            Timber.e(outOfMemory, "RAW denoise export ran out of memory; falling back to the 8-bit export")
            return RawExportOutcome.Legacy(showModelHint = false)
        } catch (error: IOException) {
            Timber.w(error, "RAW denoise export stream failed; falling back to the 8-bit export")
            return RawExportOutcome.Legacy(showModelHint = false)
        } catch (error: RuntimeException) {
            Timber.w(error, "RAW denoise export failed; falling back to the 8-bit export")
            return RawExportOutcome.Legacy(showModelHint = false)
        }
        context.ensureActive()
        val published = uri
            ?: return RawExportOutcome.Legacy(showModelHint = false)
        onProgress(PROGRESS_COMPLETE)
        return RawExportOutcome.Saved(published, denoised)
    }

    /** Reads shooting metadata without letting a malformed header abort the export. */
    private fun readMetadata(path: String): RawExifMetadata? = try {
        exifMetadata(path)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: RuntimeException) {
        Timber.w(error, "RAW EXIF metadata unavailable; exporting without it")
        null
    }

    private fun denoiseProgress(completed: Int, total: Int): Int {
        if (total <= 0) return DENOISE_PROGRESS_END
        val span = DENOISE_PROGRESS_END - DENOISE_PROGRESS_START
        return DENOISE_PROGRESS_START + (span * completed.coerceIn(0, total)) / total
    }

    private fun encodeProgress(rows: Int, total: Int): Int {
        if (total <= 0) return PROGRESS_COMPLETE
        val span = PROGRESS_COMPLETE - ENCODE_PROGRESS_START
        return ENCODE_PROGRESS_START + (span * rows.coerceIn(0, total)) / total
    }

    private fun cancelled(cause: Throwable?): CancellationException {
        if (cause is CancellationException) return cause
        return CancellationException("RAW denoise export was cancelled").apply {
            if (cause != null) initCause(cause)
        }
    }

    private companion object {

        /** ISO sentinel of the pre-decode gate; any threshold is below it. */
        const val PREFLIGHT_ISO = Float.POSITIVE_INFINITY

        /** Progress percentage before the linear decode starts. */
        const val DECODE_PROGRESS_START = 0

        /** Progress percentage after the linear decode finished. */
        const val DECODE_PROGRESS_END = 10

        /** Progress percentage at which the tile loop starts. */
        const val DENOISE_PROGRESS_START = 10

        /** Progress percentage at which the tile loop ends. */
        const val DENOISE_PROGRESS_END = 90

        /** Progress percentage at which JPEG encoding starts. */
        const val ENCODE_PROGRESS_START = 90

        /** Progress percentage after the gallery entry is published. */
        const val PROGRESS_COMPLETE = 100

        /** Upper bound of the persisted strength, mirrored by `EditorSettings`. */
        const val MAX_STRENGTH = 100
    }
}
