package cn.devcxl.photosync.editor.domain

import kotlin.math.abs

/**
 * Starting tone baseline for RAW photos when all user sliders are at zero.
 */
enum class BaseLook(val wireName: String) {
    CAMERA_DEFAULT("camera_default"),
    LINEAR_NEUTRAL("linear_neutral");

    companion object {
        fun fromWireName(raw: String?): BaseLook =
            entries.firstOrNull { it.wireName == raw } ?: CAMERA_DEFAULT
    }
}

data class CropRect(
    val left: Float = 0.0f,
    val top: Float = 0.0f,
    val right: Float = 1.0f,
    val bottom: Float = 1.0f
) {
    fun isIdentity(): Boolean =
        abs(left) < 1e-4f &&
            abs(top) < 1e-4f &&
            abs(right - 1.0f) < 1e-4f &&
            abs(bottom - 1.0f) < 1e-4f
}

data class LiquifyRef(
    val meshRelPath: String,
    val gridSize: Int = 128,
    val sha256: String = ""
)

data class GeometryOps(
    val rotate90: Int = 0,
    val flipH: Boolean = false,
    val flipV: Boolean = false,
    val straighten: Float = 0.0f,
    val crop: CropRect = CropRect(),
    val perspective: List<Float> = DEFAULT_PERSPECTIVE_QUAD,
    val liquify: LiquifyRef? = null
) {
    fun isIdentity(): Boolean =
        rotate90 == 0 &&
            !flipH &&
            !flipV &&
            abs(straighten) < 1e-4f &&
            crop.isIdentity() &&
            perspective == DEFAULT_PERSPECTIVE_QUAD &&
            liquify == null

    companion object {
        val DEFAULT_PERSPECTIVE_QUAD = listOf(0.0f, 0.0f, 1.0f, 0.0f, 1.0f, 1.0f, 0.0f, 1.0f)
    }
}

data class ToneOps(
    val exposure: Float = 0.0f,
    val brightness: Int = 0,
    val contrast: Int = 0,
    val glow: Int = 0,
    val highlights: Int = 0,
    val shadows: Int = 0,
    val whites: Int = 0,
    val blacks: Int = 0
) {
    fun isIdentity(): Boolean =
        abs(exposure) < 1e-4f &&
            brightness == 0 &&
            contrast == 0 &&
            glow == 0 &&
            highlights == 0 &&
            shadows == 0 &&
            whites == 0 &&
            blacks == 0
}

data class HslBandShift(
    val hue: Int = 0,
    val saturation: Int = 0,
    val luminance: Int = 0
) {
    fun isIdentity(): Boolean = hue == 0 && saturation == 0 && luminance == 0
}

data class HslOps(
    val red: HslBandShift = HslBandShift(),
    val orange: HslBandShift = HslBandShift(),
    val yellow: HslBandShift = HslBandShift(),
    val green: HslBandShift = HslBandShift(),
    val aqua: HslBandShift = HslBandShift(),
    val blue: HslBandShift = HslBandShift(),
    val purple: HslBandShift = HslBandShift(),
    val magenta: HslBandShift = HslBandShift()
) {
    fun isIdentity(): Boolean =
        red.isIdentity() &&
            orange.isIdentity() &&
            yellow.isIdentity() &&
            green.isIdentity() &&
            aqua.isIdentity() &&
            blue.isIdentity() &&
            purple.isIdentity() &&
            magenta.isIdentity()
}

data class CurvePoint(
    val x: Float,
    val y: Float
)

data class CurveOps(
    val rgb: List<CurvePoint> = DEFAULT_LINEAR_CURVE,
    val r: List<CurvePoint> = DEFAULT_LINEAR_CURVE,
    val g: List<CurvePoint> = DEFAULT_LINEAR_CURVE,
    val b: List<CurvePoint> = DEFAULT_LINEAR_CURVE
) {
    fun isIdentity(): Boolean =
        isChannelLinear(rgb) &&
            isChannelLinear(r) &&
            isChannelLinear(g) &&
            isChannelLinear(b)

    companion object {
        val DEFAULT_LINEAR_CURVE = listOf(CurvePoint(0.0f, 0.0f), CurvePoint(1.0f, 1.0f))

        private fun isChannelLinear(points: List<CurvePoint>): Boolean =
            points.size == 2 &&
                abs(points[0].x) < 1e-4f &&
                abs(points[0].y) < 1e-4f &&
                abs(points[1].x - 1.0f) < 1e-4f &&
                abs(points[1].y - 1.0f) < 1e-4f
    }
}

