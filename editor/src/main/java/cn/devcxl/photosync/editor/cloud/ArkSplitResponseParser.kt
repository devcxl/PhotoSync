package cn.devcxl.photosync.editor.cloud

import android.util.Base64

import org.json.JSONArray
import org.json.JSONObject

/** Outcome of parsing one Ark layer-decomposition response. */
sealed interface ArkSplitParse {

    /**
     * The response carries one base layer plus zero or more placed layers.
     *
     * @property base The boundsless layer, used as the background candidate.
     * @property layers Placed layers in **response order**; consume them through
     *   [ArkSplitOrdering] so the result never depends on that order.
     */
    class Ok(val base: ArkSplitLayerDescriptor, val layers: List<ArkSplitLayerDescriptor>) :
        ArkSplitParse

    /** The response cannot be used; [message] is a sanitized provider detail when there was one. */
    class Failed(val defect: ArkSplitDefect, val message: String? = null) : ArkSplitParse
}

/**
 * Parses the `data[]` array of an Ark `layer_decomposition` response.
 *
 * The parser never decodes a pixel. It decides the cheap structural contract only: one boundsless
 * base layer, bounded non-base layers, admissible `z_index` values, payload presence and the layer
 * count ceiling. Bounds are re-checked against the decoded base frame by [ArkSplitDecoder], because
 * their range depends on a size this step does not know yet.
 */
object ArkSplitResponseParser {

    private const val FIELD_DATA = "data"
    private const val FIELD_NAME = "name"
    private const val FIELD_Z_INDEX = "z_index"
    private const val FIELD_BOUNDING_BOX = "bounding_box"
    private const val FIELD_ABSOLUTE = "absolute"
    private const val FIELD_B64 = "b64_json"
    private const val FIELD_URL = "url"
    private const val BOUNDS_COUNT = 4

    /** Parses [body] as an Ark layer-decomposition response. */
    fun parse(body: ByteArray): ArkSplitParse {
        val json = parseJsonObject(body)
            ?: return ArkSplitParse.Failed(ArkSplitDefect.RESPONSE_NOT_JSON)
        val data = json.optJSONArray(FIELD_DATA)
            ?: return ArkSplitParse.Failed(ArkSplitDefect.NO_IMAGE)
        if (data.length() == 0) return ArkSplitParse.Failed(ArkSplitDefect.NO_IMAGE)
        if (data.length() > ArkSplitLimits.MAX_LAYERS) {
            return ArkSplitParse.Failed(ArkSplitDefect.TOO_MANY_LAYERS, providerErrorMessage(body))
        }
        val base = mutableListOf<ArkSplitLayerDescriptor>()
        val layers = mutableListOf<ArkSplitLayerDescriptor>()
        for (index in 0 until data.length()) {
            when (val entry = parseEntry(data.optJSONObject(index))) {
                is EntryParse.Failed -> return ArkSplitParse.Failed(entry.defect)
                is EntryParse.Ok -> {
                    if (entry.layer.isBase) base += entry.layer else layers += entry.layer
                }
            }
        }
        if (base.isEmpty()) {
            return ArkSplitParse.Failed(ArkSplitDefect.NO_BASE_LAYER, providerErrorMessage(body))
        }
        if (base.size > 1) {
            return ArkSplitParse.Failed(ArkSplitDefect.MULTIPLE_BASE_LAYERS, providerErrorMessage(body))
        }
        return ArkSplitParse.Ok(base.single(), layers)
    }

    private sealed interface EntryParse {
        class Ok(val layer: ArkSplitLayerDescriptor) : EntryParse

        class Failed(val defect: ArkSplitDefect) : EntryParse
    }

    private fun parseEntry(json: JSONObject?): EntryParse {
        if (json == null) return EntryParse.Failed(ArkSplitDefect.NO_IMAGE)
        val payload = when (val parsed = parsePayload(json)) {
            is PayloadParse.Failed -> return EntryParse.Failed(parsed.defect)
            is PayloadParse.Ok -> parsed.payload
        }
        val zIndex = when (val parsed = parseZIndex(json)) {
            is ZParse.Failed -> return EntryParse.Failed(ArkSplitDefect.INVALID_Z_INDEX)
            is ZParse.Ok -> parsed.zIndex
        }
        val bounds = json.optJSONObject(FIELD_BOUNDING_BOX)
        if (bounds == null) {
            return EntryParse.Ok(
                ArkSplitLayerDescriptor(
                    name = json.optString(FIELD_NAME),
                    zIndex = zIndex,
                    bounds = null,
                    payload = payload
                )
            )
        }
        val absolute = when (val parsed = parseBounds(bounds)) {
            is BoundsParse.Failed -> return EntryParse.Failed(parsed.defect)
            is BoundsParse.Ok -> parsed.bounds
        }
        return EntryParse.Ok(
            ArkSplitLayerDescriptor(
                name = json.optString(FIELD_NAME),
                zIndex = zIndex,
                bounds = absolute,
                payload = payload
            )
        )
    }

