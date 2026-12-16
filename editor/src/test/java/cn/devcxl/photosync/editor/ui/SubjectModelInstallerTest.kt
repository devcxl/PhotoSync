package cn.devcxl.photosync.editor.ui

import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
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

import cn.devcxl.photosync.editor.ui.panels.AiInferenceBarController
import cn.devcxl.photosync.editor.vision.AiModelCatalog
import cn.devcxl.photosync.editor.vision.AiModelDownloadManager
import cn.devcxl.photosync.editor.vision.AiModelSpec

/**
 * Seam under test: [SubjectModelInstaller] with a real [AiModelDownloadManager] and
 * [AiInferenceBarController]. Verifies a late verified download success cannot re-dismiss or
 * override a newer inference run.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SubjectModelInstallerTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var filesDir: File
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
            ioDispatcher = ioDispatcher,
            digest = {
                digestEntered.countDown()
                releaseDigest.await(5, TimeUnit.SECONDS)
                spec.sha256
            }
        )
        val modelFile = downloads.modelFile(spec)
        modelFile.parentFile?.mkdirs()
        RandomAccessFile(modelFile, "rw").use { it.setLength(spec.byteSize) }
        val installer = SubjectModelInstaller(
            context = context,
            filesDir = filesDir,
            scope = scope,
            inferenceBar = bar,
            onImportRequested = {},
            downloads = downloads
        )

        installer.download(
            onReady = { readyCalls.incrementAndGet() },
            onFailed = { failedCalls.incrementAndGet() }
        )
        assertTrue(digestEntered.await(5, TimeUnit.SECONDS))
        val runA = checkNotNull(bar.activeRunId)
        val runB = bar.show("run B", initialProgress = 25)
        assertNotEquals(runA, runB)
        releaseDigest.countDown()
        awaitNotBusy(installer)

        assertEquals(0, readyCalls.get())
        assertEquals(0, failedCalls.get())
        assertEquals(runB, bar.activeRunId)
        assertTrue(bar.isVisible)
        assertTrue(bar.isRunning)
        assertFalse(bar.isFailed)
        assertEquals("run B", host.labelTexts.last().toString())
        assertEquals(25, bar.progress)
        assertEquals(25, host.progressValue)
        assertTrue(host.barVisible)
    }

    private fun awaitNotBusy(installer: SubjectModelInstaller) {
        val deadline = System.currentTimeMillis() + 5_000
        while (installer.isBusy()) {
            if (System.currentTimeMillis() > deadline) {
                throw AssertionError("Installer did not finish in time")
            }
            Thread.sleep(5)
        }
        uiExecutor.submit { }.get(5, TimeUnit.SECONDS)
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