data class SplitToningOps(
    val hiHue: Int = 45,
    val hiSat: Int = 0,
    val shHue: Int = 210,
    val shSat: Int = 0,
    val balance: Int = 0
) {
    fun isIdentity(): Boolean = hiSat == 0 && shSat == 0
}

data class LutRef(
    val id: String,
    val strength: Int = 100
)

data class ColorOps(
    val temp: Int = 0,
    val tint: Int = 0,
    val saturation: Int = 0,
    val vibrance: Int = 0,
    val hsl: HslOps = HslOps(),
    val curve: CurveOps = CurveOps(),
    val split: SplitToningOps = SplitToningOps(),
    val fade: Int = 0,
    val lut: LutRef? = null
) {
    fun isIdentity(): Boolean =
        temp == 0 &&
            tint == 0 &&
            saturation == 0 &&
            vibrance == 0 &&
            hsl.isIdentity() &&
            curve.isIdentity() &&
            split.isIdentity() &&
            fade == 0 &&
            (lut == null || lut.strength == 0)
}

data class SharpenOps(
    val amount: Int = 0,
    val radius: Float = 1.0f,
    val threshold: Int = 0,
    val masking: Int = 0
) {
    fun isIdentity(): Boolean = amount == 0
}

data class NoiseReductionOps(
    val luma: Int = 0,
    val chroma: Int = 0,
    val detail: Int = 50
) {
    fun isIdentity(): Boolean = luma == 0 && chroma == 0
}

data class DetailOps(
    val sharpen: SharpenOps = SharpenOps(),
    val clarity: Int = 0,
    val texture: Int = 0,
    val dehaze: Int = 0,
    val nr: NoiseReductionOps = NoiseReductionOps()
) {
    fun isIdentity(): Boolean =
        sharpen.isIdentity() &&
            clarity == 0 &&
            texture == 0 &&
            dehaze == 0 &&
            nr.isIdentity()
}

data class GrainOps(
    val amount: Int = 0,
    val size: Int = 25,
    val roughness: Int = 50,
    val seed: Int = 104729
) {
    fun isIdentity(): Boolean = amount == 0
}

data class VignetteOps(
    val amount: Int = 0,
    val midpoint: Int = 50,
    val feather: Int = 50,
    val roundness: Int = 0
) {
    fun isIdentity(): Boolean = amount == 0
}

data class ChromaticAberrationOps(
    val redCyan: Int = 0,
    val blueYellow: Int = 0,
    val defringe: Int = 0
) {
    fun hasLateralCa(): Boolean = redCyan != 0 || blueYellow != 0

    fun isIdentity(): Boolean = !hasLateralCa() && defringe == 0
}

data class EffectsOps(
    val grain: GrainOps = GrainOps(),
    val vignette: VignetteOps = VignetteOps(),
    val ca: ChromaticAberrationOps = ChromaticAberrationOps()
) {
    fun isIdentity(): Boolean =
        grain.isIdentity() &&
            vignette.isIdentity() &&
            ca.isIdentity()
}

data class SkinOps(
    val smooth: Int = 0,
    val texture: Int = 50,
    val evenTone: Int = 0
) {
    fun isIdentity(): Boolean = smooth == 0 && evenTone == 0
}

data class ReshapeOps(
    val face: Int = 0,
    val eyes: Int = 0,
    val nose: Int = 0,
    val chin: Int = 0,
    val forehead: Int = 0,
    val smile: Int = 0
) {
    fun isIdentity(): Boolean =
        face == 0 && eyes == 0 && nose == 0 && chin == 0 && forehead == 0 && smile == 0
}

data class BodyOps(
    val waist: Int = 0,
    val legs: Int = 0,
    val waistY: Float? = null,
    val hipY: Float? = null
) {
    fun isIdentity(): Boolean = waist == 0 && legs == 0
}

