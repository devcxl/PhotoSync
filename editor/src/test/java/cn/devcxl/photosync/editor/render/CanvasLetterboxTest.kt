package cn.devcxl.photosync.editor.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Seam under test: pure canvas letterbox geometry that the GL preview and every tool overlay share.
 *
 * The rectangle can carry a non-zero parent/window origin and must keep the image's true aspect at
 * every canvas size and zoom/pan transform.
 */
class CanvasLetterboxTest {

    @Test
    fun shouldKeepTrueImageAspectAcrossCanvasSizesAndZoomLevels() {
        val canvasRects = listOf(
            CanvasRect(0f, 44f, 348f, 276f),
            CanvasRect(0f, 44f, 508f, 316f),
            CanvasRect(0f, 44f, 668f, 596f),
            CanvasRect(32f, 68f, 476f, 276f)
        )
        val imageAspects = listOf(1.0f, 1.5f, 4.0f / 3.0f, 9.0f / 16.0f, 3.0f)
        val zooms = listOf(1.0f, 1.5f, 3.0f)

        canvasRects.forEach { rect ->
            imageAspects.forEach { aspect ->
                zooms.forEach { zoom ->
                    val image = CanvasLetterbox.imageRect(
                        canvasRect = rect,
                        imageAspect = aspect,
                        rawScale = zoom,
                        offsetX = 0f,
                        offsetY = 0f
                    )
                    assertFalse(image.isEmpty)
                    assertEquals(
                        "aspect rect=$rect image=$aspect zoom=$zoom",
                        aspect,
                        image.width / image.height,
                        1e-3f
                    )
                    val centerX = rect.x + rect.width / 2.0f
                    val centerY = rect.y + rect.height / 2.0f
                    assertEquals(centerX, image.x + image.width / 2.0f, 1e-3f)
                    assertEquals(centerY, image.y + image.height / 2.0f, 1e-3f)
                    if (zoom == 1.0f) {
                        assertTrue(image.width <= rect.width + 1e-3f)
                        assertTrue(image.height <= rect.height + 1e-3f)
                        assertTrue(
                            "one axis must fill the canvas",
                            kotlin.math.abs(image.width - rect.width) < 1e-2f ||
                                kotlin.math.abs(image.height - rect.height) < 1e-2f
                        )
                    }
                }
            }
        }
    }

    @Test
    fun shouldPreserveCanvasOriginOffsetAndPanAnchor() {
        val rect = CanvasRect(32f, 68f, 476f, 276f)

        val fitted = CanvasLetterbox.imageRect(rect, 1.5f, 1f, 0f, 0f)
        assertEquals(63f, fitted.x, 1e-3f)
        assertEquals(68f, fitted.y, 1e-3f)
        assertEquals(414f, fitted.width, 1e-3f)
        assertEquals(276f, fitted.height, 1e-3f)

        val panned = CanvasLetterbox.imageRect(rect, 1.5f, 2f, 0.25f, -0.2f)
        val expectedCenterX = rect.x + rect.width / 2f + 0.25f * rect.width / 2f
        val expectedCenterY = rect.y + rect.height / 2f - (-0.2f) * rect.height / 2f
        assertEquals(expectedCenterX, panned.x + panned.width / 2f, 1e-3f)
        assertEquals(expectedCenterY, panned.y + panned.height / 2f, 1e-3f)
        assertEquals(1.5f, panned.width / panned.height, 1e-3f)
        assertEquals(828f, panned.width, 1e-3f)
        assertEquals(552f, panned.height, 1e-3f)
    }

    @Test
    fun shouldReturnEmptyImageRect_whenCanvasIsHiddenOrAspectInvalid() {
        assertTrue(CanvasLetterbox.imageRect(CanvasRect.Empty, 1.5f, 1f, 0f, 0f).isEmpty)
        assertTrue(
            CanvasLetterbox.imageRect(
                CanvasRect(32f, 68f, 0f, 276f),
                1.5f,
                1f,
                0f,
                0f
            ).isEmpty
        )
        assertTrue(CanvasLetterbox.imageRect(CanvasRect(0f, 44f, 476f, 276f), 0f, 1f, 0f, 0f).isEmpty)
        assertTrue(
            CanvasLetterbox.imageRect(CanvasRect(0f, 44f, 476f, 276f), Float.NaN, 1f, 0f, 0f).isEmpty
        )
    }

    @Test
    fun shouldMatchExistingScaleHelper_whenLetterboxingWideAndTallFrames() {
        val wide = CanvasLetterbox.scale(imageAspect = 2f, viewAspect = 1f, rawZoom = 1f)
        assertEquals(1f, wide.first, 1e-4f)
        assertEquals(0.5f, wide.second, 1e-4f)

        val tall = CanvasLetterbox.scale(imageAspect = 0.5f, viewAspect = 1f, rawZoom = 2f)
        assertEquals(1f, tall.first, 1e-4f)
        assertEquals(2f, tall.second, 1e-4f)
    }
}
