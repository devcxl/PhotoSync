package cn.devcxl.photosync.editor.render

import android.graphics.Bitmap
import android.graphics.Color

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

import cn.devcxl.photosync.editor.cloud.ArkSplitComposed
import cn.devcxl.photosync.editor.cloud.ArkSplitComposer
import cn.devcxl.photosync.editor.cloud.ArkSplitDecodedLayer
import cn.devcxl.photosync.editor.cloud.ArkSplitLayerDescriptor
import cn.devcxl.photosync.editor.cloud.ArkSplitBounds
import cn.devcxl.photosync.editor.cloud.ArkSplitPayload
import cn.devcxl.photosync.editor.cloud.ArkSplitPlan

/**
 * Seam under test: the fixed-mask re-paste of an Ark native split.
 *
 * The provider's base regenerates (and may fill in) the subject area, so the only proof that the
 * subject is protected is a **before/after comparison**: change the background, then assert the hard
 * subject region still equals the pre-split frame — not that rendering twice is deterministic.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArkSplitProtectionTest {

    private val width = 100
    private val height = 50

    @Test
    fun shouldKeepTheSubjectRegionUntouched_whenOnlyTheBackgroundIsReplaced() {
        val original = originalFrame()
        val composed = split(backgroundSubjectArea = Color.YELLOW)

        val fusedBackgroundOnly = CloudLayerSetCompositor.compose(
            subject = null,
            background = pixelsOf(composed.background),
            mask = fixedMask(),
            width = width,
            height = height
        )
        val after = blend(original, fusedBackgroundOnly)

        for (x in 0 until width / 2) {
            assertEquals(
                "Hard subject pixel x=$x must be identical before and after a background-only edit",
                pixel(original, x, 10),
                pixel(after, x, 10)
            )
        }
        assertNear(Color.GREEN, pixel(after, 75, 10))
        composed.release()
    }

    @Test
    fun shouldUseTheNativeSubjectLayer_andNeverTheBaseHole_whenBothRolesArePresent() {
        val original = originalFrame()
        val composed = split(backgroundSubjectArea = Color.YELLOW)

        val fused = CloudLayerSetCompositor.compose(
            subject = pixelsOf(composed.subject),
            background = pixelsOf(composed.background),
            mask = fixedMask(),
            width = width,
            height = height
        )
        val after = blend(original, fused)

        assertNear(Color.RED, pixel(after, 10, 10))
        assertNear(Color.GREEN, pixel(after, 75, 10))
        composed.release()
    }

    @Test
    fun shouldKeepTheBackgroundRegionUntouched_whenOnlyTheSubjectIsReplaced() {
        val original = originalFrame()
        val composed = split(backgroundSubjectArea = Color.YELLOW)

        val fusedSubjectOnly = CloudLayerSetCompositor.compose(
            subject = pixelsOf(composed.subject),
            background = null,
            mask = fixedMask(),
            width = width,
            height = height
        )
        val after = blend(original, fusedSubjectOnly)

        for (x in width / 2 until width) {
            assertEquals(
                "Hard background pixel x=$x must not move when only the subject changes",
                pixel(original, x, 10),
                pixel(after, x, 10)
            )
        }
        assertNear(Color.RED, pixel(after, 10, 10))
        composed.release()
    }

    /** Original frame: blue subject, magenta background. */
    private fun originalFrame(): IntArray = IntArray(width * height) { index ->
        if (index % width < width / 2) Color.BLUE else Color.MAGENTA
    }

    private fun pixel(frame: IntArray, x: Int, y: Int): Int = frame[y * width + x]

    private fun fixedMask(): FloatArray = FloatArray(width * height) { index ->
        if (index % width < width / 2) 1.0f else 0.0f
    }

    /**
     * Native split: the base paints the whole frame with [backgroundSubjectArea] and green; the
     * subject layer offers red only over the subject bounds.
     */
    private fun split(backgroundSubjectArea: Int): ComposedSplit {
        val baseBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            for (y in 0 until height) {
                for (x in 0 until width) {
                    setPixel(x, y, if (x < width / 2) backgroundSubjectArea else Color.GREEN)
                }
            }
        }
        val base = ArkSplitDecodedLayer(
            descriptor = descriptor("base", null),
            bitmap = baseBitmap,
            sourceWidth = width,
            sourceHeight = height
        )
        val personBitmap = Bitmap.createBitmap(width / 2, height, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.RED)
        }
        val person = ArkSplitDecodedLayer(
            descriptor = descriptor("person", ArkSplitBounds(0, 0, width / 2, height)),
            bitmap = personBitmap,
            sourceWidth = width / 2,
            sourceHeight = height
        )
        val plan = ArkSplitPlan(
            base = base,
            subjectLayers = listOf(person),
            backgroundLayers = emptyList(),
            decisions = emptyList()
        )
        val composed = ArkSplitComposer.compose(plan, width, height)
        assertNotNull("The composer must produce both role buffers", composed)
        baseBitmap.recycle()
        personBitmap.recycle()
        return ComposedSplit(composed!!)
    }

    private fun descriptor(name: String, bounds: ArkSplitBounds?) = ArkSplitLayerDescriptor(
        name = name,
        zIndex = if (bounds == null) 0 else 1,
        bounds = bounds,
        payload = ArkSplitPayload.Inline(ByteArray(0))
    )

    private fun pixelsOf(bitmap: Bitmap): CloudLayerPixels {
        val argb = IntArray(width * height)
        bitmap.getPixels(argb, 0, width, 0, 0, width, height)
        return CloudLayerPixels(width, height, argb, coverage = null, opacity = 1.0f)
    }

    /** Straight-alpha blend of the fused layer over the original frame. */
    private fun blend(original: IntArray, layer: CloudLayerPixels?): IntArray {
        if (layer == null) return original.copyOf()
        return IntArray(original.size) { index ->
            val factor = Color.alpha(layer.argb[index]) / 255.0f * layer.opacity
            if (factor <= 0.0f) {
                original[index]
            } else {
                mix(original[index], layer.argb[index], factor)
            }
        }
    }

    private fun mix(from: Int, to: Int, factor: Float): Int {
        fun channel(source: Int, target: Int, extract: (Int) -> Int): Int =
            (extract(source) + (extract(target) - extract(source)) * factor).toInt().coerceIn(0, 255)
        return Color.argb(
            channel(from, to) { Color.alpha(it) },
            channel(from, to) { Color.red(it) },
            channel(from, to) { Color.green(it) },
            channel(from, to) { Color.blue(it) }
        )
    }

    private fun assertNear(expected: Int, actual: Int) {
        assertEquals("red", Color.red(expected).toDouble(), Color.red(actual).toDouble(), TOLERANCE)
        assertEquals("green", Color.green(expected).toDouble(), Color.green(actual).toDouble(), TOLERANCE)
        assertEquals("blue", Color.blue(expected).toDouble(), Color.blue(actual).toDouble(), TOLERANCE)
    }

    private companion object {
        const val TOLERANCE = 8.0
    }

    private class ComposedSplit(private val composed: ArkSplitComposed) {
        val subject: Bitmap get() = composed.subject
        val background: Bitmap get() = composed.background

        fun release() {
            if (!composed.subject.isRecycled) composed.subject.recycle()
            if (!composed.background.isRecycled) composed.background.recycle()
        }
    }
}
