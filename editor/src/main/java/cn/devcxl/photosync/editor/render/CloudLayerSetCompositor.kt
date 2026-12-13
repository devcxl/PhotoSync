package cn.devcxl.photosync.editor.render

import android.graphics.Color

import kotlin.math.roundToInt

import timber.log.Timber

import cn.devcxl.photosync.editor.cloud.CloudGeometryDigest
import cn.devcxl.photosync.editor.domain.AiAssetStore
import cn.devcxl.photosync.editor.domain.CloudEditLayerRef
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.LayerRole
import cn.devcxl.photosync.editor.domain.isSha256Hex
import cn.devcxl.photosync.editor.vision.SubjectMaskCodec

/** Why the subject/background layer set was or was not fused into one Post-Pass A layer. */
enum class CloudLayerSetStatus {

    /** Both present roles were fused through the shared fixed mask. */
    COMPOSED,

    /** The graph carries no explicit subject/background layer. */
    NO_LAYER,

    /** A role layer exists but the local fixed `SubjectMask` is missing or unreadable. */
    NO_FIXED_MASK,

    /** A role layer is bound to a different fixed-mask asset than the graph now references. */
    MASK_CHANGED,

    /**
     * The mask is readable but cannot be placed on the frame: a non-identity framing needs the
     * upright pre-crop source aspect to invert the Pass A transform, and the caller had none.
     */
    SOURCE_ASPECT_MISSING,

    /** Every present role layer belongs to a different Pass A framing. */
    GEOMETRY_MISMATCH,

    /** Every present role layer failed its content-addressed asset check. */
    ASSET_INVALID,

    /**
     * Every present role layer is fully transparent, so the set renders nothing.
     *
     * Distinct from [ASSET_INVALID]: the layers are intact and only their opacity is zero, so
     * regenerating them is not the remedy.
     */
    OPACITY_ZERO,

    /**
     * Both present roles could not be fused, but a healthy legacy whole-image base was applied on
     * its own.
     *
     * This is the pre-split photo case: the roles are bound to a fixed mask that no longer resolves,
     * while the base still has valid pixels. Rendering the original film instead would silently undo
     * the edit the user already had, so the base keeps its own blend mask and opacity.
     */
    BASE_ONLY
}

/**
 * Outcome of one subject/background composition.
 *
 * @property status What happened.
 * @property pixels The single Post-Pass A layer to stage, or `null` when nothing applies.
 */
class CloudLayerSetComposite(
    val status: CloudLayerSetStatus,
    val pixels: CloudLayerPixels? = null
) {
    val isComposed: Boolean get() = status == CloudLayerSetStatus.COMPOSED
}

/**
 * Per-layer inspection of a role set.
 *
 * [problems] is keyed by the layer's role; `UNSPECIFIED` is the legacy base layer, not a third
 * editable role. A healthy role is absent from the map, so one damaged role can be reported while the
 * other role and the base still render.
 *
 * @property status Overall summary retained for callers that only need one value.
 */
class CloudLayerSetInspection(
    val status: CloudLayerSetStatus,
    val problems: Map<LayerRole, CloudLayerSetStatus> = emptyMap(),
    /**
     * True when the roles were refused but a healthy legacy base is still rendered underneath.
     *
     * Lets the panel say "the base survived" instead of implying the whole edit was lost: the two
     * have very different consequences for the user's photo.
     */
    val baseRetained: Boolean = false
)

/**
 * Fuses the explicit subject and background layers into the **single** Post-Pass A texture that the
 * preview and the bake already consume.
 *
 * ## Fixed mask
 * Both roles are re-pasted through one local fixed mask, the graph's `SubjectMask`: the subject
 * layer is weighted by `mask`, the background layer by `1 - mask`. The hard subject region
 * (`mask == 1`) therefore receives zero background weight, and the hard background region
 * (`mask == 0`) receives zero subject weight, so editing one role can never move the other. The
 * feather band is a fixed `mask`/`1 - mask` alpha mix, not a byte-for-byte promise.
 *
 * ## Single texture
 * The result carries the fused per-pixel alpha in its own `ARGB` channel and an opacity of `1`, so
 * the existing single-texture GL and bake paths apply it unchanged: `coverage = alpha` and the
 * colour is the straight-alpha weighted mix. Background is composed under subject, matching the
 * Pass B sampling order.
 *
 * All methods are pure CPU arithmetic; call them off the main thread only because decoding is.
 */
object CloudLayerSetCompositor {

