package cn.devcxl.photosync.editor.cloud

/**
 * A layer payload as returned by the Ark layer-decomposition request.
 *
 * Kept as a reference until the decoder admits it: an inline base64 payload already costs memory, so
 * nothing is decoded before the layer count, byte size and coordinate checks have passed.
 */
sealed interface ArkSplitPayload {

    /** Base64 payload that traveled inside the JSON response. */
    class Inline(val bytes: ByteArray) : ArkSplitPayload

    /** Provider-hosted result URL; only fetched over verified HTTPS, never with the API key. */
    class Remote(val url: String) : ArkSplitPayload
}

/**
 * Pixel bounds of one layer inside the base image, in base-image coordinates.
 *
 * Ark reports `bounding_box.absolute` as `[left, top, right, bottom]` relative to the regenerated
 * base frame. A layer without bounds is the base itself.
 */
data class ArkSplitBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {

    val width: Int get() = right - left

    val height: Int get() = bottom - top

    /** Area in pixels; used as the deterministic fallback order when `z_index` is absent. */
    val area: Long get() = width.toLong() * height.toLong()
}

/**
 * One `data[]` entry of an Ark layer-decomposition response before decoding.
 *
 * @property name Provider-assigned layer name; informative only, never a product concept.
 * @property zIndex Declared stacking order, or `null` when the response omitted it.
 * @property bounds Placement inside the base frame, or `null` for the base layer itself.
 * @property payload Inline or remote image payload.
 */
data class ArkSplitLayerDescriptor(
    val name: String,
    val zIndex: Int?,
    val bounds: ArkSplitBounds?,
    val payload: ArkSplitPayload
) {

    /** True for the one layer that carries no bounds and is used as the background candidate. */
    val isBase: Boolean get() = bounds == null
}

/** Why an Ark layer-decomposition response or request could not be used. */
enum class ArkSplitDefect {

    /** The response body was not a JSON object. */
    RESPONSE_NOT_JSON,

    /** The response carried no `data` array or an empty one. */
    NO_IMAGE,

    /** More layers than [ArkSplitLimits.MAX_LAYERS] were returned. */
    TOO_MANY_LAYERS,

    /** No layer without bounds, so there is no background candidate. */
    NO_BASE_LAYER,

    /** More than one layer without bounds. */
    MULTIPLE_BASE_LAYERS,

    /** A non-base layer carried no `bounding_box`. */
    LAYER_WITHOUT_BOUNDS,

    /** `left >= right` or `top >= bottom`. */
    INVALID_BOUNDS,

    /** A bound falls outside the base frame, or the frame itself is not admissible. */
    BOUNDS_OUT_OF_RANGE,

    /** `z_index` was present but not an integer in the accepted range. */
    INVALID_Z_INDEX,

    /** An entry had neither `b64_json` nor a usable `url`. */
    EMPTY_PAYLOAD,

    /** A payload did not decode, or was not an image this client accepts. */
    NOT_AN_IMAGE,

    /** A layer image disagrees with both the base frame and its own bounds. */
    UNEXPECTED_LAYER_SIZE,

    /** Decoded pixels of all layers together exceed the cumulative budget. */
    PIXEL_BUDGET_EXCEEDED,

    /** No layer overlapped the fixed subject mask, so a subject layer cannot be produced. */
    NO_SUBJECT_LAYER,

    /** Compressed bytes of the base plus all layers exceed the cumulative transfer budget. */
    COMPRESSED_BUDGET_EXCEEDED
}

/**
 * Hard limits applied to one Ark layer-decomposition response.
 *
 * These are client-side safety limits, not provider guarantees: a hostile or broken endpoint must not
 * be able to make the app decode an unbounded number of unbounded images.
 */
object ArkSplitLimits {

    /** Maximum number of `data[]` entries accepted. */
    const val MAX_LAYERS = 32

    /** Maximum decoded edge of any one image. */
    const val MAX_IMAGE_EDGE = 8_192

    /** Maximum decoded pixels of any one image. */
    const val MAX_IMAGE_PIXELS = 64_000_000L

    /** Maximum `z_index` accepted from the response. */
    const val MAX_Z_INDEX = 4_096

    /** Cumulative decoded-pixel budget, expressed as a multiple of the output frame. */
    const val TOTAL_PIXEL_BUDGET_FACTOR = 6L

    /** Lower bound of the cumulative budget so a tiny thumbnail cannot starve a normal split. */
    const val MIN_TOTAL_PIXEL_BUDGET = 24_000_000L

    /**
     * Cumulative **compressed** bytes accepted across the base and every layer of one response.
     *
     * The per-image edge/pixel limits bound decoding, not transfer: a response could stay under both
     * while shipping dozens of individually small but cumulatively huge PNGs, over several remote
     * URLs. This budget is spent as each payload arrives, so the download stops instead of filling
     * the heap and the cache.
     */
    const val TOTAL_COMPRESSED_BYTES_BUDGET = 96L * 1024L * 1024L

    /**
     * Per-payload ceiling applied to one remote stream read.
     *
     * A single layer must never consume more than this, even when the cumulative budget still has
     * room: the read stops at `min(this limit, remaining budget)`.
     */
    const val MAX_REMOTE_PAYLOAD_BYTES = 32L * 1024L * 1024L

    /**
     * Cumulative decoded-pixel budget for a split that targets [framePixels].
     *
     * The budget is spent by every layer the decoder admits, so a response with many large layers is
     * rejected before the heap is exhausted rather than after.
     */
    fun totalPixelBudget(framePixels: Long): Long =
        maxOf(MIN_TOTAL_PIXEL_BUDGET, framePixels.coerceAtLeast(1L) * TOTAL_PIXEL_BUDGET_FACTOR)

    /** True when one decoded image of [width] x [height] is admissible on its own. */
    fun admitsImage(width: Int, height: Int): Boolean =
        width in 1..MAX_IMAGE_EDGE &&
            height in 1..MAX_IMAGE_EDGE &&
            width.toLong() * height <= MAX_IMAGE_PIXELS
}
