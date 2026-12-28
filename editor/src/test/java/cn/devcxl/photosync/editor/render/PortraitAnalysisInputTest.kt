package cn.devcxl.photosync.editor.render

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

import android.app.Application
import android.content.Context
import android.graphics.Bitmap

import kotlinx.coroutines.runBlocking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
import cn.devcxl.photosync.editor.domain.PortraitOps
import cn.devcxl.photosync.editor.domain.SkinOps
import cn.devcxl.photosync.wrapper.LinearRawBuffer

/**
 * Seam under test: [PortraitAnalysisInputDecoder] — the independent 512px portrait analysis input.
 *
 * JPEGs must be sampled directly down to the 512px cap, RAW inputs must prefer a usable embedded
 * thumbnail and fall back to a 512px linear decode when it is missing or too small, and neither
 * path may keep a resident bitmap. The preview analysis key must also carry the bumped profile
 * fingerprint so masks computed from the old input path are never reused.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PortraitAnalysisInputTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun shouldRequestJpegDecodeAt512Cap_whenDecodingAnalysisInput() {
        var requestedCap = -1
        val decoder = PortraitAnalysisInputDecoder(
            decodeJpeg = { _, cap ->
                requestedCap = cap
                Bitmap.createBitmap(1024, 512, Bitmap.Config.ARGB_8888)
            },
            decodeRawThumbnail = { _, _ -> error("JPEG input must not hit the RAW path") },
            decodeRawLinear = { _, _ -> error("JPEG input must not hit the RAW path") }
        )

        val decoded = decoder.decode("/photos/photo.jpg", isRaw = false)

        assertNotNull(decoded)
        assertEquals(PortraitAnalysisInput.MAX_EDGE_PX, requestedCap)
        assertEquals(512, maxOf(decoded!!.width, decoded.height))
        decoded.recycle()
    }

    @Test
    fun shouldDownsampleLargeJpegAtThe512Cap() {
        val file = File(temporaryFolder.root, "large.jpg")
        val source = Bitmap.createBitmap(3000, 1200, Bitmap.Config.ARGB_8888)
        file.outputStream().use { stream ->
            assertTrue(source.compress(Bitmap.CompressFormat.JPEG, 90, stream))
        }
        source.recycle()

        val decoded = PortraitAnalysisInput.decode(file.absolutePath, isRaw = false)

        assertNotNull(decoded)
        assertEquals(512, maxOf(decoded!!.width, decoded.height))
        decoded.recycle()
    }

    @Test
    fun shouldPreferTheEmbeddedRawThumbnail_whenItIsLargeEnough() {
        val thumbnail = Bitmap.createBitmap(512, 384, Bitmap.Config.ARGB_8888)
        val decoder = PortraitAnalysisInputDecoder(
            decodeRawThumbnail = { _, cap ->
                assertEquals(PortraitAnalysisInput.MAX_EDGE_PX, cap)
                thumbnail
            },
            decodeRawLinear = { _, _ -> error("a usable thumbnail must avoid the linear decode") }
        )

        val decoded = decoder.decode("/photos/photo.dng", isRaw = true)

        assertSame(thumbnail, decoded)
        assertFalse(thumbnail.isRecycled)
        decoded?.recycle()
    }

    @Test
    fun shouldScaleDownAnOversizedEmbeddedRawThumbnail() {
        val thumbnail = Bitmap.createBitmap(1024, 768, Bitmap.Config.ARGB_8888)
        val decoder = PortraitAnalysisInputDecoder(
            decodeRawThumbnail = { _, _ -> thumbnail },
            decodeRawLinear = { _, _ -> error("a usable thumbnail must avoid the linear decode") }
        )

        val decoded = decoder.decode("/photos/photo.dng", isRaw = true)

        assertNotNull(decoded)
        assertEquals(512, maxOf(decoded!!.width, decoded.height))
        assertNotEquals(thumbnail, decoded)
        assertTrue("the oversized thumbnail is replaced and recycled", thumbnail.isRecycled)
        decoded.recycle()
    }

    @Test
    fun shouldFallBackToLinearRaw_whenTheEmbeddedThumbnailIsTooSmall() {
        val thumbnail = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888)
        val linear = smallLinearRaw()
        var linearCap = -1
        val rendered = Bitmap.createBitmap(512, 384, Bitmap.Config.ARGB_8888)
        val decoder = PortraitAnalysisInputDecoder(
            decodeRawThumbnail = { _, _ -> thumbnail },
            decodeRawLinear = { _, cap ->
                linearCap = cap
                linear
            },
            renderRawLinear = { source, cap ->
                assertSame(linear, source)
                assertEquals(PortraitAnalysisInput.MAX_EDGE_PX, cap)
                rendered
            }
        )

        val decoded = decoder.decode("/photos/photo.dng", isRaw = true)

        assertSame(rendered, decoded)
        assertEquals(PortraitAnalysisInput.MAX_EDGE_PX, linearCap)
        assertTrue("the rejected thumbnail is recycled", thumbnail.isRecycled)
        decoded?.recycle()
    }

    @Test
    fun shouldFallBackToLinearRaw_whenTheEmbeddedThumbnailIsMissing() {
        val linear = smallLinearRaw()
        val rendered = Bitmap.createBitmap(512, 384, Bitmap.Config.ARGB_8888)
        var linearCalls = 0
        val decoder = PortraitAnalysisInputDecoder(
            decodeRawThumbnail = { _, _ -> null },
            decodeRawLinear = { _, _ ->
                linearCalls++
                linear
            },
            renderRawLinear = { _, _ -> rendered }
        )

        val decoded = decoder.decode("/photos/photo.dng", isRaw = true)

        assertSame(rendered, decoded)
        assertEquals(1, linearCalls)
        decoded?.recycle()
    }

    @Test
    fun shouldReturnNull_whenRawThumbnailAndLinearDecodeBothFail() {
        val decoder = PortraitAnalysisInputDecoder(
            decodeRawThumbnail = { _, _ -> null },
            decodeRawLinear = { _, _ -> null }
        )

        assertNull(decoder.decode("/photos/photo.dng", isRaw = true))
    }

    @Test
    fun shouldDecodeAFreshThrowAwayBitmap_whenTheSameInputIsRequestedTwice() {
        var calls = 0
        val decoder = PortraitAnalysisInputDecoder(
            decodeJpeg = { _, _ ->
                calls++
                Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
            }
        )

        val first = checkNotNull(decoder.decode("/photos/photo.jpg", isRaw = false))
        val second = checkNotNull(decoder.decode("/photos/photo.jpg", isRaw = false))

        assertEquals("analysis input is not a resident cache entry", 2, calls)
        assertNotEquals(first, second)
        first.recycle()
        second.recycle()
    }

    @Test
    fun shouldCarryTheBumpedAnalysisProfileAnd512Cap_inThePreviewCacheKey() {
        val photo = File(temporaryFolder.root, "photo.jpg").apply { writeBytes(ByteArray(64)) }
        val model = File(temporaryFolder.root, "absent-model.tflite")
        val context: Context = RuntimeEnvironment.getApplication()

        val key = BakePortraitSupport.previewAnalysisKey(
            context = context,
            sourcePath = photo.absolutePath,
            isRaw = false,
            modelFile = model
        )

        assertNotNull(key)
        assertEquals(
            PortraitAnalysisInput.MAX_EDGE_PX,
            checkNotNull(key).environment.analysisMaxEdgePx
        )
        assertEquals(
            "portrait-preview-analysis-v2",
            key.environment.pipelineProfile
        )
        assertNotEquals("portrait-preview-analysis-v1", key.environment.pipelineProfile)
    }

    @Test
    fun shouldDegradeToMasklessPortrait_whenTheAnalysisInputFailed() = runBlocking {
        val photo = File(temporaryFolder.root, "portrait.jpg").apply { writeBytes(ByteArray(64)) }
        val context: Context = RuntimeEnvironment.getApplication()
        val graph = EditGraph(portrait = PortraitOps(skin = SkinOps(smooth = 50)))

        val resolved = BakePortraitSupport.resolvePreview(
            context = context,
            filesDir = temporaryFolder.root,
            sourcePath = photo.absolutePath,
            isRaw = false,
            graph = graph,
            liquifyMesh = null,
            analysisInput = PortraitAnalysisBitmap(null)
        )

        assertNull("a failed analysis must yield the mask-less fallback", resolved.skinMask)
        assertNull(resolved.warpField)
    }

    @Test
    fun shouldRecycleTheAnalysisInput_whenThePortraitGraphIsIdentity() = runBlocking {
        val photo = File(temporaryFolder.root, "identity.jpg").apply { writeBytes(ByteArray(64)) }
        val context: Context = RuntimeEnvironment.getApplication()
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)

        BakePortraitSupport.resolvePreview(
            context = context,
            filesDir = temporaryFolder.root,
            sourcePath = photo.absolutePath,
            isRaw = false,
            graph = EditGraph(),
            liquifyMesh = null,
            analysisInput = PortraitAnalysisBitmap(bitmap)
        )

        assertTrue("an unused prefetched input must not stay resident", bitmap.isRecycled)
    }

    private fun smallLinearRaw(): LinearRawBuffer = LinearRawBuffer(
        width = 2,
        height = 2,
        autoBrightGain = 1f,
        effectiveIso = 100f,
        rgba16fBuffer = ByteBuffer.allocateDirect(2 * 2 * 8).order(ByteOrder.nativeOrder())
    )
}