    /**
     * Composes [subject] and [background] over the shared [mask] **and** the legacy [base] layer.
     *
     * The base is the pre-edit whole-image cloud result of an old photo: it is applied first, then
     * the roles are blended on top, matching `mix(mix(original, base, b), role, w)`. The result is
     * folded into one straight-alpha layer over the original so the single-texture path is unchanged.
     * Where a role has no weight the base pixels survive, which is what keeps an untouched subject on
     * the pre-edit pixels instead of the original film.
     *
     * @param base Legacy `UNSPECIFIED` layer, or `null` when the photo has no pre-split result.
     */
    fun compose(
        subject: CloudLayerPixels?,
        background: CloudLayerPixels?,
        base: CloudLayerPixels?,
        mask: FloatArray,
        width: Int,
        height: Int
    ): CloudLayerPixels? {
        require(width > 0 && height > 0) { "Frame dimensions must be positive" }
        require(mask.size == width * height) { "Fixed mask does not match the frame" }
        require(subject == null || (subject.width == width && subject.height == height)) {
            "Prepared subject does not match the frame"
        }
        require(background == null || (background.width == width && background.height == height)) {
            "Prepared background does not match the frame"
        }
        require(base == null || (base.width == width && base.height == height)) {
            "Prepared base does not match the frame"
        }
        if (subject == null && background == null && base == null) return null

        val argb = IntArray(width * height)
        var covered = false
        for (index in argb.indices) {
            val maskAlpha = mask[index].coerceIn(0.0f, 1.0f)
            val baseColor = base?.argb?.getOrNull(index)
            val subjectColor = subject?.argb?.getOrNull(index)
            val backgroundColor = background?.argb?.getOrNull(index)
            val baseWeight = base?.let {
                it.opacity * (it.coverage?.getOrNull(index) ?: 1.0f) * alphaOf(it, index)
            } ?: 0.0f
            val subjectWeight = subject?.let { it.opacity * maskAlpha * alphaOf(it, index) } ?: 0.0f
            val backgroundWeight =
                background?.let { it.opacity * (1.0f - maskAlpha) * alphaOf(it, index) } ?: 0.0f
            val roleWeight = subjectWeight + backgroundWeight
            // Base first, then the role: a = b + w - b*w.
            val alpha = (baseWeight + roleWeight - baseWeight * roleWeight).coerceIn(0.0f, 1.0f)
            if (alpha <= WEIGHT_EPSILON) {
                // Keep the RGB of a fully transparent texel equal to a neighbouring colour: the
                // GL upscale interpolates RGB and alpha together, so black-transparent texels
                // would produce dark fringes around the protected region.
                val fallback = baseColor ?: subjectColor ?: backgroundColor
                if (fallback != null) {
                    argb[index] = Color.argb(0, Color.red(fallback), Color.green(fallback), Color.blue(fallback))
                }
                continue
            }
            val roleRed = mixChannelFloat(subjectColor, subjectWeight, backgroundColor, backgroundWeight) { Color.red(it) }
            val roleGreen = mixChannelFloat(subjectColor, subjectWeight, backgroundColor, backgroundWeight) { Color.green(it) }
            val roleBlue = mixChannelFloat(subjectColor, subjectWeight, backgroundColor, backgroundWeight) { Color.blue(it) }
            val baseOnly = 1.0f - roleWeight
            val red = ((baseColor?.let { Color.red(it) * baseWeight * baseOnly } ?: 0.0f) +
                roleRed * roleWeight) / alpha
            val green = ((baseColor?.let { Color.green(it) * baseWeight * baseOnly } ?: 0.0f) +
                roleGreen * roleWeight) / alpha
            val blue = ((baseColor?.let { Color.blue(it) * baseWeight * baseOnly } ?: 0.0f) +
                roleBlue * roleWeight) / alpha
            argb[index] = Color.argb(
                (alpha * BYTE_MAX).roundToInt().coerceIn(0, BYTE_MAX_INT),
                red.roundToInt().coerceIn(0, BYTE_MAX_INT),
                green.roundToInt().coerceIn(0, BYTE_MAX_INT),
                blue.roundToInt().coerceIn(0, BYTE_MAX_INT)
            )
            covered = true
        }
        if (!covered) return null
        // Opacity is baked into every pixel so the shader's `opacity * alpha` stays correct.
        return CloudLayerPixels(width, height, argb, coverage = null, opacity = 1.0f)
    }

