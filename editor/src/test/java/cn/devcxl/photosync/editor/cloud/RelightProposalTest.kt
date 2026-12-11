package cn.devcxl.photosync.editor.cloud

import android.app.Application
import android.graphics.Color

import org.junit.Assert.assertArrayEquals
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
import org.robolectric.annotation.Config

import cn.devcxl.photosync.editor.domain.AiAssetStore
import cn.devcxl.photosync.editor.render.CloudLayerBlender
import cn.devcxl.photosync.editor.render.CloudLayerPixels
import cn.devcxl.photosync.editor.render.CloudLayerSetCompositor

/**
 * Seam under test: [RelightEstimator] + [RelightComposer] — the local, light-only transform that
 * stands between a provider's relight answer and the committed subject pixels.
 *
 * The protection assertions are true before/after comparisons: a base frame is captured first, the
 * relight is applied, and the hard subject region is compared with the capture. Re-rendering the same
 * edit twice is deliberately not used as a substitute.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RelightProposalTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var blender: CloudLayerBlender

    @Before
    fun setUp() {
        blender = CloudLayerBlender(AiAssetStore(tempFolder.newFolder("files")))
    }

    @Test
    fun shouldReturnNull_whenTheSubjectRegionHasNoUsableSamples() {
        val width = 8
        val height = 8
        val base = IntArray(width * height) { color(120, 120, 120) }
        val proposed = IntArray(width * height) { color(180, 180, 180) }

        // Every pixel sits outside the hard mask, so no regional statistic can be trusted.
        assertNull(
            RelightEstimator.estimate(base, proposed, FloatArray(base.size) { 0f }, width, height)
        )
    }

    @Test
    fun shouldEstimateExposureAndWarmShift_whenTheAnswerIsBrighterAndWarmer() {
        val width = 8
        val height = 8
        val base = IntArray(width * height) { color(100, 100, 100) }
        val mask = FloatArray(base.size) { 1f }
        val proposed = IntArray(base.size) { color(160, 140, 120) }

        val proposal = requireNotNull(
            RelightEstimator.estimate(base, proposed, mask, width, height)
        )

        assertTrue("the estimate must brighten the subject", proposal.exposure > 1.2f)
        assertTrue("a warm answer must raise the red gain", proposal.redGain > 1.02f)
        assertTrue("a warm answer must lower the blue gain", proposal.blueGain < 0.98f)
        assertEquals(0.0f, proposal.lightDx, 0.02f)
        assertEquals(0.0f, proposal.lightDy, 0.02f)
    }

    @Test
    fun shouldClampTheProposal_whenTheAnswerIsWildlyDifferent() {
        val width = 8
        val height = 8
        val base = IntArray(width * height) { color(12, 12, 12) }
        val mask = FloatArray(base.size) { 1f }
        val proposed = IntArray(base.size) { color(255, 0, 0) }

        val proposal = requireNotNull(
            RelightEstimator.estimate(base, proposed, mask, width, height)
        )

        assertTrue(proposal.exposure <= RelightProposal.MAX_EXPOSURE)
        assertTrue(proposal.redGain <= RelightProposal.MAX_CHANNEL_GAIN)
        assertTrue(proposal.blueGain >= RelightProposal.MIN_CHANNEL_GAIN)
        assertTrue(
            "the directional ramp must stay bounded",
            kotlin.math.abs(proposal.lightDx) <= RelightProposal.MAX_LIGHT_SLOPE
        )
    }

    @Test
    fun shouldKeepBasePixels_whenTheProposalIsIdentity() {
        val width = 4
        val height = 4
        val base = baseFrame(width, height)
        val mask = FloatArray(base.size) { 1f }

        val relit = RelightComposer.compose(base, mask, RelightProposal.IDENTITY, width, height)

        assertArrayEquals("an identity proposal must not repaint anything", base, relit)
    }

    @Test
    fun shouldApplyOnlyABoundedGain_whenTheAnswerRepaintedTheFace() {
        val width = 16
        val height = 16
        val base = baseFrame(width, height)
        val mask = FloatArray(base.size) { 1f }
        // A "repainted face": one uniform colour that shares no pixel with the original frame.
        val repainted = IntArray(base.size) { color(20, 40, 240) }

        val proposal = requireNotNull(RelightEstimator.estimate(base, repainted, mask, width, height))
        val relit = RelightComposer.compose(base, mask, proposal, width, height)

        // A per-texel repaint would change the R/G relationship of individual pixels. Here every
        // texel is the original colour times one gain, so the R/G ratio of a texel may only differ
        // from the base by the constant ratio of the two channel gains.
        var expectedRatio = 0.0
        for (index in base.indices) {
            val ratio = channelRatioOf(relit[index], base[index])
            if (index == 0) {
                expectedRatio = ratio
            } else {
                assertEquals(
                    "texel $index was repainted instead of scaled",
                    expectedRatio,
                    ratio,
                    RATIO_TOLERANCE
                )
            }
            assertFalse(
                "the provider's pixel must never become the result",
                Color.red(relit[index]) == Color.red(repainted[index]) &&
                    Color.blue(relit[index]) == Color.blue(repainted[index])
            )
        }
    }

    @Test
    fun shouldScaleAFlatSubjectExactly_whenTheAnswerIsAUniformBrighterFrame() {
        val width = 8
        val height = 8
        val base = IntArray(width * height) { color(100, 100, 100) }
        val mask = FloatArray(base.size) { 1f }
        val brighter = IntArray(base.size) { color(150, 150, 150) }

        val proposal = requireNotNull(RelightEstimator.estimate(base, brighter, mask, width, height))
        val relit = RelightComposer.compose(base, mask, proposal, width, height)

        val expected = Math.round(100 * proposal.exposure).toInt().coerceIn(0, 255)
        for (texel in relit) {
            assertEquals("a uniform exposure change must scale, not repaint", expected, Color.red(texel))
            assertEquals(expected, Color.green(texel))
            assertEquals(expected, Color.blue(texel))
        }
    }

    @Test
    fun shouldKeepTheBackgroundTexelsAtTheirBaseColour_whenTheMaskHasNoCoverage() {
        val width = 4
        val height = 4
        val base = baseFrame(width, height)
        // Left half subject, right half background.
        val mask = FloatArray(base.size) { index -> if (index % width < width / 2) 1f else 0f }

        val relit = RelightComposer.compose(
            base,
            mask,
            RelightProposal(exposure = 1.2f),
            width,
            height
        )

        for (index in base.indices) {
            if (mask[index] > 0f) continue
            assertEquals(
                "a background texel of the relight layer must stay the original pixel",
                base[index],
                relit[index]
            )
        }
    }

    @Test
    fun shouldKeepTheHardBackgroundRegionUntouched_whenTheRelightIsComposedWithABackground() {
        val width = 4
        val height = 4
        val mask = FloatArray(width * height) { index ->
            if (index % width < width / 2) 1f else 0f
        }
        val base = baseFrame(width, height)
        val before = base.copyOf()
        val relit = RelightComposer.compose(
            base,
            mask,
            RelightProposal(exposure = 1.2f),
            width,
            height
        )
        val relitLayer = CloudLayerPixels(width, height, relit, coverage = null, opacity = 1.0f)
        val background = CloudLayerPixels(
            width,
            height,
            IntArray(width * height) { color(0, 200, 0) },
            coverage = null,
            opacity = 1.0f
        )

        val fused = requireNotNull(
            CloudLayerSetCompositor.compose(relitLayer, background, mask, width, height)
        )
        blender.blendPrepared(base, width, height, fused)

        // Left half: the relit subject (base × 1.2), right half: the new background.
        for (index in before.indices) {
            if (mask[index] > 0f) {
                assertEquals(
                    "the relit subject must be a scaled original, not a repaint",
                    Color.red(before[index]) * 1.2f,
                    Color.red(base[index]).toFloat(),
                    1.5f
                )
            } else {
                assertEquals(
                    "the background must be the background layer",
                    color(0, 200, 0),
                    base[index]
                )
            }
        }
    }

    @Test
    fun shouldKeepTheSubjectHardRegionIdentical_whenOnlyTheBackgroundChanges() {
        val width = 4
        val height = 4
        val mask = FloatArray(width * height) { index ->
            if (index % width < width / 2) 1f else 0f
        }
        val base = baseFrame(width, height)
        val before = base.copyOf()
        val background = CloudLayerPixels(
            width,
            height,
            IntArray(width * height) { color(0, 0, 200) },
            coverage = null,
            opacity = 1.0f
        )

        val backgroundOnly = requireNotNull(
            CloudLayerSetCompositor.compose(null, background, mask, width, height)
        )
        blender.blendPrepared(base, width, height, backgroundOnly)

        for (index in before.indices) {
            if (mask[index] <= 0f) continue
            assertEquals(
                "the subject hard region must equal the pre-background frame",
                before[index],
                base[index]
            )
        }
    }

    private fun baseFrame(width: Int, height: Int): IntArray =
        IntArray(width * height) { index ->
            val column = index % width
            val row = index / width
            color(
                red = 40 + column * 10,
                green = 60 + row * 10,
                blue = 90 + (column + row) * 5
            )
        }

    /** R/G relationship of one texel, the value a per-texel repaint would change. */
    private fun channelRatioOf(relit: Int, base: Int): Double =
        (Color.red(relit).toDouble() * Color.green(base).toDouble()) /
            (Color.green(relit).toDouble() * Color.red(base).toDouble())

    private fun channelOf(pixel: Int, channel: Int): Int = when (channel) {
        0 -> Color.red(pixel)
        1 -> Color.green(pixel)
        else -> Color.blue(pixel)
    }

    private fun color(red: Int, green: Int, blue: Int, alpha: Int = 255): Int =
        Color.argb(alpha, red, green, blue)

    private companion object {
        /** Integer rounding of an 8-bit texel changes the R/G relationship slightly. */
        const val RATIO_TOLERANCE = 0.06
    }
}
