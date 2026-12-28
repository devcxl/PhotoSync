package cn.devcxl.photosync.editor.render

import java.util.concurrent.atomic.AtomicReference

import android.graphics.Bitmap

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import timber.log.Timber

/**
 * Background decode of the independent 512px portrait analysis input.
 *
 * Started before the main preview source decode so a JPEG source decode and the analysis input
 * decode run concurrently; the caller awaits it only when preparing the portrait pass. The
 * prefetched pixels are never cached: they are handed to one analysis and closed afterwards.
 */
internal class AnalysisInputPrefetch private constructor(
    private val job: Deferred<PortraitAnalysisBitmap>,
    private val resultRef: AtomicReference<PortraitAnalysisBitmap?>
) : AutoCloseable {

    /** Waits for the analysis input and returns the handle whose pixels the analysis consumes. */
    suspend fun await(): PortraitAnalysisBitmap = job.await()

    /** Cancels the decode and recycles any bitmap that was not handed to an analysis. */
    override fun close() {
        job.cancel()
        resultRef.getAndSet(null)?.close()
    }

    companion object {

        /**
         * Starts [decode] on [Dispatchers.IO] without blocking the caller.
         *
         * Expected decode failures are logged and surface as a handle with `null` pixels so the
         * render proceeds mask-less; cancellation keeps propagating.
         */
        fun start(context: CoroutineContext, decode: suspend () -> Bitmap?): AnalysisInputPrefetch {
            val resultRef = AtomicReference<PortraitAnalysisBitmap?>(null)
            val job = CoroutineScope(context).async(Dispatchers.IO) {
                val bitmap = try {
                    decode()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (oom: OutOfMemoryError) {
                    Timber.e(oom, "OOM while decoding the portrait analysis input")
                    null
                } catch (error: LinkageError) {
                    Timber.w(error, "Native portrait analysis input decode unavailable")
                    null
                } catch (error: RuntimeException) {
                    Timber.w(error, "Portrait analysis input decode failed")
                    null
                }
                val result = PortraitAnalysisBitmap(bitmap)
                resultRef.set(result)
                try {
                    currentCoroutineContext().ensureActive()
                } catch (cancelled: CancellationException) {
                    if (resultRef.compareAndSet(result, null)) result.close()
                    throw cancelled
                }
                result
            }
            job.invokeOnCompletion { cause ->
                if (cause != null) {
                    resultRef.getAndSet(null)?.close()
                }
            }
            return AnalysisInputPrefetch(job, resultRef)
        }
    }
}

/**
 * The main preview source decode paired with an in-flight analysis input decode.
 *
 * The analysis prefetch is started before [main] is decoded, so the two decodes overlap. Closing
 * the inputs cancels any unfinished prefetch and releases a bitmap that no analysis consumed.
 */
internal class PreviewInputs<S> internal constructor(
    val main: S?,
    private val analysisPrefetch: AnalysisInputPrefetch?
) : AutoCloseable {

    suspend fun awaitAnalysisInput(): PortraitAnalysisBitmap? = analysisPrefetch?.await()

    override fun close() {
        analysisPrefetch?.close()
    }
}

/**
 * Starts the optional 512px analysis input decode in parallel with [decodeMain].
 *
 * When the main decode fails or is cancelled, the prefetch is abandoned and recycled; when the
 * analysis decode fails, [PreviewInputs.awaitAnalysisInput] still returns a handle with `null`
 * pixels so the caller renders without portrait masks.
 */
internal suspend fun <S> loadPreviewInputs(
    needsAnalysis: Boolean,
    decodeMain: suspend () -> S?,
    decodeAnalysisInput: suspend () -> Bitmap?
): PreviewInputs<S> {
    val prefetch = if (needsAnalysis) {
        AnalysisInputPrefetch.start(currentCoroutineContext(), decodeAnalysisInput)
    } else {
        null
    }
    val main = try {
        decodeMain()
    } catch (failure: Throwable) {
        prefetch?.close()
        throw failure
    }
    return PreviewInputs(main, prefetch)
}
