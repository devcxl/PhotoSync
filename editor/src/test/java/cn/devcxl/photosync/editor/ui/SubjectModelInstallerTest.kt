package cn.devcxl.photosync.editor.ui

import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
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
import kotlinx.coroutines.CompletableDeferred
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
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SubjectModelInstallerTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var filesDir: File
    private lateinit var modelBytes: ByteArray
    private lateinit var uiExecutor: ExecutorService
    private lateinit var ioExecutor: ExecutorService
    private lateinit var uiDispatcher: kotlinx.coroutines.CoroutineDispatcher
    private lateinit var ioDispatcher: kotlinx.coroutines.CoroutineDispatcher
    private lateinit var scope: CoroutineScope
    private lateinit var host: RecordingHost
    private lateinit var bar: AiInferenceBarController
    private val spec: AiModelSpec = AiModelCatalog.MODNET_PORTRAIT

    @Before
    fun setUp() {
        context = ContextThemeWrapper(
            RuntimeEnvironment.getApplication(),
            androidx.appcompat.R.style.Theme_AppCompat
        )
        filesDir = temporaryFolder.newFolder("files")
        modelBytes = ByteArray(spec.byteSize.toInt()) { index -> (index % 251).toByte() }
        uiExecutor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "test-ui") }
        ioExecutor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "test-io") }
        uiDispatcher = uiExecutor.asCoroutineDispatcher()
        ioDispatcher = ioExecutor.asCoroutineDispatcher()
        scope = CoroutineScope(SupervisorJob() + uiDispatcher)
        host = RecordingHost()
        bar = AiInferenceBarController(host) { }
    }

    @After
    fun tearDown() {
        scope.cancel()
        uiExecutor.shutdownNow()
        ioExecutor.shutdownNow()
    }

    @Test
    fun shouldIgnoreLateDownloadSuccess_whenNewRunStartsDuringVerification() {
        val digestEntered = CountDownLatch(1)
        val releaseDigest = CountDownLatch(1)
        val readyCalls = AtomicInteger()
        val failedCalls = AtomicInteger()
        val downloads = AiModelDownloadManager(
            modelsRootDir = File(filesDir, AiModelCatalog.MODELS_DIR_NAME),
            http = FakeModelHttpSource(modelBytes),
            ioDispatcher = ioDispatcher,
            digest = {
                digestEntered.countDown()
                releaseDigest.await(5, TimeUnit.SECONDS)
                spec.sha256
            }
        )
        val installer = SubjectModelInstaller(
            context = context,
            filesDir = filesDir,
            scope = scope,
            inferenceBar = bar,
            onImportRequested = {},
            downloads = downloads,
            mainDispatcher = uiDispatcher
        )

        installer.download(
            onReady = { readyCalls.incrementAndGet() },
            onFailed = { failedCalls.incrementAndGet() }
        )
        assertTrue(digestEntered.await(5, TimeUnit.SECONDS))
        val runA = onUi { checkNotNull(bar.activeRunId) }
        val runB = onUi { bar.show("run B", initialProgress = 25) }
        assertNotEquals(runA, runB)
        releaseDigest.countDown()
        awaitNotBusy(installer)

        assertEquals(0, readyCalls.get())
        assertEquals(0, failedCalls.get())
        assertFalse(downloads.modelFile(spec).exists())
        assertFalse(downloads.isInstalled(spec))
        assertEquals(AiModelProbeOutcome.NOT_PROBED, downloads.lastProbeResult(spec).outcome)
        assertEquals(runB, bar.activeRunId)
        assertTrue(bar.isVisible)
        assertTrue(bar.isRunning)
        assertFalse(bar.isFailed)
        assertEquals("run B", host.labelTexts.last().toString())
        assertEquals(25, bar.progress)
        assertEquals(25, host.progressValue)
        assertTrue(host.barVisible)
    }

    private fun <T> onUi(block: () -> T): T =
        uiExecutor.submit(block).get(5, TimeUnit.SECONDS)

    private fun awaitNotBusy(installer: SubjectModelInstaller) {
        val deadline = System.currentTimeMillis() + 5_000
        while (installer.isBusy()) {
            if (System.currentTimeMillis() > deadline) {
                throw AssertionError("Installer did not finish in time")
            }
            Thread.onSpinWait()
        }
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
            progressValue = percent
        }

        override fun setFailed(failed: Boolean) {
            failedState = failed
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi")
class SubjectModelInstallerCompatTest {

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
    fun shouldCancelInferenceJobAndGateLateResult_whenCanceledDuringOnReadyHandoff() {
        val barHost = RecordingBarHost()
        val bar = AiInferenceBarController(barHost) {}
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
            ): Result<File> = Result.success(File(temporaryFolder.root, "modnet.onnx"))
        }
        val installer = SubjectModelInstaller(
            context = application,
            filesDir = temporaryFolder.root,
            scope = scope,
            inferenceBar = bar,
            onImportRequested = {},
            downloads = manager
        )

        val oldStarted = CountDownLatch(1)
        val oldGate = CompletableDeferred<Unit>()
        var oldCommitted = false
        var oldFailed = 0
        installer.download(
            onReady = {
                oldStarted.countDown()
                oldGate.await()
                oldCommitted = true
            },
            onFailed = { oldFailed++ }
        )
        assertTrue("inference handoff should start", oldStarted.await(5, TimeUnit.SECONDS))
        val oldJob = scope.coroutineContext.job.children.single()
        assertTrue(installer.isBusy())

        installer.cancel()

        assertTrue("cancel must cancel the job carrying onReady inference", oldJob.isCancelled)
        assertFalse("state must reset immediately", installer.isBusy())
        assertFalse("bar must hide on cancel", bar.isVisible)

        val newStarted = CountDownLatch(1)
        val newGate = CompletableDeferred<Unit>()
        var newCommitted = false
        var newFailed = 0
        installer.download(
            onReady = {
                newStarted.countDown()
                newGate.await()
                newCommitted = true
            },
            onFailed = { newFailed++ }
        )
        assertTrue("new inference should start", newStarted.await(5, TimeUnit.SECONDS))

        oldGate.complete(Unit)
        newGate.complete(Unit)
        joinScope()

        assertFalse("canceled old inference must not commit late", oldCommitted)
        assertEquals(0, oldFailed)
        assertTrue("a fresh task must complete normally", newCommitted)
        assertEquals(0, newFailed)
        assertTrue(oldJob.isCancelled)
        assertFalse(installer.isBusy())
    }

    @Test
    fun shouldWaitForCanceledTaskExitBeforeStartingNewDownload() {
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
                    return Result.success(File(temporaryFolder.root, "modnet.onnx"))
                }
            }
            val bar = AiInferenceBarController(RecordingBarHost()) {}
            val installer = SubjectModelInstaller(
                context = application,
                filesDir = temporaryFolder.root,
                scope = testScope,
                inferenceBar = bar,
                onImportRequested = {},
                downloads = manager,
                mainDispatcher = Dispatchers.Unconfined
            )
            var ready = false
            installer.download(onReady = { ready = true }, onFailed = {})
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS))
            installer.download(onReady = { ready = true }, onFailed = {})
            assertTrue(cleanupEntered.await(5, TimeUnit.SECONDS))
            assertFalse(
                "next download must wait for the canceled task to exit",
                secondStarted.await(250, TimeUnit.MILLISECONDS)
            )
            cleanupRelease.countDown()
            assertTrue(secondStarted.await(5, TimeUnit.SECONDS))
            joinScope(testScope)
            assertTrue(ready)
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
        val installer = SubjectModelInstaller(
            context = application,
            filesDir = temporaryFolder.root,
            scope = scope,
            inferenceBar = bar,
            onImportRequested = {},
            downloads = manager
        )

        installer.download(onReady = {}, onFailed = {})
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
            "progress must be applied on the main thread",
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

    private fun joinScope(scopeToJoin: CoroutineScope = scope) {
        runBlocking {
            withTimeout(5_000) {
                while (true) {
                    val children = scopeToJoin.coroutineContext.job.children.toList()
                    if (children.isEmpty()) break
                    children.forEach { it.join() }
                }
            }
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
}
