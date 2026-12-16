package cn.devcxl.photosync.editor.render

import org.junit.Assert.assertEquals
import org.junit.Test

import cn.devcxl.photosync.editor.domain.CropRect
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.GeometryOps
import cn.devcxl.photosync.editor.ui.gesture.CanvasTransform
import cn.devcxl.photosync.editor.ui.gesture.EditorTool
import cn.devcxl.photosync.editor.ui.panels.EditorPreviewGeometry

/**
 * Seam under test: the preview draw requests and the pure preview-geometry seam must agree with the
 * shared canvas letterbox transform for Before/After and every tool overlay.
 */
class PreviewCanvasAlignmentTest {

    @Test
    fun shouldUseTheSameTransformForBeforeAndAfterDrawRequests() {
        val request = frameRequest().copy(compareOriginal = false)
        val before = request.copy(compareOriginal = true)
        val frame = PreviewFrameInput(
            textureId = 1,
            isLinear = false,
            aspect = 1.5f,
            texelWidth = 1500,
            texelHeight = 1000
        )

        val editedDraw = PreviewDrawRequests.viewportPassB(request, frame, 0, 0f)
        val beforeDraw = PreviewDrawRequests.viewportPassB(before, frame, 0, 0f)

        assertEquals(editedDraw.scaleX, beforeDraw.scaleX, 1e-4f)
        assertEquals(editedDraw.scaleY, beforeDraw.scaleY, 1e-4f)
        assertEquals(editedDraw.offsetX, beforeDraw.offsetX, 1e-4f)
        assertEquals(editedDraw.offsetY, beforeDraw.offsetY, 1e-4f)

        val effects = PreviewDrawRequests.effects(request, frame, 0)
        assertEquals(editedDraw.scaleX, effects.scaleX, 1e-4f)
        assertEquals(editedDraw.scaleY, effects.scaleY, 1e-4f)
        assertEquals(editedDraw.offsetX, effects.offsetX, 1e-4f)
        assertEquals(editedDraw.offsetY, effects.offsetY, 1e-4f)

        val expectedScale = CanvasLetterbox.scale(
            imageAspect = 1.5f,
            viewAspect = request.viewportWidth.toFloat() / request.viewportHeight.toFloat(),
            rawZoom = request.canvas.scale
        )
        assertEquals(expectedScale.first, editedDraw.scaleX, 1e-4f)
        assertEquals(expectedScale.second, editedDraw.scaleY, 1e-4f)
    }

    @Test
    fun shouldPublishCanvasRectOnRendererAndKeepHiddenRectEmpty() {
        val renderer = EditorGlRenderer()
        renderer.updateCanvasRect(CanvasRect(32f, 68f, 476f, 276f))
        assertEquals(CanvasRect(32f, 68f, 476f, 276f), renderer.canvasRect)

        renderer.updateCanvasRect(CanvasRect(32f, 68f, 0f, 276f))
        assertEquals(0f, renderer.canvasRect.width, 1e-4f)
        assertEquals(true, renderer.canvasRect.isEmpty)
    }

    @Test
    fun shouldAgreeWithCanvasLetterboxImageRect_whenMappingPreviewFrame() {
        val canvasRect = CanvasRect(32f, 68f, 476f, 276f)
        val transform = CanvasTransform(scale = 1.75f, offsetX = 0.12f, offsetY = -0.18f)
        val graph = EditGraph(
            geometry = GeometryOps(
                crop = CropRect(0.1f, 0.05f, 0.9f, 0.95f),
                straighten = 4f
            )
        )
        val sourceAspect = 1.5f

        val previewAspect = EditorPreviewGeometry.previewAspect(
            graph,
            EditorTool.CROP,
            sourceAspect
        )
        val expected = CanvasLetterbox.imageRect(
            canvasRect = canvasRect,
            imageAspect = previewAspect,
            rawScale = transform.scale,
            offsetX = transform.offsetX,
            offsetY = transform.offsetY
        )
        val actual = EditorPreviewGeometry.previewImageRect(
            canvasRect = canvasRect,
            graph = graph,
            tool = EditorTool.CROP,
            sourceAspect = sourceAspect,
            transform = transform
        )

        assertEquals(expected, actual)
    }

    private fun frameRequest(): PreviewFrameRequest {
        val canvasRect = CanvasRect(32f, 68f, 476f, 276f)
        return PreviewFrameRequest(
            sourceTextureId = 1,
            sourceWidth = 1500,
            sourceHeight = 1000,
            fullResolutionShortEdge = 1000,
            sourceAspect = 1.5f,
            isLinearInput = false,
            autoBrightGain = 1f,
            viewportWidth = canvasRect.width.toInt(),
            viewportHeight = canvasRect.height.toInt(),
            canvas = CanvasViewportTransform(
                scale = 1.75f,
                offsetX = 0.12f,
                offsetY = -0.18f
            ),
            state = RenderFrameState(outputAspectRatio = 1.5f),
            compareOriginal = false,
            graphRevision = 0
        )
    }
}