data class PortraitOps(
    val skin: SkinOps = SkinOps(),
    val reshape: ReshapeOps = ReshapeOps(),
    val body: BodyOps = BodyOps()
) {
    fun isIdentity(): Boolean =
        skin.isIdentity() &&
            reshape.isIdentity() &&
            body.isIdentity()
}

/**
 * How the background around a [SubjectOps] subject is rendered.
 *
 * [ORIGINAL] keeps the camera pixels, [TRANSPARENT] cuts them out for RGBA export and [SOLID]
 * replaces them with [SubjectOps.bgColorArgb].
 */
enum class SubjectBackgroundMode(val wireName: String) {
    ORIGINAL("original"),
    TRANSPARENT("transparent"),
    SOLID("solid");

    companion object {
        fun fromWireName(raw: String?): SubjectBackgroundMode =
            entries.firstOrNull { it.wireName.equals(raw, ignoreCase = true) } ?: ORIGINAL
    }
}

/**
 * Normalized bounding box of one [InpaintPatchRef] in the **pre-crop original image space**.
 *
 * Geometry and colour therefore apply on top of the repaired pixels instead of moving the patch.
 */
data class InpaintBBox(
    val left: Float = 0.0f,
    val top: Float = 0.0f,
    val right: Float = 1.0f,
    val bottom: Float = 1.0f
)

/**
 * Subject-mask driven appearance controls (P1).
 *
 * `maskRef` points at the content-addressed subject mask produced on device; the background mode
 * and the foreground/background relative adjustments are pure parameters. `maskRef` is deliberately
 * ignored by [isIdentity] because a mask without an effect renders nothing.
 */
data class SubjectOps(
    val maskRef: String = "",
    val bgMode: SubjectBackgroundMode = SubjectBackgroundMode.ORIGINAL,
    val bgColorArgb: Int = DEFAULT_BG_COLOR_ARGB,
    val blur: Int = 0,
    val fgExposure: Int = 0,
    val fgTemp: Int = 0,
    val fgSat: Int = 0,
    val bgExposure: Int = 0,
    val bgTemp: Int = 0,
    val bgSat: Int = 0
) {
    fun isIdentity(): Boolean =
        bgMode == SubjectBackgroundMode.ORIGINAL &&
            blur == 0 &&
            fgExposure == 0 &&
            fgTemp == 0 &&
            fgSat == 0 &&
            bgExposure == 0 &&
            bgTemp == 0 &&
            bgSat == 0

    /** True when the foreground/background relative exposure, temperature or saturation is set. */
    fun hasGradingAdjustments(): Boolean =
        fgExposure != 0 ||
            fgTemp != 0 ||
            fgSat != 0 ||
            bgExposure != 0 ||
            bgTemp != 0 ||
            bgSat != 0

    /** True when the simulated background bokeh is requested. */
    fun hasBackgroundBlur(): Boolean = blur > 0

    /**
     * True when any effect needs the refined subject alpha, i.e. the composite must be loaded even
     * with an `ORIGINAL` background.
     */
    fun requiresMaskProcessing(): Boolean =
        bgMode != SubjectBackgroundMode.ORIGINAL || hasBackgroundBlur() || hasGradingAdjustments()

    companion object {
        /** Opaque white, the default solid background of [SubjectBackgroundMode.SOLID]. */
        const val DEFAULT_BG_COLOR_ARGB: Int = 0xFFFFFFFF.toInt()
    }
}

/**
 * One ordered inpainting patch: a lossless local RGB patch plus its feathered mask, both addressed
 * by confined relative paths under the photo's edit directory.
 */
data class InpaintPatchRef(
    val bbox: InpaintBBox = InpaintBBox(),
    val patchRelPath: String,
    val maskRelPath: String,
    val sha256: String = ""
)

/**
 * Where the replacement sky of [SkyOps] comes from.
 */
enum class SkyAssetType(val wireName: String) {
    NONE("none"),
    PROCEDURAL("procedural"),
    CUSTOM("custom"),
    PACK("pack");

    companion object {
        fun fromWireName(raw: String?): SkyAssetType =
            entries.firstOrNull { it.wireName.equals(raw, ignoreCase = true) } ?: NONE
    }
}

