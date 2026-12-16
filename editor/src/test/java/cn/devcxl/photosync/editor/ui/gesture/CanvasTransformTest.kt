package cn.devcxl.photosync.editor.ui.gesture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

import cn.devcxl.photosync.editor.render.CanvasLetterbox
import cn.devcxl.photosync.editor.render.CanvasRect

/**
 * Seam under test: canvas zoom/pan state that two-finger gestures drive in every tool mode.
 */
class CanvasTransformTest {

    @Test
    fun shouldStayAtFullFrame_whenNoGestureHasHappened() {
        assertTrue(CanvasTransform().isIdentity)
    }

    @Test
    fun shouldClampScaleIntoTheSupportedRange_whenPinchingHard() {
        val zoomedIn = CanvasTransform().pinch(scaleFactor = 40.0f, focusX = 0.5f, focusY = 0.5f)
        assertEquals(CanvasTransform.MAX_SCALE, zoomedIn.scale, 1e-4f)

        val zoomedOut = CanvasTransform(scale = 2.0f).pinch(scaleFactor = 0.01f, focusX = 0.5f, focusY = 0.5f)
        assertEquals(CanvasTransform.MIN_SCALE, zoomedOut.scale, 1e-4f)
        assertEquals(0.0f, zoomedOut.offsetX, 1e-4f)
        assertEquals(0.0f, zoomedOut.offsetY, 1e-4f)
    }

    @Test
    fun shouldKeepTheFocusPointAnchored_whenPinchingOffCentre() {
        // A focus at the left edge must push the content right so that point stays put.
        val pinch = CanvasTransform().pinch(scaleFactor = 2.0f, focusX = 0.0f, focusY = 0.5f)
        assertEquals(2.0f, pinch.scale, 1e-4f)
        assertTrue("content must shift inward", pinch.offsetX < 0.0f)
        assertEquals(0.0f, pinch.offsetY, 1e-4f)
    }

    @Test
    fun shouldClampOffsets_whenPanningPastTheImageEdge() {
        val panned = CanvasTransform(scale = 2.0f).pan(deltaX = 5.0f, deltaY = -5.0f)
        assertEquals(0.5f, panned.offsetX, 1e-4f)
        assertEquals(-0.5f, panned.offsetY, 1e-4f)
    }

    @Test
    fun shouldReturnToFitToScreen_whenReset() {
        val transformed = CanvasTransform(scale = 3.0f, offsetX = 0.3f, offsetY = -0.2f)
        assertFalse(transformed.isIdentity)
        assertTrue(transformed.reset().isIdentity)
    }

    @Test
    fun shouldIgnoreNonFiniteGestures_whenPinchingOrPanning() {
        val base = CanvasTransform(scale = 2.0f, offsetX = 0.1f, offsetY = 0.1f)
        assertEquals(base, base.pinch(Float.NaN, 0.5f, 0.5f))
        assertEquals(base, base.pinch(0.0f, 0.5f, 0.5f))
        assertEquals(base, base.pan(Float.POSITIVE_INFINITY, 0.0f))
    }

    @Test
    fun shouldNormalizePinchFocusAgainstCanvasOrigin_whenPinchingAtOffsetPixels() {
        val rect = CanvasRect(x = 32f, y = 68f, width = 476f, height = 276f)
        val pixelFocusX = rect.x + rect.width * 0.25f
        val pixelFocusY = rect.y + rect.height * 0.75f

        val fromPixels = CanvasTransform().pinchAt(2.0f, pixelFocusX, pixelFocusY, rect)
        val fromNormalized = CanvasTransform().pinch(2.0f, 0.25f, 0.75f)

        assertEquals(fromNormalized, fromPixels)
        assertEquals(
            fromNormalized.offsetX,
            fromPixels.offsetX,
            1e-4f
        )
        assertEquals(
            fromNormalized.offsetY,
            fromPixels.offsetY,
            1e-4f
        )
    }

    @Test
    fun shouldNormalizePanPixelsByCanvasRectSize_whenCanvasRectHasOffset() {
        val rect = CanvasRect(x = 32f, y = 68f, width = 476f, height = 276f)
        val fromPixels = CanvasTransform(scale = 2f).panByPixels(47.6f, -27.6f, rect)
        val fromNormalized = CanvasTransform(scale = 2f).pan(0.1f, -0.1f)

        assertEquals(fromNormalized.scale, fromPixels.scale, 1e-4f)
        assertEquals(fromNormalized.offsetX, fromPixels.offsetX, 1e-4f)
        assertEquals(fromNormalized.offsetY, fromPixels.offsetY, 1e-4f)
    }


