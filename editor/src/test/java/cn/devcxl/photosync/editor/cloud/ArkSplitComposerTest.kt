package cn.devcxl.photosync.editor.cloud

import android.graphics.Bitmap
import android.graphics.Color

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Seam under test: [ArkSplitComposer] — bounds decide where a native layer lands, and the base only
 * ever feeds the background buffer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArkSplitComposerTest {

    @Test
    fun shouldPlaceALayerAtItsBounds_whenTheLayerIsNotTheBaseFrame() {
        val base = decodedBase(100, 50, Color.GREEN)
        val person = decodedLayer("person", 50, 0, 100, 50, Color.RED)
        val plan = ArkSplitPlan(
            base = base,
            subjectLayers = listOf(person),
            backgroundLayers = emptyList(),
            decisions = emptyList()
        )

        val composed = ArkSplitComposer.compose(plan, frameWidth = 100, frameHeight = 50)

        assertNotNull(composed)
        val subject = composed!!.subject
        assertEquals("The left half is outside the subject bounds", 0, Color.alpha(subject.getPixel(10, 25)))
        assertNear(Color.RED, subject.getPixel(75, 25))
        assertNear(Color.GREEN, composed.background.getPixel(10, 25))
        release(composed, plan)
    }

    @Test
    fun shouldMergeExtraLayersOverTheBase_whenTheyAreBackgroundCandidates() {
        val base = decodedBase(100, 50, Color.GREEN)
        val extra = decodedLayer("floor", 50, 0, 100, 50, Color.BLUE)
        val person = decodedLayer("person", 0, 0, 50, 50, Color.RED)
        val plan = ArkSplitPlan(
            base = base,
            subjectLayers = listOf(person),
            backgroundLayers = listOf(extra),
            decisions = emptyList()
        )

        val composed = ArkSplitComposer.compose(plan, frameWidth = 100, frameHeight = 50)!!

        assertNear(Color.GREEN, composed.background.getPixel(10, 25))
        assertNear(Color.BLUE, composed.background.getPixel(75, 25))
        assertNear(Color.RED, composed.subject.getPixel(10, 25))
        assertEquals(0, Color.alpha(composed.subject.getPixel(75, 25)))
        release(composed, plan)
    }

    @Test
    fun shouldScaleBoundsIntoTheFrame_whenTheFrameIsSmallerThanTheBase() {
        val base = decodedBase(200, 100, Color.GREEN)
        val person = decodedLayer("person", 100, 0, 200, 100, Color.RED)
        val plan = ArkSplitPlan(
            base = base,
            subjectLayers = listOf(person),
            backgroundLayers = emptyList(),
            decisions = emptyList()
        )

        val composed = ArkSplitComposer.compose(plan, frameWidth = 100, frameHeight = 50)!!

        assertEquals(0, Color.alpha(composed.subject.getPixel(25, 25)))
        assertNear(Color.RED, composed.subject.getPixel(75, 25))
        release(composed, plan)
    }

    @Test
    fun shouldLeaveTheBackgroundOpaque_whenTheBaseIsScaled() {
        val base = decodedBase(100, 50, Color.GREEN)
        val person = decodedLayer("person", 0, 0, 50, 50, Color.RED)
        val plan = ArkSplitPlan(
            base = base,
            subjectLayers = listOf(person),
            backgroundLayers = emptyList(),
            decisions = emptyList()
        )

        val composed = ArkSplitComposer.compose(plan, frameWidth = 100, frameHeight = 50)!!

        assertTrue(Color.alpha(composed.background.getPixel(10, 25)) > 0)
        release(composed, plan)
    }

    private fun assertNear(expected: Int, actual: Int) {
        assertEquals("red", Color.red(expected).toDouble(), Color.red(actual).toDouble(), TOLERANCE)
        assertEquals("green", Color.green(expected).toDouble(), Color.green(actual).toDouble(), TOLERANCE)
        assertEquals("blue", Color.blue(expected).toDouble(), Color.blue(actual).toDouble(), TOLERANCE)
        assertEquals("alpha", Color.alpha(expected).toDouble(), Color.alpha(actual).toDouble(), TOLERANCE)
    }

    private fun decodedBase(width: Int, height: Int, color: Int): ArkSplitDecodedLayer =
        ArkSplitDecodedLayer(
            descriptor = ArkSplitLayerDescriptor(
                name = "base",
                zIndex = 0,
                bounds = null,
                payload = ArkSplitPayload.Inline(ByteArray(0))
            ),
            bitmap = solid(width, height, color),
            sourceWidth = width,
            sourceHeight = height
        )

    private fun decodedLayer(
        name: String,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        color: Int
    ): ArkSplitDecodedLayer = ArkSplitDecodedLayer(
        descriptor = ArkSplitLayerDescriptor(
            name = name,
            zIndex = 1,
            bounds = ArkSplitBounds(left, top, right, bottom),
            payload = ArkSplitPayload.Inline(ByteArray(0))
        ),
        bitmap = solid(right - left, bottom - top, color),
        sourceWidth = right - left,
        sourceHeight = bottom - top
    )

    private fun solid(width: Int, height: Int, color: Int): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    private companion object {
        const val TOLERANCE = 8.0
    }

    private fun release(composed: ArkSplitComposed, plan: ArkSplitPlan) {
        composed.subject.recycle()
        composed.background.recycle()
        plan.base.bitmap.recycle()
        plan.subjectLayers.forEach { it.bitmap.recycle() }
        plan.backgroundLayers.forEach { it.bitmap.recycle() }
    }
}
