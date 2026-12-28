package cn.devcxl.photosync.tethered

import java.io.File

import android.content.Context

import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.render.BackgroundPreviewRenderer
import cn.devcxl.photosync.editor.vision.SkyMask
import cn.devcxl.photosync.editor.vision.SubjectMask

/**
 * Routes every `LiveTetherPreset` ingest preview through [BackgroundPreviewRenderer].
 *
 * A freshly downloaded photo has no stored geometry, so the preset graph alone decides the
 * background-preview decode tier (1280 for grade-only graphs, 2048 when Pass A resamples; RAW stays
 * on the 16-bit linear path), the independent 512px portrait analysis input runs in parallel with
 * the main decode, and the process-wide portrait engine warmed at startup is reused.
 *
 * [renderPreview] is the test seam; production keeps the default [BackgroundPreviewRenderer.renderToDir]
 * binding so ingest cannot drift onto a separate decode/render path.
 */
internal class TetheredPreviewPipeline(
    private val context: Context,
    private val filesDir: File,
    private val renderPreview: suspend (
        outDir: File,
        sourcePath: String,
        isRaw: Boolean,
        graph: EditGraph,
        subjectMaskOverride: SubjectMask?,
        skyMaskOverride: SkyMask?
    ) -> File? = { outDir, sourcePath, isRaw, graph, subjectMaskOverride, skyMaskOverride ->
        BackgroundPreviewRenderer.renderToDir(
            context = context,
            filesDir = filesDir,
            outDir = outDir,
            sourcePath = sourcePath,
            isRaw = isRaw,
            graph = graph,
            subjectMaskOverride = subjectMaskOverride,
            skyMaskOverride = skyMaskOverride
        )
    }
) {

    suspend fun render(
        sourcePath: String,
        isRaw: Boolean,
        graph: EditGraph,
        outDir: File,
        subjectMask: SubjectMask? = null,
        skyMask: SkyMask? = null
    ): File? = renderPreview(outDir, sourcePath, isRaw, graph, subjectMask, skyMask)
}
