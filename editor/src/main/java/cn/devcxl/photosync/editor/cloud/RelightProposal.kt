package cn.devcxl.photosync.editor.cloud

import kotlin.math.roundToInt

/**
 * A **light-only** transform derived from one extra relight response.
 *
 * The provider's relight answer is never a result: it is only a proposal. Every field describes
 * illumination — overall exposure, a relative white-balance shift and a directional ramp across the
 * frame — so the accepted pixels are always the original subject pixels multiplied by a bounded
 * gain. Identity, silhouette, clothing and skin texture are preserved by construction because the
 * returned pixels are never used as pixels, only as regional statistics.
 *
 * @property exposure Overall luminance ratio in [MIN_EXPOSURE]..[MAX_EXPOSURE].
 * @property redGain Relative red shift in [MIN_CHANNEL_GAIN]..[MAX_CHANNEL_GAIN].
 * @property greenGain Relative green shift in the same bounds.
 * @property blueGain Relative blue shift in the same bounds.
 * @property lightDx Linear light slope along the normalized x axis.
 * @property lightDy Linear light slope along the normalized y axis.
 */
data class RelightProposal(
    val exposure: Float = 1.0f,
    val redGain: Float = 1.0f,
    val greenGain: Float = 1.0f,
    val blueGain: Float = 1.0f,
    val lightDx: Float = 0.0f,
    val lightDy: Float = 0.0f
) {

    /** True when the proposal would leave every subject pixel unchanged. */
    fun isIdentity(): Boolean =
        exposure == 1.0f &&
            redGain == 1.0f &&
            greenGain == 1.0f &&
            blueGain == 1.0f &&
            lightDx == 0.0f &&
            lightDy == 0.0f

    companion object {
        /** Lower bound of a trusted exposure estimate; darker proposals are clamped, not applied. */
        const val MIN_EXPOSURE = 0.5f

        /** Upper bound of a trusted exposure estimate. */
        const val MAX_EXPOSURE = 1.8f

        /** Lower bound of a per-channel white-balance shift. */
        const val MIN_CHANNEL_GAIN = 0.8f

        /** Upper bound of a per-channel white-balance shift. */
        const val MAX_CHANNEL_GAIN = 1.25f

        /** Upper bound of the directional light slope, as a fraction of the gain. */
        const val MAX_LIGHT_SLOPE = 0.3f

        /** The neutral proposal: no light change at all. */
        val IDENTITY = RelightProposal()
    }
}

/**
 * Estimates a [RelightProposal] from a provider's relight answer.
 *
 * Only regional statistics inside the **hard** part of the fixed subject mask are read: mean
 * luminance, per-channel ratios, and the residual luminance ramp along both axes. A proposal that
 * cannot be estimated (no usable subject pixels, a frame of the wrong size) returns `null`, so the
 * caller fails the relight instead of inventing a look.
 *
 * All arithmetic is pure Kotlin over packed `ARGB_8888` integers, so the estimator is deterministic
 * and JVM-testable without a graphics stack.
 */
object RelightEstimator {

    /** Coverage at or above this threshold counts as the protected subject core. */
    private const val HARD_MASK = 0.5f

    /** Samples darker than this cannot yield a stable ratio and are skipped. */
    private const val MIN_LUMINANCE = 8.0

    /** A per-channel ratio needs at least this much signal to be meaningful. */
    private const val MIN_CHANNEL = 8.0

    /** Minimum usable subject samples before a proposal is trusted. */
    private const val MIN_SAMPLES = 16