    private sealed interface PayloadParse {
        class Ok(val payload: ArkSplitPayload) : PayloadParse

        class Failed(val defect: ArkSplitDefect) : PayloadParse
    }

    private fun parsePayload(json: JSONObject): PayloadParse {
        val encoded = json.optString(FIELD_B64).takeIf { it.isNotBlank() }
        if (encoded != null) {
            val bytes = try {
                Base64.decode(encoded, Base64.DEFAULT)
            } catch (e: IllegalArgumentException) {
                return PayloadParse.Failed(ArkSplitDefect.EMPTY_PAYLOAD)
            }
            if (bytes.isEmpty()) return PayloadParse.Failed(ArkSplitDefect.EMPTY_PAYLOAD)
            return PayloadParse.Ok(ArkSplitPayload.Inline(bytes))
        }
        val url = json.optString(FIELD_URL).takeIf { it.isNotBlank() }
            ?: return PayloadParse.Failed(ArkSplitDefect.EMPTY_PAYLOAD)
        return PayloadParse.Ok(ArkSplitPayload.Remote(url))
    }

    private sealed interface ZParse {
        class Ok(val zIndex: Int?) : ZParse

        data object Failed : ZParse
    }

    /** Reads `z_index`; absent or `null` means "not declared", which is legal. */
    private fun parseZIndex(json: JSONObject): ZParse {
        if (!json.has(FIELD_Z_INDEX) || json.isNull(FIELD_Z_INDEX)) return ZParse.Ok(null)
        val value = json.opt(FIELD_Z_INDEX)
        val z = when (value) {
            is Int -> value
            is Number -> value.toInt().takeIf { value.toDouble() == it.toDouble() }
            else -> null
        } ?: return ZParse.Failed
        if (z < 0 || z > ArkSplitLimits.MAX_Z_INDEX) return ZParse.Failed
        return ZParse.Ok(z)
    }

    private sealed interface BoundsParse {
        class Ok(val bounds: ArkSplitBounds) : BoundsParse

        class Failed(val defect: ArkSplitDefect) : BoundsParse
    }

    private fun parseBounds(json: JSONObject): BoundsParse {
        val array = json.optJSONArray(FIELD_ABSOLUTE)
            ?: return BoundsParse.Failed(ArkSplitDefect.LAYER_WITHOUT_BOUNDS)
        if (array.length() != BOUNDS_COUNT) {
            return BoundsParse.Failed(ArkSplitDefect.INVALID_BOUNDS)
        }
        val values = IntArray(BOUNDS_COUNT)
        for (index in 0 until BOUNDS_COUNT) {
            val value = array.opt(index)
            if (value !is Number) return BoundsParse.Failed(ArkSplitDefect.INVALID_BOUNDS)
            values[index] = value.toInt()
        }
        val (left, top, right, bottom) = values
        if (left < 0 || top < 0 || right <= left || bottom <= top) {
            return BoundsParse.Failed(ArkSplitDefect.INVALID_BOUNDS)
        }
        return BoundsParse.Ok(ArkSplitBounds(left = left, top = top, right = right, bottom = bottom))
    }
}

/**
 * Deterministic bottom-to-top order of the placed layers.
 *
 * - When every layer declares `z_index`, that is the primary key; equal values fall back to the
 *   deterministic key below.
 * - When any layer omits `z_index`, the declared values are ignored **for all layers** so the
 *   sequence cannot be half-ordered; the deterministic key decides.
 * - The deterministic key is (area descending, then bounds, then name, then payload fingerprint):
 *   larger areas are the lower layers, and nothing in it depends on the array position.
 */
object ArkSplitOrdering {

    /** Returns [layers] in a stable bottom-to-top order. */
    fun ordered(layers: List<ArkSplitLayerDescriptor>): List<ArkSplitLayerDescriptor> {
        if (layers.size < 2) return layers.toList()
        val useZIndex = layers.all { it.zIndex != null }
        return layers.sortedWith(
            compareBy<ArkSplitLayerDescriptor>(
                { if (useZIndex) it.zIndex ?: 0 else 0 },
                { -(it.bounds?.area ?: Long.MAX_VALUE) },
                { it.bounds?.left ?: Int.MAX_VALUE },
                { it.bounds?.top ?: Int.MAX_VALUE },
                { it.bounds?.right ?: Int.MAX_VALUE },
                { it.bounds?.bottom ?: Int.MAX_VALUE },
                { it.name },
                { payloadFingerprint(it.payload) }
            )
        )
    }

    private fun payloadFingerprint(payload: ArkSplitPayload): Int = when (payload) {
        is ArkSplitPayload.Inline -> payload.bytes.contentHashCode()
        is ArkSplitPayload.Remote -> payload.url.hashCode()
    }
}
