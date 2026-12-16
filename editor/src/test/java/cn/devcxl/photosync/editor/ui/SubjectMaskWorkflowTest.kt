package cn.devcxl.photosync.editor.ui

import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

import android.app.Application

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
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

import cn.devcxl.photosync.editor.domain.AiAssetStore
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.SubjectBackgroundMode
import cn.devcxl.photosync.editor.lut.CubeLutStore
import cn.devcxl.photosync.editor.render.EditorGlRenderer
import cn.devcxl.photosync.editor.render.EditorPreviewSession
import cn.devcxl.photosync.editor.settings.EditorSettings
import cn.devcxl.photosync.editor.ui.panels.AiInferenceBarController
import cn.devcxl.photosync.editor.ui.workspace.EditorModalRequest
import cn.devcxl.photosync.editor.vision.AiModelCatalog
import cn.devcxl.photosync.editor.vision.AiModelDownloadCancellation
import cn.devcxl.photosync.editor.vision.AiModelDownloadManager
import cn.devcxl.photosync.editor.vision.AiModelSpec
import cn.devcxl.photosync.editor.vision.DeviceMemoryTier
import cn.devcxl.photosync.editor.vision.ModnetSubjectSegmenter
import cn.devcxl.photosync.editor.vision.ModelHttpResponse
import cn.devcxl.photosync.editor.vision.ModelHttpSource
import cn.devcxl.photosync.editor.vision.OrtSessionManager

/**
 * Seam under test: [SubjectMaskWorkflow] — mode switches and cancellation invalidate both the
 * workflow and installer carrier jobs plus the flow generation, so a late download/inference
 * handoff can never commit its old graph over a newer request.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi")
class SubjectMaskWorkflowTest {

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
    fun shouldCancelDownloadHandoffAndRejectOldCommit_whenModeSwitchesBeforeInferenceReturns() {
        val root = temporaryFolder.root
        val undo = EditorUndoController()
        val previewSession = EditorPreviewSession(
            renderer = EditorGlRenderer(),
            cacheDir = temporaryFolder.newFolder("cache"),
            photoId = 1L,
            lutStore = CubeLutStore(root),
            filesDir = root
        )
        val bar = AiInferenceBarController(RecordingBarHost()) {}
        val requests = mutableListOf<EditorModalRequest>()
        var installed = false
        val manager = object : AiModelDownloadManager(
            modelsRootDir = File(root, AiModelCatalog.MODELS_DIR_NAME),
            http = NoopHttpSource,
            ioDispatcher = Dispatchers.Unconfined
        ) {
            override fun isInstalled(spec: AiModelSpec): Boolean = installed

            override suspend fun download(
                spec: AiModelSpec,
                onProgress: (Float) -> Unit,
                forceRedownload: Boolean,
                cancellation: AiModelDownloadCancellation?
            ): Result<File> {
                installed = true
                return Result.success(File(root, "modnet.onnx"))
            }
        }
        val installer = SubjectModelInstaller(
            context = application,
            filesDir = root,
            scope = scope,
            inferenceBar = bar,
            onImportRequested = {},
            modalRequester = { request ->
                requests += request
                true
            },
            downloads = manager
        )
        val composites = SubjectCompositeRefresher(root, { null }, scope, {}, {})
        val commits = mutableListOf<EditGraph>()
        val committer = SubjectGraphCommitter(
            composites = composites,
            previewSession = previewSession,
            undoController = undo,
            onGraphCommitted = { graph, _ -> commits += graph }
        )
        val segmenter = ModnetSubjectSegmenter(
            sessions = OrtSessionManager(DeviceMemoryTier.STANDARD),
            assets = AiAssetStore(root)
        )
        val runner = GatedRunner(
            context = application,
            inferenceBar = bar,
            composites = composites,
            segmenter = segmenter
        )
        val workflow = SubjectMaskWorkflow(
            context = application,
            installer = installer,
            inference = runner,
            composites = composites,
            undoController = undo,
            committer = committer,
            scope = scope
        )

        workflow.generateMask(
            undo.currentGraph,
            SubjectBackgroundMode.TRANSPARENT,
            0xFFFF0000.toInt()
        )
        val installRequest = requests.single() as EditorModalRequest.AiModelInstall
        installRequest.onDownload()
        assertTrue("old inference handoff should start", runner.firstStarted.await(5, TimeUnit.SECONDS))
        val oldJob = scope.coroutineContext.job.children.single()
        assertTrue("old installer job should be active", oldJob.isActive)

        workflow.generateMask(
            undo.currentGraph,
            SubjectBackgroundMode.SOLID,
            0xFF00FF00.toInt()
        )

        assertTrue("mode switch must cancel the old installer job", oldJob.isCancelled)
        assertEquals(SubjectBackgroundMode.SOLID, undo.currentGraph.subject.bgMode)
        assertEquals("edits/1/subject_mask_new.png", undo.currentGraph.subject.maskRef)
        assertEquals(1, commits.size)
        assertEquals(SubjectBackgroundMode.SOLID, commits.single().subject.bgMode)
        assertEquals("edits/1/subject_mask_new.png", commits.single().subject.maskRef)

        runner.oldGate.complete(Unit)
        joinScope()

        assertEquals("late old inference must not commit over the new mode", SubjectBackgroundMode.SOLID, undo.currentGraph.subject.bgMode)
        assertEquals("edits/1/subject_mask_new.png", undo.currentGraph.subject.maskRef)
        assertEquals("old inference must not add a commit", 1, commits.size)
        assertEquals(2, runner.calls.get())
        assertFalse(bar.isVisible)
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

    private class GatedRunner(
        context: Application,
        inferenceBar: AiInferenceBarController,
        composites: SubjectCompositeRefresher,
        segmenter: ModnetSubjectSegmenter
    ) : SubjectInferenceRunner(
        context = context,
        photoId = 1L,
        inferenceBar = inferenceBar,
        sourceProvider = { null },
        composites = composites,
        segmenter = segmenter
    ) {
        val calls = AtomicInteger(0)
        val firstStarted = CountDownLatch(1)
        val oldGate = CompletableDeferred<Unit>()

        override suspend fun run(modelFile: File): Result? {
            return if (calls.incrementAndGet() == 1) {
                firstStarted.countDown()
                withContext(NonCancellable) { oldGate.await() }
                Result("edits/1/subject_mask_old.png", null)
            } else {
                Result("edits/1/subject_mask_new.png", null)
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
        override fun setVisible(visible: Boolean) = Unit
        override fun setLabel(label: CharSequence) = Unit
        override fun setProgress(percent: Int) = Unit
    }
}
