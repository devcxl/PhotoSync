package cn.devcxl.photosync.editor.ui

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.cloud.CloudEditCommand
import cn.devcxl.photosync.editor.cloud.CloudEditMode
import cn.devcxl.photosync.editor.domain.EditGraph

/**
 * Builds one whole-image [CloudEditCommand] from the current canvas and prompt.
 *
 * Kept apart from [EditorCloudController] so the source-frame validation stays a pure,
 * individually testable step and the controller's state machine keeps its size. The AI 改图 panel
 * only sends [CloudEditMode.WHOLE_IMAGE]; no local mask or feather is ever attached.
 */
internal class CloudEditCommandFactory(
    private val host: EditorCloudHost,
    private val graphProvider: () -> EditGraph
) {

    /**
     * Builds the whole-image request for [prompt], or `null` after showing why it cannot be sent.
     */
    fun buildWholeImage(prompt: String): CloudEditCommand? {
        val source = host.currentPostPassABitmap()?.takeIf { !it.isRecycled }
        if (source == null || source.width <= 0 || source.height <= 0) {
            host.showFeedback(R.string.editor_cloud_source_unavailable)
            return null
        }
        return CloudEditCommand(
            mode = CloudEditMode.WHOLE_IMAGE,
            prompt = prompt,
            geometry = graphProvider().geometry,
            source = source
        )
    }
}
