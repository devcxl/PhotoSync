package cn.devcxl.photosync.editor.ui

import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

import android.app.Application
import android.net.Uri

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Seam under test: real ContentResolver delivery into asynchronous import consumers.
 *
 * The SAF callback must transfer stream ownership so an asynchronous importer can finish reading
 * before the stream is closed, while cancelled/unused imports still close exactly once.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class EditorModelImportLauncherTest {

    @Test
    fun shouldKeepStreamOpenUntilAsyncImporterConsumesAndClosesIt() {
        val application = RuntimeEnvironment.getApplication()
        val uri = Uri.parse("content://cn.devcxl.photosync.test/models/model.onnx")
        val tracking = TrackingInputStream("model-bytes".toByteArray())
        shadowOf(application.contentResolver).registerInputStream(uri, tracking)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gate = CountDownLatch(1)
        val readValue = AtomicReference<String?>()
        val jobRef = AtomicReference<Job?>()
        try {
            deliverSelectedModelDocument(application.contentResolver, uri) { stream ->
                jobRef.set(
                    scope.launchOwnedImport(stream) { input ->
                        assertTrue(gate.await(5, TimeUnit.SECONDS))
                        readValue.set(input.readBytes().decodeToString())
                    }
                )
            }
            assertFalse("launcher must not close the stream after importer returns", tracking.isClosed())
            gate.countDown()
            runBlocking {
                withTimeout(5_000) { checkNotNull(jobRef.get()).join() }
            }
            assertEquals("model-bytes", readValue.get())
            assertTrue(tracking.closeLatch.await(5, TimeUnit.SECONDS))
            assertEquals(1, tracking.closeCount())
        } finally {
            gate.countDown()
            scope.cancel()
        }
    }

    @Test
    fun shouldCloseStreamOnce_whenAsyncImportCoroutineCannotStart() {
        val application = RuntimeEnvironment.getApplication()
        val uri = Uri.parse("content://cn.devcxl.photosync.test/models/cancelled.onnx")
        val tracking = TrackingInputStream("model-bytes".toByteArray())
        shadowOf(application.contentResolver).registerInputStream(uri, tracking)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { it.cancel() }

        deliverSelectedModelDocument(application.contentResolver, uri) { stream ->
            scope.launchOwnedImport(stream) { input -> input.readBytes() }
        }

        assertTrue(tracking.closeLatch.await(5, TimeUnit.SECONDS))
        assertEquals(1, tracking.closeCount())
    }

    @Test
    fun shouldCloseStream_whenSynchronousImporterThrows() {
        val application = RuntimeEnvironment.getApplication()
        val uri = Uri.parse("content://cn.devcxl.photosync.test/models/broken.onnx")
        val tracking = TrackingInputStream("model-bytes".toByteArray())
        shadowOf(application.contentResolver).registerInputStream(uri, tracking)

        deliverSelectedModelDocument(application.contentResolver, uri) {
            throw IllegalStateException("importer blew up")
        }

        assertTrue(tracking.isClosed())
        assertEquals(1, tracking.closeCount())
    }

    private class TrackingInputStream(private val data: ByteArray) : InputStream() {

        private val index = AtomicInteger(0)
        private val closed = AtomicBoolean(false)
        private val closes = AtomicInteger(0)
        val closeLatch = CountDownLatch(1)

        fun isClosed(): Boolean = closed.get()

        fun closeCount(): Int = closes.get()

        override fun read(): Int = read(ByteArray(1), 0, 1)

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            check(!closed.get()) { "stream read after close" }
            val position = index.get()
            if (position >= data.size) return -1
            val count = minOf(length, data.size - position)
            data.copyInto(buffer, offset, position, position + count)
            index.set(position + count)
            return count
        }

        override fun close() {
            closes.incrementAndGet()
            closed.set(true)
            closeLatch.countDown()
        }
    }
}
