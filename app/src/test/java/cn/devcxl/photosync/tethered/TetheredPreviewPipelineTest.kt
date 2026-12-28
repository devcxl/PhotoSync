package cn.devcxl.photosync.tethered

import java.io.File

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory

import kotlinx.coroutines.runBlocking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.ToneOps
import cn.devcxl.photosync.editor.vision.SkyMask
import cn.devcxl.photosync.editor.vision.SubjectMask

/**
 * Seam under test: [TetheredPreviewPipeline] — all tethered ingest preview callbacks funnel into
 * [cn.devcxl.photosync.editor.render.BackgroundPreviewRenderer.renderToDir] with the preset graph
 * and optional prepared masks, and the default binding renders a new photo through the optimized
 * 1280px background preview pipeline.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TetheredPreviewPipelineTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun shouldPassEveryArgumentToTheInjectedBackgroundRenderer() = runBlocking {
        val application = RuntimeEnvironment.getApplication()
        val filesDir = temporaryFolder.newFolder("files")
        val outDir = temporaryFolder.newFolder("out")
        val source = File(temporaryFolder.root, "source.jpg").apply { writeText("source") }
        val graph = EditGraph(tone = ToneOps(contrast = 14))
        val subjectMask = SubjectMask(1, 1, floatArrayOf(1f))
        val skyMask = SkyMask(1, 1, floatArrayOf(1f), coverageRatio = 1f)
        val produced = File(outDir, "preview.jpg").apply { createNewFile() }
        var captured: RenderCall? = null
        val pipeline = TetheredPreviewPipeline(
            context = application,
            filesDir = filesDir,
            renderPreview = { outDirArg, sourceArg, isRaw, graphArg, subjectArg, skyArg ->
                captured = RenderCall(
                    outDirArg, sourceArg, isRaw, graphArg, subjectArg, skyArg
                )
                produced
            }
        )

        val rendered = pipeline.render(
            sourcePath = source.absolutePath,
            isRaw = true,
            graph = graph,
            outDir = outDir,
            subjectMask = subjectMask,
            skyMask = skyMask
        )

        assertEquals(produced, rendered)
        assertEquals(
            RenderCall(outDir, source.absolutePath, true, graph, subjectMask, skyMask),
            captured
        )
    }

    @Test
    fun shouldRenderANewPhotoThroughTheDefaultBackgroundPreviewPipeline() = runBlocking {
        val application = RuntimeEnvironment.getApplication()
        val source = File(temporaryFolder.root, "new_photo.jpg")
        val sourceBitmap = Bitmap.createBitmap(3000, 1200, Bitmap.Config.ARGB_8888)
        sourceBitmap.eraseColor(0xFF336699.toInt())
        source.outputStream().use { stream ->
            sourceBitmap.compress(Bitmap.CompressFormat.JPEG, 90, stream)
        }
        sourceBitmap.recycle()
        val outDir = temporaryFolder.newFolder("staged")
        val pipeline = TetheredPreviewPipeline(
            context = application,
            filesDir = temporaryFolder.newFolder("files-default")
        )

        val rendered = pipeline.render(
            sourcePath = source.absolutePath,
            isRaw = false,
            graph = EditGraph(tone = ToneOps(exposure = 0.4f, contrast = 12)),
            outDir = outDir
        )

        assertNotNull("the default pipeline must stage a preview", rendered)
        assertTrue(rendered!!.isFile)
        val decoded = BitmapFactory.decodeFile(rendered.absolutePath)
        assertNotNull(decoded)
        assertEquals(1280, maxOf(decoded.width, decoded.height))
        decoded.recycle()
    }

    private data class RenderCall(
        val outDir: File,
        val sourcePath: String,
        val isRaw: Boolean,
        val graph: EditGraph,
        val subjectMask: SubjectMask?,
        val skyMask: SkyMask?
    )
}