    @Test
    fun shouldPreserveRelativeZoomAndImageSpaceCenter_whenCanvasRectResizes() {
        val oldRects = listOf(
            CanvasRect(0f, 44f, 348f, 276f),
            CanvasRect(32f, 68f, 476f, 276f),
            CanvasRect(0f, 44f, 668f, 596f)
        )
        val newRects = listOf(
            CanvasRect(0f, 44f, 508f, 316f),
            CanvasRect(32f, 68f, 476f, 276f),
            CanvasRect(16f, 52f, 300f, 240f),
            CanvasRect(0f, 44f, 668f, 596f)
        )
        val aspects = listOf(1.0f, 1.5f, 9f / 16f, 3.0f)
        val transforms = listOf(
            CanvasTransform(scale = 2.5f, offsetX = 0.15f, offsetY = -0.12f),
            CanvasTransform(scale = 4.0f, offsetX = -0.2f, offsetY = 0.1f)
        )

        oldRects.forEach { oldRect ->
            newRects.forEach { newRect ->
                aspects.forEach { aspect ->
                    transforms.forEach { transform ->
                        val oldImage = CanvasLetterbox.imageRect(
                            oldRect,
                            aspect,
                            transform.scale,
                            transform.offsetX,
                            transform.offsetY
                        )
                        val oldU = (oldRect.x + oldRect.width / 2f - oldImage.x) / oldImage.width
                        val oldV = (oldRect.y + oldRect.height / 2f - oldImage.y) / oldImage.height

                        val resized = transform.resized(oldRect, newRect, aspect)

                        assertEquals(
                            "relative zoom must be kept for old=$oldRect new=$newRect aspect=$aspect",
                            transform.scale,
                            resized.scale,
                            1e-4f
                        )
                        val limit = ((resized.scale - 1f) / 2f).coerceAtLeast(0f)
                        assertTrue(kotlin.math.abs(resized.offsetX) <= limit + 1e-4f)
                        assertTrue(kotlin.math.abs(resized.offsetY) <= limit + 1e-4f)

                        val newImage = CanvasLetterbox.imageRect(
                            newRect,
                            aspect,
                            resized.scale,
                            resized.offsetX,
                            resized.offsetY
                        )
                        val newU = (newRect.x + newRect.width / 2f - newImage.x) / newImage.width
                        val newV = (newRect.y + newRect.height / 2f - newImage.y) / newImage.height
                        assertEquals(
                            "image-space centre u must survive old=$oldRect new=$newRect aspect=$aspect",
                            oldU,
                            newU,
                            1e-3f
                        )
                        assertEquals(
                            "image-space centre v must survive old=$oldRect new=$newRect aspect=$aspect",
                            oldV,
                            newV,
                            1e-3f
                        )
                        assertEquals(aspect, newImage.width / newImage.height, 1e-3f)
                    }
                }
            }
        }
    }

    @Test
    fun shouldOnlyRecenter_whenTransformIsAtFit() {
        val oldRect = CanvasRect(0f, 44f, 348f, 276f)
        val newRect = CanvasRect(32f, 68f, 476f, 276f)

        val fit = CanvasTransform().resized(oldRect, newRect, imageAspect = 1.5f)
        assertEquals(CanvasTransform(), fit)
        assertTrue(fit.isIdentity)

        val dirtyFit = CanvasTransform(scale = 1f, offsetX = 0.3f, offsetY = -0.2f)
            .resized(oldRect, newRect, imageAspect = 1.5f)
        assertTrue(dirtyFit.isIdentity)
    }

    @Test
    fun shouldClampResizedTransform_whenCenterMathExceedsNewBounds() {
        val oldRect = CanvasRect(0f, 44f, 900f, 300f)
        val newRect = CanvasRect(0f, 44f, 300f, 300f)
        val zoomed = CanvasTransform(scale = 2.0f, offsetX = 0.5f, offsetY = 0.0f)

        val resized = zoomed.resized(oldRect, newRect, imageAspect = 1.0f)
        val limit = (resized.scale - 1f) / 2f
        assertEquals(2.0f, resized.scale, 1e-4f)
        assertEquals(limit, resized.offsetX, 1e-4f)
        assertEquals(0f, resized.offsetY, 1e-4f)

        val overZoomed = CanvasTransform(scale = 20f, offsetX = 0.5f, offsetY = 0.5f)
            .resized(oldRect, newRect, imageAspect = 1.0f)
        assertEquals(CanvasTransform.MAX_SCALE, overZoomed.scale, 1e-4f)
        val maxLimit = (CanvasTransform.MAX_SCALE - 1f) / 2f
        assertTrue(kotlin.math.abs(overZoomed.offsetX) <= maxLimit + 1e-4f)
        assertTrue(kotlin.math.abs(overZoomed.offsetY) <= maxLimit + 1e-4f)
    }

    @Test
    fun shouldStayFiniteAndKeepZoom_whenResizingWithEmptyRectOrInvalidAspect() {
        val rect = CanvasRect(32f, 68f, 476f, 276f)
        val hidden = CanvasRect(32f, 68f, 0f, 276f)
        val zoomed = CanvasTransform(scale = 2.5f, offsetX = 0.2f, offsetY = -0.15f)

        val cases = listOf(
            zoomed.resized(CanvasRect.Empty, rect, 1.5f),
            zoomed.resized(rect, hidden, 1.5f),
            zoomed.resized(CanvasRect.Empty, hidden, 1.5f),
            zoomed.resized(rect, CanvasRect(0f, 44f, 508f, 316f), 0f),
            zoomed.resized(rect, CanvasRect(0f, 44f, 508f, 316f), Float.NaN),
            zoomed.resized(rect, CanvasRect(0f, 44f, 508f, 316f), -1f),
            zoomed.resized(rect, CanvasRect(0f, 44f, 508f, 316f), Float.POSITIVE_INFINITY)
        )
        cases.forEach { result ->
            assertEquals(2.5f, result.scale, 1e-4f)
            assertTrue(result.offsetX.isFinite())
            assertTrue(result.offsetY.isFinite())
            assertTrue(kotlin.math.abs(result.offsetX) <= 0.75f + 1e-4f)
            assertTrue(kotlin.math.abs(result.offsetY) <= 0.75f + 1e-4f)
        }
    }

    @Test
    fun shouldIgnoreRectBasedGestures_whenCanvasRectIsEmpty() {
        val base = CanvasTransform(scale = 2.0f, offsetX = 0.1f, offsetY = 0.1f)
        assertEquals(base, base.pinchAt(2f, 10f, 10f, CanvasRect(32f, 68f, 0f, 276f)))
        assertEquals(base, base.panByPixels(10f, 10f, CanvasRect.Empty))
    }
}