    /** Composes roles only; kept for callers that have no legacy base layer. */
    fun compose(
        subject: CloudLayerPixels?,
        background: CloudLayerPixels?,
        mask: FloatArray,
        width: Int,
        height: Int
    ): CloudLayerPixels? = compose(subject, background, null, mask, width, height)

    private fun alphaOf(pixels: CloudLayerPixels, index: Int): Float =
        Color.alpha(pixels.argb[index]) / BYTE_MAX

    private fun mixChannelFloat(
        subject: Int?,
        subjectWeight: Float,
        background: Int?,
        backgroundWeight: Float,
        channel: (Int) -> Int
    ): Float {
        val total = subjectWeight + backgroundWeight
        if (total <= WEIGHT_EPSILON) return 0.0f
        val weighted = (subject?.let { channel(it) * subjectWeight } ?: 0.0f) +
            (background?.let { channel(it) * backgroundWeight } ?: 0.0f)
        return weighted / total
    }

    private const val WEIGHT_EPSILON = 1e-6f
    private const val BYTE_MAX = 255.0f
    private const val BYTE_MAX_INT = 255
}

/**
 * Resolves and fuses the explicit role layers of [EditGraph.cloudLayers].
 *
 * The local fixed mask is the graph's `SubjectMask`. A missing or unreadable mask, and a role layer
 * that fails its asset check or belongs to another framing, is refused rather than silently pasted:
 * the caller then stages no layer, exactly as a legacy single-layer miss does.
 */
class CloudLayerSetResolver(private val assets: AiAssetStore) {

    private val blender = CloudLayerBlender(assets)
    private val maskLoader = CloudFixedMaskLoader(assets)

    /**
     * @param sourceAspect Width/height ratio of the upright **pre-crop** source, or `null` when the
     *   caller cannot supply it. A non-identity framing needs it to map the pre-crop mask through
     *   the same Pass A inverse the frame went through; without it the set is refused instead of
     *   stretching the mask across the crop.
     * @return A fused layer, or a non-[CloudLayerSetStatus.COMPOSED] status explaining the refusal.
     */
    fun resolve(
        graph: EditGraph,
        width: Int,
        height: Int,
        sourceAspect: Float? = null
    ): CloudLayerSetComposite {
        val subjectLayer = graph.layerForRole(LayerRole.SUBJECT)
        val backgroundLayer = graph.layerForRole(LayerRole.BACKGROUND)
        if (subjectLayer == null && backgroundLayer == null) {
            return CloudLayerSetComposite(CloudLayerSetStatus.NO_LAYER)
        }
        if (width <= 0 || height <= 0) {
            return CloudLayerSetComposite(CloudLayerSetStatus.ASSET_INVALID)
        }
        val maskRef = graph.subject.maskRef.trim()
        if (maskRef.isEmpty()) {
            return baseOnlyOr(graph, width, height, CloudLayerSetStatus.NO_FIXED_MASK)
        }
        // Every role layer must be bound to the same generation-time fixed mask. A later mask
        // regeneration changes a layer's meaning without changing its geometry digest, so it must be
        // refused rather than composed through the new mask.
        val present = listOfNotNull(subjectLayer, backgroundLayer)
        if (present.any { it.fixedMaskRef?.trim() != maskRef }) {
            return baseOnlyOr(graph, width, height, CloudLayerSetStatus.MASK_CHANGED)
        }
        // A non-identity framing maps the pre-crop mask through the Pass A inverse, which needs the
        // upright source aspect. Name that reason explicitly instead of letting the mask loader's
        // `null` report the mask as missing.
        if (!graph.geometry.isIdentity() && !isUsableAspect(sourceAspect)) {
            return baseOnlyOr(graph, width, height, CloudLayerSetStatus.SOURCE_ASPECT_MISSING)
        }
        val mask = maskLoader.coverage(maskRef, graph.geometry, width, height, sourceAspect)
            ?: return baseOnlyOr(graph, width, height, CloudLayerSetStatus.NO_FIXED_MASK)

        val subjectLoad = loadLayer(subjectLayer, graph, width, height, useOwnMask = false)
        val backgroundLoad = loadLayer(backgroundLayer, graph, width, height, useOwnMask = false)
        // The legacy whole-image layer is the pre-edit base: roles are blended on top of it, so an
        // untouched region keeps those pixels instead of the original film.
        val baseLoad = loadLayer(
            graph.layerForRole(LayerRole.UNSPECIFIED),
            graph,
            width,
            height,
            useOwnMask = true
        )
        val subject = subjectLoad.pixels
        val background = backgroundLoad.pixels
        val pixels = CloudLayerSetCompositor.compose(
            subject,
            background,
            baseLoad.pixels,
            mask,
            width,
            height
        )
        if (pixels != null) {
            return CloudLayerSetComposite(CloudLayerSetStatus.COMPOSED, pixels)
        }
        val statuses = listOfNotNull(subjectLoad.status, backgroundLoad.status, baseLoad.status)
        // A transparent sibling is not a damage report: `inspectDetailed` does not record opacity in
        // `problems` either, so counting it as a failure here would name ASSET_INVALID for a set the
        // panel calls GEOMETRY_MISMATCH. Filter it out and decide on the real refusals.
        val failures = statuses.filterNot { it == CloudBlendStatus.OPACITY_ZERO }
        val status = when {
            failures.isNotEmpty() && failures.all { it == CloudBlendStatus.GEOMETRY_MISMATCH } ->
                CloudLayerSetStatus.GEOMETRY_MISMATCH
            statuses.isNotEmpty() && statuses.all { it == CloudBlendStatus.OPACITY_ZERO } ->
                CloudLayerSetStatus.OPACITY_ZERO
            else -> CloudLayerSetStatus.ASSET_INVALID
        }
        return CloudLayerSetComposite(status)
    }