/**
 * Sky replacement parameters and the reference to the selected sky asset (P3).
 *
 * The mask itself is computed per photo; [assetIdOrRelPath] is either a built-in procedural id,
 * a user-imported asset path or a downloadable pack id. A `NONE` asset type makes the whole group
 * a rendering no-op regardless of the remaining fields.
 */
data class SkyOps(
    val maskRef: String = "",
    val assetType: SkyAssetType = SkyAssetType.NONE,
    val assetIdOrRelPath: String = "",
    val assetSha256: String = "",
    val relight: Int = 0,
    val horizonOffset: Float = 0.0f,
    val horizonFeather: Int = 0,
    val edgeShift: Int = 0
) {
    fun isIdentity(): Boolean =
        assetType == SkyAssetType.NONE &&
            relight == 0 &&
            abs(horizonOffset) < 1e-4f &&
            horizonFeather == 0 &&
            edgeShift == 0
}

/**
 * Role of one [CloudEditLayerRef] inside the subject/background [LayerSplit].
 *
 * Legacy layers written before the split carry no role and decode to [UNSPECIFIED]. Neither the
 * renderer nor the asset collector may infer a role from the mere presence of a layer: "a layer
 * exists" never means "foreground".
 */
enum class LayerRole(val wireName: String) {
    SUBJECT("subject"),
    BACKGROUND("background"),
    UNSPECIFIED("");

    companion object {
        /** Maps a persisted role name; a missing or unknown value means [UNSPECIFIED]. */
        fun fromWireName(raw: String?): LayerRole =
            entries.firstOrNull { it.wireName.isNotEmpty() && it.wireName.equals(raw, ignoreCase = true) }
                ?: UNSPECIFIED
    }
}

/**
 * The layer a new cloud edit is applied to.
 *
 * This is current selection state, not an edit parameter: switching it changes no generated pixel
 * and it is never persisted inside a layer.
 */
enum class LayerTarget(val role: LayerRole) {
    SUBJECT(LayerRole.SUBJECT),
    BACKGROUND(LayerRole.BACKGROUND)
}

/**
 * A pixel layer returned by a BYOK cloud edit endpoint (P4).
 *
 * The layer is mounted in the Post-Pass A / Pre-Pass B space and bound to the geometry digest it
 * was generated for; a later geometry change invalidates it. [role] is explicit for every layer the
 * subject/background split writes; older single-layer results keep [LayerRole.UNSPECIFIED].
 *
 * [maskRelPath] is the **provider blend mask** the service persisted (a coverage PNG). [fixedMaskRef]
 * is the content-addressed `SubjectMask` a role layer was generated against, so the renderer and the
 * offline collector never confuse the two. Legacy layers leave [fixedMaskRef] `null`.
 */
data class CloudEditLayerRef(
    val imageRelPath: String,
    val maskRelPath: String? = null,
    val sha256: String = "",
    val opacity: Int = 100,
    val featherPx: Float = 0.0f,
    val geometryDigest: String = "",
    val providerTag: String = "",
    val role: LayerRole = LayerRole.UNSPECIFIED,
    val fixedMaskRef: String? = null
)

/**
 * Non-destructive RAW AI denoise parameters (spec §8.1).
 *
 * This group is **pure parameters**: it never references a pixel asset and nothing about it is
 * persisted beyond the JSON document. `enabled` only states the user's intent; the pixels are
 * recomputed from the source every time the editor opens, because a full-resolution linear frame
 * (183 MiB at 24 MP) would exceed the 64 MiB AI asset budget.
 *
 * @property enabled Turns the TreeNet Light pass on.
 * @property strength Blend factor in `0..100`; `0` is the identity.
 * @property isoOverride Manual ISO correction, or `null` to use the frame's `effectiveIso`.
 * @property modelId Catalog entry to run; blank selects the pinned TreeNet Light default.
 */
