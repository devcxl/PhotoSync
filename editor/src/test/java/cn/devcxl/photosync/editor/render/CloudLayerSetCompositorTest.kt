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
import cn.devcxl.photosync.editor.domain.CropRect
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
        val maskRef = writeMask(floatArrayOf(1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f))
        val graph = EditGraph(
            subject = SubjectOps(maskRef = maskRef),
            cloudLayers = listOf(
                writeLayer(LayerRole.BACKGROUND, SOLID_RED, maskRef),
                writeLayer(LayerRole.SUBJECT, SOLID_GREEN, maskRef)
            )
        )

        val result = CloudLayerSetResolver(assets).resolve(graph, WIDTH, HEIGHT)

        assertTrue(result.isComposed)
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
            cloudLayers = listOf(writeLayer(LayerRole.BACKGROUND, SOLID_RED, MISSING_MASK_REF))
        )

        val result = CloudLayerSetResolver(assets).resolve(graph, WIDTH, HEIGHT)

        assertEquals(CloudLayerSetStatus.NO_FIXED_MASK, result.status)
        assertNull(result.pixels)
    }

    @Test
    fun shouldRefuseTheSet_whenACommittedLayerWasBoundToAnotherMask() {
        val currentMask = writeMask(floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f))
        val staleMask = writeMask(floatArrayOf(1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f))
        val graph = EditGraph(
            subject = SubjectOps(maskRef = currentMask),
            cloudLayers = listOf(writeLayer(LayerRole.BACKGROUND, SOLID_RED, staleMask))
        )

        val result = CloudLayerSetResolver(assets).resolve(graph, WIDTH, HEIGHT)

        assertEquals(
            "a layer generated for another mask must not be composed through the new one",
            CloudLayerSetStatus.MASK_CHANGED,
            result.status
        )
        assertNull(result.pixels)
    }

    @Test
    fun shouldReportMaskChanged_whenInspectingALayerBoundToAnotherMask() {
        val currentMask = writeMask(floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f))
        val staleMask = writeMask(floatArrayOf(1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f))
        val graph = EditGraph(
            subject = SubjectOps(maskRef = currentMask),
            cloudLayers = listOf(writeLayer(LayerRole.BACKGROUND, SOLID_RED, staleMask))
        )

        assertEquals(
            CloudLayerSetStatus.MASK_CHANGED,
            CloudLayerSetResolver(assets).inspectDetailed(graph).status
        )
    }

    @Test
    fun shouldReportAssetMissing_whenInspectingATamperedLayer() {
        val maskRef = writeMask(floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f))
        val background = writeLayer(LayerRole.BACKGROUND, SOLID_RED, maskRef)
        File(filesDir, background.imageRelPath).writeBytes(byteArrayOf(1, 2, 3))
        val graph = EditGraph(
            subject = SubjectOps(maskRef = maskRef),
            cloudLayers = listOf(background)
        )

        assertEquals(
            CloudLayerSetStatus.ASSET_INVALID,
            CloudLayerSetResolver(assets).inspectDetailed(graph).status
        )
    }

    @Test
    fun shouldRefuseATamperedRoleLayer_whenItsAssetFailsVerification() {
        val maskRef = writeMask(floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f))
        val background = writeLayer(LayerRole.BACKGROUND, SOLID_RED, maskRef)
        File(filesDir, background.imageRelPath).writeBytes(byteArrayOf(1, 2, 3))
        val graph = EditGraph(
            subject = SubjectOps(maskRef = maskRef),
            cloudLayers = listOf(background)
        )

        val result = CloudLayerSetResolver(assets).resolve(graph, WIDTH, HEIGHT)

        assertEquals(CloudLayerSetStatus.ASSET_INVALID, result.status)
        assertNull(result.pixels)
    }

    @Test
    fun shouldRefuseTheSet_whenEveryRoleLayerBelongsToAnotherFraming() {
        val maskRef = writeMask(floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f))
        val background = writeLayer(LayerRole.BACKGROUND, SOLID_RED, maskRef)
            .copy(geometryDigest = CloudGeometryDigest.digest(GeometryOps(crop = CROPPED)))
        val graph = EditGraph(
            subject = SubjectOps(maskRef = maskRef),
            cloudLayers = listOf(background)
        )

        val result = CloudLayerSetResolver(assets).resolve(graph, WIDTH, HEIGHT)

        assertEquals(CloudLayerSetStatus.GEOMETRY_MISMATCH, result.status)
        assertNull(result.pixels)
    }

    @Test
    fun shouldKeepTheMatchingRole_whenTheOtherRoleBelongsToAnotherFraming() {
        val maskRef = writeMask(floatArrayOf(1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f))
        val subject = writeLayer(LayerRole.SUBJECT, SOLID_GREEN, maskRef)
        val background = writeLayer(LayerRole.BACKGROUND, SOLID_RED, maskRef)
            .copy(geometryDigest = CloudGeometryDigest.digest(GeometryOps(crop = CROPPED)))
        val graph = EditGraph(
            subject = SubjectOps(maskRef = maskRef),
            cloudLayers = listOf(subject, background)
        )

        val result = CloudLayerSetResolver(assets).resolve(graph, WIDTH, HEIGHT)

        assertTrue(result.isComposed)
    }

    @Test
    fun shouldMapTheFixedMaskThroughTheCrop_whenTheFramingIsNotIdentity() {
        // 4 px wide mask: left half subject, right half background. Cropping to the right half must
        // yield all-background coverage; a blind stretch would still expose the left half as subject.
        val maskRef = writeMask(floatArrayOf(1f, 1f, 0f, 0f), width = 4, height = 1)
        val cropGeometry = GeometryOps(crop = CropRect(0.75f, 0f, 1f, 1f))
        val background = writeLayer(LayerRole.BACKGROUND, SOLID_RED, maskRef, width = 4, height = 1)
            .copy(geometryDigest = CloudGeometryDigest.digest(cropGeometry))
        val graph = EditGraph(
            subject = SubjectOps(maskRef = maskRef),
            geometry = cropGeometry,
            cloudLayers = listOf(background)
        )

        val result = CloudLayerSetResolver(assets).resolve(
            graph = graph,
            width = 2,
            height = 1,
            sourceAspect = 4.0f
        )

        assertTrue(result.isComposed)
        val composed = checkNotNull(result.pixels)
        // The cropped region is entirely background, so the background role is fully applied.
        assertEquals(255, Color.alpha(composed.argb[0]))
        assertEquals(255, Color.alpha(composed.argb[1]))
    }

    @Test
    fun shouldRefuseTheSet_whenTheFramingNeedsASourceAspectThatIsMissing() {
        // A crop cannot place the pre-crop mask without the upright source aspect: the set must be
        // refused for that reason, not reported as a missing fixed mask.
        val maskRef = writeMask(floatArrayOf(1f, 1f, 0f, 0f), width = 4, height = 1)
        val cropGeometry = GeometryOps(crop = CropRect(0.75f, 0f, 1f, 1f))
        val background = writeLayer(LayerRole.BACKGROUND, SOLID_RED, maskRef, width = 4, height = 1)
            .copy(geometryDigest = CloudGeometryDigest.digest(cropGeometry))
        val graph = EditGraph(
            subject = SubjectOps(maskRef = maskRef),
            geometry = cropGeometry,
            cloudLayers = listOf(background)
        )
        val resolver = CloudLayerSetResolver(assets)

        listOf(null, 0.0f, Float.NaN, Float.POSITIVE_INFINITY).forEach { aspect ->
            val refused = resolver.resolve(graph, 2, 1, aspect)
            assertEquals(
                "aspect=$aspect cannot place the mask across a non-identity framing",
                CloudLayerSetStatus.SOURCE_ASPECT_MISSING,
                refused.status
            )
            assertNull(refused.pixels)
        }

        // The same graph composes once a usable source aspect is supplied.
        assertTrue(resolver.resolve(graph, 2, 1, sourceAspect = 4.0f).isComposed)
    }

    @Test
    fun shouldKeepTheHealthyRole_whenTheOtherRoleHasZeroOpacity() {
        val maskRef = writeMask(floatArrayOf(1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f))
        val graph = EditGraph(
            subject = SubjectOps(maskRef = maskRef),
            cloudLayers = listOf(
                writeLayer(LayerRole.SUBJECT, SOLID_GREEN, maskRef, opacity = 0),
                writeLayer(LayerRole.BACKGROUND, SOLID_RED, maskRef)
            )
        )

        val result = CloudLayerSetResolver(assets).resolve(graph, WIDTH, HEIGHT)

        assertTrue("a fully transparent sibling must not invalidate the set", result.isComposed)
        val frame = BASE_FRAME.copyOf()
        val before = BASE_FRAME.copyOf()
        blender.blendPrepared(frame, WIDTH, HEIGHT, checkNotNull(result.pixels))
        // The transparent subject contributes nothing; the background owns its hard region.
        assertUnchanged(before, frame, intArrayOf(0, 1, 4, 5))
        assertEquals(SOLID_RED, frame[2])
        assertEquals(SOLID_RED, frame[6])
    }

    @Test
    fun shouldReportOpacityZero_whenEveryRoleIsFullyTransparentAndNoBaseExists() {
        val maskRef = writeMask(floatArrayOf(1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f))
        val graph = EditGraph(
            subject = SubjectOps(maskRef = maskRef),
            cloudLayers = listOf(
                writeLayer(LayerRole.SUBJECT, SOLID_GREEN, maskRef, opacity = 0),
                writeLayer(LayerRole.BACKGROUND, SOLID_RED, maskRef, opacity = 0)
            )
        )
        val resolver = CloudLayerSetResolver(assets)

        val result = resolver.resolve(graph, WIDTH, HEIGHT)

        assertEquals(
            "nothing is rendered because every role is transparent, not because an asset is broken",
            CloudLayerSetStatus.OPACITY_ZERO,
            result.status
        )
        assertNull(result.pixels)
        assertEquals(
            CloudLayerSetStatus.OPACITY_ZERO,
            resolver.inspectDetailed(graph).status
        )
    }

    @Test
    fun shouldPreferTheGeometryRefusal_whenATransparentSiblingIsMixedIn() {
        // The subject belongs to another framing and the background is fully transparent. The
        // transparent sibling must not turn the real refusal into "asset broken": the panel reports
        // only the geometry problem (opacity is not a problem there either), so resolve must agree.
        val maskRef = writeMask(floatArrayOf(1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f))
        val graph = EditGraph(
            subject = SubjectOps(maskRef = maskRef),
            cloudLayers = listOf(
                writeLayer(LayerRole.SUBJECT, SOLID_GREEN, maskRef)
                    .copy(geometryDigest = CloudGeometryDigest.digest(GeometryOps(crop = CROPPED))),
                writeLayer(LayerRole.BACKGROUND, SOLID_RED, maskRef, opacity = 0)
            )
        )
        val resolver = CloudLayerSetResolver(assets)

        val result = resolver.resolve(graph, WIDTH, HEIGHT)

        assertEquals(
            "a transparent sibling is not an asset failure",
            CloudLayerSetStatus.GEOMETRY_MISMATCH,
            result.status
        )
        assertNull(result.pixels)
        val inspection = resolver.inspectDetailed(graph)
        assertEquals(CloudLayerSetStatus.GEOMETRY_MISMATCH, inspection.status)
        assertEquals(
            mapOf(LayerRole.SUBJECT to CloudLayerSetStatus.GEOMETRY_MISMATCH),
            inspection.problems
        )
    }

    @Test
    fun shouldKeepTheBase_whenEveryRoleIsFullyTransparent() {
        val maskRef = writeMask(floatArrayOf(1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f))
        val graph = EditGraph(
            subject = SubjectOps(maskRef = maskRef),
            cloudLayers = listOf(
                writeBase(SOLID_BLUE),
                writeLayer(LayerRole.SUBJECT, SOLID_GREEN, maskRef, opacity = 0),
                writeLayer(LayerRole.BACKGROUND, SOLID_RED, maskRef, opacity = 0)
            )
        )

        val result = CloudLayerSetResolver(assets).resolve(graph, WIDTH, HEIGHT)

        assertEquals(
            "the transparent roles render nothing, so the healthy base is what the user sees",
            CloudLayerSetStatus.COMPOSED,
            result.status
        )
        val frame = BASE_FRAME.copyOf()
        blender.blendPrepared(frame, WIDTH, HEIGHT, checkNotNull(result.pixels))
        frame.indices.forEach { index -> assertEquals(SOLID_BLUE, frame[index]) }
    }

    @Test
    fun shouldKeepTheLegacyBaseInTheSubjectRegion_whenTheBackgroundRoleIsAdded() {
        val maskRef = writeMask(floatArrayOf(1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f))
        val graph = EditGraph(
            subject = SubjectOps(maskRef = maskRef),
            cloudLayers = listOf(
                writeBase(SOLID_BLUE),
                writeLayer(LayerRole.BACKGROUND, SOLID_RED, maskRef)
            )
        )

        val result = CloudLayerSetResolver(assets).resolve(graph, WIDTH, HEIGHT)

        assertTrue(result.isComposed)
        val frame = BASE_FRAME.copyOf()
        blender.blendPrepared(frame, WIDTH, HEIGHT, checkNotNull(result.pixels))
        // The untouched subject must stay on the pre-edit base pixels, never the original film.
        assertEquals(SOLID_BLUE, frame[0])
        assertEquals(SOLID_BLUE, frame[1])
        assertEquals(SOLID_BLUE, frame[4])
        assertEquals(SOLID_BLUE, frame[5])
        assertEquals(SOLID_RED, frame[2])
        assertEquals(SOLID_RED, frame[3])
    }

    @Test
    fun shouldKeepTheLegacyBaseInTheBackgroundRegion_whenTheSubjectRoleIsAdded() {
        val maskRef = writeMask(floatArrayOf(1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f))
        val graph = EditGraph(
            subject = SubjectOps(maskRef = maskRef),
            cloudLayers = listOf(
                writeBase(SOLID_BLUE),
                writeLayer(LayerRole.SUBJECT, SOLID_GREEN, maskRef)
            )
        )

        val result = CloudLayerSetResolver(assets).resolve(graph, WIDTH, HEIGHT)

        assertTrue(result.isComposed)
        val frame = BASE_FRAME.copyOf()
        blender.blendPrepared(frame, WIDTH, HEIGHT, checkNotNull(result.pixels))
        assertEquals(SOLID_GREEN, frame[0])
        assertEquals(SOLID_GREEN, frame[1])
        assertEquals(SOLID_GREEN, frame[4])
        assertEquals(SOLID_GREEN, frame[5])
        assertEquals(SOLID_BLUE, frame[2])
        assertEquals(SOLID_BLUE, frame[3])
    }

    @Test
    fun shouldOverlayBothRolesOnTopOfTheLegacyBase_whenBothArePresent() {
        val maskRef = writeMask(floatArrayOf(1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f))
        val graph = EditGraph(
            subject = SubjectOps(maskRef = maskRef),
            cloudLayers = listOf(
                writeBase(SOLID_BLUE),
                writeLayer(LayerRole.SUBJECT, SOLID_GREEN, maskRef),
                writeLayer(LayerRole.BACKGROUND, SOLID_RED, maskRef)
            )
        )

        val result = CloudLayerSetResolver(assets).resolve(graph, WIDTH, HEIGHT)

        assertTrue(result.isComposed)
        val frame = BASE_FRAME.copyOf()
        blender.blendPrepared(frame, WIDTH, HEIGHT, checkNotNull(result.pixels))
        assertEquals(SOLID_GREEN, frame[0])
        assertEquals(SOLID_RED, frame[2])
    }

    @Test
    fun shouldKeepTheHealthyRoleAndReportOnlyTheDamagedOne_whenOneRoleAssetIsMissing() {
        val maskRef = writeMask(floatArrayOf(1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f))
        val subject = writeLayer(LayerRole.SUBJECT, SOLID_GREEN, maskRef)
        val background = writeLayer(LayerRole.BACKGROUND, SOLID_RED, maskRef)
        File(filesDir, background.imageRelPath).writeBytes(byteArrayOf(1, 2, 3))
        val graph = EditGraph(
            subject = SubjectOps(maskRef = maskRef),
            cloudLayers = listOf(subject, background)
        )

        val result = CloudLayerSetResolver(assets).resolve(graph, WIDTH, HEIGHT)

        assertTrue("the healthy role must still render", result.isComposed)
        val frame = BASE_FRAME.copyOf()
        blender.blendPrepared(frame, WIDTH, HEIGHT, checkNotNull(result.pixels))
        assertEquals(SOLID_GREEN, frame[0])
        // The damaged background does not mask the healthy subject, and the set reports the damage.
        val inspection = CloudLayerSetResolver(assets).inspectDetailed(graph)
        assertEquals(setOf(LayerRole.BACKGROUND), inspection.problems.keys)
        assertEquals(CloudLayerSetStatus.ASSET_INVALID, inspection.problems[LayerRole.BACKGROUND])
        assertTrue(LayerRole.SUBJECT !in inspection.problems)
        assertEquals(CloudLayerSetStatus.ASSET_INVALID, inspection.status)
    }

    @Test
    fun shouldUseTheLegacyBaseThroughTheSharedPreviewEntryPoint_whenBackgroundIsAdded() {
        val maskRef = writeMask(floatArrayOf(1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f))
        val graph = EditGraph(
            subject = SubjectOps(maskRef = maskRef),
            cloudLayers = listOf(
                writeBase(SOLID_BLUE),
                writeLayer(LayerRole.BACKGROUND, SOLID_RED, maskRef)
            )
        )

        // The preview entry point and the bake both call CloudLayerSetResolver.resolve.
        val pixels = checkNotNull(CloudPreviewBlend.prepare(assets, graph, WIDTH, HEIGHT))
        val frame = BASE_FRAME.copyOf()
        blender.blendPrepared(frame, WIDTH, HEIGHT, pixels)

        assertEquals(SOLID_BLUE, frame[0])
        assertEquals(SOLID_RED, frame[2])
    }

    @Test
    fun shouldBlendAFractionalLegacyBaseUnderTheBackgroundRole() {
        val maskRef = writeMask(floatArrayOf(1f, 1f, 0f, 0f, 1f, 1f, 0f, 0f))
        val graph = EditGraph(
            subject = SubjectOps(maskRef = maskRef),
            cloudLayers = listOf(
                writeBase(SOLID_BLUE, opacity = 50),
                writeLayer(LayerRole.BACKGROUND, SOLID_RED, maskRef)
            )
        )

        val result = CloudLayerSetResolver(assets).resolve(graph, WIDTH, HEIGHT)

        assertTrue(result.isComposed)
        val frame = BASE_FRAME.copyOf()
        blender.blendPrepared(frame, WIDTH, HEIGHT, checkNotNull(result.pixels))
        // Background region: the role fully covers the 50% base (a = b + w - b*w = 1).
        assertEquals(SOLID_RED, frame[2])
        // Subject region: only the 50% opaque base remains, blended over the original.
        val original = BASE_FRAME[0]
        assertEquals(
            (Color.red(original) * 0.5f + Color.red(SOLID_BLUE) * 0.5f + 0.5f).toInt(),
            Color.red(frame[0])
        )
    }

    private fun writeBase(color: Int, opacity: Int = 100): CloudEditLayerRef {
        val ref = checkNotNull(assets.write(PHOTO_ID, AiAssetKind.CLOUD_LAYER, pngBytes(color)))
        return CloudEditLayerRef(
            imageRelPath = ref.relativePath,
            maskRelPath = null,
            sha256 = ref.sha256,
            opacity = opacity,
            geometryDigest = CloudGeometryDigest.digest(GeometryOps()),
            providerTag = "test",
            role = LayerRole.UNSPECIFIED,
            fixedMaskRef = null
        )
    }

    private fun writeMask(
        coverage: FloatArray,
        width: Int = WIDTH,
        height: Int = HEIGHT
    ): String {
        val mask = SubjectMask(width, height, coverage)
        val bytes = checkNotNull(SubjectMaskCodec.encode(mask))
        return checkNotNull(assets.write(PHOTO_ID, AiAssetKind.SUBJECT_MASK, bytes)).relativePath
    }

    private fun writeLayer(
        role: LayerRole,
        color: Int,
        maskRef: String,
        width: Int = WIDTH,
        height: Int = HEIGHT,
        opacity: Int = 100
    ): CloudEditLayerRef {
        val ref = checkNotNull(assets.write(PHOTO_ID, AiAssetKind.CLOUD_LAYER, pngBytes(color, width, height)))
        return CloudEditLayerRef(
            imageRelPath = ref.relativePath,
            maskRelPath = null,
            sha256 = ref.sha256,
            opacity = opacity,
            geometryDigest = CloudGeometryDigest.digest(GeometryOps()),
            providerTag = "test",
            role = role,
            fixedMaskRef = maskRef
        )
    }

    private fun layerPixels(color: Int, opacity: Float): CloudLayerPixels {
        val argb = IntArray(WIDTH * HEIGHT) { Color.argb(255, Color.red(color), Color.green(color), Color.blue(color)) }
        return CloudLayerPixels(WIDTH, HEIGHT, argb, coverage = null, opacity = opacity)
    }

    private fun pngBytes(color: Int, width: Int = WIDTH, height: Int = HEIGHT): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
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
        val SOLID_BLUE: Int = Color.rgb(20, 60, 220)
        val MISSING_MASK_REF = "edits/21/subject_mask_${"f".repeat(64)}.png"
        val BASE_FRAME: IntArray = IntArray(WIDTH * HEIGHT) { index ->
            Color.rgb(20 + index * 3, 40 + index * 5, 60 + index * 7)
        }
        val CROPPED = cn.devcxl.photosync.editor.domain.CropRect(0.1f, 0.1f, 0.9f, 0.9f)
    }
}
