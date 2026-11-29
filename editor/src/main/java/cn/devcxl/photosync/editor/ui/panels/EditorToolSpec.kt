package cn.devcxl.photosync.editor.ui.panels

import kotlin.math.abs

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.domain.CropRect
import cn.devcxl.photosync.editor.domain.DiscreteOrientationOps
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditParameterKey
import cn.devcxl.photosync.editor.domain.GeometryOps
import cn.devcxl.photosync.editor.ui.gesture.EditorGroup
import cn.devcxl.photosync.editor.ui.gesture.EditorTool

/**
 * How the tier-1 control slot drives a tool.
 */
internal enum class EditorControlStyle {
    /** Zero-snap dial slider with a numeric read-out. */
    DIAL,

    /** One-tap action such as a quarter turn or a mirror. */
    INSTANT,

    /** Dedicated icon action bar for ±90° rotation, horizontal/vertical flip and reset. */
    ROTATE_FLIP,

    /** The preview canvas owns the gesture; no dial is shown. */
    CANVAS,

    /** The canvas owns the gesture and the tool needs its own brush control block. */
    LIQUIFY,

    /** 4-channel monotone cubic tone curve editor. */
    CURVE,

    /** 8-band OKLCH HSL mixer panel. */
    HSL,

    /** Cartesian OKLab split-toning panel. */
    SPLIT_TONING,

    /** `.cube` 3D LUT importer with LUT chips and a strength slider. */
    LUT,

    /** Film grain panel (amount, size, roughness). */
    GRAIN,

    /** Post-crop vignette panel (amount, midpoint, feather, roundness). */
    VIGNETTE,

    /** Sharpening panel: amount, radius, threshold and masking rows. */
    SHARPEN,

    /** Noise reduction panel: luma, chroma and detail rows. */
    NOISE_REDUCTION,

    /** Portrait skin smoothing panel: smooth, texture and even-tone rows. */
    SKIN,

    /** Portrait face reshaping panel: the six MLS axes. */
    FACE_RESHAPE,

    /** Portrait body reshaping panel: waist and legs. */
    BODY_RESHAPE,

    /** Subject cut-out panel: original / transparent / solid background and preset swatches. */
    SUBJECT,

    /** Inpainting brush panel: paint/erase mode, brush size, clear and confirm. */
    INPAINT,

    /** P3 sky panel: four procedural presets, imported skies and the relight/horizon sliders. */
    SKY,

    /** P4 BYOK cloud panel: request shape, prompt, generate and layer opacity. */
    CLOUD,

    /** RAW AI denoise panel: enable switch, strength slider and automatic/manual ISO. */
    RAW_DENOISE,

    /** Preset library panel: save the current look, apply a preset, clear preset axes. */
    PRESET
}

/**
 * Range and formatting of a tier-1 dial slider.
 */
internal data class DialSpec(
    val min: Float,
    val max: Float,
    val step: Float,
    val zeroSnapThreshold: Float,
    val valueFormatRes: Int
)

/**
 * Declarative description of one editor sub-tool: label, undo coalescing key, how the tier-1
 * control drives it, and how its value maps onto the [EditGraph].
 */
internal data class EditorToolSpec(
    val tool: EditorTool,
    val group: EditorGroup,
    val labelRes: Int,
    val modifiedLabelRes: Int,
    val parameterKey: EditParameterKey,
    val controlStyle: EditorControlStyle,
    val dial: DialSpec? = null,
    val readValue: (EditGraph) -> Float = { 0.0f },
    val writeValue: (EditGraph, Float) -> EditGraph = { graph, _ -> graph },
    val isModified: (EditGraph) -> Boolean = { false },
    val instantAction: ((EditGraph) -> EditGraph)? = null,
    val reset: (EditGraph) -> EditGraph = { it }
)

/**
 * Registry of the tools delivered so far: geometry (including liquify), tone, white balance,
 * display color, the Pass C spatial-detail group, the Pass D effect panels (3D LUT, film grain,
 * post-crop vignette), lens dispersion / defringe, the Portrait group (skin, face and body) and the
 * AI group (subject cut-out, smart erase, sky replacement, RAW denoise and the opt-in BYOK cloud
 * layer).
 */
internal object EditorToolCatalog {

