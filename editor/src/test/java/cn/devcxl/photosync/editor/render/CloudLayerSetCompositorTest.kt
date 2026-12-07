package cn.devcxl.photosync.editor.render

import java.io.ByteArrayOutputStream
import java.io.File

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color

import org.junit.Assert.assertEquals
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
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.GeometryOps
import cn.devcxl.photosync.editor.domain.LayerRole
import cn.devcxl.photosync.editor.domain.SubjectOps
import cn.devcxl.photosync.editor.vision.SubjectMask
import cn.devcxl.photosync.editor.vision.SubjectMaskCodec

/**
 * Seam under test: [CloudLayerSetCompositor] and [CloudLayerSetResolver] — the subject/background
 * split fused through one local fixed mask, before the existing single-texture GL/bake path.
 *
 * The protection assertions are genuine before/after comparisons: a base frame is captured first,
 * then one role is applied, and the **other** role's hard region is compared with the captured
 * frame. Re-rendering the same edit image twice is deliberately not used as a substitute.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CloudLayerSetCompositorTest {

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

    @Test
    fun shouldLeaveTheSubjectHardRegionUntouched_whenOnlyTheBackgroundChanges() {
        // Left half is hard subject (mask 1), right half is hard background (mask 0).
        val mask = floatArrayOf(1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f)
        val base = BASE_FRAME.copyOf()
        val before = base.copyOf()
        val background = layerPixels(SOLID_RED, opacity = 1.0f)

        val composed = checkNotNull(
            CloudLayerSetCompositor.compose(null, background, mask, WIDTH, HEIGHT)
        )
        blender.blendPrepared(base, WIDTH, HEIGHT, composed)

        assertUnchanged(before, base, intArrayOf(0, 1, 4, 5))
        assertChanged(before, base, intArrayOf(2, 3, 6, 7))
        assertEquals(SOLID_RED, base[2])
    }

    @Test
    fun shouldLeaveTheBackgroundHardRegionUntouched_whenOnlyTheSubjectChanges() {
        val mask = floatArrayOf(1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f)
        val base = BASE_FRAME.copyOf()
        val before = base.copyOf()
        val subject = layerPixels(SOLID_GREEN, opacity = 1.0f)

        val composed = checkNotNull(
            CloudLayerSetCompositor.compose(subject, null, mask, WIDTH, HEIGHT)
        )
        blender.blendPrepared(base, WIDTH, HEIGHT, composed)

        assertUnchanged(before, base, intArrayOf(2, 3, 6, 7))
        assertChanged(before, base, intArrayOf(0, 1, 4, 5))
        assertEquals(SOLID_GREEN, base[0])
    }

    @Test
    fun shouldBlendTheFeatherBandWithAFixedAlpha_whenBothRolesMeet() {
        // Every pixel sits in the same half-covered band: subject and background weights are 0.5.
        val halfMask = FloatArray(WIDTH * HEIGHT) { 0.5f }
        val composed = checkNotNull(
            CloudLayerSetCompositor.compose(
                subject = layerPixels(Color.WHITE, opacity = 1.0f),
                background = layerPixels(Color.BLACK, opacity = 1.0f),
                mask = halfMask,
                width = WIDTH,
                height = HEIGHT
            )
        )

        // Weight is fixed by the mask, not by any provider promise: 0.5 + 0.5 = 1.0 alpha.
        assertEquals(255, Color.alpha(composed.argb[0]))
        assertEquals(128, Color.red(composed.argb[0]))
        assertEquals(128, Color.green(composed.argb[0]))
        assertEquals(128, Color.blue(composed.argb[0]))

        val quarterMask = FloatArray(WIDTH * HEIGHT) { 0.25f }
        val quarter = checkNotNull(
            CloudLayerSetCompositor.compose(
                subject = layerPixels(Color.WHITE, opacity = 1.0f),
                background = layerPixels(Color.BLACK, opacity = 1.0f),
                mask = quarterMask,
                width = WIDTH,
                height = HEIGHT
            )
        )
        // subject weight 0.25, background weight 0.75 -> deterministic 64.
        assertEquals(64, Color.red(quarter.argb[0]))
    }

    @Test
    fun shouldScaleTheCompositeAlphaByEachRolesOpacity_whenOpacityIsBelowFull() {
        val fullMask = FloatArray(WIDTH * HEIGHT) { 1f }
        val composed = checkNotNull(
            CloudLayerSetCompositor.compose(
                subject = layerPixels(Color.WHITE, opacity = 0.5f),
                background = null,
                mask = fullMask,
                width = WIDTH,
                height = HEIGHT
            )
        )

        // The role opacity is baked into the fused alpha so the GL uniform can stay fully open.
        assertEquals(128, Color.alpha(composed.argb[0]))
        assertEquals(1.0f, composed.opacity, 0.0f)
        assertNull(composed.coverage)
    }

    @Test
    fun shouldReturnNoLayer_whenNeitherRoleIsPresent() {
        assertNull(
            CloudLayerSetCompositor.compose(null, null, FloatArray(WIDTH * HEIGHT), WIDTH, HEIGHT)
        )
    }

    @Test
    fun shouldFuseBothRolesThroughTheSharedMask_whenAssetsAndMaskAreValid() {
        val graph = EditGraph(
            subject = SubjectOps(maskRef = writeMask(floatArrayOf(1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f))),
            cloudLayers = listOf(
                writeLayer(LayerRole.BACKGROUND, SOLID_RED),
                writeLayer(LayerRole.SUBJECT, SOLID_GREEN)
            )
        )

        val result = CloudLayerSetResolver(assets).resolve(graph, WIDTH, HEIGHT)

        assertTrue(result.isComposed)
        assertEquals(setOf(LayerRole.SUBJECT, LayerRole.BACKGROUND), result.appliedRoles)
        val composed = checkNotNull(result.pixels)
        // Subject hard region receives the subject layer, background hard region the background one.
        val base = BASE_FRAME.copyOf()
        blender.blendPrepared(base, WIDTH, HEIGHT, composed)
        assertEquals(SOLID_GREEN, base[0])
        assertEquals(SOLID_RED, base[2])
    }

    @Test
    fun shouldRefuseTheRoleSet_whenTheFixedSubjectMaskIsMissing() {
        val graph = EditGraph(
            cloudLayers = listOf(writeLayer(LayerRole.BACKGROUND, SOLID_RED))
        )

        val result = CloudLayerSetResolver(assets).resolve(graph, WIDTH, HEIGHT)

        assertEquals(CloudLayerSetStatus.NO_FIXED_MASK, result.status)
        assertNull(result.pixels)
    }

    @Test
    fun shouldRefuseATamperedRoleLayer_whenItsAssetFailsVerification() {
        val background = writeLayer(LayerRole.BACKGROUND, SOLID_RED)
        File(filesDir, background.imageRelPath).writeBytes(byteArrayOf(1, 2, 3))
        val graph = EditGraph(
            subject = SubjectOps(maskRef = writeMask(floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f))),
            cloudLayers = listOf(background)
        )

        val result = CloudLayerSetResolver(assets).resolve(graph, WIDTH, HEIGHT)

        assertEquals(CloudLayerSetStatus.ASSET_INVALID, result.status)
        assertNull(result.pixels)
    }

    @Test
    fun shouldRefuseTheSet_whenEveryRoleLayerBelongsToAnotherFraming() {
        val background = writeLayer(LayerRole.BACKGROUND, SOLID_RED)
            .copy(geometryDigest = CloudGeometryDigest.digest(GeometryOps(crop = CROPPED)))
        val graph = EditGraph(
            subject = SubjectOps(maskRef = writeMask(floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f))),
            cloudLayers = listOf(background)
        )

        val result = CloudLayerSetResolver(assets).resolve(graph, WIDTH, HEIGHT)

        assertEquals(CloudLayerSetStatus.GEOMETRY_MISMATCH, result.status)
        assertNull(result.pixels)
    }

    @Test
    fun shouldKeepTheMatchingRole_whenTheOtherRoleBelongsToAnotherFraming() {
        val subject = writeLayer(LayerRole.SUBJECT, SOLID_GREEN)
        val background = writeLayer(LayerRole.BACKGROUND, SOLID_RED)
            .copy(geometryDigest = CloudGeometryDigest.digest(GeometryOps(crop = CROPPED)))
        val graph = EditGraph(
            subject = SubjectOps(maskRef = writeMask(floatArrayOf(1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f))),
            cloudLayers = listOf(subject, background)
        )

        val result = CloudLayerSetResolver(assets).resolve(graph, WIDTH, HEIGHT)

        assertTrue(result.isComposed)
        assertEquals(setOf(LayerRole.SUBJECT), result.appliedRoles)
    }

    private fun writeMask(coverage: FloatArray): String {
        val mask = SubjectMask(WIDTH, HEIGHT, coverage)
        val bytes = checkNotNull(SubjectMaskCodec.encode(mask))
        return checkNotNull(assets.write(PHOTO_ID, AiAssetKind.SUBJECT_MASK, bytes)).relativePath
    }

    private fun writeLayer(role: LayerRole, color: Int): CloudEditLayerRef {
        val ref = checkNotNull(assets.write(PHOTO_ID, AiAssetKind.CLOUD_LAYER, pngBytes(color)))
        return CloudEditLayerRef(
            imageRelPath = ref.relativePath,
            sha256 = ref.sha256,
            opacity = 100,
            geometryDigest = CloudGeometryDigest.digest(GeometryOps()),
            providerTag = "test",
            role = role
        )
    }

    private fun layerPixels(color: Int, opacity: Float): CloudLayerPixels {
        val argb = IntArray(WIDTH * HEIGHT) { Color.argb(255, Color.red(color), Color.green(color), Color.blue(color)) }
        return CloudLayerPixels(WIDTH, HEIGHT, argb, coverage = null, opacity = opacity)
    }

    private fun pngBytes(color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        val output = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
        bitmap.recycle()
        return output.toByteArray()
    }

    private fun assertUnchanged(before: IntArray, after: IntArray, indices: IntArray) {
        indices.forEach { index ->
            assertEquals("pixel $index moved although its hard region was protected", before[index], after[index])
        }
    }

    private fun assertChanged(before: IntArray, after: IntArray, indices: IntArray) {
        indices.forEach { index ->
            assertTrue("pixel $index should have received the edited role", before[index] != after[index])
        }
    }

    private companion object {
        const val PHOTO_ID = 21L
        const val WIDTH = 2
        const val HEIGHT = 4

        val SOLID_RED: Int = Color.rgb(220, 30, 30)
        val SOLID_GREEN: Int = Color.rgb(30, 200, 60)
        val BASE_FRAME: IntArray = IntArray(WIDTH * HEIGHT) { index ->
            Color.rgb(20 + index * 3, 40 + index * 5, 60 + index * 7)
        }
        val CROPPED = cn.devcxl.photosync.editor.domain.CropRect(0.1f, 0.1f, 0.9f, 0.9f)
    }
}
