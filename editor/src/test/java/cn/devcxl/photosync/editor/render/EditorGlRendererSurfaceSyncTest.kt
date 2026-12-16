package cn.devcxl.photosync.editor.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Seam under test: [EditorGlRenderer] surface/geometry coordination without real GL.
 *
 * Main-thread rectangle publication only updates the requested geometry snapshot; the GL thread
 * applies the actual surface size to GL viewport/rectangle/transform in `onSurfaceChanged`, and a
 * frame is drawn only when the actual surface matches the published rectangle.
 */
class EditorGlRendererSurfaceSyncTest {

    @Test
    fun shouldNotMutateGlViewportWhenMainThreadPublishesCanvasRect() {
        val harness = GlHarness()
        val rect = CanvasRect(32f, 68f, 476f, 276f)
        val transform = CanvasViewportTransform(2.5f, 0.15f, -0.12f)

        harness.renderer.updateCanvasRect(rect)
        harness.publish(rect, transform)

        assertEquals(rect, harness.renderer.canvasRect)
        assertEquals("main publish must not call glViewport", emptyList<Pair<Int, Int>>(), harness.viewportCalls)
        assertEquals(1 to 1, harness.renderer.currentViewportSize)
        assertEquals(CanvasRect.Empty, harness.renderer.appliedCanvasRect)
        assertEquals(0, harness.redrawRequests)
        assertFalse(harness.pendingRender)

        harness.mainRequestRender()
        assertFalse("no surface yet must skip drawing", harness.drain())
        assertTrue(harness.drawn.isEmpty())
    }

    @Test
    fun shouldApplyActualSurfaceSizeOnGlThreadAndDrawOneConsistentFrame() {
        val harness = GlHarness()
        val rect = CanvasRect(32f, 68f, 476f, 276f)
        val transform = CanvasViewportTransform(2.5f, 0.15f, -0.12f)
        harness.publish(rect, transform)

        harness.surface(476, 276)

        assertEquals(listOf(476 to 276), harness.viewportCalls)
        assertEquals(1, harness.redrawRequests)
        assertEquals(rect, harness.renderer.appliedCanvasRect)
        assertEquals(transform, harness.renderer.appliedCanvasTransform)
        assertEquals(476 to 276, harness.renderer.currentViewportSize)
        assertTrue(harness.pendingRender)

        assertTrue(harness.drain())
        assertEquals(1, harness.drawn.size)
        val frame = harness.drawn.single()
        assertEquals(476, frame.viewportWidth)
        assertEquals(276, frame.viewportHeight)
        assertEquals(rect, frame.canvasRect)
        assertEquals(transform, frame.transform)
        assertFrameLetterboxMatches(frame, imageAspect = 1.5f)

        // Duplicate callback after drawing must not request or produce another frame.
        harness.surface(476, 276)
        assertEquals(1, harness.redrawRequests)
        assertFalse(harness.pendingRender)
        assertFalse(harness.drain())

        // A same-size transform change draws with the existing surface size and viewport.
        val nextTransform = CanvasViewportTransform(1.75f, 0.1f, 0.05f)
        harness.renderer.canvasTransform = nextTransform
        harness.mainRequestRender()
        assertTrue(harness.drain())
        assertEquals(2, harness.drawn.size)
        assertEquals(nextTransform, harness.drawn.last().transform)
        assertEquals(listOf(476 to 276), harness.viewportCalls)
        assertEquals(1, harness.redrawRequests)

        // Main-thread rectangle publication after surface setup still leaves GL state untouched.
        val pendingRect = CanvasRect(40f, 72f, 348f, 240f)
        harness.renderer.updateCanvasRect(pendingRect)
        assertEquals(pendingRect, harness.renderer.canvasRect)
        assertEquals(listOf(476 to 276), harness.viewportCalls)
        assertEquals(476 to 276, harness.renderer.currentViewportSize)
        assertEquals(rect, harness.renderer.appliedCanvasRect)
    }

