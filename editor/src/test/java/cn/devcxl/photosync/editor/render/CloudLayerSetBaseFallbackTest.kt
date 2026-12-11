package cn.devcxl.photosync.editor.render

import java.io.ByteArrayOutputStream
import java.io.File

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color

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
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

import cn.devcxl.photosync.editor.cloud.CloudGeometryDigest
import cn.devcxl.photosync.editor.domain.AiAssetKind
import cn.devcxl.photosync.editor.domain.AiAssetStore
import cn.devcxl.photosync.editor.domain.CloudEditLayerRef
import cn.devcxl.photosync.editor.domain.CropRect
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.GeometryOps
import cn.devcxl.photosync.editor.domain.LayerRole
import cn.devcxl.photosync.editor.domain.SubjectOps
import cn.devcxl.photosync.editor.ui.widgets.CloudLayerProblem
import cn.devcxl.photosync.editor.ui.cloudLayerProblem
import cn.devcxl.photosync.editor.vision.SubjectMask
import cn.devcxl.photosync.editor.vision.SubjectMaskCodec

/**
 * Seam under test: the legacy whole-image base when the explicit role set cannot be composed.
 *
 * A photo edited before the split can hold a valid base under roles that are now unusable (their
 * fixed mask was regenerated or lost). Dropping the whole set would silently revert the photo to its
 * original film, so the base must survive with **its own** blend mask and opacity, and the panel must
 * say so. These are before/after comparisons: the expected pixel is computed from the original frame
 * and the base colour, never from a re-render of the same pipeline.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CloudLayerSetBaseFallbackTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var filesDir: File
    private lateinit var assets: AiAssetStore
    private lateinit var blender: CloudLayerBlender

    @Before
    fun setUp() {
        filesDir = tempFolder.newFolder("files")
        assets = AiAssetStore(filesDir)
        blender = CloudLayerBlender(assets)
    }

    // --- base survives a refused role set -------------------------------------------------------

    @Test
    fun shouldApplyTheBasesOwnBlendMaskAndOpacity_whenTheFixedMaskIsMissing() {
        // Half-coverage base mask everywhere, plus 50% opacity: a whole-image paste would give the
        // solid colour instead of this doubled attenuation.
        val base = writeBase(SOLID_BLUE, opacity = 50, blendCoverage = 0.5f)
        val graph = EditGraph(
            subject = SubjectOps(maskRef = ""),
            cloudLayers = listOf(
                base,
                writeRoleLayer(LayerRole.SUBJECT, SOLID_GREEN, FIXED_MASK),
                writeRoleLayer(LayerRole.BACKGROUND, SOLID_RED, FIXED_MASK)
            )
        )

        val result = CloudLayerSetResolver(assets).resolve(graph, WIDTH, HEIGHT)

        assertEquals(CloudLayerSetStatus.BASE_ONLY, result.status)
        assertFalse("a base-only result is not a composed role set", result.isComposed)
        val pixels = checkNotNull(result.pixels) { "the healthy base must produce pixels" }

        val frame = BASE_FRAME.copyOf()
        blender.blendPrepared(frame, WIDTH, HEIGHT, pixels)

        val original = BASE_FRAME[0]
        val expectedRed = (Color.red(original) * 0.75f + Color.red(SOLID_BLUE) * 0.25f + 0.5f).toInt()
        assertEquals("base coverage 0.5 x opacity 0.5 must both apply", expectedRed, Color.red(frame[0]))
    }

    @Test
    fun shouldKeepTheBaseAndNameIt_whenTheRolesAreBoundToAChangedMask() {
        val base = writeBase(SOLID_BLUE)
        val graph = EditGraph(
            subject = SubjectOps(maskRef = writeMask(floatArrayOf(1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f))),
            cloudLayers = listOf(
                base,
                writeRoleLayer(LayerRole.SUBJECT, SOLID_GREEN, OLD_MASK),
                writeRoleLayer(LayerRole.BACKGROUND, SOLID_RED, OLD_MASK)
            )
        )

        val result = CloudLayerSetResolver(assets).resolve(graph, WIDTH, HEIGHT)
        assertEquals(CloudLayerSetStatus.BASE_ONLY, result.status)
        assertNotNull(result.pixels)

        val inspection = CloudLayerSetResolver(assets).inspectDetailed(graph)
        assertEquals(CloudLayerSetStatus.MASK_CHANGED, inspection.status)
        assertEquals(
            "both roles must be named, not hidden behind the base",
            setOf(LayerRole.SUBJECT, LayerRole.BACKGROUND),
            inspection.problems.keys
        )
        assertTrue("the base is healthy, so it is not a problem entry", inspection.baseRetained)
        assertEquals(
            CloudLayerProblem.BASE_KEPT_MASK_CHANGED,
            cloudLayerProblem(inspection)
        )
    }

    @Test
    fun shouldKeepTheBaseAndNameIt_whenTheFramingNeedsASourceAspectThatIsMissing() {
        // The roles are healthy but their mask cannot be placed on the cropped frame; the base is the
        // only thing left that keeps the photo from reverting to the original.
        val maskRef = writeMask(floatArrayOf(1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f))
        val cropGeometry = GeometryOps(crop = CropRect(0.2f, 0.1f, 0.9f, 0.8f))
        val cropDigest = CloudGeometryDigest.digest(cropGeometry)
        val base = writeBase(SOLID_BLUE).copy(geometryDigest = cropDigest)
        val graph = EditGraph(
            subject = SubjectOps(maskRef = maskRef),
            geometry = cropGeometry,
            cloudLayers = listOf(
                base,
                writeRoleLayer(LayerRole.SUBJECT, SOLID_GREEN, maskRef)
                    .copy(geometryDigest = cropDigest),
                writeRoleLayer(LayerRole.BACKGROUND, SOLID_RED, maskRef)
                    .copy(geometryDigest = cropDigest)
            )
        )

        val result = CloudLayerSetResolver(assets).resolve(graph, WIDTH, HEIGHT)

        assertEquals(CloudLayerSetStatus.BASE_ONLY, result.status)
        val frame = BASE_FRAME.copyOf()
        blender.blendPrepared(frame, WIDTH, HEIGHT, checkNotNull(result.pixels))
        assertEquals(SOLID_BLUE, frame[0])

        val inspection = CloudLayerSetResolver(assets).inspectDetailed(graph)
        assertEquals(CloudLayerSetStatus.SOURCE_ASPECT_MISSING, inspection.status)
        assertEquals(
            "both roles must be named, not hidden behind the base",
            setOf(LayerRole.SUBJECT, LayerRole.BACKGROUND),
            inspection.problems.keys
        )
        assertTrue("the base is healthy, so it is retained", inspection.baseRetained)
        assertEquals(
            CloudLayerProblem.BASE_KEPT_SOURCE_ASPECT_MISSING,
            cloudLayerProblem(inspection)
        )
    }

    @Test
    fun shouldKeepTheBaseAndNameIt_whenARoleAssetIsDamaged() {
        val maskRef = writeMask(floatArrayOf(1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f))
        val base = writeBase(SOLID_BLUE)
        val background = writeRoleLayer(LayerRole.BACKGROUND, SOLID_RED, maskRef)
        File(filesDir, background.imageRelPath).writeBytes(byteArrayOf(1, 2, 3))
        val graph = EditGraph(
            subject = SubjectOps(maskRef = maskRef),
            cloudLayers = listOf(base, background)
        )

        val result = CloudLayerSetResolver(assets).resolve(graph, WIDTH, HEIGHT)
        assertEquals(CloudLayerSetStatus.COMPOSED, result.status)
        val frame = BASE_FRAME.copyOf()
        blender.blendPrepared(frame, WIDTH, HEIGHT, checkNotNull(result.pixels))
        frame.indices.forEach { index ->
            assertEquals("the damaged role is skipped, so the base owns the frame", SOLID_BLUE, frame[index])
        }

        val inspection = CloudLayerSetResolver(assets).inspectDetailed(graph)
        assertEquals(CloudLayerSetStatus.ASSET_INVALID, inspection.status)
        assertEquals(setOf(LayerRole.BACKGROUND), inspection.problems.keys)
        assertTrue(
            "the base renders under the damaged role, so it must be advertised as retained",
            inspection.baseRetained
        )
        assertEquals(CloudLayerProblem.BACKGROUND_DEGRADED, cloudLayerProblem(inspection))
    }

    @Test
    fun shouldKeepTheBaseAndNameIt_whenNoFixedMaskIsReadable() {
        val graph = EditGraph(
            subject = SubjectOps(maskRef = ""),
            cloudLayers = listOf(
                writeBase(SOLID_BLUE),
                writeRoleLayer(LayerRole.BACKGROUND, SOLID_RED, FIXED_MASK)
            )
        )

        val inspection = CloudLayerSetResolver(assets).inspectDetailed(graph)

        assertEquals(CloudLayerSetStatus.NO_FIXED_MASK, inspection.status)
        assertEquals(setOf(LayerRole.BACKGROUND), inspection.problems.keys)
        assertTrue(inspection.baseRetained)
        assertEquals(
            CloudLayerProblem.BASE_KEPT_FIXED_MASK_MISSING,
            cloudLayerProblem(inspection)
        )
    }

    @Test
    fun shouldNotClaimABase_whenTheBaseItselfIsDamaged() {
        val base = writeBase(SOLID_BLUE)
        File(filesDir, base.imageRelPath).writeBytes(byteArrayOf(1, 2, 3))
        val graph = EditGraph(
            subject = SubjectOps(maskRef = ""),
            cloudLayers = listOf(
                base,
                writeRoleLayer(LayerRole.BACKGROUND, SOLID_RED, FIXED_MASK)
            )
        )

        val result = CloudLayerSetResolver(assets).resolve(graph, WIDTH, HEIGHT)
        assertNull("nothing healthy is left, so nothing may be staged", result.pixels)
        assertEquals(CloudLayerSetStatus.NO_FIXED_MASK, result.status)

        val inspection = CloudLayerSetResolver(assets).inspectDetailed(graph)
        assertFalse("a damaged base must not be advertised as retained", inspection.baseRetained)
        assertEquals(
            "the shared mask problem still wins over the base damage",
            CloudLayerProblem.FIXED_MASK_MISSING,
            cloudLayerProblem(inspection)
        )
    }

    @Test
    fun shouldNotFallBackToTheOriginalFilm_whenTheRolesAreRefusedThroughThePreviewEntryPoint() {
        val graph = EditGraph(
            subject = SubjectOps(maskRef = ""),
            cloudLayers = listOf(
                writeBase(SOLID_BLUE),
                writeRoleLayer(LayerRole.SUBJECT, SOLID_GREEN, FIXED_MASK)
            )
        )

        val pixels = checkNotNull(
            CloudPreviewBlend.prepare(assets, graph, WIDTH, HEIGHT)
        ) { "the preview must still stage the base instead of dropping the cloud layer" }
        val frame = BASE_FRAME.copyOf()
        blender.blendPrepared(frame, WIDTH, HEIGHT, pixels)

        assertTrue(
            "the frame must carry the base, not the untouched original",
            frame.indices.any { frame[it] != BASE_FRAME[it] }
        )
        assertEquals(SOLID_BLUE, frame[0])
    }

    // --- base + new background ------------------------------------------------------------------

    @Test
    fun shouldKeepTheSubjectHardRegion_whenTheBackgroundIsAddedOverAPartialBase() {
        val maskRef = writeMask(floatArrayOf(1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f))
        val base = writeBase(SOLID_BLUE, opacity = 50, blendCoverage = 0.5f)

        // Before: the legacy base alone, through the legacy single-layer path.
        val baseOnlyFrame = BASE_FRAME.copyOf()
        val baseOnlyPixels = checkNotNull(
            CloudPreviewBlend.prepare(
                assets,
                EditGraph(cloudLayers = listOf(base)),
                WIDTH,
                HEIGHT
            )
        )
        blender.blendPrepared(baseOnlyFrame, WIDTH, HEIGHT, baseOnlyPixels)

        // After: the same base under a newly added background role.
        val withRoleFrame = BASE_FRAME.copyOf()
        val rolePixels = checkNotNull(
            CloudPreviewBlend.prepare(
                assets,
                EditGraph(
                    subject = SubjectOps(maskRef = maskRef),
                    cloudLayers = listOf(
                        base,
                        writeRoleLayer(LayerRole.BACKGROUND, SOLID_RED, maskRef)
                    )
                ),
                WIDTH,
                HEIGHT
            )
        )
        blender.blendPrepared(withRoleFrame, WIDTH, HEIGHT, rolePixels)

        SUBJECT_INDICES.forEach { index ->
            assertEquals(
                "the subject hard region must not move when a background is added (pixel $index)",
                baseOnlyFrame[index],
                withRoleFrame[index]
            )
        }
        BACKGROUND_INDICES.forEach { index ->
            assertEquals(
                "the added background must own its region (pixel $index)",
                SOLID_RED,
                withRoleFrame[index]
            )
        }
    }

    // --- helpers --------------------------------------------------------------------------------

    private fun writeBase(
        color: Int,
        opacity: Int = 100,
        blendCoverage: Float? = null
    ): CloudEditLayerRef {
        val ref = checkNotNull(assets.write(PHOTO_ID, AiAssetKind.CLOUD_LAYER, pngBytes(color)))
        val maskPath = blendCoverage?.let { coverage ->
            val bytes = pngBytes(
                Color.rgb(
                    (coverage * 255f + 0.5f).toInt(),
                    (coverage * 255f + 0.5f).toInt(),
                    (coverage * 255f + 0.5f).toInt()
                )
            )
            checkNotNull(assets.write(PHOTO_ID, AiAssetKind.CLOUD_MASK, bytes)).relativePath
        }
        return CloudEditLayerRef(
            imageRelPath = ref.relativePath,
            maskRelPath = maskPath,
            sha256 = ref.sha256,
            opacity = opacity,
            geometryDigest = CloudGeometryDigest.digest(GeometryOps()),
            providerTag = "test",
            role = LayerRole.UNSPECIFIED,
            fixedMaskRef = null
        )
    }

    private fun writeMask(coverage: FloatArray): String {
        val mask = SubjectMask(WIDTH, HEIGHT, coverage)
        val bytes = checkNotNull(SubjectMaskCodec.encode(mask))
        return checkNotNull(assets.write(PHOTO_ID, AiAssetKind.SUBJECT_MASK, bytes)).relativePath
    }

    private fun writeRoleLayer(role: LayerRole, color: Int, maskRef: String): CloudEditLayerRef {
        val ref = checkNotNull(assets.write(PHOTO_ID, AiAssetKind.CLOUD_LAYER, pngBytes(color)))
        return CloudEditLayerRef(
            imageRelPath = ref.relativePath,
            maskRelPath = null,
            sha256 = ref.sha256,
            opacity = 100,
            geometryDigest = CloudGeometryDigest.digest(GeometryOps()),
            providerTag = "test",
            role = role,
            fixedMaskRef = maskRef
        )
    }

    private fun pngBytes(color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        val output = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
        bitmap.recycle()
        return output.toByteArray()
    }

    private companion object {
        const val PHOTO_ID = 31L
        const val WIDTH = 2
        const val HEIGHT = 4

        val SOLID_RED: Int = Color.rgb(220, 30, 30)
        val SOLID_GREEN: Int = Color.rgb(30, 200, 60)
        val SOLID_BLUE: Int = Color.rgb(20, 60, 220)

        /** A mask reference no asset backs; only role binding reads it. */
        val FIXED_MASK = "edits/31/subject_mask_${"a".repeat(64)}.png"
        val OLD_MASK = "edits/31/subject_mask_${"b".repeat(64)}.png"

        /** mask = 1 on the left column of each row: indices 0,1,4,5. */
        val SUBJECT_INDICES = intArrayOf(0, 1, 4, 5)
        val BACKGROUND_INDICES = intArrayOf(2, 3, 6, 7)

        val BASE_FRAME: IntArray = IntArray(WIDTH * HEIGHT) { index ->
            Color.rgb(20 + index * 3, 40 + index * 5, 60 + index * 7)
        }
    }
}
