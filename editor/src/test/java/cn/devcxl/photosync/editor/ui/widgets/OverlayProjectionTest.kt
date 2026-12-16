package cn.devcxl.photosync.editor.ui.widgets

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

import cn.devcxl.photosync.editor.domain.CropRect
import cn.devcxl.photosync.editor.render.CanvasRect
import cn.devcxl.photosync.editor.ui.gesture.CanvasTransform
import cn.devcxl.photosync.editor.ui.gesture.CropHandle

/**
 * Seam under test: [OverlayProjection] must project into the actual canvas rectangle, including a
 * non-zero window/parent origin, across different canvas sizes, zoom/pan transforms and brush radii.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OverlayProjectionTest {

    @Test
    fun shouldMapUvAndRectsIntoOffsetCanvasRect_whenFrameIsLetterboxed() {
        val projection = OverlayProjection()
        val canvas = CanvasRect(32f, 68f, 476f, 276f)

        assertTrue(projection.update(canvas, frameAspect = 1.5f, transform = CanvasTransform()))

        // 476x276 canvas is wider than 3:2, so the image is height-limited: 414x276.
        assertEquals(63f, projection.imageRect.left, TOL)
        assertEquals(68f, projection.imageRect.top, TOL)
        assertEquals(477f, projection.imageRect.right, TOL)
        assertEquals(344f, projection.imageRect.bottom, TOL)

        assertEquals(63f, projection.xOf(0f), TOL)
        assertEquals(477f, projection.xOf(1f), TOL)
        assertEquals(68f, projection.yOf(0f), TOL)
        assertEquals(344f, projection.yOf(1f), TOL)
        assertEquals(0.25f, projection.uOf(projection.xOf(0.25f)), TOL)
        assertEquals(0.75f, projection.vOf(projection.yOf(0.75f)), TOL)

        val crop = CropRect(0.25f, 0.25f, 0.75f, 0.75f)
        val pixels = projection.rectToPixels(crop)
        assertEquals(166.5f, pixels.left, TOL)
        assertEquals(137f, pixels.top, TOL)
        assertEquals(373.5f, pixels.right, TOL)
        assertEquals(275f, pixels.bottom, TOL)
    }

    @Test
    fun shouldHitTestAndDragCropHandlesInOffsetCanvasRect_whenZoomed() {
        val projection = OverlayProjection()
        val canvas = CanvasRect(32f, 68f, 476f, 276f)
        val transform = CanvasTransform(scale = 2f, offsetX = 0.1f, offsetY = 0f)
        assertTrue(projection.update(canvas, frameAspect = 1.5f, transform = transform))
        val crop = CropRect(0.2f, 0.2f, 0.8f, 0.8f)

        val topLeftX = projection.xOf(crop.left)
        val topLeftY = projection.yOf(crop.top)
        assertEquals(
            CropHandle.TOP_LEFT,
            projection.hitTestCrop(crop, topLeftX, topLeftY, radiusPx = 16f)
        )
        assertNotNull(projection.hitTestCrop(crop, projection.xOf(0.5f), projection.yOf(0.5f), 8f))
        assertNull(projection.hitTestCrop(crop, canvas.x + 1f, canvas.y + 1f, 4f))

        val stepU = 0.1f * projection.imageRect.width()
        val dragged = projection.dragCrop(
            cropRect = crop,
            handle = CropHandle.TOP_LEFT,
            stepX = stepU,
            stepY = 0.1f * projection.imageRect.height(),
            lockedAspect = null,
            frameAspect = 1.5f
        )
        assertNotNull(dragged)
        assertEquals(0.3f, checkNotNull(dragged).left, 1e-3f)
        assertEquals(0.3f, checkNotNull(dragged).top, 1e-3f)

        val pinX = projection.xOf(0f)
        val pinY = projection.yOf(0f)
        val quad = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
        assertEquals(0, projection.hitTestPin(quad, pinX, pinY, radiusPx = 12f))
        val draggedPin = projection.dragPin(
            quad,
            0,
            0.05f * projection.imageRect.width(),
            0.05f * projection.imageRect.height()
        )
        assertNotNull(draggedPin)
        assertEquals(0.05f, checkNotNull(draggedPin)[0], 1e-3f)
        assertEquals(0.05f, checkNotNull(draggedPin)[1], 1e-3f)
    }

    @Test
    fun shouldScaleBrushRadiusAndStraightenStepByCanvasRect() {
        val rects = listOf(
            CanvasRect(0f, 44f, 348f, 276f),
            CanvasRect(0f, 44f, 668f, 596f),
            CanvasRect(32f, 68f, 476f, 276f)
        )
        rects.forEach { canvas ->
            val projection = OverlayProjection()
            assertTrue(projection.update(canvas, 1.5f, CanvasTransform()))
            assertEquals(0.08f * projection.imageRect.width(), projection.radiusPx(0.08f), TOL)
            assertEquals(
                -0.25f * 90f,
                projection.straightenDeltaDegrees(canvas.width / 4f, 90f),
                1e-3f
            )
        }
    }

    @Test
    fun shouldReportInactiveProjection_whenCanvasRectIsEmpty() {
        val projection = OverlayProjection()
        val canvas = CanvasRect(32f, 68f, 0f, 276f)

        assertFalse(projection.update(canvas, 1.5f, CanvasTransform()))
        assertTrue(projection.imageRect.isEmpty)
        assertEquals(0f, projection.radiusPx(0.08f), TOL)
        assertEquals(0f, projection.straightenDeltaDegrees(50f, 90f), TOL)
        assertNull(projection.hitTestCrop(CropRect(), 100f, 100f, 10f))
        assertEquals(-1, projection.hitTestPin(floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f), 1f, 1f, 10f))
        assertNull(projection.dragCrop(CropRect(), CropHandle.MOVE, 1f, 1f, null, 1.5f))
        assertNull(projection.dragPin(floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f), 0, 1f, 1f))
    }

    @Test
    fun shouldKeepLegacyViewportOverloadOriginAtZero() {
        val projection = OverlayProjection()
        assertTrue(projection.update(476, 276, 1.5f, CanvasTransform()))
        assertEquals(31f, projection.imageRect.left, TOL)
        assertEquals(0f, projection.imageRect.top, TOL)
        assertEquals(445f, projection.imageRect.right, TOL)
        assertEquals(276f, projection.imageRect.bottom, TOL)
    }

    private companion object {
        const val TOL = 1e-3f
    }
}
