package cn.devcxl.photosync.editor.ui

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast

import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditParameterKey
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.ProceduralSkyPreset
import cn.devcxl.photosync.editor.domain.SkyAssetType
import cn.devcxl.photosync.editor.domain.SkyCustomAssetStore
import cn.devcxl.photosync.editor.domain.SkyOps
import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.lut.CubeLutStore
import cn.devcxl.photosync.editor.render.EditorGlRenderer
import cn.devcxl.photosync.editor.render.EditorPreviewSession
import cn.devcxl.photosync.editor.render.EditorSource
import cn.devcxl.photosync.editor.ui.panels.AiInferenceBarController
import cn.devcxl.photosync.editor.vision.SkyMask
import cn.devcxl.photosync.editor.vision.SkySegmentation
import cn.devcxl.photosync.editor.vision.SkySegmenter
import cn.devcxl.photosync.editor.vision.SubjectImage

/**
 * Seam under test: [EditorSkyController] — a `< 3 %` segmentation restores the neutral sky instead
 * of keeping a half-built group, and deleting an imported asset clears the graph that referenced it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EditorSkyControllerTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var application: Application
    private lateinit var scope: CoroutineScope
    private lateinit var session: EditorPreviewSession
    private lateinit var feedback: RecordingFeedback

    @Before
    fun setUp() {
        application = RuntimeEnvironment.getApplication()
        feedback = RecordingFeedback()
        ShadowToast.reset()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        session = EditorPreviewSession(
            renderer = EditorGlRenderer(),
            cacheDir = temporaryFolder.newFolder("cache"),
            photoId = 1L,
            lutStore = CubeLutStore(temporaryFolder.root),
            filesDir = temporaryFolder.root
        )
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun shouldRestoreTheNeutralSky_whenSegmentationFindsLessThanThreePercent() {
        val undo = EditorUndoController(
            EditGraph(
                sky = SkyOps(
                    assetType = SkyAssetType.PROCEDURAL,
                    assetIdOrRelPath = ProceduralSkyPreset.CLEAR_BLUE.wireId
                )
            )
        )
        val controller = controller(
            undo = undo,
            segmenter = FixedSkySegmenter(maskOf(0.01f)),
            sourceProvider = { tinySource() }
        )

        val applied = runBlocking { controller.applySkyWhenMaskAvailable(proceduralSky()) }

        assertFalse(applied)
        assertEquals(SkyOps(), undo.currentGraph.sky)
        assertEquals(
            listOf(application.getString(R.string.editor_sky_no_sky_hint)),
            feedback.messages
        )
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test
    fun shouldReportDeleteFailureThroughFeedbackWithoutDialogOrToast_whenAssetDoesNotExist() {
        val controller = controller(undo = EditorUndoController(), segmenter = FixedSkySegmenter(maskOf(0.0f)))

        controller.requestDeleteCustom("not-a-sha")

        assertNull("sky deletion confirmation moved inline; no dialog may open", ShadowDialog.getLatestDialog())
        assertEquals(
            listOf(application.getString(R.string.editor_sky_import_failed)),
            feedback.messages
        )
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test
    fun shouldDeleteTheImportedAssetAndClearTheGraphInline_whenDeletingACustomSky() {
        val store = SkyCustomAssetStore(temporaryFolder.root)
        val asset = checkNotNull(store.importJpeg(jpegOf(64, 64), 64, 64))
        val undo = EditorUndoController(
            EditGraph(
                sky = SkyOps(
                    assetType = SkyAssetType.CUSTOM,
                    assetIdOrRelPath = asset.relativePath,
                    assetSha256 = asset.sha256
                )
            )
        )
        val controller = controller(undo = undo, segmenter = FixedSkySegmenter(maskOf(0.0f)))

        controller.requestDeleteCustom(asset.sha256)

        assertNull("inline sky deletion must not open an AlertDialog", ShadowDialog.getLatestDialog())
        assertFalse(store.contains(asset.sha256))
        assertEquals(SkyOps(), undo.currentGraph.sky)
    }

    @Test
    fun shouldDiscardLateSegmentationResult_whenDeletingCustomSkyMidSegmentation() {
        val store = SkyCustomAssetStore(temporaryFolder.root)
        val asset = checkNotNull(store.importJpeg(jpegOf(64, 64), 64, 64))
        val customSky = SkyOps(
            assetType = SkyAssetType.CUSTOM,
            assetIdOrRelPath = asset.relativePath,
            assetSha256 = asset.sha256
        )
        val undo = EditorUndoController(EditGraph(sky = customSky))
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val committed = mutableListOf<EditGraph>()
        var uiRefreshes = 0
        val controller = controller(
            undo = undo,
            segmenter = GatedSkySegmenter(maskOf(0.5f), started, release),
            sourceProvider = { tinySource() },
            onGraphCommitted = { graph, _ -> committed += graph },
            onUiRefresh = { uiRefreshes++ }
        )

        controller.select(customSky)
        assertTrue("segmentation should start", started.await(5, TimeUnit.SECONDS))
        controller.requestDeleteCustom(asset.sha256)

        assertFalse(store.contains(asset.sha256))
        assertEquals(SkyOps(), undo.currentGraph.sky)
        assertEquals(1, committed.size)
        assertEquals(1, uiRefreshes)

        release.countDown()
        joinScope()

        assertFalse("deleted asset must not be recreated", store.contains(asset.sha256))
        assertEquals("late result must not restore the deleted sky", SkyOps(), undo.currentGraph.sky)
        assertEquals("late result must not add a graph commit", 1, committed.size)
        assertEquals("late result must not refresh UI state", 1, uiRefreshes)
        assertTrue("late result must not show stale feedback", feedback.messages.isEmpty())

        // A fresh selection after the deletion still segments and commits normally.
        controller.select(proceduralSky())
        joinScope()
        assertEquals(SkyAssetType.PROCEDURAL, undo.currentGraph.sky.assetType)
        assertEquals(2, committed.size)
    }

    @Test
    fun shouldKeepNewSkySegmentationRunning_whenDeletingDifferentCustomSky() {
        val store = SkyCustomAssetStore(temporaryFolder.root)
        val assetA = checkNotNull(store.importJpeg(jpegOf(64, 64), 64, 64))
        val assetB = checkNotNull(store.importJpeg(jpegOf(80, 64), 80, 64))
        val undo = EditorUndoController(
            EditGraph(
                sky = SkyOps(
                    assetType = SkyAssetType.CUSTOM,
                    assetIdOrRelPath = assetA.relativePath,
                    assetSha256 = assetA.sha256
                )
            )
        )
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val committed = mutableListOf<EditGraph>()
        val controller = controller(
            undo = undo,
            segmenter = GatedSkySegmenter(maskOf(0.6f), started, release),
            sourceProvider = { tinySource() },
            onGraphCommitted = { graph, _ -> committed += graph }
        )

        controller.select(
            SkyOps(
                assetType = SkyAssetType.CUSTOM,
                assetIdOrRelPath = assetB.relativePath,
                assetSha256 = assetB.sha256
            )
        )
        assertTrue("new sky segmentation should start", started.await(5, TimeUnit.SECONDS))
        controller.requestDeleteCustom(assetA.sha256)

        assertFalse(store.contains(assetA.sha256))
        assertTrue(store.contains(assetB.sha256))
        assertEquals(SkyOps(), undo.currentGraph.sky)

        release.countDown()
        joinScope()

        assertEquals(SkyAssetType.CUSTOM, undo.currentGraph.sky.assetType)
        assertEquals(assetB.sha256, undo.currentGraph.sky.assetSha256)
        assertTrue(undo.currentGraph.sky.maskRef.isNotBlank())
        assertEquals(2, committed.size)
    }

    private fun controller(
        undo: EditorUndoController,
        segmenter: SkySegmenter,
        sourceProvider: () -> EditorSource? = { null },
        onGraphCommitted: (EditGraph, EditParameterKey) -> Unit = { _, _ -> },
        onUiRefresh: () -> Unit = {}
    ): EditorSkyController = EditorSkyController(
        context = application,
        filesDir = temporaryFolder.root,
        photoId = 1L,
        undoController = undo,
        previewSession = session,
        inferenceBar = AiInferenceBarController(
            host = object : AiInferenceBarController.Host {
                override fun setVisible(visible: Boolean) = Unit
                override fun setLabel(label: CharSequence) = Unit
                override fun setProgress(percent: Int) = Unit
            },
            onCancelRequested = {}
        ),
        scope = scope,
        onGraphEdited = { _, _ -> },
        onGraphCommitted = onGraphCommitted,
        onUiRefresh = onUiRefresh,
        feedback = feedback,
        segmenter = segmenter,
        sourceProvider = sourceProvider
    )

    private fun joinScope() {
        runBlocking {
            withTimeout(5_000) {
                scope.coroutineContext.job.children.toList().forEach { it.join() }
            }
        }
    }

    private fun proceduralSky(): SkyOps = SkyOps(
        assetType = SkyAssetType.PROCEDURAL,
        assetIdOrRelPath = ProceduralSkyPreset.CLEAR_BLUE.wireId
    )

    private fun tinySource(): EditorSource {
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(80, 140, 210))
        }
        return EditorSource.BitmapSource(full = bitmap, proxy = bitmap)
    }

    private fun maskOf(skyFraction: Float): SkyMask {
        val width = 8
        val height = 8
        val skyRows = (height * skyFraction).toInt()
        val probability = FloatArray(width * height) { index ->
            if (index / width < skyRows) 1.0f else 0.0f
        }
        return SkyMask(width, height, probability, SkyMask.coverageOf(probability))
    }

    /** Minimal JPEG: SOI, one SOF0 carrying [width] x [height], EOI. */
    private fun jpegOf(width: Int, height: Int): ByteArray = byteArrayOf(
        0xFF.toByte(), 0xD8.toByte(),
        0xFF.toByte(), 0xC0.toByte(),
        0x00, 0x11,
        0x08,
        (height ushr 8).toByte(), height.toByte(),
        (width ushr 8).toByte(), width.toByte(),
        0x03, 0x01, 0x11, 0x00, 0x02, 0x11, 0x01, 0x03, 0x11, 0x01,
        0xFF.toByte(), 0xD9.toByte()
    )

    private class RecordingFeedback : EditorFeedback {
        val messages = mutableListOf<String>()

        override fun show(messageRes: Int) {
            messages += RuntimeEnvironment.getApplication().getString(messageRes)
        }

        override fun show(message: CharSequence) {
            messages += message.toString()
        }
    }

    private class FixedSkySegmenter(private val mask: SkyMask) : SkySegmenter {
        override fun segment(image: SubjectImage): Result<SkySegmentation> =
            Result.success(SkySegmentation(mask, mask.coverageRatio >= SkyMask.MIN_USABLE_COVERAGE))
    }

    private class GatedSkySegmenter(
        private val mask: SkyMask,
        private val started: CountDownLatch,
        private val release: CountDownLatch
    ) : SkySegmenter {
        override fun segment(image: SubjectImage): Result<SkySegmentation> {
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            return Result.success(
                SkySegmentation(mask, mask.coverageRatio >= SkyMask.MIN_USABLE_COVERAGE)
            )
        }
    }
}
