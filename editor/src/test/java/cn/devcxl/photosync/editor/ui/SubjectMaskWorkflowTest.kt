package cn.devcxl.photosync.editor.ui

import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color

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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.storage.AiAssetRef
import cn.devcxl.photosync.editor.storage.AiAssetStore
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.SubjectBackgroundMode
import cn.devcxl.photosync.editor.domain.SubjectOps
import cn.devcxl.photosync.editor.lut.CubeLutStore
import cn.devcxl.photosync.editor.render.EditorGlRenderer
import cn.devcxl.photosync.editor.render.EditorPreviewSession
import cn.devcxl.photosync.editor.render.EditorSource
import cn.devcxl.photosync.editor.render.SubjectComposite
import cn.devcxl.photosync.editor.settings.AiTierOverride
import cn.devcxl.photosync.editor.settings.EditorSettings
import cn.devcxl.photosync.editor.ui.panels.AiInferenceBarController
import cn.devcxl.photosync.editor.ui.workspace.EditorModalRequest
import cn.devcxl.photosync.editor.vision.AiModelCatalog
import cn.devcxl.photosync.editor.vision.AiModelDownloadCancellation
import cn.devcxl.photosync.editor.vision.AiModelDownloadManager
import cn.devcxl.photosync.editor.vision.AiModelSpec
import cn.devcxl.photosync.editor.settings.DeviceMemoryTier
import cn.devcxl.photosync.editor.vision.ModnetSubjectSegmenter
import cn.devcxl.photosync.editor.vision.ModelHttpResponse
import cn.devcxl.photosync.editor.vision.ModelHttpSource
import cn.devcxl.photosync.editor.vision.OrtSessionManager
import cn.devcxl.photosync.editor.vision.SubjectImage

