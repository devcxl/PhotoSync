package cn.devcxl.photosync.editor.ui

import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

import android.app.Application
import android.view.LayoutInflater

import androidx.appcompat.view.ContextThemeWrapper

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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

import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.domain.BaseLook
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.storage.LiquifyMeshStore
import cn.devcxl.photosync.editor.domain.LiquifySession
import cn.devcxl.photosync.editor.lut.CubeLutStore
import cn.devcxl.photosync.editor.render.EditorGlRenderer
import cn.devcxl.photosync.editor.render.EditorPreviewSession
import cn.devcxl.photosync.editor.ui.gesture.CanvasTransform
import cn.devcxl.photosync.editor.ui.gesture.EditorGroup
import cn.devcxl.photosync.editor.ui.gesture.EditorTool
import cn.devcxl.photosync.editor.ui.workspace.EditorWorkspaceController
import cn.devcxl.photosync.editor.ui.workspace.EditorWorkspaceHost
import cn.devcxl.photosync.editor.ui.workspace.EditorWorkspaceLayout

/**
 * Seam under test: [EditorAiToolHost]'s real cancellation wiring to the bar action bound by
 * [EditorWorkspaceController]. Verifies one cancel callback per run and stale raw-denoise run
 * callbacks not touching the newer run.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi", application = Application::class)
class EditorAiToolHostCancelChainTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var application: Application
    private lateinit var binding: ActivityEditorBinding
    private lateinit var scope: CoroutineScope
    private var rawDenoiseCancelCount = 0
    private var host: EditorAiToolHost? = null

    @Before
    fun setUp() {
        application = RuntimeEnvironment.getApplication()
    }

    @After
    fun tearDown() {
        host?.release()
        if (::scope.isInitialized) scope.cancel()
    }

    @Test
    fun shouldCancelOnceThroughBoundBarAction_andIgnoreStaleRawDenoiseCallbacks() {
        val aiTools = createHost()
        val runA = aiTools.showRawDenoiseProgress("RAW A", 10)
        assertEquals("RAW A", binding.aiInferenceLabel.text.toString())
        assertEquals(10, binding.aiInferenceProgress.progress)

        binding.aiInferenceCancel.performClick()

        assertEquals(1, rawDenoiseCancelCount)
        assertEquals(0, binding.aiInferenceProgress.progress)

        aiTools.updateRawDenoiseProgress(runA, "RAW A late", 90)
        aiTools.showRawDenoiseFailure(runA, "RAW A failed")
        aiTools.hideRawDenoiseProgress(runA)
        assertEquals("RAW A", binding.aiInferenceLabel.text.toString())
        assertEquals(0, binding.aiInferenceProgress.progress)

        val runB = aiTools.showRawDenoiseProgress("RAW B", 20)
        assertEquals("RAW B", binding.aiInferenceLabel.text.toString())
        assertEquals(20, binding.aiInferenceProgress.progress)

        aiTools.updateRawDenoiseProgress(runA, "A stale", 90)
        aiTools.showRawDenoiseFailure(runA, "A failed")
        aiTools.hideRawDenoiseProgress(runA)
        assertEquals("RAW B", binding.aiInferenceLabel.text.toString())
        assertEquals(20, binding.aiInferenceProgress.progress)
        assertTrue(aiTools.isAiRunCurrent(runB))
        assertFalse(aiTools.isAiRunCurrent(runA))

        aiTools.hideRawDenoiseProgress(runB)
        binding.aiInferenceCancel.performClick()
        assertEquals(1, rawDenoiseCancelCount)

        val runC = aiTools.showRawDenoiseProgress("RAW C", 5)
        binding.aiInferenceCancel.performClick()
        binding.aiInferenceCancel.performClick()
        assertEquals(2, rawDenoiseCancelCount)
        assertFalse(aiTools.isAiRunCurrent(runC))
    }

    @Test
    fun shouldHideBarAndIgnoreLateCallbacks_whenReleasedForDestroy() {
        val aiTools = createHost()
        val runId = aiTools.showRawDenoiseProgress("RAW A", 40)
        assertTrue(aiTools.isAiRunCurrent(runId))
        assertEquals(40, binding.aiInferenceProgress.progress)

        aiTools.release()
        aiTools.release()

        assertFalse(aiTools.isAiRunCurrent(runId))
        assertEquals(0, rawDenoiseCancelCount)
        assertEquals(0, binding.aiInferenceProgress.progress)

        aiTools.updateRawDenoiseProgress(runId, "late", 90)
        aiTools.showRawDenoiseFailure(runId, "late failure")
        aiTools.hideRawDenoiseProgress(runId)
        assertEquals(0, binding.aiInferenceProgress.progress)
        assertEquals("RAW A", binding.aiInferenceLabel.text.toString())
    }

    @Test
    fun shouldKeepNewRunWhenOldCancelCallbackIsStillRunning() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelledRunIds = CopyOnWriteArrayList<Long>()
        val aiTools = createHost { runId ->
            cancelledRunIds += runId
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        val runA = aiTools.showRawDenoiseProgress("RAW A", 10)
        val cancelThread = Thread { binding.aiInferenceCancel.performClick() }
        cancelThread.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        val startNanos = System.nanoTime()
        val runB = aiTools.showRawDenoiseProgress("RAW B", 20)
        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L

        assertTrue("new show must not wait for old cancel, took ${elapsedMs}ms", elapsedMs < 2_000L)
        assertEquals("RAW B", binding.aiInferenceLabel.text.toString())
        assertEquals(20, binding.aiInferenceProgress.progress)
        assertTrue(aiTools.isAiRunCurrent(runB))
        assertFalse(aiTools.isAiRunCurrent(runA))

        release.countDown()
        cancelThread.join(5_000)
        assertFalse(cancelThread.isAlive)
        assertEquals(listOf(runA), cancelledRunIds)
        assertTrue(aiTools.isAiRunCurrent(runB))
        assertEquals("RAW B", binding.aiInferenceLabel.text.toString())
        assertEquals(20, binding.aiInferenceProgress.progress)

        binding.aiInferenceCancel.performClick()
        assertEquals(listOf(runA, runB), cancelledRunIds)
        assertFalse(aiTools.isAiRunCurrent(runB))
    }

    private fun createHost(
        onRawDenoiseCancel: (Long) -> Unit = { _ -> rawDenoiseCancelCount++ }
    ): EditorAiToolHost {
        val context = ContextThemeWrapper(
            application,
            androidx.appcompat.R.style.Theme_AppCompat_NoActionBar
        )
        binding = ActivityEditorBinding.inflate(LayoutInflater.from(context))
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val filesDir = temporaryFolder.newFolder("files")
        val previewSession = EditorPreviewSession(
            renderer = EditorGlRenderer(),
            cacheDir = temporaryFolder.newFolder("cache"),
            photoId = 1L,
            lutStore = CubeLutStore(filesDir),
            filesDir = filesDir
        )
        val workspace = EditorWorkspaceController(binding, FakeWorkspaceHost()).also { it.bind() }
        val created = EditorAiToolHost(
            context = context,
            binding = binding,
            filesDir = filesDir,
            photoId = 1L,
            sourcePath = "photo.arw",
            isRaw = true,
            undoController = EditorUndoController(EditGraph()),
            previewSession = previewSession,
            scope = scope,
            liquifySession = LiquifySession(LiquifyMeshStore(filesDir)::read),
            analysisProvider = { null },
            onCanvasTransform = { _: CanvasTransform -> },
            onGraphChanged = {},
            onRepaintRequested = {},
            launchImport = { _: (InputStream) -> Unit, _: () -> Unit -> },
            panelProvider = { error("panel is not used by this cancellation test") },
            onPreviewGraph = {},
            workspaceController = workspace,
            onRawDenoiseCancel = onRawDenoiseCancel
        )
        host = created
        return created
    }

    private class FakeWorkspaceHost : EditorWorkspaceHost {
        override fun applyWorkspaceLayout(layout: EditorWorkspaceLayout) = Unit

        override fun onCategorySelected(group: EditorGroup, tool: EditorTool) = Unit

        override fun onToolSelected(tool: EditorTool) = Unit

        override fun onDrawerExpandedChanged(expanded: Boolean) = Unit

        override fun onUndoRequested() = Unit

        override fun onRedoRequested() = Unit

        override fun onCompareChanged(comparing: Boolean) = Unit

        override fun onBaseLookSelected(baseLook: BaseLook) = Unit

        override fun onSaveAndFinishRequested() = Unit

        override fun onExportRequested() = Unit

        override fun launchModelImport(importer: (InputStream) -> Unit) = Unit
    }
}
