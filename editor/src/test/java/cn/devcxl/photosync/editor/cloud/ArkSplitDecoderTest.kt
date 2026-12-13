package cn.devcxl.photosync.editor.cloud

import android.graphics.Bitmap
import android.graphics.Color

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Seam under test: [ArkSplitDecoder] — the provider-controlled sizes that reach the heap, and the
 * bounds that tell the composer where a layer belongs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArkSplitDecoderTest {

    @Test
    fun shouldSampleDownToTheCompositionFrame_whenTheProviderReturnsABiggerBase() {
        val parsed = parsed(base(800, 600), layer("person", 100, 50, 300, 200))

        val decoded = ArkSplitDecoder(
            frameLongEdgePx = 200,
            framePixels = 200L * 150L
        ).decode(parsed) as ArkSplitDecode.Ok

        assertEquals(200, decoded.base.bitmap.width)
        assertEquals(150, decoded.base.bitmap.height)
        assertTrue(decoded.layers.single().bitmap.width <= 200)
        decoded.base.bitmap.recycle()
        decoded.layers.forEach { it.bitmap.recycle() }
    }

    @Test
    fun shouldRejectLayer_whenItsBoundsFallOutsideTheBase() {
        val parsed = parsed(base(100, 100), layer("person", 10, 10, 180, 180))

        val decoded = ArkSplitDecoder(frameLongEdgePx = 128, framePixels = 128L * 128L).decode(parsed)

        assertEquals(ArkSplitDefect.BOUNDS_OUT_OF_RANGE, (decoded as ArkSplitDecode.Failed).defect)
    }

    @Test
    fun shouldRejectLayer_whenTheCumulativePixelBudgetIsExhausted() {
        val decoder = ArkSplitDecoder(
            frameLongEdgePx = 512,
            framePixels = 512L * 512L,
            budgetPixels = 15_000L
        )
        val parsed = parsed(
            base(100, 100),
            layer("first", 0, 0, 100, 100),
            layer("second", 50, 50, 100, 100)
        )

        val decoded = decoder.decode(parsed)

        assertEquals(ArkSplitDefect.PIXEL_BUDGET_EXCEEDED, (decoded as ArkSplitDecode.Failed).defect)
    }

    @Test
    fun shouldRejectLayer_whenThePayloadIsNotAnImage() {
        val parsed = ArkSplitParse.Ok(
            baseDescriptor(8, 6),
            listOf(
                ArkSplitLayerDescriptor(
                    name = "junk",
                    zIndex = 1,
                    bounds = ArkSplitBounds(0, 0, 4, 4),
                    payload = ArkSplitPayload.Inline("not an image".toByteArray())
                )
            )
        )

        val decoded = ArkSplitDecoder(frameLongEdgePx = 128, framePixels = 128L * 128L).decode(parsed)

        assertEquals(ArkSplitDefect.NOT_AN_IMAGE, (decoded as ArkSplitDecode.Failed).defect)
    }

    @Test
    fun shouldRejectLayer_whenItsAspectMatchesNeitherTheBaseNorItsBounds() {
        val parsed = parsed(
            base(200, 100),
            ArkSplitLayerDescriptor(
                name = "square",
                zIndex = 1,
                bounds = ArkSplitBounds(0, 0, 100, 50),
                payload = ArkSplitPayload.Inline(imageBytes(50, 50))
            )
        )

        val decoded = ArkSplitDecoder(frameLongEdgePx = 200, framePixels = 200L * 100L).decode(parsed)

        assertEquals(
            ArkSplitDefect.UNEXPECTED_LAYER_SIZE,
            (decoded as ArkSplitDecode.Failed).defect
        )
    }

    @Test
    fun shouldAdmitALayerWhoseAspectMatchesItsBounds_whenTheLayerIsACrop() {
        val parsed = parsed(
            base(200, 100),
            ArkSplitLayerDescriptor(
                name = "crop",
                zIndex = 1,
                bounds = ArkSplitBounds(0, 0, 100, 50),
                payload = ArkSplitPayload.Inline(imageBytes(100, 50, Color.GREEN))
            )
        )

        val decoded = ArkSplitDecoder(frameLongEdgePx = 200, framePixels = 200L * 100L).decode(parsed)

        assertTrue(decoded is ArkSplitDecode.Ok)
        (decoded as ArkSplitDecode.Ok).also {
            it.base.bitmap.recycle()
            it.layers.forEach { layer -> layer.bitmap.recycle() }
        }
    }

    private fun parsed(
        base: ArkSplitLayerDescriptor,
        vararg layers: ArkSplitLayerDescriptor
    ): ArkSplitParse.Ok = ArkSplitParse.Ok(base, layers.toList())

    private fun base(width: Int, height: Int): ArkSplitLayerDescriptor = baseDescriptor(width, height)

    private fun baseDescriptor(width: Int, height: Int): ArkSplitLayerDescriptor =
        ArkSplitLayerDescriptor(
            name = "base",
            zIndex = 0,
            bounds = null,
            payload = ArkSplitPayload.Inline(imageBytes(width, height, Color.BLUE))
        )

    private fun layer(name: String, left: Int, top: Int, right: Int, bottom: Int): ArkSplitLayerDescriptor =
        ArkSplitLayerDescriptor(
            name = name,
            zIndex = 1,
            bounds = ArkSplitBounds(left, top, right, bottom),
            payload = ArkSplitPayload.Inline(
                imageBytes(
                    width = (right - left).coerceAtMost(256),
                    height = (bottom - top).coerceAtMost(256),
                    format = Bitmap.CompressFormat.PNG
                )
            )
        )

    private fun imageBytes(
        width: Int,
        height: Int,
        color: Int = Color.RED
    ): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(color)
            val output = java.io.ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            return output.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }
}