data class RawDenoiseOps(
    val enabled: Boolean = false,
    val strength: Int = DEFAULT_STRENGTH,
    val isoOverride: Int? = null,
    val modelId: String = ""
) {

    /** True when this group must be skipped by the renderer. */
    fun isIdentity(): Boolean = !enabled

    companion object {

        /** Default strength of a freshly enabled group, shared with `EditorSettings`. */
        const val DEFAULT_STRENGTH = 70

        /** Legal lower bound of [strength]. */
        const val MIN_STRENGTH = 0

        /** Legal upper bound of [strength]. */
        const val MAX_STRENGTH = 100

        /** Legal lower bound of a manual [isoOverride]. */
        const val MIN_ISO_OVERRIDE = 50

        /** Legal upper bound of a manual [isoOverride], the conditioning formula's ceiling. */
        const val MAX_ISO_OVERRIDE = 65_535
    }
}

/**
 * Non-destructive parametric edit graph for a single photo.
 *
 * Schema v3 replaces the single optional `cloudLayer` with the [cloudLayers] set of the
 * subject/background [LayerSplit]. Every AI group defaults to a neutral value, so an untouched
 * graph reports [isIdentity] and keeps the renderer's zero-cost short circuit. A v1/v2 document
 * still decodes losslessly: its absent `cloudLayers` falls back to an empty list, and a legacy
 * single `cloudLayer` becomes the one element of the set with [LayerRole.UNSPECIFIED].
 */
data class EditGraph(
    val schema: Int = CURRENT_SCHEMA_VERSION,
    val baseLook: BaseLook = BaseLook.CAMERA_DEFAULT,
    val geometry: GeometryOps = GeometryOps(),
    val tone: ToneOps = ToneOps(),
    val color: ColorOps = ColorOps(),
    val detail: DetailOps = DetailOps(),
    val effects: EffectsOps = EffectsOps(),
    val portrait: PortraitOps = PortraitOps(),
    val subject: SubjectOps = SubjectOps(),
    val inpaint: List<InpaintPatchRef> = emptyList(),
    val sky: SkyOps = SkyOps(),
    val cloudLayers: List<CloudEditLayerRef> = emptyList(),
    val rawDenoise: RawDenoiseOps = RawDenoiseOps()
) {
    /**
     * Returns true when every parameter equals its neutral default so no edit record needs
     * to be persisted.
     */
    fun isIdentity(): Boolean =
        baseLook == BaseLook.CAMERA_DEFAULT &&
            geometry.isIdentity() &&
            tone.isIdentity() &&
            color.isIdentity() &&
            detail.isIdentity() &&
            effects.isIdentity() &&
            portrait.isIdentity() &&
            subject.isIdentity() &&
            inpaint.isEmpty() &&
            sky.isIdentity() &&
            cloudLayers.isEmpty() &&
            rawDenoise.isIdentity()

    /** The single layer explicitly carrying [role], or `null`. Never inferred from other layers. */
    fun layerForRole(role: LayerRole): CloudEditLayerRef? =
        cloudLayers.firstOrNull { it.role == role }

    /** True when at least one layer carries an explicit subject/background role. */
    fun hasRoleLayers(): Boolean = cloudLayers.any { it.role != LayerRole.UNSPECIFIED }

    /**
     * Replaces the layer carrying [updated]'s role, or appends it.
     *
     * The other role is left untouched, so a background edit never rewrites the subject layer.
     * Layers of [LayerRole.UNSPECIFIED] replace the first legacy entry.
     */
    fun withLayerReplacing(updated: CloudEditLayerRef): EditGraph {
        val index = cloudLayers.indexOfFirst { it.role == updated.role }
        val layers = if (index >= 0) {
            cloudLayers.toMutableList().also { it[index] = updated }
        } else {
            cloudLayers + updated
        }
        return copy(cloudLayers = layers)
    }

    /** Removes every layer carrying [role]; the other role is preserved. */
    fun withoutRole(role: LayerRole): EditGraph =
        copy(cloudLayers = cloudLayers.filterNot { it.role == role })

    /**
     * True when Pass A (crop, rotate, straighten, perspective, lateral CA or warp mesh) must run;
     * display-domain `defringe` runs in Pass B and does not force a Pass A resample.
     */
    fun requiresPassAGeometry(hasWarp: Boolean = false): Boolean =
        !geometry.isIdentity() || effects.ca.hasLateralCa() || hasWarp

    companion object {
        const val CURRENT_SCHEMA_VERSION = 3
    }
}