    private val specs: Map<EditorTool, EditorToolSpec> =
        (
            EditorPresetSpecs.presetSpecs() +
                cropAndStraightenSpecs() +
                flipAndPerspectiveSpecs() +
                EditorToneDetailSpecs.toneSpecs() +
                EditorColorSpecs.colourSpecs() +
                EditorSpatialDetailSpecs.spatialDetailSpecs() +
                EditorToneDetailSpecs.detailSpecs() +
                EditorPortraitSpecs.portraitSpecs() +
                AiSubjectSpecs.subjectSpecs() +
                AiEraseSpecs.eraseSpecs() +
                AiSkySpecs.skySpecs() +
                AiCloudSpecs.cloudSpecs() +
                AiRawDenoiseSpecs.rawDenoiseSpecs()
            )
            .associateBy { it.tool }

    /**
     * Returns the sub-tools of [group] in chip order.
     */
    fun toolsFor(group: EditorGroup): List<EditorToolSpec> = specs.values.filter { it.group == group }

    /**
     * Returns the spec of [tool].
     */
    fun specFor(tool: EditorTool): EditorToolSpec? = specs[tool]

    /**
     * Returns the first tool of [group], or [EditorTool.NONE] when the group is not available yet.
     */
    fun defaultToolFor(group: EditorGroup): EditorTool =
        toolsFor(group).firstOrNull()?.tool ?: EditorTool.NONE

    private fun cropAndStraightenSpecs(): List<EditorToolSpec> = listOf(
        EditorToolSpec(
            tool = EditorTool.CROP,
            group = EditorGroup.GEOMETRY,
            labelRes = R.string.editor_tool_crop,
            modifiedLabelRes = R.string.editor_tool_crop_modified,
            parameterKey = EditParameterKey.GEOMETRY_CROP,
            controlStyle = EditorControlStyle.CANVAS,
            isModified = { !it.geometry.crop.isIdentity() },
            reset = { it.copy(geometry = it.geometry.copy(crop = CropRect())) }
        ),
        EditorToolSpec(
            tool = EditorTool.STRAIGHTEN,
            group = EditorGroup.GEOMETRY,
            labelRes = R.string.editor_tool_straighten,
            modifiedLabelRes = R.string.editor_tool_straighten_modified,
            parameterKey = EditParameterKey.GEOMETRY_STRAIGHTEN,
            controlStyle = EditorControlStyle.DIAL,
            dial = DialSpec(
                min = -45.0f,
                max = 45.0f,
                step = 0.1f,
                zeroSnapThreshold = 0.25f,
                valueFormatRes = R.string.editor_value_degrees_fmt
            ),
            readValue = { it.geometry.straighten },
            writeValue = { graph, value -> graph.copy(geometry = graph.geometry.copy(straighten = value)) },
            isModified = { abs(it.geometry.straighten) >= 1e-4f },
            reset = { it.copy(geometry = it.geometry.copy(straighten = 0.0f)) }
        )
    )

    private fun flipAndPerspectiveSpecs(): List<EditorToolSpec> = listOf(
        EditorToolSpec(
            tool = EditorTool.ROTATE90,
            group = EditorGroup.GEOMETRY,
            labelRes = R.string.editor_tool_rotate_flip,
            modifiedLabelRes = R.string.editor_tool_rotate_flip_modified,
            parameterKey = EditParameterKey.GEOMETRY_ROTATE_FLIP,
            controlStyle = EditorControlStyle.ROTATE_FLIP,
            isModified = { DiscreteOrientationOps.isOrientationModified(it.geometry) },
            reset = { it.copy(geometry = DiscreteOrientationOps.resetOrientation(it.geometry)) }
        ),
        EditorToolSpec(
            tool = EditorTool.PERSPECTIVE,
            group = EditorGroup.GEOMETRY,
            labelRes = R.string.editor_tool_perspective,
            modifiedLabelRes = R.string.editor_tool_perspective_modified,
            parameterKey = EditParameterKey.GEOMETRY_PERSPECTIVE,
            controlStyle = EditorControlStyle.CANVAS,
            isModified = { it.geometry.perspective != GeometryOps.DEFAULT_PERSPECTIVE_QUAD },
            reset = {
                it.copy(
                    geometry = it.geometry.copy(perspective = GeometryOps.DEFAULT_PERSPECTIVE_QUAD)
                )
            }
        ),
        EditorToolSpec(
            tool = EditorTool.LIQUIFY,
            group = EditorGroup.GEOMETRY,
            labelRes = R.string.editor_tool_liquify,
            modifiedLabelRes = R.string.editor_tool_liquify_modified,
            parameterKey = EditParameterKey.GEOMETRY_LIQUIFY,
            controlStyle = EditorControlStyle.LIQUIFY,
            isModified = { it.geometry.liquify != null },
            reset = { it.copy(geometry = it.geometry.copy(liquify = null)) }
        )
    )
}