    @Test
    fun shouldSkipEarlyMainRedrawUntilMatchingSurfaceArrives_andDrawOnce() {
        val harness = GlHarness()
        val oldRect = CanvasRect(32f, 68f, 476f, 276f)
        val oldTransform = CanvasViewportTransform()
        harness.publish(oldRect, oldTransform)
        harness.surface(476, 276)
        assertTrue(harness.drain())
        harness.drawn.clear()
        val baseRedrawRequests = harness.redrawRequests

        val newRect = CanvasRect(32f, 68f, 348f, 276f)
        val newTransform = CanvasViewportTransform(2.0f, 0.2f, -0.1f)
        harness.publish(newRect, newTransform)
        harness.mainRequestRender()

        // A late callback for the old surface must not request a frame or draw stale geometry.
        harness.surface(476, 276)
        assertEquals(baseRedrawRequests, harness.redrawRequests)
        assertFalse("early main redraw must skip while surface is old", harness.drain())
        assertTrue(harness.drawn.isEmpty())

        // The matching surface callback applies the new size and requests the single frame.
        harness.surface(348, 276)
        assertEquals(baseRedrawRequests + 1, harness.redrawRequests)
        assertTrue(harness.drain())
        assertEquals(1, harness.drawn.size)
        val frame = harness.drawn.single()
        assertEquals(348, frame.viewportWidth)
        assertEquals(276, frame.viewportHeight)
        assertEquals(newRect, frame.canvasRect)
        assertEquals(newTransform, frame.transform)
        assertFrameLetterboxMatches(frame, imageAspect = 1.5f)

        // A repeated matching surface callback must not schedule another frame.
        harness.surface(348, 276)
        assertEquals(baseRedrawRequests + 1, harness.redrawRequests)
        assertFalse(harness.drain())
    }

    @Test
    fun shouldIgnoreDuplicateAndOutOfOrderSurfaceCallbacksWithoutMismatchedFrames() {
        val harness = GlHarness()
        val rect = CanvasRect(32f, 68f, 348f, 276f)
        val transform = CanvasViewportTransform(2.0f, 0.2f, -0.1f)
        harness.publish(rect, transform)

        harness.surface(348, 276)
        harness.surface(348, 276)
        assertEquals("duplicate callback before draw must coalesce", 1, harness.redrawRequests)
        assertTrue(harness.drain())
        assertEquals(1, harness.drawn.size)
        harness.surface(348, 276)
        assertEquals("duplicate callback after draw must be ignored", 1, harness.redrawRequests)

        // A stale out-of-order surface size changes the real viewport but cannot draw published rect.
        harness.surface(476, 276)
        assertEquals(1, harness.redrawRequests)
        assertEquals(476 to 276, harness.renderer.currentViewportSize)
        harness.mainRequestRender()
        assertFalse("published 348x276 must not draw on a 476x276 surface", harness.drain())
        assertEquals(1, harness.drawn.size)

        // Returning to the matching surface requests and draws exactly one consistent frame.
        harness.surface(348, 276)
        assertEquals(2, harness.redrawRequests)
        assertTrue(harness.drain())
        assertEquals(2, harness.drawn.size)
        val frame = harness.drawn.last()
        assertEquals(348, frame.viewportWidth)
        assertEquals(276, frame.viewportHeight)
        assertEquals(rect, frame.canvasRect)
        assertEquals(transform, frame.transform)
    }

