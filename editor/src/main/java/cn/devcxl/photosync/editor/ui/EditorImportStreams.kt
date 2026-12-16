package cn.devcxl.photosync.editor.ui

import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * SAF/import input stream that guarantees the underlying stream is closed at most once.
 *
 * Ownership is transferred from the picker launcher to the asynchronous consuming task; multiple
 * cleanup paths (success, failure, cancellation, synchronous exception) may call close but the
 * delegate sees exactly one close.
 */
internal class OwnedImportInputStream(
    private val delegate: InputStream
) : InputStream() {

    private val closed = AtomicBoolean(false)

    /** True once [close] has been invoked for this owned stream. */
    val isClosed: Boolean
        get() = closed.get()

    override fun read(): Int = delegate.read()

    override fun read(buffer: ByteArray): Int = delegate.read(buffer)

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        delegate.read(buffer, offset, length)

    override fun available(): Int = delegate.available()

    override fun skip(byteCount: Long): Long = delegate.skip(byteCount)

    override fun markSupported(): Boolean = delegate.markSupported()

    override fun mark(readlimit: Int) = delegate.mark(readlimit)

    override fun reset() = delegate.reset()

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            try {
                delegate.close()
            } catch (io: IOException) {
                Timber.w(io, "Imported stream could not be closed")
            } catch (error: RuntimeException) {
                Timber.w(error, "Imported stream close failed")
            }
        }
    }
}

/**
 * Ownership-safe dispatch helpers for document-picker streams consumed asynchronously.
 *
 * Synchronous callers must not wrap the stream in `use`: the launcher transfers ownership to the
 * importer, closes only when invocation itself fails, and coroutine consumers close in a `finally`
 * plus job-completion guard so canceled/never-started tasks and synchronous failures cannot leak.
 */
internal object EditorImportStreams {

    /** Wraps [input] in an idempotent close-once stream, preserving an existing wrapper. */
    fun wrap(input: InputStream): OwnedImportInputStream =
        input as? OwnedImportInputStream ?: OwnedImportInputStream(input)

    /** Closes [stream] quietly; safe to call repeatedly and from cleanup paths. */
    fun closeQuietly(stream: InputStream) {
        try {
            stream.close()
        } catch (error: Throwable) {
            Timber.w(error, "Imported stream could not be closed")
        }
    }

    /**
     * Opens the selected stream through [open] and hands ownership to [importer].
     *
     * Cancellation/no selection/open failure returns without a stream. A synchronous failure thrown
     * by [importer] closes the owned stream exactly once before returning; on normal return the
     * consumer owns closing.
     */
    fun dispatch(
        open: () -> InputStream?,
        importer: (InputStream) -> Unit
    ): OwnedImportInputStream? {
        val raw = try {
            open()
        } catch (error: Throwable) {
            Timber.e(error, "The selected AI asset could not be opened")
            return null
        } ?: return null
        val owned = wrap(raw)
        return try {
            importer(owned)
            owned
        } catch (error: Throwable) {
            closeQuietly(owned)
            Timber.e(error, "The selected AI asset could not be consumed")
            owned
        }
    }

    /**
     * Launches [block] with an owned stream and guarantees it closes exactly once.
     *
     * The stream stays open while the async consumer reads it. Success, failure, cancellation and
     * a coroutine that never starts all close it exactly once; synchronous launch errors close it
     * before rethrowing so the caller's catch path can safely close the same close-once wrapper.
     */
    fun launchConsuming(
        scope: CoroutineScope,
        input: InputStream,
        block: suspend (InputStream) -> Unit
    ): Job {
        val owned = wrap(input)
        val job = try {
            scope.launch {
                try {
                    block(owned)
                } finally {
                    closeQuietly(owned)
                }
            }
        } catch (error: Throwable) {
            closeQuietly(owned)
            throw error
        }
        job.invokeOnCompletion { closeQuietly(owned) }
        if (job.isCompleted) closeQuietly(owned)
        return CancelClosingJob(job, owned)
    }

    /** Delegates job operations while closing the owned stream as soon as [cancel] is requested. */
    @Suppress("OVERRIDE_DEPRECATION")
    private class CancelClosingJob(
        private val delegate: Job,
        private val stream: OwnedImportInputStream
    ) : Job by delegate {
        override fun cancel(cause: CancellationException?) {
            closeQuietly(stream)
            delegate.cancel(cause)
        }

        override fun cancel() {
            closeQuietly(stream)
            delegate.cancel()
        }
    }
}