/**
 * Seam under test: [SubjectMaskWorkflow] — mode switches and cancellation invalidate both the
 * workflow and installer carrier jobs plus the flow generation, so a late download/inference
 * handoff can never commit its old graph over a newer request.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SubjectMaskWorkflowTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var application: Application
    private lateinit var scope: CoroutineScope
    private var previousTier: AiTierOverride = AiTierOverride.AUTO

    @Before
    fun setUp() {
        application = RuntimeEnvironment.getApplication()
        previousTier = EditorSettings(application).tierOverride
        EditorSettings(application).tierOverride = AiTierOverride.STANDARD
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        EditorSettings(application).tierOverride = previousTier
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

    @Test
    fun shouldCancelPendingMaskLoadAndIgnoreLateCommit_whenReleasedForDestroy() {
        val root = temporaryFolder.root
        val maskRef = "edits/1/subject_mask_${"c".repeat(64)}.png"
        val undo = EditorUndoController(
            EditGraph(subject = SubjectOps(maskRef = maskRef, bgMode = SubjectBackgroundMode.ORIGINAL))
        )
        val previewSession = previewSession(root)
        val bar = AiInferenceBarController(RecordingProgressBarHost()) {}
        val installer = installer(root, bar, mutableListOf(), installedManager(root, true))
        val composites = GatedComposites(root)
        val commits = mutableListOf<EditGraph>()
        val workflow = workflow(
            root = root,
            undo = undo,
            previewSession = previewSession,
            bar = bar,
            installer = installer,
            runner = stubRunner(root, bar, composites),
            composites = composites,
            commits = commits
        )

        workflow.requestAdjustment(SubjectOps(blur = 35))
        assertTrue("pending mask load should start", composites.started.await(5, TimeUnit.SECONDS))
        workflow.release()
        workflow.release()
        composites.release.complete(Unit)
        joinScope()

        assertTrue("late load must not commit after destroy", commits.isEmpty())
        assertEquals(0, undo.currentGraph.subject.blur)
        workflow.requestAdjustment(SubjectOps(blur = 55))
        joinScope()
        assertTrue("late adjustment after destroy must not start work", commits.isEmpty())
    }

    @Test
    fun shouldClearStalePendingStateAndCommitAdjustment_whenTransparentPromptDismissedThenSliderDownloaded() {
        val root = temporaryFolder.root
        val undo = EditorUndoController()
        val previewSession = previewSession(root)
        val barHost = RecordingProgressBarHost()
        val bar = AiInferenceBarController(barHost) {}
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
        val installer = installer(root, bar, requests, manager)
        val composites = object : SubjectCompositeRefresher(root, { null }, scope, {}, {}) {
            override suspend fun load(graph: EditGraph): SubjectComposite? = dummyComposite()
        }
        val commits = mutableListOf<EditGraph>()
        val workflow = workflow(
            root = root,
            undo = undo,
            previewSession = previewSession,
            bar = bar,
            installer = installer,
            runner = stubRunner(root, bar, composites),
            composites = composites,
            commits = commits
        )

        workflow.generateMask(undo.currentGraph, SubjectBackgroundMode.TRANSPARENT, 0xFFFF0000.toInt())
        val transparentPrompt = requests.single() as EditorModalRequest.AiModelInstall
        workflow.requestAdjustment(SubjectOps(blur = 99, fgTemp = 77))
        transparentPrompt.onDismiss()

        workflow.requestAdjustment(SubjectOps(blur = 40))
        val downloadPrompt = requests.last() as EditorModalRequest.AiModelInstall
        downloadPrompt.onDownload()
        joinScope()

        val afterFirst = undo.currentGraph.subject
        assertTrue("slider-triggered download inference must commit", afterFirst.maskRef.isNotBlank())
        assertEquals(SubjectBackgroundMode.ORIGINAL, afterFirst.bgMode)
        assertEquals(SubjectOps.DEFAULT_BG_COLOR_ARGB, afterFirst.bgColorArgb)
        assertEquals(40, afterFirst.blur)
        assertEquals(0, afterFirst.fgTemp)
        assertEquals(1, commits.size)
        assertFalse(bar.isVisible)

        workflow.requestAdjustment(SubjectOps(blur = 75, fgTemp = 25))
        joinScope()
        assertEquals(75, undo.currentGraph.subject.blur)
        assertEquals(25, undo.currentGraph.subject.fgTemp)
        assertEquals(afterFirst.maskRef, undo.currentGraph.subject.maskRef)

        workflow.requestAdjustment(SubjectOps(blur = 12, fgTemp = 25))
        joinScope()
        assertEquals(12, undo.currentGraph.subject.blur)
        assertEquals(25, undo.currentGraph.subject.fgTemp)
    }

    @Test
    fun shouldKeepHandedOffBarTokenAndNotStealOtherToolBar_afterDownloadHandoff() {
        val root = temporaryFolder.root
        val undo = EditorUndoController()
        val previewSession = previewSession(root)
        val barHost = RecordingProgressBarHost()
        val bar = AiInferenceBarController(barHost) {}
        val requests = mutableListOf<EditorModalRequest>()
        var installed = false
        val downloadStarted = CountDownLatch(1)
        val downloadGate = CompletableDeferred<Unit>()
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
                downloadStarted.countDown()
                downloadGate.await()
                installed = true
                return Result.success(File(root, "modnet.onnx"))
            }
        }
        val installer = installer(root, bar, requests, manager)
        val source = tinySource()
        val composites = SubjectCompositeRefresher(root, { source }, scope, {}, {})
        val segmenter = ImmediateSegmenter(root)
        val runner = SubjectInferenceRunner(
            context = application,
            photoId = 1L,
            inferenceBar = bar,
            sourceProvider = { source },
            composites = composites,
            segmenter = segmenter
        )
        val commits = mutableListOf<EditGraph>()
        val workflow = workflow(
            root = root,
            undo = undo,
            previewSession = previewSession,
            bar = bar,
            installer = installer,
            runner = runner,
            composites = composites,
            commits = commits
        )

        workflow.generateMask(undo.currentGraph, SubjectBackgroundMode.TRANSPARENT, 0xFFFF0000.toInt())
        val request = requests.single() as EditorModalRequest.AiModelInstall
        request.onDownload()
        assertTrue("download should start", downloadStarted.await(5, TimeUnit.SECONDS))
        assertTrue(bar.isVisible)

        bar.show("B tool", initialProgress = 60)
        assertEquals("B tool", barHost.label)
        assertEquals(60, barHost.progressValue)

        downloadGate.complete(Unit)
        pumpUntil { commits.isNotEmpty() && scope.coroutineContext.job.children.none() }

        assertTrue("old onReady/inference must not hide the new bar owner", bar.isVisible)
        assertEquals(60, bar.progress)
        assertEquals(60, barHost.progressValue)
        assertEquals("B tool", barHost.label)
        assertFalse(barHost.labels.contains(application.getString(R.string.editor_subject_inference_label)))
        assertEquals(SubjectBackgroundMode.TRANSPARENT, undo.currentGraph.subject.bgMode)
        assertEquals("edits/1/subject_mask_handoff.png", undo.currentGraph.subject.maskRef)
    }

    @Test
    fun shouldMergePendingAdjustmentsIntoExistingMaskLoadCommit() {
        val root = temporaryFolder.root
        val maskRef = "edits/1/subject_mask_${"a".repeat(64)}.png"
        val undo = EditorUndoController(
            EditGraph(subject = SubjectOps(maskRef = maskRef, bgMode = SubjectBackgroundMode.ORIGINAL))
        )
        val previewSession = previewSession(root)
        val bar = AiInferenceBarController(RecordingProgressBarHost()) {}
        val installer = installer(root, bar, mutableListOf(), installedManager(root, true))
        val composites = GatedComposites(root)
        val commits = mutableListOf<EditGraph>()
        val workflow = workflow(
            root = root,
            undo = undo,
            previewSession = previewSession,
            bar = bar,
            installer = installer,
            runner = stubRunner(root, bar, composites),
            composites = composites,
            commits = commits
        )

        workflow.applyExistingMask(undo.currentGraph, SubjectBackgroundMode.TRANSPARENT, 0xFFFF0000.toInt())
        assertTrue("existing mask load should start", composites.started.await(5, TimeUnit.SECONDS))

        workflow.requestAdjustment(SubjectOps(blur = 35))
        workflow.requestAdjustment(SubjectOps(blur = 60, fgTemp = 25))
        composites.release.complete(Unit)
        joinScope()

        val loaded = undo.currentGraph.subject
        assertEquals(maskRef, loaded.maskRef)
        assertEquals(SubjectBackgroundMode.TRANSPARENT, loaded.bgMode)
        assertEquals(0xFFFF0000.toInt(), loaded.bgColorArgb)
        assertEquals("latest pending strength must commit", 60, loaded.blur)
        assertEquals("latest pending colour temperature must commit", 25, loaded.fgTemp)
        assertEquals(1, commits.size)

        workflow.requestAdjustment(SubjectOps(blur = 15, fgTemp = 25))
        joinScope()
        assertEquals(15, undo.currentGraph.subject.blur)
        assertEquals(25, undo.currentGraph.subject.fgTemp)
        assertEquals(2, commits.size)
    }

    @Test
    fun shouldMergeLatestAdjustmentsWhileRequestingAdjustmentLoadsExistingMask() {
        val root = temporaryFolder.root
        val maskRef = "edits/1/subject_mask_${"b".repeat(64)}.png"
        val undo = EditorUndoController(
            EditGraph(subject = SubjectOps(maskRef = maskRef, bgMode = SubjectBackgroundMode.ORIGINAL))
        )
        val previewSession = previewSession(root)
        val bar = AiInferenceBarController(RecordingProgressBarHost()) {}
        val installer = installer(root, bar, mutableListOf(), installedManager(root, true))
        val composites = GatedComposites(root)
        val commits = mutableListOf<EditGraph>()
        val workflow = workflow(
            root = root,
            undo = undo,
            previewSession = previewSession,
            bar = bar,
            installer = installer,
            runner = stubRunner(root, bar, composites),
            composites = composites,
            commits = commits
        )

        workflow.requestAdjustment(SubjectOps(blur = 30))
        assertTrue("adjustment-triggered load should start", composites.started.await(5, TimeUnit.SECONDS))
        workflow.requestAdjustment(SubjectOps(blur = 55, fgSat = 40))
        composites.release.complete(Unit)
        joinScope()

        val committed = undo.currentGraph.subject
        assertEquals(maskRef, committed.maskRef)
        assertEquals(55, committed.blur)
        assertEquals(40, committed.fgSat)
        assertEquals(1, commits.size)

        workflow.requestAdjustment(SubjectOps(blur = 10, fgSat = 40))
        joinScope()
        assertEquals(10, undo.currentGraph.subject.blur)
        assertEquals(40, undo.currentGraph.subject.fgSat)
        assertEquals(2, commits.size)
    }

    @Test
    fun shouldPreserveTargetModeColorAndGrading_throughGatedLocalImport() {
        val root = temporaryFolder.root
        val undo = EditorUndoController()
        val previewSession = previewSession(root)
        val barHost = RecordingProgressBarHost()
        val bar = AiInferenceBarController(barHost) {}
        val requests = mutableListOf<EditorModalRequest>()
        var installed = false
        var importRequested = 0
        val importStarted = CountDownLatch(1)
        val importGate = CompletableDeferred<Unit>()
        val manager = object : AiModelDownloadManager(
            modelsRootDir = File(root, AiModelCatalog.MODELS_DIR_NAME),
            http = NoopHttpSource,
            ioDispatcher = Dispatchers.Unconfined
        ) {
            override fun isInstalled(spec: AiModelSpec): Boolean = installed

            override suspend fun importLocalAny(
                candidates: List<AiModelSpec>,
                input: InputStream,
                onProgress: (Float) -> Unit
            ): Result<File> {
                importStarted.countDown()
                importGate.await()
                installed = true
                return Result.success(File(root, "modnet.onnx"))
            }
        }
        val installer = installer(
            root = root,
            bar = bar,
            requests = requests,
            manager = manager,
            onImportRequested = { importRequested++ }
        )
        val composites = object : SubjectCompositeRefresher(root, { null }, scope, {}, {}) {
            override suspend fun load(graph: EditGraph): SubjectComposite? = dummyComposite()
        }
        val commits = mutableListOf<EditGraph>()
        val workflow = workflow(
            root = root,
            undo = undo,
            previewSession = previewSession,
            bar = bar,
            installer = installer,
            runner = stubRunner(root, bar, composites),
            composites = composites,
            commits = commits
        )

        workflow.generateMask(undo.currentGraph, SubjectBackgroundMode.TRANSPARENT, 0xFF00AAFF.toInt())
        val prompt = requests.single() as EditorModalRequest.AiModelInstall
        workflow.requestAdjustment(SubjectOps(blur = 45, fgTemp = 20))
        prompt.onImport()
        assertEquals(1, importRequested)
        prompt.onDismiss()

        workflow.importModel(ByteArrayInputStream(byteArrayOf(1, 2, 3)))
        assertTrue("SAF import IO should start", importStarted.await(5, TimeUnit.SECONDS))
        assertTrue("import should not commit before SAF stream completes", commits.isEmpty())
        importGate.complete(Unit)
        joinScope()

        val subject = undo.currentGraph.subject
        assertEquals(SubjectBackgroundMode.TRANSPARENT, subject.bgMode)
        assertEquals(0xFF00AAFF.toInt(), subject.bgColorArgb)
        assertEquals(45, subject.blur)
        assertEquals(20, subject.fgTemp)
        assertEquals("edits/1/subject_mask_stub_1.png", subject.maskRef)
        assertEquals(1, commits.size)
    }

    @Test
    fun shouldClearPendingState_whenLocalImportCancelledBeforeSafReturns() {
        val root = temporaryFolder.root
        val undo = EditorUndoController()
        val previewSession = previewSession(root)
        val bar = AiInferenceBarController(RecordingProgressBarHost()) {}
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
        val installer = installer(root, bar, requests, manager)
        val composites = object : SubjectCompositeRefresher(root, { null }, scope, {}, {}) {
            override suspend fun load(graph: EditGraph): SubjectComposite? = dummyComposite()
        }
        val commits = mutableListOf<EditGraph>()
        val workflow = workflow(
            root = root,
            undo = undo,
            previewSession = previewSession,
            bar = bar,
            installer = installer,
            runner = stubRunner(root, bar, composites),
            composites = composites,
            commits = commits
        )

        workflow.generateMask(undo.currentGraph, SubjectBackgroundMode.TRANSPARENT, 0xFF00AAFF.toInt())
        val prompt = requests.single() as EditorModalRequest.AiModelInstall
        workflow.requestAdjustment(SubjectOps(blur = 45, fgTemp = 20))
        prompt.onImport()
        prompt.onDismiss()
        workflow.importModelCancelled()

        workflow.requestAdjustment(SubjectOps(blur = 15))
        val retryPrompt = requests.last() as EditorModalRequest.AiModelInstall
        retryPrompt.onDownload()
        joinScope()

        val subject = undo.currentGraph.subject
        assertEquals(SubjectBackgroundMode.ORIGINAL, subject.bgMode)
        assertEquals(SubjectOps.DEFAULT_BG_COLOR_ARGB, subject.bgColorArgb)
        assertEquals(15, subject.blur)
        assertEquals(0, subject.fgTemp)
        assertEquals("edits/1/subject_mask_stub_1.png", subject.maskRef)
    }

    @Test
    fun shouldClearStaleSliderGrading_whenSliderInferenceFailsThenPresetApplies() {
        val root = temporaryFolder.root
        val undo = EditorUndoController()
        val previewSession = previewSession(root)
        val bar = AiInferenceBarController(RecordingProgressBarHost()) {}
        val installer = installer(root, bar, mutableListOf(), installedManager(root, true))
        val composites = object : SubjectCompositeRefresher(root, { null }, scope, {}, {}) {
            override suspend fun load(graph: EditGraph): SubjectComposite? = dummyComposite()
        }
        val segmenter = ModnetSubjectSegmenter(
            sessions = OrtSessionManager(DeviceMemoryTier.STANDARD),
            assets = AiAssetStore(root)
        )
        val calls = AtomicInteger(0)
        val runner = object : SubjectInferenceRunner(
            context = application,
            photoId = 1L,
            inferenceBar = bar,
            sourceProvider = { null },
            composites = composites,
            segmenter = segmenter
        ) {
            override suspend fun run(modelFile: File): Result? =
                if (calls.incrementAndGet() == 1) {
                    null
                } else {
                    Result("edits/1/subject_mask_preset.png", null)
                }
        }
        val commits = mutableListOf<EditGraph>()
        val workflow = workflow(
            root = root,
            undo = undo,
            previewSession = previewSession,
            bar = bar,
            installer = installer,
            runner = runner,
            composites = composites,
            commits = commits
        )

        workflow.requestAdjustment(SubjectOps(blur = 35, fgTemp = 15))
        joinScope()
        assertTrue("failed slider inference must not commit", commits.isEmpty())

        val preset = SubjectOps(
            blur = 10,
            fgTemp = 65,
            fgSat = 40,
            bgMode = SubjectBackgroundMode.SOLID,
            bgColorArgb = 0xFF112233.toInt()
        )
        undo.resetTo(EditGraph(subject = preset))
        workflow.ensureMaskForPreset()
        joinScope()

        val subject = undo.currentGraph.subject
        assertEquals(10, subject.blur)
        assertEquals(65, subject.fgTemp)
        assertEquals(40, subject.fgSat)
        assertEquals(SubjectBackgroundMode.SOLID, subject.bgMode)
        assertEquals(0xFF112233.toInt(), subject.bgColorArgb)
        assertEquals("edits/1/subject_mask_preset.png", subject.maskRef)
    }

    @Test
    fun shouldSupersedeOldSliderPendingAndInference_whenStartingIndependentPreset() {
        val root = temporaryFolder.root
        val undo = EditorUndoController()
        val previewSession = previewSession(root)
        val bar = AiInferenceBarController(RecordingProgressBarHost()) {}
        val installer = installer(root, bar, mutableListOf(), installedManager(root, true))
        val composites = object : SubjectCompositeRefresher(root, { null }, scope, {}, {}) {
            override suspend fun load(graph: EditGraph): SubjectComposite? = dummyComposite()
        }
        val segmenter = ModnetSubjectSegmenter(
            sessions = OrtSessionManager(DeviceMemoryTier.STANDARD),
            assets = AiAssetStore(root)
        )
        val calls = AtomicInteger(0)
        val oldStarted = CountDownLatch(1)
        val oldGate = CompletableDeferred<Unit>()
        val runner = object : SubjectInferenceRunner(
            context = application,
            photoId = 1L,
            inferenceBar = bar,
            sourceProvider = { null },
            composites = composites,
            segmenter = segmenter
        ) {
            override suspend fun run(modelFile: File): Result? {
                return if (calls.incrementAndGet() == 1) {
                    oldStarted.countDown()
                    oldGate.await()
                    Result("edits/1/subject_mask_old.png", null)
                } else {
                    Result("edits/1/subject_mask_preset.png", null)
                }
            }
        }
        val commits = mutableListOf<EditGraph>()
        val workflow = workflow(
            root = root,
            undo = undo,
            previewSession = previewSession,
            bar = bar,
            installer = installer,
            runner = runner,
            composites = composites,
            commits = commits
        )

        workflow.requestAdjustment(SubjectOps(blur = 35, fgTemp = 15))
        assertTrue("old slider inference should start", oldStarted.await(5, TimeUnit.SECONDS))

        val preset = SubjectOps(
            blur = 10,
            fgTemp = 65,
            bgMode = SubjectBackgroundMode.SOLID,
            bgColorArgb = 0xFF112233.toInt()
        )
        undo.resetTo(EditGraph(subject = preset))
        workflow.ensureMaskForPreset()
        oldGate.complete(Unit)
        joinScope()

        val subject = undo.currentGraph.subject
        assertEquals(10, subject.blur)
        assertEquals(65, subject.fgTemp)
        assertEquals(SubjectBackgroundMode.SOLID, subject.bgMode)
        assertEquals(0xFF112233.toInt(), subject.bgColorArgb)
        assertEquals("edits/1/subject_mask_preset.png", subject.maskRef)
        assertEquals("old slider must not commit over preset", 1, commits.size)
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

    private fun previewSession(root: File): EditorPreviewSession = EditorPreviewSession(
        renderer = EditorGlRenderer(),
        cacheDir = File(root, "preview-cache").apply { mkdirs() },
        photoId = 1L,
        lutStore = CubeLutStore(root),
        filesDir = root
    )

    private fun installer(
        root: File,
        bar: AiInferenceBarController,
        requests: MutableList<EditorModalRequest>,
        manager: AiModelDownloadManager,
        onImportRequested: () -> Unit = {}
    ): SubjectModelInstaller = SubjectModelInstaller(
        context = application,
        filesDir = root,
        scope = scope,
        inferenceBar = bar,
        onImportRequested = onImportRequested,
        modalRequester = { request ->
            requests += request
            true
        },
        downloads = manager
    )

    private fun workflow(
        root: File,
        undo: EditorUndoController,
        previewSession: EditorPreviewSession,
        bar: AiInferenceBarController,
        installer: SubjectModelInstaller,
        runner: SubjectInferenceRunner,
        composites: SubjectCompositeRefresher,
        commits: MutableList<EditGraph>
    ): SubjectMaskWorkflow {
        val committer = SubjectGraphCommitter(
            composites = composites,
            previewSession = previewSession,
            undoController = undo,
            onGraphCommitted = { graph, _ -> commits += graph }
        )
        return SubjectMaskWorkflow(
            context = application,
            installer = installer,
            inference = runner,
            composites = composites,
            undoController = undo,
            committer = committer,
            scope = scope
        )
    }

    private fun installedManager(root: File, installed: Boolean): AiModelDownloadManager =
        object : AiModelDownloadManager(
            modelsRootDir = File(root, AiModelCatalog.MODELS_DIR_NAME),
            http = NoopHttpSource,
            ioDispatcher = Dispatchers.Unconfined
        ) {
            override fun isInstalled(spec: AiModelSpec): Boolean = installed
        }

    private fun stubRunner(
        root: File,
        bar: AiInferenceBarController,
        composites: SubjectCompositeRefresher
    ): StubRunner = StubRunner(
        context = application,
        bar = bar,
        composites = composites,
        segmenter = ModnetSubjectSegmenter(
            sessions = OrtSessionManager(DeviceMemoryTier.STANDARD),
            assets = AiAssetStore(root)
        )
    )

    private fun dummyComposite(): SubjectComposite = SubjectComposite(
        width = 1,
        height = 1,
        alpha = floatArrayOf(0.5f),
        foreground = floatArrayOf(0f, 0f, 0f),
        background = floatArrayOf(1f, 1f, 1f)
    )

    private fun tinySource(): EditorSource {
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(80, 140, 210))
        }
        return EditorSource.BitmapSource(full = bitmap, proxy = bitmap)
    }

    private fun pumpUntil(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(5)
        }
        ShadowLooper.idleMainLooper()
        assertTrue("condition timed out", condition())
    }

    private class StubRunner(
        context: Application,
        bar: AiInferenceBarController,
        composites: SubjectCompositeRefresher,
        segmenter: ModnetSubjectSegmenter
    ) : SubjectInferenceRunner(
        context = context,
        photoId = 1L,
        inferenceBar = bar,
        sourceProvider = { null },
        composites = composites,
        segmenter = segmenter
    ) {
        private val calls = AtomicInteger(0)

        override suspend fun run(modelFile: File): Result? =
            Result("edits/1/subject_mask_stub_${calls.incrementAndGet()}.png", null)
    }

    private class ImmediateSegmenter(root: File) : ModnetSubjectSegmenter(
        sessions = OrtSessionManager(DeviceMemoryTier.STANDARD),
        assets = AiAssetStore(root)
    ) {
        override suspend fun segment(
            image: SubjectImage,
            modelFile: File
        ): Result<cn.devcxl.photosync.editor.vision.SubjectMask> = Result.success(
                cn.devcxl.photosync.editor.vision.SubjectMask(
                    4,
                    4,
                    FloatArray(16) { 0.5f }
                )
            )

        override fun saveMask(
            photoId: Long,
            mask: cn.devcxl.photosync.editor.vision.SubjectMask
        ): AiAssetRef = AiAssetRef("edits/1/subject_mask_handoff.png", "handoff")
    }

    private class GatedComposites(root: File) : SubjectCompositeRefresher(
        filesDir = root,
        sourceProvider = { null },
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        onCompositeReady = {},
        onRepaintRequested = {}
    ) {
        val started = CountDownLatch(1)
        val release = CompletableDeferred<Unit>()
        private var gateFirst = true

        override suspend fun load(graph: EditGraph): SubjectComposite? {
            if (gateFirst) {
                gateFirst = false
                started.countDown()
                release.await()
            }
            return SubjectComposite(
                width = 1,
                height = 1,
                alpha = floatArrayOf(0.5f),
                foreground = floatArrayOf(0f, 0f, 0f),
                background = floatArrayOf(1f, 1f, 1f)
            )
        }
    }

    private class RecordingProgressBarHost : AiInferenceBarController.Host {
        var barVisible = false
        var label = ""
        var progressValue = -1
        val labels = mutableListOf<String>()

        override fun setVisible(visible: Boolean) {
            barVisible = visible
        }

        override fun setLabel(label: CharSequence) {
            this.label = label.toString()
            labels += this.label
        }

        override fun setProgress(percent: Int) {
            progressValue = percent
        }
    }

    private class RecordingBarHost : AiInferenceBarController.Host {
        override fun setVisible(visible: Boolean) = Unit
        override fun setLabel(label: CharSequence) = Unit
        override fun setProgress(percent: Int) = Unit
    }
}
