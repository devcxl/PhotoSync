package cn.devcxl.photosync.editor.ui

import java.io.ByteArrayInputStream
import java.io.File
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

import androidx.appcompat.view.ContextThemeWrapper

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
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

import cn.devcxl.photosync.editor.ui.panels.AiInferenceBarController
import cn.devcxl.photosync.editor.vision.AiModelCatalog
import cn.devcxl.photosync.editor.vision.AiModelDownloadManager
import cn.devcxl.photosync.editor.vision.AiModelProbeOutcome
import cn.devcxl.photosync.editor.vision.AiModelSpec
import cn.devcxl.photosync.editor.vision.ModelHttpResponse
import cn.devcxl.photosync.editor.vision.ModelHttpSource

/**
 * Seam under test: [RawDenoiseModelInstaller] with a real [AiModelDownloadManager] and
 * [AiInferenceBarController]. Covers stale install successes after cancellation/new runs and
 * moving download progress onto the UI scope dispatcher.
 */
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
            Thread(runnable, "test-ui")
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
            host.progressThreads.all { it.name == "test-ui" }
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
            downloads = downloads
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
