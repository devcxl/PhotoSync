package cn.devcxl.photosync.editor.ui

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

import android.app.Application
import android.net.Uri

import androidx.activity.ComponentActivity

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.lut.CubeLutStore
import cn.devcxl.photosync.editor.render.EditorGlRenderer
import cn.devcxl.photosync.editor.render.EditorPreviewSession

/**
 * Seam under test: [EditorLutImportCoordinator] + [CubeLutStore] with a blocking SAF stream.
 * Verifies destruction interrupts a synchronous read, never publishes a cache, cleans temporary
 * files, ignores late UI callbacks and keeps normal imports working.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class EditorLutImportDestroyTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var application: Application
    private lateinit var root: File
    private lateinit var activity: ComponentActivity
    private lateinit var lutStore: CubeLutStore
    private lateinit var undo: EditorUndoController
    private lateinit var feedback: RecordingFeedback
    private var graphChanges = 0
    private var coordinator: EditorLutImportCoordinator? = null

    @Before
    fun setUp() {
        application = RuntimeEnvironment.getApplication()
        root = temporaryFolder.newFolder("lut-destroy")
        activity = Robolectric.buildActivity(ComponentActivity::class.java).create().get()
        lutStore = CubeLutStore(root)
        undo = EditorUndoController()
        feedback = RecordingFeedback()
        graphChanges = 0
    }

    @After
    fun tearDown() {
        coordinator?.release()
        ShadowLooper.idleMainLooper()
    }

    @Test
    fun shouldCloseBlockedStream_abortReadAndWriteNoCache_whenDestroyed() {
        val uri = Uri.parse("content://cn.devcxl.photosync.test/document/blocked.cube")
        val stream = BlockingInputStream()
        shadowOf(activity.contentResolver).registerInputStream(uri, stream)
        val created = createCoordinator()
        created.import(uri)
        assertTrue("synchronous read should start", stream.readStarted.await(5, TimeUnit.SECONDS))
        awaitCondition { feedback.messages.isNotEmpty() }
        val feedbackBeforeRelease = feedback.messages.toList()

        created.release()
        created.release()

        assertTrue("destroy must close the in-flight stream", stream.closeLatch.await(5, TimeUnit.SECONDS))
        assertEquals("stream must close once", 1, stream.closeCount.get())
        assertTrue("blocked read must be interrupted", stream.readExited.await(5, TimeUnit.SECONDS))
        awaitCondition { !hasAnyLutFiles() && !hasActiveImport() }

        assertTrue("no cache may be written after destroy", lutStore.installedLuts().isEmpty())
        assertFalse("no temporary cache file may remain", hasAnyLutFiles())
        assertNull(undo.currentGraph.color.lut)
        assertEquals(0, graphChanges)
        assertEquals(
            "late import callbacks must not touch UI feedback",
            feedbackBeforeRelease,
            feedback.messages
        )
    }

    @Test
    fun shouldDiscardCacheAndSkipUi_whenDestroyedRightAfterStreamReadCompletes() {
        val uri = Uri.parse("content://cn.devcxl.photosync.test/document/late.cube")
        lateinit var created: EditorLutImportCoordinator
        val stream = object : InputStream() {
            private val delegate = ByteArrayInputStream(validCube().toByteArray())
            private val reads = AtomicInteger(0)

            override fun read(): Int = delegate.read()

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val result = delegate.read(buffer, offset, length)
                if (reads.incrementAndGet() == 2) {
                    // Simulate destruction landing just as the final bytes/EOF arrive.
                    created.release()
                }
                return result
            }
        }
        shadowOf(activity.contentResolver).registerInputStream(uri, stream)
        created = createCoordinator()
        created.import(uri)
        awaitCondition { created.isReleased }
        awaitCondition { !hasAnyLutFiles() && !hasActiveImport() }
        ShadowLooper.idleMainLooper()

        assertTrue("cancelled import must not publish a cache", lutStore.installedLuts().isEmpty())
        assertFalse("cancelled import must not leave temp files", hasAnyLutFiles())
        assertNull(undo.currentGraph.color.lut)
        assertEquals(0, graphChanges)
        assertFalse(feedback.messages.any { it == activity.getString(R.string.editor_lut_imported) })
        assertFalse(feedback.messages.any { it == activity.getString(R.string.editor_lut_import_failed) })
    }

    @Test
    fun shouldDeleteTemporaryCacheAndNotPublish_whenCancelledBeforeAtomicRename() {
        var cancel = false
        lutStore.beforeAtomicPublishHook = { cancel = true }

        val result = lutStore.importFromStream(
            "cancel-before-publish.cube",
            ByteArrayInputStream(validCube().toByteArray())
        ) { cancel }

        assertTrue(result.isFailure)
        assertTrue(lutStore.installedLuts().isEmpty())
        assertFalse("temporary cache must be removed on cancellation", hasAnyLutFiles())
    }

    @Test
    fun shouldImportAndBindLutNormally_whenNotDestroyed() {
        val uri = Uri.parse("content://cn.devcxl.photosync.test/document/good.cube")
        val stream = ByteArrayInputStream(validCube().toByteArray())
        shadowOf(activity.contentResolver).registerInputStream(uri, stream)
        val created = createCoordinator()
        created.import(uri)
        awaitCondition { graphChanges == 1 }
        ShadowLooper.idleMainLooper()

        val installed = lutStore.installedLuts()
        assertEquals(1, installed.size)
        assertNotNull(undo.currentGraph.color.lut)
        assertEquals(installed.single().id, undo.currentGraph.color.lut?.id)
        assertTrue(feedback.messages.contains(activity.getString(R.string.editor_lut_importing)))
        assertTrue(feedback.messages.contains(activity.getString(R.string.editor_lut_imported)))
        assertTrue(stream.read() == -1)
        assertFalse(hasAnyTempFiles())
    }

    @Test
    fun shouldReturnNoCacheAndNoTemp_whenCubeStoreCancelledBeforeWrite() {
        var cancel = false
        var reads = 0
        val input = object : InputStream() {
            private val delegate = ByteArrayInputStream(validCube().toByteArray())
            override fun read(): Int = delegate.read()
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (reads == 0) {
                    reads++
                    return delegate.read(buffer, offset, length)
                }
                cancel = true
                return -1
            }
        }

        val result = lutStore.importFromStream("cancelled.cube", input) { cancel }

        assertTrue(result.isFailure)
        assertTrue(lutStore.installedLuts().isEmpty())
        assertFalse(hasAnyLutFiles())
    }

    private fun createCoordinator(): EditorLutImportCoordinator {
        val preview = EditorPreviewSession(
            renderer = EditorGlRenderer(),
            cacheDir = File(root, "preview-cache").apply { mkdirs() },
            photoId = 1L,
            lutStore = lutStore,
            filesDir = root
        )
        return EditorLutImportCoordinator(
            activity = activity,
            lutStore = lutStore,
            undoController = undo,
            previewSession = preview,
            feedback = feedback,
            onGraphChanged = { graphChanges++ }
        ).also { coordinator = it }
    }

    private fun hasActiveImport(): Boolean {
        val job = coordinator?.activeImportJob
        return job != null && job.isActive
    }

    private fun awaitCondition(timeoutSeconds: Long = 5, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        while (System.nanoTime() < deadline) {
            ShadowLooper.idleMainLooper()
            if (condition()) return
            Thread.sleep(5)
        }
        ShadowLooper.idleMainLooper()
        assertTrue("condition timed out", condition())
    }

    private fun hasAnyLutFiles(): Boolean =
        File(root, "luts").walkTopDown().any { it.isFile }

    private fun hasAnyTempFiles(): Boolean =
        File(root, "luts").walkTopDown().any { it.isFile && it.name.endsWith(".tmp") }

    private fun validCube(): String = """
        TITLE "Destroy Test"
        LUT_3D_SIZE 2
        0 0 0
        1 0 0
        0 1 0
        1 1 0
        0 0 1
        1 0 1
        0 1 1
        1 1 1
    """.trimIndent()

    private class BlockingInputStream : InputStream() {
        val readStarted = CountDownLatch(1)
        val readExited = CountDownLatch(1)
        val closeLatch = CountDownLatch(1)
        val closeCount = AtomicInteger(0)
        private val closed = AtomicBoolean(false)
        private val lock = Object()

        override fun read(): Int = read(ByteArray(1), 0, 1)

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            readStarted.countDown()
            try {
                synchronized(lock) {
                    while (!closed.get()) {
                        lock.wait()
                    }
                }
                throw IOException("stream closed by editor destruction")
            } finally {
                readExited.countDown()
            }
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                closeCount.incrementAndGet()
                closeLatch.countDown()
                synchronized(lock) { lock.notifyAll() }
            }
        }
    }

    private class RecordingFeedback : EditorFeedback {
        val messages = mutableListOf<String>()

        override fun show(messageRes: Int) {
            messages += RuntimeEnvironment.getApplication().getString(messageRes)
        }

        override fun show(message: CharSequence) {
            messages += message.toString()
        }
    }
}
