package cn.devcxl.photosync.editor.render

import android.graphics.Color

import kotlin.math.roundToInt

import timber.log.Timber

import cn.devcxl.photosync.editor.cloud.CloudGeometryDigest
import cn.devcxl.photosync.editor.domain.AiAssetStore
import cn.devcxl.photosync.editor.domain.CloudEditLayerRef
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.GeometryMath
import cn.devcxl.photosync.editor.domain.LayerRole
import cn.devcxl.photosync.editor.vision.SubjectMask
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

    /** Every present role layer belongs to a different Pass A framing. */
    GEOMETRY_MISMATCH,

    /** Every present role layer failed its content-addressed asset check. */
    ASSET_INVALID
}

/**
 * Outcome of one subject/background composition.
 *
 * @property status What happened.
 * @property pixels The single Post-Pass A layer to stage, or `null` when nothing applies.
 * @property appliedRoles The roles that contributed pixels.
 */
class CloudLayerSetComposite(
    val status: CloudLayerSetStatus,
    val pixels: CloudLayerPixels? = null,
    val appliedRoles: Set<LayerRole> = emptySet()
) {
    val isComposed: Boolean get() = status == CloudLayerSetStatus.COMPOSED
}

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
     * Composes [subject] and [background] over the shared [mask].
     *
     * @param subject Prepared subject layer, or `null` when the subject role is not edited.
     * @param background Prepared background layer, or `null` when the background role is not edited.
     * @param mask Shared fixed-mask coverage in `0..1`, row-major, frame sized.
     * @return One frame-sized layer with per-pixel fused alpha, or `null` when nothing applies.
     */
    fun compose(
        subject: CloudLayerPixels?,
        background: CloudLayerPixels?,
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
        if (subject == null && background == null) return null

        val argb = IntArray(width * height)
        var covered = false
        for (index in argb.indices) {
            val maskAlpha = mask[index].coerceIn(0.0f, 1.0f)
            val subjectColor = subject?.argb?.getOrNull(index)
            val backgroundColor = background?.argb?.getOrNull(index)
            val subjectWeight = subject?.let { it.opacity * maskAlpha * alphaOf(it, index) } ?: 0.0f
            val backgroundWeight =
                background?.let { it.opacity * (1.0f - maskAlpha) * alphaOf(it, index) } ?: 0.0f
            val weight = subjectWeight + backgroundWeight
            if (weight <= WEIGHT_EPSILON) {
                // Keep the RGB of a fully transparent texel equal to a neighbouring colour: the
                // GL upscale interpolates RGB and alpha together, so black-transparent texels
                // would produce dark fringes around the protected region.
                val fallback = subjectColor ?: backgroundColor
                if (fallback != null) {
                    argb[index] = Color.argb(0, Color.red(fallback), Color.green(fallback), Color.blue(fallback))
                }
                continue
            }
            val red = mixChannel(subjectColor, subjectWeight, backgroundColor, backgroundWeight) { Color.red(it) }
            val green = mixChannel(subjectColor, subjectWeight, backgroundColor, backgroundWeight) { Color.green(it) }
            val blue = mixChannel(subjectColor, subjectWeight, backgroundColor, backgroundWeight) { Color.blue(it) }
            val alpha = (weight * BYTE_MAX).roundToInt().coerceIn(0, BYTE_MAX_INT)
            argb[index] = Color.argb(alpha, red, green, blue)
            covered = true
        }
        if (!covered) return null
        // Opacity is baked into every pixel so the shader's `opacity * alpha` stays correct.
        return CloudLayerPixels(width, height, argb, coverage = null, opacity = 1.0f)
    }

    private fun alphaOf(pixels: CloudLayerPixels, index: Int): Float =
        Color.alpha(pixels.argb[index]) / BYTE_MAX

    private fun mixChannel(
        subject: Int?,
        subjectWeight: Float,
        background: Int?,
        backgroundWeight: Float,
        channel: (Int) -> Int
    ): Int {
        val total = subjectWeight + backgroundWeight
        if (total <= WEIGHT_EPSILON) return 0
        val weighted = (subject?.let { channel(it) * subjectWeight } ?: 0.0f) +
            (background?.let { channel(it) * backgroundWeight } ?: 0.0f)
        return (weighted / total).roundToInt().coerceIn(0, BYTE_MAX_INT)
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
        if (maskRef.isEmpty()) return CloudLayerSetComposite(CloudLayerSetStatus.NO_FIXED_MASK)
        // Every role layer must be bound to the same generation-time fixed mask. A later mask
        // regeneration changes a layer's meaning without changing its geometry digest, so it must be
        // refused rather than composed through the new mask.
        val present = listOfNotNull(subjectLayer, backgroundLayer)
        if (present.any { it.fixedMaskRef?.trim() != maskRef }) {
            return CloudLayerSetComposite(CloudLayerSetStatus.MASK_CHANGED)
        }
        val mask = loadFixedMask(graph, maskRef, width, height, sourceAspect)
            ?: return CloudLayerSetComposite(CloudLayerSetStatus.NO_FIXED_MASK)

        val subjectLoad = load(subjectLayer, graph, width, height)
        val backgroundLoad = load(backgroundLayer, graph, width, height)
        val subject = subjectLoad.pixels
        val background = backgroundLoad.pixels
        val pixels = CloudLayerSetCompositor.compose(subject, background, mask, width, height)
        if (pixels != null) {
            val applied = buildSet {
                if (subject != null) add(LayerRole.SUBJECT)
                if (background != null) add(LayerRole.BACKGROUND)
            }
            return CloudLayerSetComposite(CloudLayerSetStatus.COMPOSED, pixels, applied)
        }
        val statuses = listOfNotNull(subjectLoad.status, backgroundLoad.status)
        val status = if (statuses.isNotEmpty() && statuses.all { it == CloudBlendStatus.GEOMETRY_MISMATCH }) {
            CloudLayerSetStatus.GEOMETRY_MISMATCH
        } else {
            CloudLayerSetStatus.ASSET_INVALID
        }
        return CloudLayerSetComposite(status)
    }

    /**
     * Lightweight, pixel-free status of the role set for the panel.
     *
     * Reads and verifies the fixed mask and each layer payload but does not decode or compose pixels,
     * so it can report a missing asset or a changed mask without deleting anything or regenerating.
     */
    fun inspect(graph: EditGraph): CloudLayerSetStatus {
        val subjectLayer = graph.layerForRole(LayerRole.SUBJECT)
        val backgroundLayer = graph.layerForRole(LayerRole.BACKGROUND)
        if (subjectLayer == null && backgroundLayer == null) {
            return CloudLayerSetStatus.NO_LAYER
        }
        val maskRef = graph.subject.maskRef.trim()
        if (maskRef.isEmpty()) return CloudLayerSetStatus.NO_FIXED_MASK
        val present = listOfNotNull(subjectLayer, backgroundLayer)
        if (present.any { it.fixedMaskRef?.trim() != maskRef }) {
            return CloudLayerSetStatus.MASK_CHANGED
        }
        val maskDigest = SubjectMaskCodec.digestFromRef(maskRef)
            ?: return CloudLayerSetStatus.NO_FIXED_MASK
        if (assets.read(maskRef, maskDigest) == null) {
            return CloudLayerSetStatus.NO_FIXED_MASK
        }
        var anyValid = false
        var anyGeometryMismatch = false
        var anyAssetInvalid = false
        present.forEach { layer ->
            if (!CloudGeometryDigest.matches(layer, graph.geometry)) {
                anyGeometryMismatch = true
                return@forEach
            }
            val digest = layer.sha256.trim().takeIf(::isSha256Hex) ?: digestFromPath(layer.imageRelPath)
            if (digest == null || assets.read(layer.imageRelPath, digest) == null) {
                anyAssetInvalid = true
            } else {
                anyValid = true
            }
        }
        return when {
            anyValid -> CloudLayerSetStatus.COMPOSED
            anyAssetInvalid -> CloudLayerSetStatus.ASSET_INVALID
            anyGeometryMismatch -> CloudLayerSetStatus.GEOMETRY_MISMATCH
            else -> CloudLayerSetStatus.ASSET_INVALID
        }
    }

    private fun digestFromPath(relativePath: String): String? {
        val name = relativePath.substringAfterLast('/').substringBeforeLast('.')
        return name.substringAfterLast('_', "").takeIf(::isSha256Hex)
    }

    private fun isSha256Hex(value: String): Boolean =
        value.length == 64 && value.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }

    private fun load(
        layer: CloudEditLayerRef?,
        graph: EditGraph,
        width: Int,
        height: Int
    ): PreparedRole {
        if (layer == null) return PreparedRole(null, null)
        return when (val loaded = blender.prepareImage(layer, graph.geometry, width, height)) {
            is CloudLayerLoad.Ready -> PreparedRole(loaded.pixels, null)
            is CloudLayerLoad.NotApplied -> {
                Timber.w("Role layer skipped: %s", loaded.status)
                PreparedRole(null, loaded.status)
            }
        }
    }

    private class PreparedRole(val pixels: CloudLayerPixels?, val status: CloudBlendStatus?)

    /**
     * Reads the content-addressed `SubjectMask` and maps it into the output frame.
     *
     * For a non-identity Pass A framing the mask is sampled through the same inverse homography the
     * frame was resampled with, so a crop or rotation does not stretch the pre-crop silhouette.
     *
     * @return The shared coverage, or `null` when the reference is absent, escaping, tampered with,
     *   not a decodable mask, or cannot be mapped because [sourceAspect] is unknown.
     */
    private fun loadFixedMask(
        graph: EditGraph,
        maskRef: String,
        width: Int,
        height: Int,
        sourceAspect: Float?
    ): FloatArray? {
        val digest = SubjectMaskCodec.digestFromRef(maskRef) ?: return null
        val payload = assets.read(maskRef, digest) ?: return null
        val subjectMask = SubjectMaskCodec.decode(payload) ?: return null
        if (graph.geometry.isIdentity()) return resample(subjectMask, width, height)
        val aspect = sourceAspect?.takeIf { it.isFinite() && it > 0.0f } ?: return null
        val inverse = GeometryMath.buildPassAInverseMatrix(graph.geometry, aspect)
        val coverage = FloatArray(width * height)
        for (row in 0 until height) {
            val v = (row + 0.5f) / height
            for (column in 0 until width) {
                val u = (column + 0.5f) / width
                val source = inverse.map(u, v)
                coverage[row * width + column] = subjectMask.sample(source.u, source.v)
            }
        }
        return coverage
    }

    private fun resample(mask: SubjectMask, width: Int, height: Int): FloatArray {
        if (mask.width == width && mask.height == height) return mask.alpha.copyOf()
        val coverage = FloatArray(width * height)
        for (row in 0 until height) {
            val v = (row + 0.5f) / height
            for (column in 0 until width) {
                val u = (column + 0.5f) / width
                coverage[row * width + column] = mask.sample(u, v)
            }
        }
        return coverage
    }
}
