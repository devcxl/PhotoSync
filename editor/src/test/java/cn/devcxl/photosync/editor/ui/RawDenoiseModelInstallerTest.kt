package cn.devcxl.photosync.editor.ui

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.appcompat.view.ContextThemeWrapper
import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.ui.panels.AiInferenceBarController
import cn.devcxl.photosync.editor.vision.AiModelCatalog
import cn.devcxl.photosync.editor.vision.AiModelDownloadCancellation
import cn.devcxl.photosync.editor.vision.AiModelDownloadManager
import cn.devcxl.photosync.editor.vision.AiModelFailureReason
import cn.devcxl.photosync.editor.vision.AiModelInstallException
import cn.devcxl.photosync.editor.vision.AiModelProbeOutcome
import cn.devcxl.photosync.editor.vision.AiModelSpec
import cn.devcxl.photosync.editor.vision.ModelHttpResponse
import cn.devcxl.photosync.editor.vision.ModelHttpSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RawDenoiseModelInstallerTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var filesDir: File
    private lateinit var modelsRootDir: File
    private lateinit var modelBytes: ByteArray
    private lateinit var uiExecutor: ExecutorService
    private lateinit var ioExecutor: ExecutorService
    private lateinit var uiDispatcher: kotlinx.coroutines.CoroutineDispatcher
    private lateinit var ioDispatcher: kotlinx.coroutines.CoroutineDispatcher
    private lateinit var uiThread: Thread
    private lateinit var scope: CoroutineScope
    private lateinit var host: RecordingHost
    private lateinit var bar: AiInferenceBarController
    private var installer: RawDenoiseModelInstaller? = null
    private var cancelCount = 0

    private val spec: AiModelSpec = AiModelCatalog.RAW_DENOISE_TREENET_LIGHT

    @Before
    fun setUp() {
        context = ContextThemeWrapper(
            RuntimeEnvironment.getApplication(),
            androidx.appcompat.R.style.Theme_AppCompat
        )
        filesDir = temporaryFolder.newFolder("files")
        modelsRootDir = File(filesDir, AiModelCatalog.MODELS_DIR_NAME)
        modelBytes = ByteArray(spec.byteSize.toInt()) { index -> (index % 251).toByte() }
        uiExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "test-ui").also { uiThread = it }
        }
        ioExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "test-io")
        }
        uiDispatcher = uiExecutor.asCoroutineDispatcher()
        ioDispatcher = ioExecutor.asCoroutineDispatcher()
        scope = CoroutineScope(SupervisorJob() + uiDispatcher)
        host = RecordingHost()
        bar = AiInferenceBarController(host) {
            cancelCount++
            installer?.cancel()
        }
    }

    @After
    fun tearDown() {
        ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.dismiss()
        scope.cancel()
        installer = null
        uiExecutor.shutdownNow()
        ioExecutor.shutdownNow()
    }

    @Test
    fun shouldRollbackPromotedModelAndKeepNewRun_whenNewRunStartsInsidePromotion() {
        val readyCalls = AtomicInteger()
        val created = createInstaller(
            digest = { spec.sha256 },
            http = FakeModelHttpSource(modelBytes)
        )
        val installer = created.first
        val downloads = created.second
        downloads.afterPromoteHook = { bar.show("run B", initialProgress = 30) }
        installer.requestInstall { readyCalls.incrementAndGet() }

        installer.download()
        awaitNotBusy(installer)

        assertEquals(0, readyCalls.get())
        assertFalse(downloads.modelFile(spec).exists())
        assertFalse(downloads.isInstalled(spec))
        assertEquals(AiModelProbeOutcome.NOT_PROBED, downloads.lastProbeResult(spec).outcome)
        assertTrue(downloads.partFile(spec).isFile)
        assertTrue(bar.isVisible)
        assertTrue(bar.isRunning)
        assertEquals("run B", host.labelTexts.last().toString())
        assertEquals(30, bar.progress)
        assertEquals(30, host.progressValue)
        assertTrue(host.barVisible)
    }

    @Test
    fun shouldRollbackPromotedModel_whenCancelledInsidePromotion() {
        val readyCalls = AtomicInteger()
        val created = createInstaller(
            digest = { spec.sha256 },
            http = FakeModelHttpSource(modelBytes)
        )
        val installer = created.first
        val downloads = created.second
        downloads.afterPromoteHook = { bar.onActionClicked() }
        installer.requestInstall { readyCalls.incrementAndGet() }

        installer.download()
        awaitNotBusy(installer)

        assertTrue(bar.isCancelRequested)
        assertFalse(bar.isVisible)
        assertEquals(0, readyCalls.get())
        assertFalse(downloads.modelFile(spec).exists())
        assertFalse(downloads.isInstalled(spec))
        assertEquals(AiModelProbeOutcome.NOT_PROBED, downloads.lastProbeResult(spec).outcome)
        assertFalse(bar.isVisible)
        assertFalse(host.barVisible)
    }

    @Test
    fun shouldDispatchDownloadProgressOnTheScopeDispatcher_notTheIoThread() {
        val ready = CountDownLatch(1)
        val created = createInstaller(digest = { spec.sha256 })
        val downloads = created.second
        created.first.requestInstall { ready.countDown() }
        createCachedModelFile(downloads)

        created.first.download()

        assertTrue(ready.await(5, TimeUnit.SECONDS))
        assertTrue(host.progressValues.contains(100))
        assertTrue(host.progressThreads.isNotEmpty())
        assertTrue(
            "progress must be applied on the UI scope thread, got ${host.progressThreads.map { it.name }}",
            host.progressThreads.all { it === uiThread }
        )
        assertTrue(host.labelTexts.all { it.isNotBlank() })
    }

    @Test
    fun shouldIgnoreLateDownloadSuccess_whenNewRunStartsDuringVerifyOrPromotion() {
        val digestEntered = CountDownLatch(1)
        val releaseDigest = CountDownLatch(1)
        val readyCalls = AtomicInteger()
        val created = createInstaller(
            digest = {
                digestEntered.countDown()
                releaseDigest.await(5, TimeUnit.SECONDS)
                spec.sha256
            },
            http = FakeModelHttpSource(modelBytes)
        )
        val installer = created.first
        val downloads = created.second
        installer.requestInstall { readyCalls.incrementAndGet() }

        installer.download()
        assertTrue(digestEntered.await(5, TimeUnit.SECONDS))
        val runA = onUi { checkNotNull(bar.activeRunId) }
        val runB = onUi { bar.show("run B", initialProgress = 20) }
        assertNotEquals(runA, runB)
        releaseDigest.countDown()
        awaitNotBusy(installer)

        assertEquals(0, readyCalls.get())
        assertFalse(downloads.modelFile(spec).exists())
        assertFalse(downloads.isInstalled(spec))
        assertEquals(AiModelProbeOutcome.NOT_PROBED, downloads.lastProbeResult(spec).outcome)
        assertEquals(runB, bar.activeRunId)
        assertTrue(bar.isVisible)
        assertTrue(bar.isRunning)
        assertFalse(bar.isFailed)
        assertEquals("run B", host.labelTexts.last().toString())
        assertEquals(20, bar.progress)
        assertEquals(20, host.progressValue)
        assertTrue(host.barVisible)
    }

    @Test
    fun shouldIgnoreLateImportSuccess_whenNewRunStarts() {
        val digestEntered = CountDownLatch(1)
        val releaseDigest = CountDownLatch(1)
        val readyCalls = AtomicInteger()
        val created = createInstaller(
            digest = {
                digestEntered.countDown()
                releaseDigest.await(5, TimeUnit.SECONDS)
                spec.sha256
            }
        )
        val installer = created.first
        installer.requestInstall { readyCalls.incrementAndGet() }
        val bytes = ByteArray(spec.byteSize.toInt())

        installer.import(ByteArrayInputStream(bytes))
        assertTrue(digestEntered.await(5, TimeUnit.SECONDS))
        val runA = onUi { checkNotNull(bar.activeRunId) }
        val runB = onUi { bar.show("run B", initialProgress = 35) }
        assertNotEquals(runA, runB)
        releaseDigest.countDown()
        val downloads = created.second
        awaitNotBusy(installer)

        assertEquals(0, readyCalls.get())
        assertFalse(downloads.modelFile(spec).exists())
        assertFalse(downloads.isInstalled(spec))
        assertEquals(AiModelProbeOutcome.NOT_PROBED, downloads.lastProbeResult(spec).outcome)
        assertEquals(runB, bar.activeRunId)
        assertTrue(bar.isVisible)
        assertTrue(bar.isRunning)
        assertEquals("run B", host.labelTexts.last().toString())
        assertEquals(35, bar.progress)
        assertEquals(35, host.progressValue)
        assertTrue(host.barVisible)
    }

    @Test
    fun shouldNotReShowBarOrFinishInstall_whenCancelledDownloadSucceedsLate() {
        val digestEntered = CountDownLatch(1)
        val releaseDigest = CountDownLatch(1)
        val readyCalls = AtomicInteger()
        val created = createInstaller(
            digest = {
                digestEntered.countDown()
                releaseDigest.await(5, TimeUnit.SECONDS)
                spec.sha256
            },
            http = FakeModelHttpSource(modelBytes)
        )
        val installer = created.first
        val downloads = created.second
        installer.requestInstall { readyCalls.incrementAndGet() }

        installer.download()
        assertTrue(digestEntered.await(5, TimeUnit.SECONDS))
        assertTrue(bar.isVisible)
        onUi { bar.onActionClicked() }
        assertTrue(bar.isCancelRequested)
        assertFalse(bar.isVisible)
        val runB = onUi { bar.show("run B", initialProgress = 15) }
        releaseDigest.countDown()
        awaitNotBusy(installer)

        assertEquals(0, readyCalls.get())
        assertFalse(downloads.modelFile(spec).exists())
        assertFalse(downloads.isInstalled(spec))
        assertEquals(AiModelProbeOutcome.NOT_PROBED, downloads.lastProbeResult(spec).outcome)
        assertEquals(runB, bar.activeRunId)
        assertTrue(bar.isVisible)
        assertTrue(bar.isRunning)
        assertEquals("run B", host.labelTexts.last().toString())
        assertEquals(15, bar.progress)
        assertEquals(15, host.progressValue)
        assertTrue(host.barVisible)
    }

    @Test
    fun shouldKeepSafStreamOpenUntilAsyncImportFinishes_andCloseItOnce() {
        val digestEntered = CountDownLatch(1)
        val releaseDigest = CountDownLatch(1)
        val ready = CountDownLatch(1)
        val created = createInstaller(
            digest = {
                digestEntered.countDown()
                releaseDigest.await(5, TimeUnit.SECONDS)
                spec.sha256
            }
        )
        val tracking = TrackingInputStream(ByteArray(spec.byteSize.toInt()))
        created.first.requestInstall { ready.countDown() }

        created.first.import(tracking)
        assertTrue(digestEntered.await(5, TimeUnit.SECONDS))
        assertFalse("stream must stay open while the async import verifies it", tracking.isClosed())
        releaseDigest.countDown()
        assertTrue(ready.await(5, TimeUnit.SECONDS))
        assertTrue(tracking.closeLatch.await(5, TimeUnit.SECONDS))
        assertEquals(1, tracking.closeCount())
        assertTrue(created.second.isInstalled(spec))
        assertTrue(tracking.readCompleted.get())
    }

    private class TrackingInputStream(private val data: ByteArray) : java.io.InputStream() {

        private val index = AtomicInteger(0)
        private val closed = AtomicBoolean(false)
        private val closes = AtomicInteger(0)
        val closeLatch = CountDownLatch(1)
        val readCompleted = AtomicBoolean(false)

        fun isClosed(): Boolean = closed.get()

        fun closeCount(): Int = closes.get()

        override fun read(): Int = read(ByteArray(1), 0, 1)

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            check(!closed.get()) { "stream read after close" }
            val position = index.get()
            if (position >= data.size) {
                readCompleted.set(true)
                return -1
            }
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

    private fun createInstaller(
        digest: (File) -> String,
        http: ModelHttpSource? = null
    ): Pair<RawDenoiseModelInstaller, AiModelDownloadManager> {
        val downloads = if (http == null) {
            AiModelDownloadManager(
                modelsRootDir = modelsRootDir,
                ioDispatcher = ioDispatcher,
                digest = digest
            )
        } else {
            AiModelDownloadManager(
                modelsRootDir = modelsRootDir,
                http = http,
                ioDispatcher = ioDispatcher,
                digest = digest
            )
        }
        val created = RawDenoiseModelInstaller(
            context = context,
            filesDir = filesDir,
            scope = scope,
            inferenceBar = bar,
            onImportRequested = {},
            downloads = downloads,
            mainDispatcher = uiDispatcher
        )
        installer = created
        return created to downloads
    }

    private fun createCachedModelFile(downloads: AiModelDownloadManager) {
        val file = downloads.modelFile(spec)
        file.parentFile?.mkdirs()
        RandomAccessFile(file, "rw").use { it.setLength(spec.byteSize) }
    }

    private fun <T> onUi(block: () -> T): T =
        uiExecutor.submit(block).get(5, TimeUnit.SECONDS)

    private fun awaitNotBusy(installer: RawDenoiseModelInstaller) {
        val deadline = System.currentTimeMillis() + 5_000
        while (installer.isBusy()) {
            if (System.currentTimeMillis() > deadline) {
                throw AssertionError("Installer did not finish in time")
            }
            Thread.onSpinWait()
        }
        // Let the queued UI progress/dismiss callbacks drain on the test UI executor.
        uiExecutor.submit { }.get(5, TimeUnit.SECONDS)
    }

    private class FakeModelHttpSource(private val bytes: ByteArray) : ModelHttpSource {
        override fun open(url: String, rangeStart: Long): ModelHttpResponse =
            ModelHttpResponse(
                statusCode = 200,
                totalBytes = bytes.size.toLong(),
                body = ByteArrayInputStream(bytes)
            )
    }

    private class RecordingHost : AiInferenceBarController.Host {
        val progressValues = CopyOnWriteArrayList<Int>()
        val progressThreads = CopyOnWriteArrayList<Thread>()
        val labelTexts = CopyOnWriteArrayList<CharSequence>()
        @Volatile var barVisible = false
        @Volatile var progressValue = -1
        @Volatile var failedState = false

        override fun setVisible(visible: Boolean) {
            barVisible = visible
        }

        override fun setLabel(label: CharSequence) {
            labelTexts += label
        }

        override fun setProgress(percent: Int) {
            progressThreads += Thread.currentThread()
            progressValues += percent
            progressValue = percent
        }

        override fun setFailed(failed: Boolean) {
            failedState = failed
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi")
class RawDenoiseModelInstallerCompatTest {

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