    @Test
    fun shouldHandleHiddenShrinkGrowAndAspectChangesSafely() {
        val harness = GlHarness()
        val initialRect = CanvasRect(32f, 68f, 476f, 276f)
        val initialTransform = CanvasViewportTransform()
        harness.publish(initialRect, initialTransform)
        harness.surface(476, 276)
        assertTrue(harness.drain())
        assertEquals(1, harness.drawn.size)

        // Hidden canvas: queued redraws are skipped and the applied rect stays empty.
        val hiddenRect = CanvasRect(32f, 68f, 0f, 276f)
        harness.publish(hiddenRect, CanvasViewportTransform(2f, 0.1f, -0.1f))
        harness.mainRequestRender()
        assertFalse(harness.drain())
        harness.surface(476, 276)
        assertTrue(harness.renderer.appliedCanvasRect.isEmpty)
        assertEquals(1, harness.drawn.size)

        // Grow with an aspect ratio change.
        val grownRect = CanvasRect(32f, 68f, 508f, 316f)
        val grownTransform = CanvasViewportTransform(1.8f, 0.15f, -0.12f)
        harness.publish(grownRect, grownTransform)
        harness.mainRequestRender()
        assertFalse(harness.drain())
        harness.surface(508, 316)
        assertTrue(harness.drain())
        assertEquals(2, harness.drawn.size)
        assertEquals(grownRect, harness.drawn.last().canvasRect)
        assertEquals(grownTransform, harness.drawn.last().transform)
        assertEquals(508, harness.drawn.last().viewportWidth)
        assertEquals(316, harness.drawn.last().viewportHeight)

        // Shrink with another aspect ratio and offset origin.
        val shrunkRect = CanvasRect(16f, 52f, 300f, 240f)
        val shrunkTransform = CanvasViewportTransform(2.4f, -0.2f, 0.1f)
        harness.publish(shrunkRect, shrunkTransform)
        harness.surface(300, 240)
        assertTrue(harness.drain())
        assertEquals(3, harness.drawn.size)
        val shrunk = harness.drawn.last()
        assertEquals(shrunkRect, shrunk.canvasRect)
        assertEquals(shrunkTransform, shrunk.transform)
        assertEquals(300, shrunk.viewportWidth)
        assertEquals(240, shrunk.viewportHeight)

        // Degenerate surface size is coerced safely and never draws a mismatched frame.
        harness.surface(0, 0)
        assertEquals(1 to 1, harness.renderer.currentViewportSize)
        harness.mainRequestRender()
        assertFalse(harness.drain())
        assertEquals(3, harness.drawn.size)
    }

    private fun assertFrameLetterboxMatches(frame: CanvasFrameGeometry, imageAspect: Float) {
        val image = CanvasLetterbox.imageRect(
            canvasRect = frame.canvasRect,
            imageAspect = imageAspect,
            rawScale = frame.transform.scale,
            offsetX = frame.transform.offsetX,
            offsetY = frame.transform.offsetY
        )
        val expectedScale = CanvasLetterbox.scale(
            imageAspect = imageAspect,
            viewAspect = frame.canvasRect.width / frame.canvasRect.height,
            rawZoom = frame.transform.scale
        )
        assertEquals(frame.viewportWidth.toFloat(), frame.canvasRect.width, 1e-4f)
        assertEquals(frame.viewportHeight.toFloat(), frame.canvasRect.height, 1e-4f)
        assertEquals(
            frame.viewportWidth.toFloat() / frame.viewportHeight,
            frame.canvasRect.width / frame.canvasRect.height,
            1e-4f
        )
        assertEquals(imageAspect, image.width / image.height, 1e-3f)
        assertEquals(frame.canvasRect.width * expectedScale.first, image.width, 1e-3f)
        assertEquals(frame.canvasRect.height * expectedScale.second, image.height, 1e-3f)
        assertTrue(image.width > 0f && image.height > 0f)
    }

    private class GlHarness {
        val viewportCalls = mutableListOf<Pair<Int, Int>>()
        val drawn = mutableListOf<CanvasFrameGeometry>()
        var redrawRequests = 0
        var pendingRender = false

        val renderer = EditorGlRenderer { width, height ->
            viewportCalls += width to height
        }.apply {
            requestSurfaceRedraw = {
                redrawRequests++
                pendingRender = true
            }
            frameDrawSeam = { geometry -> drawn += geometry }
        }

        fun publish(canvasRect: CanvasRect, transform: CanvasViewportTransform) {
            renderer.updateCanvasGeometry(canvasRect, transform)
        }

        fun mainRequestRender() {
            pendingRender = true
        }

        fun surface(width: Int, height: Int) {
            renderer.onSurfaceChanged(null, width, height)
        }

        fun drain(): Boolean {
            if (!pendingRender) return false
            pendingRender = false
            val before = drawn.size
            renderer.onDrawFrame(null)
            return drawn.size > before
        }
    }
}