    /**
     * Estimates the light change between [base] and [proposed] inside [mask].
     *
     * @param base Original subject pixels in the frame space of the request.
     * @param proposed Provider answer, resampled to the same frame size.
     * @param mask Fixed-mask coverage in `0..1`, row-major.
     * @return A bounded proposal, or `null` when the subject region is too small or too dark.
     */
    fun estimate(
        base: IntArray,
        proposed: IntArray,
        mask: FloatArray,
        width: Int,
        height: Int
    ): RelightProposal? {
        if (width <= 0 || height <= 0) return null
        if (base.size != width * height || proposed.size != base.size || mask.size != base.size) {
            return null
        }
        var samples = 0
        var baseLuminance = 0.0
        var proposedLuminance = 0.0
        var redRatio = 0.0
        var greenRatio = 0.0
        var blueRatio = 0.0
        for (index in base.indices) {
            if (mask[index] < HARD_MASK) continue
            val source = base[index]
            val answer = proposed[index]
            if (alphaOf(source) == 0 || alphaOf(answer) == 0) continue
            val sourceLuminance = luminanceOf(source)
            if (sourceLuminance < MIN_LUMINANCE) continue
            samples++
            baseLuminance += sourceLuminance
            proposedLuminance += luminanceOf(answer)
            redRatio += channelRatio(redOf(source).toDouble(), redOf(answer).toDouble())
            greenRatio += channelRatio(greenOf(source).toDouble(), greenOf(answer).toDouble())
            blueRatio += channelRatio(blueOf(source).toDouble(), blueOf(answer).toDouble())
        }
        if (samples < MIN_SAMPLES) return null
        val meanLuminance = baseLuminance / samples
        val exposure = (proposedLuminance / baseLuminance)
            .toFloat()
            .coerceIn(RelightProposal.MIN_EXPOSURE, RelightProposal.MAX_EXPOSURE)
        // Channel ratios are expressed relative to the overall exposure, so a uniformly brighter
        // frame stays a pure exposure change instead of a double-counted warm shift.
        val redGain = relativeGain(redRatio / samples, exposure)
        val greenGain = relativeGain(greenRatio / samples, exposure)
        val blueGain = relativeGain(blueRatio / samples, exposure)
        var residualDx = 0.0
        var residualDy = 0.0
        var xSquare = 0.0
        var ySquare = 0.0
        for (row in 0 until height) {
            val v = (row + 0.5) / height * 2.0 - 1.0
            for (column in 0 until width) {
                val index = row * width + column
                if (mask[index] < HARD_MASK) continue
                val source = base[index]
                if (alphaOf(source) == 0 || luminanceOf(source) < MIN_LUMINANCE) continue
                val residual = luminanceOf(proposed[index]) - luminanceOf(source) * exposure
                val u = (column + 0.5) / width * 2.0 - 1.0
                residualDx += residual * u
                residualDy += residual * v
                xSquare += u * u
                ySquare += v * v
            }
        }
        val slopeScale = meanLuminance.coerceAtLeast(MIN_LUMINANCE)
        val dx = if (xSquare > 0.0) (residualDx / xSquare / slopeScale) else 0.0
        val dy = if (ySquare > 0.0) (residualDy / ySquare / slopeScale) else 0.0
        return RelightProposal(
            exposure = exposure,
            redGain = redGain,
            greenGain = greenGain,
            blueGain = blueGain,
            lightDx = dx.toFloat().coerceIn(
                -RelightProposal.MAX_LIGHT_SLOPE,
                RelightProposal.MAX_LIGHT_SLOPE
            ),
            lightDy = dy.toFloat().coerceIn(
                -RelightProposal.MAX_LIGHT_SLOPE,
                RelightProposal.MAX_LIGHT_SLOPE
            )
        )
    }

    private fun relativeGain(ratio: Double, exposure: Float): Float =
        if (ratio <= 0.0) {
            1.0f
        } else {
            (ratio / exposure).toFloat().coerceIn(
                RelightProposal.MIN_CHANNEL_GAIN,
                RelightProposal.MAX_CHANNEL_GAIN
            )
        }

    private fun channelRatio(base: Double, proposed: Double): Double =
        if (base < MIN_CHANNEL) 0.0 else proposed / base
}

