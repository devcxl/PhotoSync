package cn.devcxl.photosync.editor.render

import org.junit.Assert.assertEquals
import org.junit.Test

import cn.devcxl.photosync.editor.domain.BodyOps
import cn.devcxl.photosync.editor.domain.ChromaticAberrationOps
import cn.devcxl.photosync.editor.domain.CropRect
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EffectsOps
import cn.devcxl.photosync.editor.domain.GeometryOps
import cn.devcxl.photosync.editor.domain.LiquifyRef
import cn.devcxl.photosync.editor.domain.PortraitOps
import cn.devcxl.photosync.editor.domain.ReshapeOps
import cn.devcxl.photosync.editor.domain.SkinOps

/**
 * Seam under test: the background-preview source decode cap derived from the target [EditGraph].
 *
 * A graph that only grades — or only applies Pass C skin smoothing — produces a 1280px preview
 * without resampling, so the source can be decoded at 1280. Any Pass A geometry, lateral CA,
 * liquify or portrait displacement resamples the pixels and keeps the 2048 cap.
 */
class EditorSourceDecodeCapTest {

    @Test
    fun shouldKeep1280OutputAndProxyCapsUnchanged() {
        assertEquals(1280, OffscreenPreviewFrames.MAX_EDGE_PX)
        assertEquals(1280, EditorSourceLoader.BACKGROUND_PREVIEW_MAX_EDGE_PX)
        assertEquals(2048, EditorSourceLoader.BACKGROUND_PREVIEW_RESAMPLED_MAX_EDGE_PX)
        assertEquals(1024, EditorSourceLoader.LINEAR_PROXY_MAX_EDGE_PX)
    }

    @Test
    fun shouldDecodeAt1280_whenGraphNeedsNoPassAResampling() {
        val graphs = listOf(
            "identity" to EditGraph(),
            "skin smoothing" to EditGraph(portrait = PortraitOps(skin = SkinOps(smooth = 50))),
            "defringe" to EditGraph(
                effects = EffectsOps(ca = ChromaticAberrationOps(defringe = 50))
            )
        )

        graphs.forEach { (label, graph) ->
            assertEquals(
                "$label must use the 1280 cap",
                EditorSourceLoader.BACKGROUND_PREVIEW_MAX_EDGE_PX,
                EditorSourceLoader.backgroundPreviewDecodeCap(graph)
            )
        }
    }

    @Test
    fun shouldDecodeAt2048_whenGraphNeedsPassAResampling() {
        val graphs = listOf(
            "crop" to EditGraph(
                geometry = GeometryOps(
                    crop = CropRect(left = 0.1f, top = 0.1f, right = 0.9f, bottom = 0.9f)
                )
            ),
            "rotate" to EditGraph(geometry = GeometryOps(rotate90 = 1)),
            "flip" to EditGraph(geometry = GeometryOps(flipH = true)),
            "straighten" to EditGraph(geometry = GeometryOps(straighten = 3.0f)),
            "perspective" to EditGraph(
                geometry = GeometryOps(
                    perspective = listOf(0f, 0f, 0.9f, 0.05f, 0.95f, 0.95f, 0f, 1f)
                )
            ),
            "liquify" to EditGraph(
                geometry = GeometryOps(liquify = LiquifyRef(meshRelPath = "liquify.mesh"))
            ),
            "lateral ca" to EditGraph(
                effects = EffectsOps(ca = ChromaticAberrationOps(redCyan = 20))
            ),
            "portrait reshape" to EditGraph(
                portrait = PortraitOps(reshape = ReshapeOps(face = 30))
            ),
            "portrait body" to EditGraph(
                portrait = PortraitOps(body = BodyOps(waist = 30))
            )
        )

        graphs.forEach { (label, graph) ->
            assertEquals(
                "$label must use the 2048 cap",
                EditorSourceLoader.BACKGROUND_PREVIEW_RESAMPLED_MAX_EDGE_PX,
                EditorSourceLoader.backgroundPreviewDecodeCap(graph)
            )
        }
    }
}
