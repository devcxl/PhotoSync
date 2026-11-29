package cn.devcxl.photosync.editor.ui.panels

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.domain.EditParameterKey
import cn.devcxl.photosync.editor.domain.RawDenoiseOps
import cn.devcxl.photosync.editor.ui.gesture.EditorGroup
import cn.devcxl.photosync.editor.ui.gesture.EditorTool

/**
 * The `AI -> RAW 降噪` sub-tool: the pinned TreeNet Light pass driven by a switch, a strength
 * slider and an automatic/manual ISO choice.
 *
 * The tool's "modified" marker is [RawDenoiseOps.enabled]; its reset drops the whole group in one
 * undo step. The three controls share [EditParameterKey.AI_RAW_DENOISE], so a continuous strength
 * drag collapses into one undo step. All inference, caching and progress wiring belongs to
 * [cn.devcxl.photosync.editor.ui.EditorRawDenoiseCoordinator].
 */
internal object AiRawDenoiseSpecs {

    /** Tool specs contributed to the shared [EditorToolCatalog] for the AI group. */
    fun rawDenoiseSpecs(): List<EditorToolSpec> = listOf(
        EditorToolSpec(
            tool = EditorTool.AI_RAW_DENOISE,
            group = EditorGroup.AI,
            labelRes = R.string.editor_tool_ai_raw_denoise,
            modifiedLabelRes = R.string.editor_tool_ai_raw_denoise_modified,
            parameterKey = EditParameterKey.AI_RAW_DENOISE,
            controlStyle = EditorControlStyle.RAW_DENOISE,
            isModified = { graph -> graph.rawDenoise.enabled },
            reset = { graph -> graph.copy(rawDenoise = RawDenoiseOps()) }
        )
    )
}
