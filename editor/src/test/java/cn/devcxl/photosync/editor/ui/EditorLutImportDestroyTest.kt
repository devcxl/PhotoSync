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

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
        val importJob = requireNotNull(created.activeImportJob)
        assertTrue("synchronous read should start", stream.readStarted.await(5, TimeUnit.SECONDS))
        awaitCondition { feedback.messages.isNotEmpty() }
        val feedbackBeforeRelease = feedback.messages.toList()

        created.release()
        created.release()

        assertTrue("destroy must close the in-flight stream", stream.closeLatch.await(5, TimeUnit.SECONDS))
        assertEquals("stream must close once", 1, stream.closeCount.get())
        assertTrue("blocked read must be interrupted", stream.readExited.await(5, TimeUnit.SECONDS))
        awaitJobCompleted(importJob)
        ShadowLooper.idleMainLooper()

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
        val releaseAllowed = CountDownLatch(1)
        val stream = object : InputStream() {
            private val delegate = ByteArrayInputStream(validCube().toByteArray())
            private val reads = AtomicInteger(0)

            override fun read(): Int = delegate.read()

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (reads.incrementAndGet() == 2) {
                    assertTrue(
                        "test must arm the destroy hook before EOF",
                        releaseAllowed.await(5, TimeUnit.SECONDS)
                    )
                    // Simulate destruction landing just as the final bytes/EOF arrive.
                    created.release()
                    return delegate.read(buffer, offset, length)
                }
                return delegate.read(buffer, offset, length)
            }
        }
        shadowOf(activity.contentResolver).registerInputStream(uri, stream)
        created = createCoordinator()
        created.import(uri)
        val importJob = requireNotNull(created.activeImportJob)
        releaseAllowed.countDown()
        awaitCondition { created.isReleased }
        awaitJobCompleted(importJob)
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
        val importJob = requireNotNull(created.activeImportJob)
        awaitCondition { graphChanges == 1 }
        awaitJobCompleted(importJob)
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
    fun shouldImportSecondLutAfterPreviousImportCompletes_whenImportsAreSequential() {
        val firstUri = Uri.parse("content://cn.devcxl.photosync.test/document/first.cube")
        val secondUri = Uri.parse("content://cn.devcxl.photosync.test/document/second.cube")
        shadowOf(activity.contentResolver).registerInputStream(
            firstUri,
            ByteArrayInputStream(validCube().toByteArray())
        )
        shadowOf(activity.contentResolver).registerInputStream(
            secondUri,
            ByteArrayInputStream(validCube().toByteArray())
        )
        val created = createCoordinator()

        created.import(firstUri)
        val firstJob = requireNotNull(created.activeImportJob)
        awaitCondition { graphChanges == 1 }
        awaitJobCompleted(firstJob)

        created.import(secondUri)
        val secondJob = requireNotNull(created.activeImportJob)
        awaitCondition { graphChanges == 2 }
        awaitJobCompleted(secondJob)

        val installed = lutStore.installedLuts()
        assertEquals(2, installed.size)
        assertNotNull(undo.currentGraph.color.lut)
        assertFalse(hasAnyTempFiles())
    }

    @Test
    fun shouldRejectParallelImport_andCancelAllOnDestroy_thenAllowFreshImport() {
        val firstUri = Uri.parse("content://cn.devcxl.photosync.test/document/parallel-1.cube")
        val secondUri = Uri.parse("content://cn.devcxl.photosync.test/document/parallel-2.cube")
        val firstStream = BlockingInputStream()
        val secondStream = BlockingInputStream()
        shadowOf(activity.contentResolver).registerInputStream(firstUri, firstStream)
        shadowOf(activity.contentResolver).registerInputStream(secondUri, secondStream)
        val created = createCoordinator()

        created.import(firstUri)
        assertTrue("first read should start", firstStream.readStarted.await(5, TimeUnit.SECONDS))
        val firstJob = requireNotNull(created.activeImportJob)
        awaitCondition { feedback.messages.isNotEmpty() }
        val feedbackBeforeSecond = feedback.messages.toList()

        created.import(secondUri)

        assertSame("parallel import must not replace the active job", firstJob, created.activeImportJob)
        assertFalse(
            "rejected parallel import must not open/read its stream",
            secondStream.readStarted.await(200, TimeUnit.MILLISECONDS)
        )
        assertEquals("rejected parallel import must not emit UI feedback", feedbackBeforeSecond, feedback.messages)

        created.release()
        created.release()

        assertTrue("destroy must close the active stream", firstStream.closeLatch.await(5, TimeUnit.SECONDS))
        assertEquals(1, firstStream.closeCount.get())
        assertTrue("blocked read must be interrupted", firstStream.readExited.await(5, TimeUnit.SECONDS))
        awaitJobCompleted(firstJob)
        assertFalse("unopened parallel stream must stay untouched", secondStream.isClosed())
        assertTrue("no cache may survive destroy", lutStore.installedLuts().isEmpty())
        assertFalse(hasAnyLutFiles())
        assertNull(undo.currentGraph.color.lut)
        assertEquals(0, graphChanges)

        // A fresh coordinator can still import normally after the previous teardown completed.
        val thirdUri = Uri.parse("content://cn.devcxl.photosync.test/document/parallel-3.cube")
        val thirdStream = ByteArrayInputStream(validCube().toByteArray())
        shadowOf(activity.contentResolver).registerInputStream(thirdUri, thirdStream)
        val fresh = createCoordinator()
        fresh.import(thirdUri)
        val freshJob = requireNotNull(fresh.activeImportJob)
        awaitCondition { graphChanges == 1 }
        awaitJobCompleted(freshJob)

        assertEquals(1, lutStore.installedLuts().size)
        assertNotNull(undo.currentGraph.color.lut)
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

    private fun awaitJobCompleted(job: kotlinx.coroutines.Job, timeoutSeconds: Long = 5) {
        awaitCondition(timeoutSeconds) { job.isCompleted }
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

        fun isClosed(): Boolean = closed.get()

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
