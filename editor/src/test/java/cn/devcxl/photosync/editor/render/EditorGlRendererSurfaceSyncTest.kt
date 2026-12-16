package cn.devcxl.photosync.editor.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Seam under test: [EditorGlRenderer] surface/geometry coordination without real GL.
 *
 * The harness models the standard `GLSurfaceView`/GLThread contract: `onWindowResize` marks a
 * pending draw and size change, `onSurfaceChanged` applies the actual surface size, and the
 * framework immediately runs `onDrawFrame` for that pending resize. A transform-only update still
 * relies on the main-thread `requestRender` pending flag.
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
        assertFalse(harness.pendingRender)

        harness.mainRequestRender()
        assertEquals("no surface yet must skip drawing", 0, harness.glThreadStep())
        assertTrue(harness.drawn.isEmpty())
    }

    @Test
    fun shouldApplyActualSurfaceSizeOnGlThreadAndDrawOneConsistentFrame() {
        val harness = GlHarness()
        val rect = CanvasRect(32f, 68f, 476f, 276f)
        val transform = CanvasViewportTransform(2.5f, 0.15f, -0.12f)
        harness.publish(rect, transform)

        harness.windowResize(476, 276)
        assertEquals("frame is drawn by the GLThread pass", 0, harness.drawn.size)
        assertEquals(1, harness.glThreadStep())

        assertEquals(listOf(476 to 276), harness.viewportCalls)
        assertEquals(476 to 276, harness.renderer.currentViewportSize)
        assertEquals(rect, harness.renderer.appliedCanvasRect)
        assertEquals(transform, harness.renderer.appliedCanvasTransform)
        assertFalse(harness.pendingRender)
        assertEquals(1, harness.drawn.size)
        val frame = harness.drawn.single()
        assertEquals(476, frame.viewportWidth)
        assertEquals(276, frame.viewportHeight)
        assertEquals(rect, frame.canvasRect)
        assertEquals(transform, frame.transform)
        assertFrameLetterboxMatches(frame, imageAspect = 1.5f)

        // No duplicate frame from the same surface state.
        assertEquals(0, harness.glThreadStep())
        assertEquals(1, harness.drawn.size)

        // Main-thread rectangle publication after surface setup still leaves GL state untouched.
        val pendingRect = CanvasRect(40f, 72f, 348f, 240f)
        harness.renderer.updateCanvasRect(pendingRect)
        assertEquals(pendingRect, harness.renderer.canvasRect)
        assertEquals(listOf(476 to 276), harness.viewportCalls)
        assertEquals(476 to 276, harness.renderer.currentViewportSize)
        assertEquals(rect, harness.renderer.appliedCanvasRect)
    }

    @Test
    fun shouldDrawOneFrame_whenOnlyTransformChangesWithoutSurfaceChange() {
        val harness = GlHarness()
        val rect = CanvasRect(32f, 68f, 476f, 276f)
        harness.publish(rect, CanvasViewportTransform())
        harness.windowResize(476, 276)
        assertEquals(1, harness.glThreadStep())
        assertEquals(1, harness.drawn.size)

        val nextTransform = CanvasViewportTransform(1.75f, 0.1f, 0.05f)
        harness.renderer.canvasTransform = nextTransform
        harness.mainRequestRender()
        assertEquals(1, harness.glThreadStep())

        assertEquals(2, harness.drawn.size)
        assertEquals(nextTransform, harness.drawn.last().transform)
        assertEquals(476 to 276, harness.drawn.last().viewportWidth to harness.drawn.last().viewportHeight)
        assertEquals(listOf(476 to 276), harness.viewportCalls)
        assertFalse(harness.pendingRender)
        assertEquals(0, harness.glThreadStep())
    }

    @Test
    fun shouldDrawExactlyOneFrame_whenResizeMatchesSurface() {
        val harness = GlHarness()
        val oldRect = CanvasRect(32f, 68f, 476f, 276f)
        harness.publish(oldRect, CanvasViewportTransform())
        harness.windowResize(476, 276)
        assertEquals(1, harness.glThreadStep())
        assertEquals(1, harness.drawn.size)

        val newRect = CanvasRect(32f, 68f, 348f, 276f)
        val newTransform = CanvasViewportTransform(2.0f, 0.2f, -0.1f)
        harness.publish(newRect, newTransform)
        // The main-thread redraw request may already be pending before layout reports the resize.
        harness.mainRequestRender()
        harness.windowResize(348, 276)

        assertEquals("matching resize must draw exactly one frame", 1, harness.glThreadStep())
        assertEquals(2, harness.drawn.size)
        val frame = harness.drawn.last()
        assertEquals(348, frame.viewportWidth)
        assertEquals(276, frame.viewportHeight)
        assertEquals(newRect, frame.canvasRect)
        assertEquals(newTransform, frame.transform)
        assertFrameLetterboxMatches(frame, imageAspect = 1.5f)
        assertFalse("renderer must not leave a second frame pending", harness.pendingRender)
        assertEquals(0, harness.glThreadStep())
        assertEquals(2, harness.drawn.size)
    }

    @Test
    fun shouldSkipEarlyMainRedrawUntilMatchingSurfaceArrives_andDrawOnce() {
        val harness = GlHarness()
        val oldRect = CanvasRect(32f, 68f, 476f, 276f)
        harness.publish(oldRect, CanvasViewportTransform())
        harness.windowResize(476, 276)
        assertEquals(1, harness.glThreadStep())
        harness.drawn.clear()

        val newRect = CanvasRect(32f, 68f, 348f, 276f)
        val newTransform = CanvasViewportTransform(2.0f, 0.2f, -0.1f)
        harness.publish(newRect, newTransform)
        harness.mainRequestRender()

        // Early main redraw happens while the actual surface still has the old size.
        assertEquals(0, harness.glThreadStep())
        assertTrue(harness.drawn.isEmpty())

        // A late callback for the old surface must also skip drawing stale geometry.
        harness.windowResize(476, 276)
        assertEquals(0, harness.glThreadStep())
        assertTrue(harness.drawn.isEmpty())

        // The matching surface pass draws exactly one consistent frame.
        harness.windowResize(348, 276)
        assertEquals(1, harness.glThreadStep())
        assertEquals(1, harness.drawn.size)
        val frame = harness.drawn.single()
        assertEquals(348, frame.viewportWidth)
        assertEquals(276, frame.viewportHeight)
        assertEquals(newRect, frame.canvasRect)
        assertEquals(newTransform, frame.transform)
        assertFrameLetterboxMatches(frame, imageAspect = 1.5f)

        assertEquals(0, harness.glThreadStep())
        assertFalse(harness.pendingRender)
    }

    @Test
    fun shouldIgnoreDuplicateAndOutOfOrderSurfaceCallbacksWithoutMismatchedFrames() {
        val harness = GlHarness()
        val rect = CanvasRect(32f, 68f, 348f, 276f)
        val transform = CanvasViewportTransform(2.0f, 0.2f, -0.1f)
        harness.publish(rect, transform)
        harness.windowResize(348, 276)
        assertEquals(1, harness.glThreadStep())
        assertEquals(1, harness.drawn.size)
        val viewportCallCount = harness.viewportCalls.size

        // Direct duplicate callbacks without a pending framework frame must not draw or re-issue GL.
        harness.renderer.onSurfaceChanged(null, 348, 276)
        harness.renderer.onSurfaceChanged(null, 348, 276)
        assertEquals(0, harness.glThreadStep())
        assertEquals(1, harness.drawn.size)
        assertEquals(viewportCallCount, harness.viewportCalls.size)

        // A repeated framework resize pass still draws one frame, never a second pending one.
        harness.windowResize(348, 276)
        assertEquals(1, harness.glThreadStep())
        assertEquals(2, harness.drawn.size)
        assertFalse(harness.pendingRender)
        assertEquals(0, harness.glThreadStep())

        // A stale out-of-order surface size can change the real viewport but cannot draw the
        // published 348x276 rect, and a following main redraw must still skip.
        harness.windowResize(476, 276)
        assertEquals(0, harness.glThreadStep())
        assertEquals(2, harness.drawn.size)
        assertEquals(476 to 276, harness.renderer.currentViewportSize)
        harness.mainRequestRender()
        assertEquals(0, harness.glThreadStep())
        assertEquals(2, harness.drawn.size)

        // Returning to the matching surface draws one consistent frame.
        harness.windowResize(348, 276)
        assertEquals(1, harness.glThreadStep())
        assertEquals(3, harness.drawn.size)
        val frame = harness.drawn.last()
        assertEquals(348, frame.viewportWidth)
        assertEquals(276, frame.viewportHeight)
        assertEquals(rect, frame.canvasRect)
        assertEquals(transform, frame.transform)
        assertEquals(0, harness.glThreadStep())
    }

    @Test
    fun shouldHandleHiddenShrinkGrowAndAspectChangesSafely() {
        val harness = GlHarness()
        val initialRect = CanvasRect(32f, 68f, 476f, 276f)
        val initialTransform = CanvasViewportTransform()
        harness.publish(initialRect, initialTransform)
        harness.windowResize(476, 276)
        assertEquals(1, harness.glThreadStep())
        assertEquals(1, harness.drawn.size)

        // Hidden canvas: queued redraws are skipped and the applied rect stays empty.
        val hiddenRect = CanvasRect(32f, 68f, 0f, 276f)
        harness.publish(hiddenRect, CanvasViewportTransform(2f, 0.1f, -0.1f))
        harness.mainRequestRender()
        assertEquals(0, harness.glThreadStep())
        harness.windowResize(476, 276)
        assertEquals(0, harness.glThreadStep())
        assertTrue(harness.renderer.appliedCanvasRect.isEmpty)
        assertEquals(1, harness.drawn.size)

        // Grow with an aspect ratio change.
        val grownRect = CanvasRect(32f, 68f, 508f, 316f)
        val grownTransform = CanvasViewportTransform(1.8f, 0.15f, -0.12f)
        harness.publish(grownRect, grownTransform)
        harness.mainRequestRender()
        assertEquals(0, harness.glThreadStep())
        harness.windowResize(508, 316)
        assertEquals(1, harness.glThreadStep())
        assertEquals(2, harness.drawn.size)
        assertEquals(grownRect, harness.drawn.last().canvasRect)
        assertEquals(grownTransform, harness.drawn.last().transform)
        assertEquals(508, harness.drawn.last().viewportWidth)
        assertEquals(316, harness.drawn.last().viewportHeight)

        // Shrink with another aspect ratio and offset origin.
        val shrunkRect = CanvasRect(16f, 52f, 300f, 240f)
        val shrunkTransform = CanvasViewportTransform(2.4f, -0.2f, 0.1f)
        harness.publish(shrunkRect, shrunkTransform)
        harness.windowResize(300, 240)
        assertEquals(1, harness.glThreadStep())
        assertEquals(3, harness.drawn.size)
        val shrunk = harness.drawn.last()
        assertEquals(shrunkRect, shrunk.canvasRect)
        assertEquals(shrunkTransform, shrunk.transform)
        assertEquals(300, shrunk.viewportWidth)
        assertEquals(240, shrunk.viewportHeight)

        // Degenerate surface size is coerced safely and never draws a mismatched frame.
        harness.windowResize(0, 0)
        assertEquals(0, harness.glThreadStep())
        assertEquals(1 to 1, harness.renderer.currentViewportSize)
        harness.mainRequestRender()
        assertEquals(0, harness.glThreadStep())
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
        var pendingRender = false
        private var pendingResize: Pair<Int, Int>? = null

        val renderer = EditorGlRenderer { width, height ->
            viewportCalls += width to height
        }.apply {
            frameDrawSeam = { geometry -> drawn += geometry }
        }

        fun publish(canvasRect: CanvasRect, transform: CanvasViewportTransform) {
            renderer.updateCanvasGeometry(canvasRect, transform)
        }

        fun mainRequestRender() {
            pendingRender = true
        }

        /** Mirrors `GLSurfaceView.onWindowResize`: pending render + size change. */
        fun windowResize(width: Int, height: Int) {
            pendingRender = true
            pendingResize = width to height
        }

        /**
         * One GLThread loop pass: a pending resize applies `onSurfaceChanged` and then runs the
         * framework-guaranteed `onDrawFrame`; otherwise a pending main render runs one draw.
         */
        fun glThreadStep(): Int {
            val before = drawn.size
            val resize = pendingResize
            if (resize != null) {
                pendingResize = null
                pendingRender = false
                renderer.onSurfaceChanged(null, resize.first, resize.second)
                renderer.onDrawFrame(null)
            } else if (pendingRender) {
                pendingRender = false
                renderer.onDrawFrame(null)
            }
            return drawn.size - before
        }
    }
}
