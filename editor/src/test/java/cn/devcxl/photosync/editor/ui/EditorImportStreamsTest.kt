package cn.devcxl.photosync.editor.ui

import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Seam under test: [EditorImportStreams] ownership transfers for SAF-style async imports.
 */
class EditorImportStreamsTest {

    @Test
    fun shouldKeepStreamOpenDuringAsyncConsumption_andCloseOnceOnSuccess() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val input = TrackingInputStream()
        val gate = CompletableDeferred<Unit>()
        val job = EditorImportStreams.launchConsuming(scope, input) { stream ->
            assertFalse(input.isClosed)
            assertEquals(1, stream.read())
            assertFalse("stream must stay open during async consumption", input.isClosed)
            gate.await()
            assertFalse(input.isClosed)
        }

        assertFalse(input.isClosed)
        gate.complete(Unit)
        runBlocking { job.join() }

        assertTrue(input.isClosed)
        assertEquals(1, input.closeCount)
        scope.cancel()
    }

    @Test
    fun shouldCloseOnceWhenConsumptionFails() {
        val handler = CoroutineExceptionHandler { _, _ -> }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined + handler)
        val input = TrackingInputStream()
        val job = EditorImportStreams.launchConsuming(scope, input) {
            throw IOException("boom")
        }

        runBlocking { job.join() }

        assertTrue(input.isClosed)
        assertEquals(1, input.closeCount)
        scope.cancel()
    }

    @Test
    fun shouldCloseOnceWhenConsumptionIsCancelled() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val input = TrackingInputStream()
        val gate = CompletableDeferred<Unit>()
        val job = EditorImportStreams.launchConsuming(scope, input) {
            gate.await()
        }

        assertFalse(input.isClosed)
        job.cancel()
        runBlocking { job.join() }

        assertTrue(input.isClosed)
        assertEquals(1, input.closeCount)
        scope.cancel()
    }

    @Test
    fun shouldCloseOnceWhenCoroutineNeverStarts() {
        val canceledScope = CoroutineScope(Job().apply { cancel() })
        val input = TrackingInputStream()
        val job = EditorImportStreams.launchConsuming(canceledScope, input) {
            error("must not run")
        }

        runBlocking { job.join() }

        assertTrue(input.isClosed)
        assertEquals(1, input.closeCount)
    }

    @Test
    fun shouldNotCloseBeforeAsyncConsumerFinishes_whenDispatcherTransfersOwnership() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val input = TrackingInputStream()
        val gate = CompletableDeferred<Unit>()
        val owned = EditorImportStreams.dispatch(
            open = { input },
            importer = { stream ->
                EditorImportStreams.launchConsuming(scope, stream) { gate.await() }
            }
        )

        assertNotNull(owned)
        assertFalse("dispatch must not close before async consumer finishes", input.isClosed)
        gate.complete(Unit)
        runBlocking {
            scope.coroutineContext.job.children.toList().forEach { it.join() }
        }

        assertTrue(input.isClosed)
        assertEquals(1, input.closeCount)
        scope.cancel()
    }

    @Test
    fun shouldCloseOnceAndNotThrow_whenImporterThrowsSynchronouslyInDispatch() {
        val input = TrackingInputStream()
        val owned = EditorImportStreams.dispatch(
            open = { input },
            importer = { throw IllegalStateException("sync failure") }
        )

        assertNotNull(owned)
        assertTrue(input.isClosed)
        assertEquals(1, input.closeCount)
        owned!!.close()
        assertEquals("close must remain idempotent", 1, input.closeCount)
    }

    @Test
    fun shouldNotOpenOrLeak_whenDispatchIsCancelledOrOpenFails() {
        var importerCalls = 0
        val canceled = EditorImportStreams.dispatch(
            open = { null },
            importer = { importerCalls++ }
        )
        assertNull(canceled)

        val failed = EditorImportStreams.dispatch(
            open = { throw IOException("open failed") },
            importer = { importerCalls++ }
        )
        assertNull(failed)
        assertEquals(0, importerCalls)
    }

    private class TrackingInputStream(
        private val payload: ByteArray = byteArrayOf(1, 2, 3)
    ) : InputStream() {
        private var position = 0
        private val closeCounter = AtomicInteger(0)

        val closeCount: Int
            get() = closeCounter.get()

        val isClosed: Boolean
            get() = closeCounter.get() > 0

        override fun read(): Int {
            if (position >= payload.size) return -1
            return payload[position++].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (position >= payload.size) return -1
            val count = minOf(length, payload.size - position)
            System.arraycopy(payload, position, buffer, offset, count)
            position += count
            return count
        }

        override fun close() {
            closeCounter.incrementAndGet()
        }
    }
}
