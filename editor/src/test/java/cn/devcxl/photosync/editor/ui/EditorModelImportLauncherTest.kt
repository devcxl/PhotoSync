package cn.devcxl.photosync.editor.ui

import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger

import android.net.Uri

import androidx.activity.ComponentActivity

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Seam under test: [EditorModelImportLauncher] must transfer SAF stream ownership to the async
 * importer instead of closing it as soon as the picker callback returns.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi")
class EditorModelImportLauncherTest {

    private val uri: Uri = Uri.parse("content://cn.devcxl.photosync.test/document/sky")

    @Test
    fun shouldKeepStreamOpenDuringAsyncConsumption_andCloseOnceAfterCompletion() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).create().get()
        val stream = TrackingInputStream()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val gate = CompletableDeferred<Unit>()
        val launcher = EditorModelImportLauncher(activity) { stream }

        launcher.dispatchSelectedUri(uri) { opened ->
            EditorImportStreams.launchConsuming(scope, opened) { gate.await() }
        }

        assertFalse("launcher must not close the stream before async consumption", stream.isClosed)

        gate.complete(Unit)
        runBlocking {
            scope.coroutineContext.job.children.toList().forEach { it.join() }
        }

        assertTrue(stream.isClosed)
        assertEquals(1, stream.closeCount)
        scope.cancel()
    }

    @Test
    fun shouldCloseOnceAndSwallowSynchronousImporterFailure() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).create().get()
        val stream = TrackingInputStream()
        val launcher = EditorModelImportLauncher(activity) { stream }

        launcher.dispatchSelectedUri(uri) {
            throw IllegalStateException("synchronous importer failure")
        }

        assertTrue(stream.isClosed)
        assertEquals(1, stream.closeCount)
    }

    @Test
    fun shouldNotOpenOrLeak_whenSelectionIsCanceledOrImporterIsMissing() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).create().get()
        val stream = TrackingInputStream()
        var opens = 0
        val launcher = EditorModelImportLauncher(activity) {
            opens++
            stream
        }

        launcher.dispatchSelectedUri(null) { error("must not run") }
        launcher.dispatchSelectedUri(uri, null)

        assertEquals(0, opens)
        assertFalse(stream.isClosed)
    }

    @Test
    fun shouldInvokeCancelledCallback_whenPickerCanceledOrOpenFails() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).create().get()
        var cancelled = 0
        val launcher = EditorModelImportLauncher(activity) { null }

        launcher.dispatchSelectedUri(null, { error("must not run") }, { cancelled++ })
        launcher.dispatchSelectedUri(uri, null, { cancelled++ })
        launcher.dispatchSelectedUri(uri, { error("must not run") }, { cancelled++ })

        assertEquals(3, cancelled)
    }

    private class TrackingInputStream : InputStream() {
        private val closeCounter = AtomicInteger(0)

        val closeCount: Int
            get() = closeCounter.get()

        val isClosed: Boolean
            get() = closeCounter.get() > 0

        override fun read(): Int = -1

        override fun close() {
            closeCounter.incrementAndGet()
        }
    }
}