/**
 * Applies a [RelightProposal] to the original subject pixels through the fixed mask.
 *
 * The output is always `base * boundedGain`: the provider's answer never contributes a pixel, so a
 * model that repainted the face cannot replace it. Alpha follows the base texel (the camera frame or
 * an existing subject layer), so a fully masked-out region cannot lose its RGB to PNG
 * premultiplication; the fixed-mask protection itself is applied by the layer-set compositor, which
 * weights this layer by `mask`.
 */
object RelightComposer {

    /**
     * @param base Original subject pixels; must match [width] x [height].
     * @param mask Fixed-mask coverage in `0..1`, row-major.
     * @param proposal Bounded light proposal from [RelightEstimator].
     * @return A new `ARGB_8888` buffer with the relit subject.
     */
    fun compose(
        base: IntArray,
        mask: FloatArray,
        proposal: RelightProposal,
        width: Int,
        height: Int
    ): IntArray {
        require(width > 0 && height > 0) { "Frame dimensions must be positive" }
        require(base.size == width * height) { "Base pixels do not match the frame" }
        require(mask.size == base.size) { "Fixed mask does not match the frame" }
        val output = IntArray(base.size)
        for (row in 0 until height) {
            val v = (row + 0.5f) / height * 2.0f - 1.0f
            for (column in 0 until width) {
                val index = row * width + column
                val source = base[index]
                val coverage = mask[index].coerceIn(0.0f, 1.0f)
                if (coverage <= 0.0f) {
                    // Outside the subject the relight changes nothing at all.
                    output[index] = source
                    continue
                }
                val u = (column + 0.5f) / width * 2.0f - 1.0f
                val light = (1.0f + proposal.lightDx * u + proposal.lightDy * v)
                    .coerceIn(MIN_LIGHT, MAX_LIGHT)
                val exposure = (proposal.exposure * light).coerceIn(MIN_GAIN, MAX_GAIN)
                // A feathered texel receives only its share of the light change, so the fixed-mask
                // edge stays a smooth transition instead of a step.
                val red = easedChannel(redOf(source), exposure * proposal.redGain, coverage)
                val green = easedChannel(greenOf(source), exposure * proposal.greenGain, coverage)
                val blue = easedChannel(blueOf(source), exposure * proposal.blueGain, coverage)
                // Alpha follows the base texel. Premultiplied PNG encoding zeroes the RGB of a
                // transparent texel, so an alpha derived from the mask would destroy the colour the
                // GL upscale interpolates across the feather band. The fixed mask, not this alpha,
                // is what keeps the relight inside the subject.
                output[index] = argb(alphaOf(source), red, green, blue)
            }
        }
        return output
    }

    /** Applies `coverage` of a gain to one channel, keeping the texel unchanged at zero coverage. */
    private fun easedChannel(source: Int, gain: Float, coverage: Float): Int {
        val eased = 1.0f + coverage * (gain - 1.0f)
        return channel(source * eased)
    }

    private fun channel(value: Float): Int =
        value.roundToInt().coerceIn(0, BYTE_MAX_INT)

    private const val MIN_LIGHT = 0.5f
    private const val MAX_LIGHT = 1.5f
    private const val MIN_GAIN = 0.1f
    private const val MAX_GAIN = 4.0f
    private const val BYTE_MAX_INT = 255
}

internal fun alphaOf(color: Int): Int = (color ushr 24) and 0xFF

internal fun redOf(color: Int): Int = (color ushr 16) and 0xFF

internal fun greenOf(color: Int): Int = (color ushr 8) and 0xFF

internal fun blueOf(color: Int): Int = color and 0xFF

internal fun argb(alpha: Int, red: Int, green: Int, blue: Int): Int =
    (alpha shl 24) or (red shl 16) or (green shl 8) or blue

internal fun luminanceOf(color: Int): Double =
    redOf(color) * 0.2126 + greenOf(color) * 0.7152 + blueOf(color) * 0.0722
