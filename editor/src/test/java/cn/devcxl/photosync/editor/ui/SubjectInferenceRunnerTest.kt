package cn.devcxl.photosync.editor.ui

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.storage.AiAssetRef
import cn.devcxl.photosync.editor.storage.AiAssetStore
import cn.devcxl.photosync.editor.render.EditorSource
import cn.devcxl.photosync.editor.ui.panels.AiInferenceBarController
import cn.devcxl.photosync.editor.settings.DeviceMemoryTier
import cn.devcxl.photosync.editor.vision.ModnetInference
import cn.devcxl.photosync.editor.vision.ModnetSubjectSegmenter
import cn.devcxl.photosync.editor.vision.OrtSessionFactory
import cn.devcxl.photosync.editor.vision.OrtSessionHandle
import cn.devcxl.photosync.editor.vision.OrtSessionManager
import cn.devcxl.photosync.editor.vision.SubjectImage
import cn.devcxl.photosync.editor.vision.SubjectMask

/**
 * Seam under test: [SubjectInferenceRunner] — bar progress, label, failure and dismissal are
 * token-scoped, main-thread only, and cannot overwrite or hide another tool's shared bar.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SubjectInferenceRunnerTest {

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
    fun shouldUpdateProgressLabelAndFinishOnMain_whenCurrentRunCompletes() {
        val host = ThreadRecordingBarHost()
        val bar = AiInferenceBarController(host) {}
        val feedback = ThreadRecordingFeedback()
        val segmenter = FakeSegmenter(
            root = temporaryFolder.root,
            outcome = { Result.success(maskOf(4)) }
        )
        val runner = runner(bar, segmenter, feedback)
        val model = File(temporaryFolder.root, "modnet.onnx").apply { writeBytes(byteArrayOf(1)) }
        val job = scope.launch { runner.run(model) }

        assertTrue(segmenter.started.await(5, TimeUnit.SECONDS))
        segmenter.gate.countDown()
        pumpUntil { job.isCompleted }

        assertNotNull("current inference should finish normally", job)
        assertEquals(emptyList<String>(), feedback.messages)
        assertEquals(
            application.getString(R.string.editor_subject_inference_label),
            host.labels.first()
        )
        assertTrue(host.labels.contains(application.getString(R.string.editor_subject_refine_label)))
        assertTrue(host.progressValues.contains(35))
        assertTrue(host.progressValues.contains(75))
        assertFalse(bar.isVisible)
        assertFalse(host.barVisible)
        assertTrue(host.progressThreads.isNotEmpty())
        assertTrue(host.progressThreads.all { it === Looper.getMainLooper().thread })
        assertTrue(host.labelThreads.all { it === Looper.getMainLooper().thread })
        assertTrue(host.visibilityThreads.all { it === Looper.getMainLooper().thread })
    }

    @Test
    fun shouldNotOverwriteOrHideNewBarOwner_whenLateSuccessUpdatesArrive() {
        val host = ThreadRecordingBarHost()
        val bar = AiInferenceBarController(host) {}
        val feedback = ThreadRecordingFeedback()
        val segmenter = FakeSegmenter(
            root = temporaryFolder.root,
            outcome = { Result.success(maskOf(4)) }
        )
        val runner = runner(bar, segmenter, feedback)
        val model = File(temporaryFolder.root, "modnet.onnx").apply { writeBytes(byteArrayOf(1)) }
        val job = scope.launch { runner.run(model) }

        assertTrue(segmenter.started.await(5, TimeUnit.SECONDS))
        bar.show("B tool", initialProgress = 60)
        assertEquals("B tool", host.label)
        assertEquals(60, host.progressValue)

        segmenter.gate.countDown()
        pumpUntil { job.isCompleted }

        assertTrue("old end must not hide the new owner", bar.isVisible)
        assertEquals(60, bar.progress)
        assertEquals(60, host.progressValue)
        assertEquals("B tool", host.label)
        assertTrue(host.progressThreads.all { it === Looper.getMainLooper().thread })
        assertTrue(host.labelThreads.all { it === Looper.getMainLooper().thread })
        assertTrue(host.visibilityThreads.all { it === Looper.getMainLooper().thread })
    }

    @Test
    fun shouldNotHideOrWriteFeedbackOverNewBarOwner_whenLateFailureArrives() {
        val host = ThreadRecordingBarHost()
        val bar = AiInferenceBarController(host) {}
        val feedback = ThreadRecordingFeedback()
        val segmenter = FakeSegmenter(
            root = temporaryFolder.root,
            outcome = { Result.failure(IllegalStateException("segment failed")) }
        )
        val runner = runner(bar, segmenter, feedback)
        val model = File(temporaryFolder.root, "modnet.onnx").apply { writeBytes(byteArrayOf(1)) }
        val job = scope.launch { runner.run(model) }

        assertTrue(segmenter.started.await(5, TimeUnit.SECONDS))
        bar.show("B tool", initialProgress = 55)
        assertEquals("B tool", host.label)
        assertEquals(55, host.progressValue)

        segmenter.gate.countDown()
        pumpUntil { job.isCompleted }

        assertTrue("old failure must not hide the new owner", bar.isVisible)
        assertEquals(55, bar.progress)
        assertEquals(55, host.progressValue)
        assertEquals("B tool", host.label)
        assertTrue("stale failure feedback must be gated", feedback.messages.isEmpty())
        assertTrue(host.progressThreads.all { it === Looper.getMainLooper().thread })
        assertTrue(host.labelThreads.all { it === Looper.getMainLooper().thread })
        assertTrue(host.visibilityThreads.all { it === Looper.getMainLooper().thread })
    }

    @Test
    fun shouldShowFailureFeedbackAndDismissOwnBarOnMain_whenCurrentInferenceFails() {
        val host = ThreadRecordingBarHost()
        val bar = AiInferenceBarController(host) {}
        val feedback = ThreadRecordingFeedback()
        val segmenter = FakeSegmenter(
            root = temporaryFolder.root,
            outcome = { Result.failure(IllegalStateException("segment failed")) }
        )
        val runner = runner(bar, segmenter, feedback)
        val model = File(temporaryFolder.root, "modnet.onnx").apply { writeBytes(byteArrayOf(1)) }

        val result = runBlocking {
            val job = scope.launch { runner.run(model) }
            assertTrue(segmenter.started.await(5, TimeUnit.SECONDS))
            segmenter.gate.countDown()
            withTimeout(5_000) {
                while (!job.isCompleted) {
                    ShadowLooper.idleMainLooper()
                    Thread.sleep(5)
                }
            }
            job.join()
            null
        }

        assertNull(result)
        assertFalse(bar.isVisible)
        assertEquals(
            listOf(application.getString(R.string.editor_subject_inference_failed)),
            feedback.messages
        )
        assertTrue(feedback.threads.all { it === Looper.getMainLooper().thread })
        assertTrue(host.progressThreads.all { it === Looper.getMainLooper().thread })
        assertTrue(host.labelThreads.all { it === Looper.getMainLooper().thread })
        assertTrue(host.visibilityThreads.all { it === Looper.getMainLooper().thread })
    }

    @Test
    fun shouldSerializeBlockedOldInferenceBeforeStartingNewInference() {
        val host = ThreadRecordingBarHost()
        val bar = AiInferenceBarController(host) {}
        val feedback = ThreadRecordingFeedback()
        val segmenter = ConcurrencySegmenter(temporaryFolder.root)
        val runner = runner(bar, segmenter, feedback)
        val model = File(temporaryFolder.root, "modnet.onnx").apply { writeBytes(byteArrayOf(1)) }
        var oldResult: SubjectInferenceRunner.Result? = null
        var newResult: SubjectInferenceRunner.Result? = null
        val oldJob = scope.launch { oldResult = runner.run(model) }
        assertTrue("old inference should start", segmenter.firstStarted.await(5, TimeUnit.SECONDS))

        oldJob.cancel()
        val newJob = scope.launch { newResult = runner.run(model) }

        assertFalse(
            "new inference must wait for the old synchronous segmenter call to exit",
            segmenter.secondStarted.await(250, TimeUnit.MILLISECONDS)
        )
        assertEquals(1, segmenter.calls.get())
        assertEquals(1, segmenter.maxActive.get())

        segmenter.firstRelease.countDown()
        pumpUntil { oldJob.isCompleted && newJob.isCompleted }

        assertEquals(2, segmenter.calls.get())
        assertEquals("segmenter calls must never overlap", 1, segmenter.maxActive.get())
        assertNull("canceled old inference must not return a result", oldResult)
        assertNotNull("new inference must complete normally", newResult)
        assertEquals("edits/1/subject_mask_new.png", newResult!!.maskRef)
        assertTrue(
            "new mask must carry the new call's values",
            segmenter.lastMask!!.alpha.all { kotlin.math.abs(it - 0.75f) < 1e-3f }
        )
        assertTrue(host.progressThreads.all { it === Looper.getMainLooper().thread })
    }

    @Test
    fun shouldNotShowOrHideNewBarOwner_whenHandoffTokenIsStale() {
        val host = ThreadRecordingBarHost()
        val bar = AiInferenceBarController(host) {}
        val feedback = ThreadRecordingFeedback()
        val segmenter = FakeSegmenter(
            root = temporaryFolder.root,
            outcome = { Result.success(maskOf(4)) }
        )
        val runner = runner(bar, segmenter, feedback)
        val model = File(temporaryFolder.root, "modnet.onnx").apply { writeBytes(byteArrayOf(1)) }
        val downloadToken = bar.show("downloading", initialProgress = 20)
        bar.show("B tool", initialProgress = 60)
        var result: SubjectInferenceRunner.Result? = null
        val job = scope.launch {
            result = withContext(SubjectInferenceHandoff(downloadToken)) { runner.run(model) }
        }

        assertTrue(segmenter.started.await(5, TimeUnit.SECONDS))
        segmenter.gate.countDown()
        pumpUntil { job.isCompleted }

        assertNotNull(result)
        assertTrue("stale handoff must not hide the new owner", bar.isVisible)
        assertEquals(60, bar.progress)
        assertEquals(60, host.progressValue)
        assertEquals("B tool", host.label)
        assertFalse(host.labels.contains(application.getString(R.string.editor_subject_inference_label)))
        assertTrue(host.progressThreads.all { it === Looper.getMainLooper().thread })
        assertTrue(host.labelThreads.all { it === Looper.getMainLooper().thread })
        assertTrue(host.visibilityThreads.all { it === Looper.getMainLooper().thread })
    }

    @Test
    fun shouldReuseInheritedTokenWithoutShowing_whenHandoffTokenStillCurrent() {
        val host = ThreadRecordingBarHost()
        val bar = AiInferenceBarController(host) {}
        val feedback = ThreadRecordingFeedback()
        val segmenter = FakeSegmenter(
            root = temporaryFolder.root,
            outcome = { Result.success(maskOf(4)) }
        )
        val runner = runner(bar, segmenter, feedback)
        val model = File(temporaryFolder.root, "modnet.onnx").apply { writeBytes(byteArrayOf(1)) }
        val downloadToken = bar.show("downloading", initialProgress = 20)
        var result: SubjectInferenceRunner.Result? = null
        val job = scope.launch {
            result = withContext(SubjectInferenceHandoff(downloadToken)) { runner.run(model) }
        }

        assertTrue(segmenter.started.await(5, TimeUnit.SECONDS))
        segmenter.gate.countDown()
        pumpUntil { job.isCompleted }

        assertNotNull(result)
        assertFalse("current inference should finish and hide its bar", bar.isVisible)
        assertEquals("handoff must not call show again", 1, host.visibleTrueCount)
        assertTrue(host.labels.contains(application.getString(R.string.editor_subject_inference_label)))
        assertTrue(host.labels.contains(application.getString(R.string.editor_subject_refine_label)))
        assertTrue(host.progressValues.contains(35))
        assertTrue(host.progressValues.contains(75))
        assertTrue(host.progressThreads.all { it === Looper.getMainLooper().thread })
        assertTrue(host.labelThreads.all { it === Looper.getMainLooper().thread })
        assertTrue(host.visibilityThreads.all { it === Looper.getMainLooper().thread })
    }

    @Test
    fun shouldCancelRunnerWaitingForDirectInference_withoutRunningInferenceOrBlockingNextTask() {
        val host = ThreadRecordingBarHost()
        val bar = AiInferenceBarController(host) {}
        val feedback = ThreadRecordingFeedback()
        val model = File(temporaryFolder.root, "modnet.onnx").apply { writeBytes(byteArrayOf(1)) }
        val directStarted = CountDownLatch(1)
        val directRelease = CountDownLatch(1)
        val inferenceCalls = AtomicInteger(0)
        val inference = ModnetInference { _, _ ->
            val call = inferenceCalls.incrementAndGet()
            if (call == 1) {
                directStarted.countDown()
                directRelease.await(5, TimeUnit.SECONDS)
            }
            val size = 512 * 512
            val value = if (call == 1) 0.25f else 0.75f
            FloatArray(size) { value }
        }
        val segmenter = ModnetSubjectSegmenter(
            sessions = OrtSessionManager(
                tier = DeviceMemoryTier.LOW,
                sessionFactory = OrtSessionFactory { file, _ ->
                    object : OrtSessionHandle {
                        override val modelPath: String = file.absolutePath
                        override fun close() = Unit
                    }
                }
            ),
            assets = AiAssetStore(temporaryFolder.root),
            inference = inference
        )
        val source = tinySource()
        val composites = SubjectCompositeRefresher(
            filesDir = temporaryFolder.root,
            sourceProvider = { source },
            scope = scope,
            onCompositeReady = {},
            onRepaintRequested = {}
        )
        val runner = SubjectInferenceRunner(
            context = application,
            photoId = 1L,
            inferenceBar = bar,
            sourceProvider = { source },
            composites = composites,
            segmenter = segmenter,
            feedback = feedback
        )
        val image = SubjectImage(4, 4, IntArray(16) { 0xFF808080.toInt() })
        var directResult: Result<SubjectMask>? = null
        val directThread = Thread {
            directResult = runBlocking { segmenter.segment(image, model) }
        }.apply { start() }
        try {
            assertTrue("direct inference should hold model gate", directStarted.await(5, TimeUnit.SECONDS))

            var runnerResult: SubjectInferenceRunner.Result? = null
            var runnerCompleted = false
            val runnerJob = scope.launch {
                runnerResult = runner.run(model)
                runnerCompleted = true
            }
            assertTrue("runner should show its bar while waiting", bar.isVisible)
            Thread.sleep(100)
            assertEquals(1, inferenceCalls.get())

            runnerJob.cancel()
            pumpUntil { runnerJob.isCompleted }

            assertTrue(runnerJob.isCancelled)
            assertFalse("canceled waiting runner must not run inference", runnerCompleted)
            assertNull(runnerResult)
            assertEquals("canceled runner must not enter model inference", 1, inferenceCalls.get())

            directRelease.countDown()
            directThread.join(5_000)
            assertFalse("direct call should finish", directThread.isAlive)
            val directMask = directResult ?: error("direct result missing")
            assertTrue(directMask.isSuccess)
            assertTrue(directMask.getOrThrow().alpha.all { kotlin.math.abs(it - 0.25f) < 1e-4f })

            var nextResult: SubjectInferenceRunner.Result? = null
            val nextJob = scope.launch { nextResult = runner.run(model) }
            pumpUntil { nextJob.isCompleted }

            assertNotNull("next task should complete normally", nextResult)
            assertEquals("next task should execute one new inference", 2, inferenceCalls.get())
            assertFalse(bar.isVisible)
            assertTrue(host.progressThreads.all { it === Looper.getMainLooper().thread })
        } finally {
            directRelease.countDown()
            directThread.join(2_000)
        }
    }

    private fun runner(
        bar: AiInferenceBarController,
        segmenter: ModnetSubjectSegmenter,
        feedback: EditorFeedback
    ): SubjectInferenceRunner {
        val source = tinySource()
        val composites = SubjectCompositeRefresher(
            filesDir = temporaryFolder.root,
            sourceProvider = { source },
            scope = scope,
            onCompositeReady = {},
            onRepaintRequested = {}
        )
        return SubjectInferenceRunner(
            context = application,
            photoId = 1L,
            inferenceBar = bar,
            sourceProvider = { source },
            composites = composites,
            segmenter = segmenter,
            feedback = feedback
        )
    }

    private fun tinySource(): EditorSource {
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(80, 140, 210))
        }
        return EditorSource.BitmapSource(full = bitmap, proxy = bitmap)
    }

    private fun maskOf(size: Int): SubjectMask =
        SubjectMask(size, size, FloatArray(size * size) { 0.5f })

    private fun pumpUntil(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(5)
        }
        ShadowLooper.idleMainLooper()
        assertTrue("condition timed out", condition())
    }

    private class FakeSegmenter(
        root: File,
        private val outcome: () -> Result<SubjectMask>
    ) : ModnetSubjectSegmenter(
        sessions = OrtSessionManager(DeviceMemoryTier.STANDARD),
        assets = AiAssetStore(root)
    ) {
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)

        override suspend fun segment(
            image: cn.devcxl.photosync.editor.vision.SubjectImage,
            modelFile: File
        ): Result<SubjectMask> {
            started.countDown()
            gate.await(5, TimeUnit.SECONDS)
            return outcome()
        }

        override fun saveMask(photoId: Long, mask: SubjectMask): AiAssetRef =
            AiAssetRef("edits/$photoId/subject_mask_test.png", "test")
    }

    private class ConcurrencySegmenter(root: File) : ModnetSubjectSegmenter(
        sessions = OrtSessionManager(DeviceMemoryTier.STANDARD),
        assets = AiAssetStore(root)
    ) {
        val calls = AtomicInteger(0)
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val firstStarted = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val firstRelease = CountDownLatch(1)

        @Volatile
        var lastMask: SubjectMask? = null

        override suspend fun segment(
            image: cn.devcxl.photosync.editor.vision.SubjectImage,
            modelFile: File
        ): Result<SubjectMask> {
            val call = calls.incrementAndGet()
            val now = active.incrementAndGet()
            maxActive.accumulateAndGet(now) { a, b -> maxOf(a, b) }
            try {
                if (call == 1) {
                    firstStarted.countDown()
                    firstRelease.await(5, TimeUnit.SECONDS)
                } else {
                    secondStarted.countDown()
                }
                val alpha = if (call == 1) 0.25f else 0.75f
                return Result.success(SubjectMask(4, 4, FloatArray(16) { alpha })).also {
                    lastMask = it.getOrThrow()
                }
            } finally {
                active.decrementAndGet()
            }
        }

        override fun saveMask(photoId: Long, mask: SubjectMask): AiAssetRef =
            AiAssetRef(
                "edits/$photoId/subject_mask_${if (mask.alpha[0] > 0.5f) "new" else "old"}.png",
                "test"
            )
    }

    private class ThreadRecordingBarHost : AiInferenceBarController.Host {
        var barVisible = false
        var visibleTrueCount = 0
        var label = ""
        var progressValue = -1
        val labels = mutableListOf<String>()
        val progressValues = mutableListOf<Int>()
        val progressThreads = mutableListOf<Thread>()
        val labelThreads = mutableListOf<Thread>()
        val visibilityThreads = mutableListOf<Thread>()

        override fun setVisible(visible: Boolean) {
            barVisible = visible
            if (visible) visibleTrueCount++
            visibilityThreads += Thread.currentThread()
        }

        override fun setLabel(label: CharSequence) {
            this.label = label.toString()
            labels += this.label
            labelThreads += Thread.currentThread()
        }

        override fun setProgress(percent: Int) {
            progressValue = percent
            progressValues += percent
            progressThreads += Thread.currentThread()
        }
    }

    private class ThreadRecordingFeedback : EditorFeedback {
        val messages = mutableListOf<String>()
        val threads = mutableListOf<Thread>()

        override fun show(messageRes: Int) {
            messages += RuntimeEnvironment.getApplication().getString(messageRes)
            threads += Thread.currentThread()
        }

        override fun show(message: CharSequence) {
            messages += message.toString()
            threads += Thread.currentThread()
        }
    }
}
