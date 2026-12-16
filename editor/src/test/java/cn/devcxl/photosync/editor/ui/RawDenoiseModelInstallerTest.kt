package cn.devcxl.photosync.editor.ui

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

import android.app.Application
import android.os.Looper

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.ui.panels.AiInferenceBarController
import cn.devcxl.photosync.editor.vision.AiModelCatalog
import cn.devcxl.photosync.editor.vision.AiModelDownloadCancellation
import cn.devcxl.photosync.editor.vision.AiModelDownloadManager
import cn.devcxl.photosync.editor.vision.AiModelFailureReason
import cn.devcxl.photosync.editor.vision.AiModelInstallException
import cn.devcxl.photosync.editor.vision.AiModelSpec
import cn.devcxl.photosync.editor.vision.ModelHttpResponse
import cn.devcxl.photosync.editor.vision.ModelHttpSource

/**
 * Seam under test: [RawDenoiseModelInstaller] task ownership — a completed/failed download must not
 * leave a stale cancellation token that prevents a later import job/stream from being cancelled.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi")
class RawDenoiseModelInstallerTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var application: Application
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        application = RuntimeEnvironment.getApplication()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun shouldCancelCurrentImportAndCloseStreamOnce_whenDownloadFailedBeforeImport() {
        val feedback = LatchingFeedback()
        val barHost = RecordingBarHost()
        val bar = AiInferenceBarController(barHost) {}
        val failingHttp = object : ModelHttpSource {
            override fun open(url: String, rangeStart: Long): ModelHttpResponse =
                ModelHttpResponse(
                    statusCode = 404,
                    totalBytes = 0L,
                    body = ByteArrayInputStream(ByteArray(0))
                )
        }
        val downloads = AiModelDownloadManager(
            modelsRootDir = File(temporaryFolder.root, AiModelCatalog.MODELS_DIR_NAME),
            http = failingHttp,
            ioDispatcher = Dispatchers.IO
        )
        val installer = RawDenoiseModelInstaller(
            context = application,
            filesDir = temporaryFolder.root,
            scope = scope,
            inferenceBar = bar,
            onImportRequested = {},
            feedback = feedback,
            downloads = downloads
        )

        installer.download()
        assertTrue("failed download should finish", feedback.firstShow.await(5, TimeUnit.SECONDS))
        joinScope()
        assertFalse("bar must be dismissed after failed download", bar.isVisible)
        assertFalse("failed download must not leave installer busy", installer.isBusy())
        val messagesAfterDownload = feedback.messages.size

        val stream = GatedConsumingInputStream(ByteArray(512) { index -> (index % 251).toByte() })
        installer.import(stream)
        assertTrue("import IO should start", stream.readStarted.await(5, TimeUnit.SECONDS))
        assertTrue("bar visible during import", bar.isVisible)
        assertTrue("import task should be active", installer.isBusy())
        val importJob = scope.coroutineContext.job.children.single()

        installer.cancel()

        assertTrue("cancel must cancel the current import job", importJob.isCancelled)
        assertTrue("cancel must close the stream", stream.isClosed)
        assertEquals("stream must close exactly once", 1, stream.closeCount)
        runBlocking { withTimeout(5_000) { importJob.join() } }
        assertFalse("bar must be hidden after cancel", bar.isVisible)
        assertFalse("installer state must reset after cancel", installer.isBusy())
        assertEquals("cancel must not show stale failure feedback", messagesAfterDownload, feedback.messages.size)

        // A fresh import after the cancelled one must not inherit the old task/token.
        val nextStream = GatedConsumingInputStream(ByteArray(16) { 7 })
        installer.import(nextStream)
        assertTrue("next import should start", nextStream.readStarted.await(5, TimeUnit.SECONDS))
        assertTrue("next import should be active", installer.isBusy())
        val nextJob = scope.coroutineContext.job.children.single()
        installer.cancel()
        assertTrue("next import job must be cancelled", nextJob.isCancelled)
        assertEquals(1, nextStream.closeCount)
        runBlocking { withTimeout(5_000) { nextJob.join() } }
        assertFalse(installer.isBusy())
        assertEquals(1, stream.closeCount)
    }

    @Test
    fun shouldCancelOnlyTheNewImport_whenANewImportSupersedesAnOlderOne() {
        val feedback = LatchingFeedback()
        val barHost = RecordingBarHost()
        val bar = AiInferenceBarController(barHost) {}
        val installer = RawDenoiseModelInstaller(
            context = application,
            filesDir = temporaryFolder.root,
            scope = scope,
            inferenceBar = bar,
            onImportRequested = {},
            feedback = feedback
        )

        val first = GatedConsumingInputStream(ByteArray(64) { 1 })
        installer.import(first)
        assertTrue(first.readStarted.await(5, TimeUnit.SECONDS))
        val firstJob = scope.coroutineContext.job.children.single()
        assertTrue(installer.isBusy())

        val second = GatedConsumingInputStream(ByteArray(64) { 2 })
        installer.import(second)
        assertTrue(second.readStarted.await(5, TimeUnit.SECONDS))
        assertTrue("superseded import job must be cancelled", firstJob.isCancelled)
        assertTrue("superseded import stream must close once", first.isClosed)
        assertEquals(1, first.closeCount)
        assertTrue("new import must be active", installer.isBusy())
        assertTrue(bar.isVisible)

        val secondJob = scope.coroutineContext.job.children.first { it !== firstJob }
        installer.cancel()
        assertTrue("cancel must cancel the current import job", secondJob.isCancelled)
        assertTrue(second.isClosed)
        assertEquals(1, second.closeCount)
        runBlocking {
            withTimeout(5_000) {
                firstJob.join()
                secondJob.join()
            }
        }
        assertFalse(installer.isBusy())
        assertFalse(bar.isVisible)
        assertEquals(1, first.closeCount)
    }

    @Test
    fun shouldWaitForCanceledDownloadExitBeforeStartingNextDownload() {
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val firstStarted = CountDownLatch(1)
            val cleanupEntered = CountDownLatch(1)
            val cleanupRelease = CountDownLatch(1)
            val secondStarted = CountDownLatch(1)
            val calls = AtomicInteger(0)
            val manager = object : AiModelDownloadManager(
                modelsRootDir = File(temporaryFolder.root, AiModelCatalog.MODELS_DIR_NAME),
                http = NoopHttpSource,
                ioDispatcher = Dispatchers.Unconfined
            ) {
                override suspend fun download(
                    spec: AiModelSpec,
                    onProgress: (Float) -> Unit,
                    forceRedownload: Boolean,
                    cancellation: AiModelDownloadCancellation?
                ): Result<File> {
                    if (calls.incrementAndGet() == 1) {
                        try {
                            firstStarted.countDown()
                            awaitCancellation()
                        } finally {
                            withContext(NonCancellable + Dispatchers.IO) {
                                cleanupEntered.countDown()
                                cleanupRelease.await(5, TimeUnit.SECONDS)
                            }
                        }
                    }
                    secondStarted.countDown()
                    return Result.failure(
                        AiModelInstallException(AiModelFailureReason.TRANSPORT, "stop")
                    )
                }
            }
            val bar = AiInferenceBarController(RecordingBarHost()) {}
            val installer = RawDenoiseModelInstaller(
                context = application,
                filesDir = temporaryFolder.root,
                scope = testScope,
                inferenceBar = bar,
                onImportRequested = {},
                feedback = LatchingFeedback(),
                downloads = manager,
                mainDispatcher = Dispatchers.Unconfined
            )

            installer.download()
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS))
            installer.download()
            assertTrue("previous canceled task should enter cleanup", cleanupEntered.await(5, TimeUnit.SECONDS))
            assertFalse(
                "the next download must wait until the previous task fully exits",
                secondStarted.await(250, TimeUnit.MILLISECONDS)
            )

            cleanupRelease.countDown()
            assertTrue("new download should start after old cleanup", secondStarted.await(5, TimeUnit.SECONDS))
            runBlocking {
                withTimeout(5_000) {
                    while (true) {
                        val children = testScope.coroutineContext.job.children.toList()
                        if (children.isEmpty()) break
                        children.forEach { it.join() }
                    }
                }
            }
        } finally {
            testScope.cancel()
        }
    }

    @Test
    fun shouldUpdateProgressOnMainAndIgnoreLateProgressAfterAnotherToolTakesBar() {
        val barHost = ThreadRecordingBarHost()
        val bar = AiInferenceBarController(barHost) {}
        val firstProgressQueued = CountDownLatch(1)
        val lateGate = CountDownLatch(1)
        val lateProgressQueued = CountDownLatch(1)
        val manager = object : AiModelDownloadManager(
            modelsRootDir = File(temporaryFolder.root, AiModelCatalog.MODELS_DIR_NAME),
            http = NoopHttpSource,
            ioDispatcher = Dispatchers.IO
        ) {
            override suspend fun download(
                spec: AiModelSpec,
                onProgress: (Float) -> Unit,
                forceRedownload: Boolean,
                cancellation: AiModelDownloadCancellation?
            ): Result<File> = withContext(Dispatchers.IO) {
                onProgress(0.25f)
                firstProgressQueued.countDown()
                lateGate.await(5, TimeUnit.SECONDS)
                onProgress(0.9f)
                lateProgressQueued.countDown()
                Result.failure(AiModelInstallException(AiModelFailureReason.TRANSPORT, "fail"))
            }
        }
        val installer = RawDenoiseModelInstaller(
            context = application,
            filesDir = temporaryFolder.root,
            scope = scope,
            inferenceBar = bar,
            onImportRequested = {},
            feedback = LatchingFeedback(),
            downloads = manager
        )

        installer.download()
        assertTrue(firstProgressQueued.await(5, TimeUnit.SECONDS))
        ShadowLooper.idleMainLooper()
        assertEquals(25, bar.progress)
        assertEquals(25, barHost.progressValue)
        assertEquals(
            application.getString(R.string.editor_subject_model_downloading),
            barHost.label
        )
        assertTrue(barHost.progressThreads.isNotEmpty())
        assertTrue(
            "progress updates must run on the main thread",
            barHost.progressThreads.all { it === Looper.getMainLooper().thread }
        )

        bar.show("B tool", initialProgress = 40)
        assertEquals(40, barHost.progressValue)
        assertEquals("B tool", barHost.label)

        lateGate.countDown()
        assertTrue(lateProgressQueued.await(5, TimeUnit.SECONDS))
        ShadowLooper.idleMainLooper()
        assertEquals("late progress must not overwrite the new owner", 40, bar.progress)
        assertEquals(40, barHost.progressValue)
        assertEquals("B tool", barHost.label)
        assertTrue(bar.isVisible)

        joinScope()
        ShadowLooper.idleMainLooper()
        assertTrue("old cleanup must not hide the new owner's bar", bar.isVisible)
        assertEquals(40, barHost.progressValue)
        assertEquals("B tool", barHost.label)
    }

    private fun joinScope() {
        runBlocking {
            withTimeout(5_000) {
                while (true) {
                    val children = scope.coroutineContext.job.children.toList()
                    if (children.isEmpty()) break
                    children.forEach { it.join() }
                }
            }
        }
    }

    private class LatchingFeedback : EditorFeedback {
        val messages = mutableListOf<String>()
        val firstShow = CountDownLatch(1)

        override fun show(messageRes: Int) {
            messages += RuntimeEnvironment.getApplication().getString(messageRes)
            firstShow.countDown()
        }

        override fun show(message: CharSequence) {
            messages += message.toString()
            firstShow.countDown()
        }
    }

    private class RecordingBarHost : AiInferenceBarController.Host {
        var barVisible = false
        var label = ""
        var progressValue = -1

        override fun setVisible(visible: Boolean) {
            barVisible = visible
        }

        override fun setLabel(label: CharSequence) {
            this.label = label.toString()
        }

        override fun setProgress(percent: Int) {
            progressValue = percent
        }
    }

    private object NoopHttpSource : ModelHttpSource {
        override fun open(url: String, rangeStart: Long): ModelHttpResponse =
            ModelHttpResponse(
                statusCode = 404,
                totalBytes = 0L,
                body = ByteArrayInputStream(ByteArray(0))
            )
    }

    private class ThreadRecordingBarHost : AiInferenceBarController.Host {
        @Volatile
        var progressValue = -1
        @Volatile
        var label = ""
        val progressThreads = mutableListOf<Thread>()

        override fun setVisible(visible: Boolean) = Unit

        override fun setLabel(label: CharSequence) {
            this.label = label.toString()
        }

        override fun setProgress(percent: Int) {
            progressValue = percent
            progressThreads += Thread.currentThread()
        }
    }

    private class GatedConsumingInputStream(
        private val payload: ByteArray
    ) : InputStream() {
        private val gate = CountDownLatch(1)
        private val closeCounter = AtomicInteger(0)
        private var position = 0
        val readStarted = CountDownLatch(1)

        val closeCount: Int
            get() = closeCounter.get()

        val isClosed: Boolean
            get() = closeCounter.get() > 0

        override fun read(): Int {
            val single = ByteArray(1)
            return if (read(single, 0, 1) <= 0) -1 else single[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            readStarted.countDown()
            gate.await(5, TimeUnit.SECONDS)
            if (isClosed) throw IOException("stream closed")
            if (position >= payload.size) return -1
            val count = minOf(length, payload.size - position)
            System.arraycopy(payload, position, buffer, offset, count)
            position += count
            return count
        }

        override fun close() {
            closeCounter.incrementAndGet()
            gate.countDown()
        }
    }
}
