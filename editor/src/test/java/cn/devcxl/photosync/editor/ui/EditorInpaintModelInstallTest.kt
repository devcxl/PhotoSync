package cn.devcxl.photosync.editor.ui

import java.io.ByteArrayInputStream
import java.io.File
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
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.ui.panels.AiInferenceBarController
import cn.devcxl.photosync.editor.ui.workspace.EditorModalRequest
import cn.devcxl.photosync.editor.vision.AiModelCatalog
import cn.devcxl.photosync.editor.vision.AiModelDownloadCancellation
import cn.devcxl.photosync.editor.vision.AiModelDownloadManager
import cn.devcxl.photosync.editor.vision.AiModelFailureReason
import cn.devcxl.photosync.editor.vision.AiModelInstallException
import cn.devcxl.photosync.editor.vision.AiModelSpec
import cn.devcxl.photosync.editor.vision.MiGanFailureReason
import cn.devcxl.photosync.editor.vision.MiGanInpaintException
import cn.devcxl.photosync.editor.vision.ModelHttpResponse
import cn.devcxl.photosync.editor.vision.ModelHttpSource

/**
 * Seam under test: [EditorInpaintController] install/inference progress ownership — progress updates
 * are main-thread and bar-token aware, and a canceled/old download waits for its predecessor.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi")
class EditorInpaintModelInstallTest {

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
    fun shouldUpdateDownloadProgressOnMainAndIgnoreLateProgressAfterAnotherToolTakesBar() {
        val barHost = ThreadRecordingBarHost()
        val bar = AiInferenceBarController(barHost) {}
        val requests = mutableListOf<EditorModalRequest>()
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
        val controller = controller(
            inferenceBar = bar,
            modalRequester = { request ->
                requests += request
                true
            },
            downloads = manager
        )
        try {
            controller.onInpaintFailed(MiGanInpaintException(MiGanFailureReason.MODEL_MISSING, "missing"))
            val installRequest = requests.single() as EditorModalRequest.AiModelInstall
            installRequest.onDownload()

            assertTrue(firstProgressQueued.await(5, TimeUnit.SECONDS))
            ShadowLooper.idleMainLooper()
            assertEquals(25, bar.progress)
            assertEquals(25, barHost.progressValue)
            assertEquals(
                application.getString(R.string.editor_inpaint_model_downloading),
                barHost.label
            )
            assertTrue(barHost.progressThreads.isNotEmpty())
            assertTrue(
                "download progress must be applied on the main thread",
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
        } finally {
            controller.release()
        }
    }

    @Test
    fun shouldUpdateInferenceProgressOnMainAndIgnoreLateUpdatesAfterAnotherToolTakesBar() {
        val barHost = ThreadRecordingBarHost()
        val bar = AiInferenceBarController(barHost) {}
        val controller = controller(
            inferenceBar = bar,
            modalRequester = { true }
        )
        try {
            controller.onInpaintInferenceStarted()
            assertEquals(
                application.getString(R.string.editor_inpaint_inference_running),
                barHost.label
            )

            runOnBackground { controller.onInpaintInferenceProgress(30) }
            ShadowLooper.idleMainLooper()
            assertEquals(30, bar.progress)
            assertEquals(30, barHost.progressValue)
            assertTrue(
                "inference progress must be applied on the main thread",
                barHost.progressThreads.all { it === Looper.getMainLooper().thread }
            )

            bar.show("B tool", initialProgress = 60)
            runOnBackground { controller.onInpaintInferenceProgress(80) }
            ShadowLooper.idleMainLooper()
            assertEquals("late progress must not overwrite the new owner", 60, bar.progress)
            assertEquals(60, barHost.progressValue)
            assertEquals("B tool", barHost.label)
            assertTrue(bar.isVisible)

            runOnBackground { controller.onInpaintInferenceFinished() }
            ShadowLooper.idleMainLooper()
            assertTrue("old finish must not hide the new owner's bar", bar.isVisible)
            assertEquals(60, barHost.progressValue)
            assertEquals("B tool", barHost.label)
        } finally {
            controller.release()
        }
    }

    @Test
    fun shouldUpdateBatchLabelOnMainAndIgnoreLateLabelAfterAnotherToolTakesBar() {
        val barHost = ThreadRecordingBarHost()
        val bar = AiInferenceBarController(barHost) {}
        val controller = controller(
            inferenceBar = bar,
            modalRequester = { true }
        )
        try {
            controller.onInpaintInferenceStarted()
            assertEquals(
                application.getString(R.string.editor_inpaint_inference_running),
                barHost.label
            )

            runOnBackground { controller.postCurrentInferenceBatchLabel("Batch 1/2") }
            ShadowLooper.idleMainLooper()
            assertEquals("Batch 1/2", barHost.label)
            assertTrue(
                "batch label must be applied on the main thread",
                barHost.labelThreads.isNotEmpty() &&
                    barHost.labelThreads.all { it === Looper.getMainLooper().thread }
            )

            bar.show("B tool", initialProgress = 55)
            assertEquals("B tool", barHost.label)
            assertEquals(55, barHost.progressValue)

            runOnBackground { controller.postCurrentInferenceBatchLabel("late batch 2/2") }
            ShadowLooper.idleMainLooper()
            assertEquals("late batch label must not overwrite the new owner", "B tool", barHost.label)
            assertEquals(55, barHost.progressValue)
            assertTrue(bar.isVisible)
        } finally {
            controller.release()
        }
    }

    @Test
    fun shouldWaitForCanceledDownloadToExitBeforeStartingNextDownload() {
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val requests = mutableListOf<EditorModalRequest>()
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
        val controller = EditorInpaintController(
            context = application,
            filesDir = temporaryFolder.root,
            photoId = 1L,
            sourcePath = "source.jpg",
            isRaw = false,
            undoController = EditorUndoController(),
            inferenceBar = AiInferenceBarController(ThreadRecordingBarHost()) {},
            scope = testScope,
            sourceProvider = { null },
            warpFieldProvider = { null },
            onCanvasTransform = {},
            onGraphCommitted = { _, _ -> },
            onPatchesApplied = {},
            onImportRequested = {},
            onConfirmRequested = {},
            feedback = NoOpEditorFeedback,
            modalRequester = { request ->
                requests += request
                true
            },
            downloads = manager,
            mainDispatcher = Dispatchers.Unconfined
        )
        try {
            controller.onInpaintFailed(MiGanInpaintException(MiGanFailureReason.MODEL_MISSING, "missing"))
            (requests.last() as EditorModalRequest.AiModelInstall).onDownload()
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS))

            controller.onInpaintFailed(MiGanInpaintException(MiGanFailureReason.MODEL_MISSING, "missing"))
            (requests.last() as EditorModalRequest.AiModelInstall).onDownload()
            assertTrue(cleanupEntered.await(5, TimeUnit.SECONDS))
            assertFalse(
                "next download must wait for the canceled task to exit",
                secondStarted.await(250, TimeUnit.MILLISECONDS)
            )
            cleanupRelease.countDown()
            assertTrue(secondStarted.await(5, TimeUnit.SECONDS))
            joinScope(testScope)
        } finally {
            controller.release()
            testScope.cancel()
        }
    }

    private fun controller(
        inferenceBar: AiInferenceBarController,
        modalRequester: (EditorModalRequest) -> Boolean,
        downloads: AiModelDownloadManager? = null
    ): EditorInpaintController = EditorInpaintController(
        context = application,
        filesDir = temporaryFolder.root,
        photoId = 1L,
        sourcePath = "source.jpg",
        isRaw = false,
        undoController = EditorUndoController(),
        inferenceBar = inferenceBar,
        scope = scope,
        sourceProvider = { null },
        warpFieldProvider = { null },
        onCanvasTransform = {},
        onGraphCommitted = { _, _ -> },
        onPatchesApplied = {},
        onImportRequested = {},
        onConfirmRequested = {},
        feedback = NoOpEditorFeedback,
        modalRequester = modalRequester,
        downloads = downloads ?: AiModelDownloadManager(
            modelsRootDir = File(temporaryFolder.root, AiModelCatalog.MODELS_DIR_NAME),
            http = NoopHttpSource,
            ioDispatcher = Dispatchers.Unconfined
        )
    )

    private fun runOnBackground(block: () -> Unit) {
        val thread = Thread(block)
        thread.start()
        thread.join(5_000)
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

    private class ThreadRecordingBarHost : AiInferenceBarController.Host {
        @Volatile
        var progressValue = -1
        @Volatile
        var label = ""
        val progressThreads = mutableListOf<Thread>()
        val labelThreads = mutableListOf<Thread>()

        override fun setVisible(visible: Boolean) = Unit

        override fun setLabel(label: CharSequence) {
            this.label = label.toString()
            labelThreads += Thread.currentThread()
        }

        override fun setProgress(percent: Int) {
            progressValue = percent
            progressThreads += Thread.currentThread()
        }
    }
}