    /**
     * Lightweight, pixel-free, per-layer status of the layer set for the panel.
     *
     * Reads and verifies the fixed mask and each layer payload but does not decode or compose pixels,
     * so it can report a missing asset or a changed mask without deleting anything or regenerating.
     * A healthy role is simply absent from [CloudLayerSetInspection.problems]; the caller keeps
     * rendering it.
     *
     * @param sourceAspect Width/height ratio of the upright **pre-crop** source, or `null` when the
     *   caller cannot supply it. Must match what [resolve] receives, or the panel would contradict
     *   the frame: a non-identity framing without one is a [CloudLayerSetStatus.SOURCE_ASPECT_MISSING]
     *   refusal, not a missing mask.
     */
    fun inspectDetailed(graph: EditGraph, sourceAspect: Float? = null): CloudLayerSetInspection {
        val subjectLayer = graph.layerForRole(LayerRole.SUBJECT)
        val backgroundLayer = graph.layerForRole(LayerRole.BACKGROUND)
        val baseLayer = graph.layerForRole(LayerRole.UNSPECIFIED)
        val roleLayers = listOfNotNull(subjectLayer, backgroundLayer)
        if (roleLayers.isEmpty() && baseLayer == null) {
            return CloudLayerSetInspection(CloudLayerSetStatus.NO_LAYER)
        }
        val problems = linkedMapOf<LayerRole, CloudLayerSetStatus>()
        if (roleLayers.isNotEmpty()) {
            val maskRef = graph.subject.maskRef.trim()
            val maskRefusal = when {
                maskRef.isEmpty() -> CloudLayerSetStatus.NO_FIXED_MASK
                roleLayers.any { it.fixedMaskRef?.trim() != maskRef } ->
                    CloudLayerSetStatus.MASK_CHANGED
                else -> {
                    // The mask must decode, not merely exist: the resolver decodes it to build the
                    // coverage, so an undecodable payload is the same refusal, not a healthy set.
                    val maskDigest = SubjectMaskCodec.digestFromRef(maskRef)
                    val payload = maskDigest?.let { assets.read(maskRef, it) }
                    when {
                        maskDigest == null -> CloudLayerSetStatus.NO_FIXED_MASK
                        payload == null -> CloudLayerSetStatus.NO_FIXED_MASK
                        SubjectMaskCodec.decode(payload) == null -> CloudLayerSetStatus.NO_FIXED_MASK
                        !graph.geometry.isIdentity() && !isUsableAspect(sourceAspect) ->
                            CloudLayerSetStatus.SOURCE_ASPECT_MISSING
                        else -> null
                    }
                }
            }
            if (maskRefusal != null) {
                // Name the roles as damaged instead of returning a bare status: the resolver may
                // still render a healthy legacy base underneath, and the panel must say so.
                roleLayers.forEach { problems[it.role] = maskRefusal }
                baseLayer?.let { layer ->
                    inspectLayer(layer, graph)?.let { problems[LayerRole.UNSPECIFIED] = it }
                }
                val baseRetained = baseLayer != null && problems[LayerRole.UNSPECIFIED] == null
                return CloudLayerSetInspection(maskRefusal, problems, baseRetained)
            }
            roleLayers.forEach { layer ->
                inspectLayer(layer, graph)?.let { problems[layer.role] = it }
            }
        }
        baseLayer?.let { layer ->
            inspectLayer(layer, graph)?.let { problems[LayerRole.UNSPECIFIED] = it }
        }
        val status = when {
            // Only the opacity is zero here: the layers passed their asset checks, so "asset broken"
            // would send the user off to regenerate intact files.
            problems.isEmpty() && baseLayer == null && roleLayers.all { it.opacity <= 0 } ->
                CloudLayerSetStatus.OPACITY_ZERO
            problems.isEmpty() -> CloudLayerSetStatus.COMPOSED
            problems.values.all { it == CloudLayerSetStatus.GEOMETRY_MISMATCH } ->
                CloudLayerSetStatus.GEOMETRY_MISMATCH
            else -> CloudLayerSetStatus.ASSET_INVALID
        }
        // One damaged role does not take the healthy base down with it: the resolver still renders it
        // under the surviving layers, so the panel may not imply the whole edit went away.
        val baseRetained = baseLayer != null &&
            problems[LayerRole.UNSPECIFIED] == null &&
            problems.keys.any { it != LayerRole.UNSPECIFIED }
        return CloudLayerSetInspection(status, problems, baseRetained)
    }

