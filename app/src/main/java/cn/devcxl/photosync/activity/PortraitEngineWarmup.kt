package cn.devcxl.photosync.activity

import java.util.concurrent.atomic.AtomicBoolean

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Runs the process-wide MediaPipe portrait engine warmup at most once, on a background dispatcher.
 *
 * The instance lives in `App`, so Activity recreation never starts a second warmup. The injected
 * [warmEngine] is the test seam; production wires `BackgroundPreviewRenderer.warmPortraitEngine`.
 * A failed warmup is logged and swallowed: the next portrait render falls back to lazy init.
 */
internal class PortraitEngineWarmup(
    private val scope: CoroutineScope,
    private val warmEngine: suspend () -> Boolean,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {

    private val started = AtomicBoolean(false)

    /** Starts the single background warmup attempt; later calls are no-ops. */
    fun warmOnce() {
        if (!started.compareAndSet(false, true)) return
        scope.launch(ioDispatcher) {
            try {
                if (!warmEngine()) {
                    Timber.w("Portrait engine warmup did not complete; lazy init will retry on demand")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (oom: OutOfMemoryError) {
                Timber.e(oom, "Portrait engine warmup ran out of memory; lazy init will retry on demand")
            } catch (error: RuntimeException) {
                Timber.w(error, "Portrait engine warmup failed; lazy init will retry on demand")
            }
        }
    }
}
