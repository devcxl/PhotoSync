package cn.devcxl.photosync.editor.cloud

import java.util.Base64

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Seam under test: [ArkSplitResponseParser] and [ArkSplitOrdering] — the provider contract of the
 * layer-decomposition response, decided without decoding a single pixel.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ArkSplitResponseParserTest {

    @Test
    fun shouldParseBaseAndLayersWithTheirBounds_whenResponseIsWellFormed() {
        val body = response(
            basePayload(),
            layer("person", z = 1, left = 10, top = 20, right = 110, bottom = 220),
            layer("floor", z = 2, left = 0, top = 200, right = 100, bottom = 400)
        )

        val parsed = ArkSplitResponseParser.parse(body)

        assertTrue("Expected a parsed response", parsed is ArkSplitParse.Ok)
        val ok = parsed as ArkSplitParse.Ok
        assertEquals("layer-0", ok.base.name)
        assertEquals(listOf("person", "floor"), ok.layers.map { it.name })
        assertEquals(ArkSplitBounds(10, 20, 110, 220), ok.layers.first().bounds)
        assertEquals(2, ok.layers.last().zIndex)
    }

    @Test
    fun shouldRejectResponse_whenNoLayerCanServeAsTheBase() {
        val body = response(layer("person", z = 1, left = 0, top = 0, right = 10, bottom = 10))

        val parsed = ArkSplitResponseParser.parse(body)

        assertEquals(ArkSplitDefect.NO_BASE_LAYER, (parsed as ArkSplitParse.Failed).defect)
    }

    @Test
    fun shouldRejectResponse_whenTwoLayersAreBoundsless() {
        val body = response(basePayload(), basePayload())

        val parsed = ArkSplitResponseParser.parse(body)

        assertEquals(ArkSplitDefect.MULTIPLE_BASE_LAYERS, (parsed as ArkSplitParse.Failed).defect)
    }

    @Test
    fun shouldRejectResponse_whenTheLayerCountExceedsTheLimit() {
        val entries = mutableListOf<JSONObject>(basePayload())
        repeat(ArkSplitLimits.MAX_LAYERS) { index ->
            entries += layer("l$index", z = index + 1, left = 0, top = 0, right = 10, bottom = 10)
        }

        val parsed = ArkSplitResponseParser.parse(response(*entries.toTypedArray()))

        assertEquals(ArkSplitDefect.TOO_MANY_LAYERS, (parsed as ArkSplitParse.Failed).defect)
    }

    @Test
    fun shouldRejectResponse_whenALayerHasInvertedBounds() {
        val body = response(
            basePayload(),
            layer("broken", z = 1, left = 100, top = 0, right = 10, bottom = 20)
        )

        val parsed = ArkSplitResponseParser.parse(body)

        assertEquals(ArkSplitDefect.INVALID_BOUNDS, (parsed as ArkSplitParse.Failed).defect)
    }

    @Test
    fun shouldRejectResponse_whenALayerHasAnOutOfRangeZIndex() {
        val body = response(
            basePayload(),
            layer("person", z = ArkSplitLimits.MAX_Z_INDEX + 1, left = 0, top = 0, right = 5, bottom = 5)
        )

        val parsed = ArkSplitResponseParser.parse(body)

        assertEquals(ArkSplitDefect.INVALID_Z_INDEX, (parsed as ArkSplitParse.Failed).defect)
    }

    @Test
    fun shouldRejectResponse_whenALayerCarriesNoPayload() {
        val body = response(
            basePayload(),
            JSONObject()
                .put("name", "empty")
                .put("z_index", 1)
                .put("bounding_box", absoluteBounds(0, 0, 5, 5))
        )

        val parsed = ArkSplitResponseParser.parse(body)

        assertEquals(ArkSplitDefect.EMPTY_PAYLOAD, (parsed as ArkSplitParse.Failed).defect)
    }

    @Test
    fun shouldRejectResponse_whenTheBodyIsNotJson() {
        val parsed = ArkSplitResponseParser.parse("not json".toByteArray())

        assertEquals(ArkSplitDefect.RESPONSE_NOT_JSON, (parsed as ArkSplitParse.Failed).defect)
    }

    @Test
    fun shouldOrderBottomToTopByZIndex_whenTheArrayIsShuffled() {
        val parsed = ArkSplitResponseParser.parse(
            response(
                layer("top", z = 9, left = 0, top = 0, right = 50, bottom = 50),
                basePayload(),
                layer("middle", z = 3, left = 0, top = 0, right = 50, bottom = 50),
                layer("bottom", z = 1, left = 0, top = 0, right = 50, bottom = 50)
            )
        ) as ArkSplitParse.Ok

        assertEquals(
            listOf("bottom", "middle", "top"),
            ArkSplitOrdering.ordered(parsed.layers).map { it.name }
        )
    }

    @Test
    fun shouldOrderDeterministicallyByArea_whenZIndexIsMissing() {
        val large = layer("large", z = null, left = 0, top = 0, right = 200, bottom = 200)
        val small = layer("small", z = null, left = 10, top = 10, right = 60, bottom = 60)

        val forward = ArkSplitResponseParser.parse(response(basePayload(), large, small))
        val reversed = ArkSplitResponseParser.parse(response(basePayload(), small, large))

        val forwardOrder = ArkSplitOrdering.ordered((forward as ArkSplitParse.Ok).layers).map { it.name }
        val reversedOrder = ArkSplitOrdering.ordered((reversed as ArkSplitParse.Ok).layers).map { it.name }
        assertEquals(
            "The larger (lower) layer must come first regardless of array order",
            listOf("large", "small"),
            forwardOrder
        )
        assertEquals(forwardOrder, reversedOrder)
    }

    @Test
    fun shouldOrderByBounds_whenTwoLayersShareTheSameZIndex() {
        val left = layer("left", z = 1, left = 0, top = 0, right = 100, bottom = 100)
        val right = layer("right", z = 1, left = 100, top = 0, right = 200, bottom = 100)

        val forward = ArkSplitResponseParser.parse(response(basePayload(), right, left))
        val reversed = ArkSplitResponseParser.parse(response(basePayload(), left, right))

        assertEquals(
            listOf("left", "right"),
            ArkSplitOrdering.ordered((forward as ArkSplitParse.Ok).layers).map { it.name }
        )
        assertEquals(
            listOf("left", "right"),
            ArkSplitOrdering.ordered((reversed as ArkSplitParse.Ok).layers).map { it.name }
        )
    }

    private fun response(vararg entries: JSONObject): ByteArray {
        val data = JSONArray()
        entries.forEach(data::put)
        return JSONObject().put("data", data).toString().toByteArray()
    }

    private fun basePayload(): JSONObject = JSONObject()
        .put("name", "layer-0")
        .put("z_index", 0)
        .put("b64_json", base64("base"))

    private fun layer(
        name: String,
        z: Int?,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int
    ): JSONObject = JSONObject()
        .put("name", name)
        .apply { z?.let { put("z_index", it) } }
        .put("bounding_box", absoluteBounds(left, top, right, bottom))
        .put("b64_json", base64(name))

    private fun absoluteBounds(left: Int, top: Int, right: Int, bottom: Int): JSONObject =
        JSONObject().put("absolute", JSONArray(listOf(left, top, right, bottom)))

    private fun base64(text: String): String =
        Base64.getEncoder().encodeToString(text.toByteArray())
}