    /** True when the aspect can drive the Pass A inverse: finite and strictly positive. */
    private fun isUsableAspect(sourceAspect: Float?): Boolean =
        sourceAspect != null && sourceAspect.isFinite() && sourceAspect > 0.0f

    /** @return The layer's own problem, or `null` when it is healthy. */
    private fun inspectLayer(layer: CloudEditLayerRef, graph: EditGraph): CloudLayerSetStatus? {
        if (!CloudGeometryDigest.matches(layer, graph.geometry)) {
            return CloudLayerSetStatus.GEOMETRY_MISMATCH
        }
        val digest = layer.sha256.trim().takeIf(::isSha256Hex) ?: digestFromPath(layer.imageRelPath)
        if (digest == null || assets.read(layer.imageRelPath, digest) == null) {
            return CloudLayerSetStatus.ASSET_INVALID
        }
        return null
    }

    private fun digestFromPath(relativePath: String): String? {
        val name = relativePath.substringAfterLast('/').substringBeforeLast('.')
        return name.substringAfterLast('_', "").takeIf(::isSha256Hex)
    }

    /**
     * Loads one layer for the frame.
     *
     * @param useOwnMask True for the legacy whole-image base, whose own blend mask and opacity
     *   describe how it covered the original; a role layer is re-pasted through the graph's fixed
     *   subject mask instead, which only governs the role blend on top of the base.
     */
    private fun loadLayer(
        layer: CloudEditLayerRef?,
        graph: EditGraph,
        width: Int,
        height: Int,
        useOwnMask: Boolean
    ): PreparedRole {
        if (layer == null) return PreparedRole(null, null)
        val loaded = if (useOwnMask) {
            blender.prepare(layer, graph.geometry, width, height)
        } else {
            blender.prepareImage(layer, graph.geometry, width, height)
        }
        return when (loaded) {
            is CloudLayerLoad.Ready -> PreparedRole(loaded.pixels, null)
            is CloudLayerLoad.NotApplied -> {
                val label = if (useOwnMask) "Legacy base" else "Role"
                Timber.w("%s layer skipped: %s", label, loaded.status)
                PreparedRole(null, loaded.status)
            }
        }
    }

    /**
     * A refused role set, unless a healthy legacy base can stand in for it.
     *
     * A photo edited before the split can hold a valid whole-image base; dropping it because the
     * *role* mask no longer resolves would silently revert to the original film. The base keeps its
     * own blend mask and opacity, i.e. the exact legacy single-layer behaviour.
     */
    private fun baseOnlyOr(
        graph: EditGraph,
        width: Int,
        height: Int,
        refused: CloudLayerSetStatus
    ): CloudLayerSetComposite {
        val base = graph.layerForRole(LayerRole.UNSPECIFIED)
            ?: return CloudLayerSetComposite(refused)
        val pixels = loadLayer(base, graph, width, height, useOwnMask = true).pixels
            ?: return CloudLayerSetComposite(refused)
        return CloudLayerSetComposite(status = CloudLayerSetStatus.BASE_ONLY, pixels = pixels)
    }

    private class PreparedRole(val pixels: CloudLayerPixels?, val status: CloudBlendStatus?)
}
