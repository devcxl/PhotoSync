package cn.devcxl.photosync.editor.cloud

import android.graphics.Color

/** What the mapper did with one native layer. */
enum class ArkSplitUse {

    /** The layer lies over the fixed subject mask and becomes the subject candidate. */
    SUBJECT,

    /** The layer does not describe the subject, so it is merged into the background candidate. */
    BACKGROUND_MERGE,

    /** The layer carries no visible pixel and is discarded. */
    DROPPED
}

/**
 * Enumerable fate of one native layer.
 *
 * @property name Provider-assigned name, kept only to explain what happened.
 * @property zIndex Declared order, or `null` when absent.
 * @property subjectShare Mean fixed-mask coverage over the layer's opaque pixels, in `0..1`.
 * @property use What the composer will do with the layer.
 */
data class ArkSplitLayerDecision(
    val name: String,
    val zIndex: Int?,
    val subjectShare: Float,
    val use: ArkSplitUse
)

/**
 * The deterministic role plan of one native split.
 *
 * @property base The boundsless layer, always the background candidate.
 * @property subjectLayers Layers mapped to the subject role, bottom to top.
 * @property backgroundLayers Extra layers merged over the base, bottom to top.
 * @property decisions One entry per placed layer, in z order; the base is not included.
 */
class ArkSplitPlan(
    val base: ArkSplitDecodedLayer,
    val subjectLayers: List<ArkSplitDecodedLayer>,
    val backgroundLayers: List<ArkSplitDecodedLayer>,
    val decisions: List<ArkSplitLayerDecision>
) {

    /** True when the plan can produce a subject layer at all. */
    val hasSubject: Boolean get() = subjectLayers.isNotEmpty()
}

/**
 * Maps native layers onto the two product roles: subject and background.
 *
 * No object list ever leaves this step. A layer either overlaps the local fixed subject mask (and
 * becomes part of the single subject layer), is merged into the background candidate, or is dropped
 * as empty. The decision is recorded so the UI can say what happened.
 *
 * The local fixed mask remains authoritative: this mapping only decides *which native pixels are
 * offered* for each role. Final pixels are still composed through the mask by
 * [cn.devcxl.photosync.editor.render.CloudLayerSetCompositor].
 */
object ArkSplitRoleMapper {

    /** Minimum mean mask coverage for a layer to count as the subject. */
    const val SUBJECT_SHARE_THRESHOLD = 0.5f

    /** Alpha above which a layer pixel counts as visible. */
    private const val ALPHA_VISIBLE = 24

    /** At most this many samples per axis; the mask is smooth, so a grid is enough. */
    private const val MAX_SAMPLES_PER_AXIS = 128

    /**
     * @param decoded Validated split pixels.
     * @param subjectAt Fixed-mask sampler in **base-image normalized coordinates**.
     * @return The plan, or `null` when no layer overlaps the subject (an unusable split).
     */
    fun plan(
        decoded: ArkSplitDecode.Ok,
        subjectAt: (u: Float, v: Float) -> Float
    ): ArkSplitPlan? {
        val ordered = ArkSplitOrdering.ordered(decoded.layers.map { it.descriptor })
        val byDescriptor = decoded.layers.associateBy { it.descriptor }
        val decisions = mutableListOf<ArkSplitLayerDecision>()
        val subject = mutableListOf<ArkSplitDecodedLayer>()
        val background = mutableListOf<ArkSplitDecodedLayer>()
        for (descriptor in ordered) {
            val layer = byDescriptor[descriptor] ?: continue
            val share = subjectShare(decoded.base, layer, subjectAt)
            val use = when {
                share <= 0.0f && visibleShare(layer) <= 0.0f -> ArkSplitUse.DROPPED
                share >= SUBJECT_SHARE_THRESHOLD -> ArkSplitUse.SUBJECT
                else -> ArkSplitUse.BACKGROUND_MERGE
            }
            decisions += ArkSplitLayerDecision(
                name = descriptor.name,
                zIndex = descriptor.zIndex,
                subjectShare = share,
                use = use
            )
            when (use) {
                ArkSplitUse.SUBJECT -> subject += layer
                ArkSplitUse.BACKGROUND_MERGE -> background += layer
                ArkSplitUse.DROPPED -> Unit
            }
        }
        if (subject.isEmpty()) return null
        return ArkSplitPlan(
            base = decoded.base,
            subjectLayers = subject,
            backgroundLayers = background,
            decisions = decisions
        )
    }

    private fun subjectShare(
        base: ArkSplitDecodedLayer,
        layer: ArkSplitDecodedLayer,
        subjectAt: (Float, Float) -> Float
    ): Float {
        val stepX = (layer.bitmap.width / MAX_SAMPLES_PER_AXIS).coerceAtLeast(1)
        val stepY = (layer.bitmap.height / MAX_SAMPLES_PER_AXIS).coerceAtLeast(1)
        var sum = 0.0f
        var samples = 0
        var y = 0
        while (y < layer.bitmap.height) {
            var x = 0
            while (x < layer.bitmap.width) {
                if (Color.alpha(layer.bitmap.getPixel(x, y)) >= ALPHA_VISIBLE) {
                    val (u, v) = baseCoordinates(base, layer, x, y)
                    sum += subjectAt(u, v).coerceIn(0.0f, 1.0f)
                    samples++
                }
                x += stepX
            }
            y += stepY
        }
        if (samples == 0) return 0.0f
        return sum / samples
    }

    private fun visibleShare(layer: ArkSplitDecodedLayer): Float {
        val stepX = (layer.bitmap.width / MAX_SAMPLES_PER_AXIS).coerceAtLeast(1)
        val stepY = (layer.bitmap.height / MAX_SAMPLES_PER_AXIS).coerceAtLeast(1)
        var visible = 0
        var samples = 0
        var y = 0
        while (y < layer.bitmap.height) {
            var x = 0
            while (x < layer.bitmap.width) {
                if (Color.alpha(layer.bitmap.getPixel(x, y)) >= ALPHA_VISIBLE) visible++
                samples++
                x += stepX
            }
            y += stepY
        }
        return if (samples == 0) 0.0f else visible.toFloat() / samples
    }

    /** Maps one layer pixel into the base image's normalized coordinate space. */
    internal fun baseCoordinates(
        base: ArkSplitDecodedLayer,
        layer: ArkSplitDecodedLayer,
        x: Int,
        y: Int
    ): Pair<Float, Float> {
        val bounds = layer.descriptor.bounds
        val u = if (bounds == null) {
            (x + 0.5f) / layer.bitmap.width
        } else {
            (bounds.left + (x + 0.5f) * bounds.width / layer.bitmap.width) / base.sourceWidth
        }
        val v = if (bounds == null) {
            (y + 0.5f) / layer.bitmap.height
        } else {
            (bounds.top + (y + 0.5f) * bounds.height / layer.bitmap.height) / base.sourceHeight
        }
        return u.coerceIn(0.0f, 1.0f) to v.coerceIn(0.0f, 1.0f)
    }
}
