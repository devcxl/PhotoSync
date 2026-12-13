package cn.devcxl.photosync.editor.cloud

import java.io.File

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Base64

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Seam under test: [ArkEditSplitProvider] against a loopback endpoint — the decomposition request
 * shape, the response contract and the "no retry, no credential forwarding" guarantees.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArkEditSplitProviderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private var server: LoopbackHttpServer? = null

    @After
    fun tearDown() {
        server?.close()
    }

    @Test
    fun shouldSendOneImageJsonDecompositionRequest_whenSplitting() {
        lateinit var captured: TestHttpRequest
        startServer { request ->
            captured = request
            jsonResponse(successBody())
        }
        val image = uploadHandle(tempFolder.root, imageBytes(format = Bitmap.CompressFormat.JPEG))

        val result = runBlocking {
            provider().split(ArkSplitRequest(image = image, prompt = "去掉背景里的路人"))
        }

        server?.throwIfFailed()
        assertTrue("Expected a parsed split", result is ArkSplitResult.Success)
        val success = result as ArkSplitResult.Success
        assertEquals("layer-0", success.parse.base.name)
        assertEquals(listOf("person"), success.parse.layers.map { it.name })
        assertEquals("POST", captured.method)
        assertEquals("/api/v3/images/generations", captured.path)
        assertEquals("Bearer ark-test-key", captured.header("authorization"))
        assertTrue(captured.header("content-type").orEmpty().startsWith("application/json"))
        val body = captured.jsonObject()
        assertEquals("ark-model", body.getString("model"))
        assertEquals(true, body.getBoolean("layer_decomposition"))
        assertFalse(
            "no declared cap means no version-specific option: the server default rules",
            body.has("layer_decomposition_options")
        )
        assertTrue("The user prompt must survive", body.getString("prompt").contains("去掉背景里的路人"))
        assertTrue(
            "One input image only",
            body.getString("image").startsWith("data:image/jpeg;base64,")
        )
        assertFalse("Decomposition forbids a transparent-background generation", body.has("background"))
        assertFalse("The platform watermark default must not be overridden", body.has("watermark"))
        assertFalse("Ark has no mask input", body.has("mask"))
        assertFalse("The staged upload must be deleted", image.file.exists())
    }

    @Test
    fun shouldFailTheSplit_whenTheResponseHasNoBaseLayer() {
        startServer {
            jsonResponse(
                JSONObject()
                    .put(
                        "data",
                        JSONArray().put(
                            JSONObject()
                                .put("name", "person")
                                .put("z_index", 1)
                                .put("bounding_box", bounds(0, 0, 4, 4))
                                .put("b64_json", encodeBase64(imageBytes()))
                        )
                    )
                    .toString()
            )
        }

        val result = runBlocking {
            provider().split(
                ArkSplitRequest(uploadHandle(tempFolder.root, imageBytes()), prompt = "")
            )
        }

        assertTrue("A split without a base must fail visibly", result is ArkSplitResult.Failure)
    }

    @Test
    fun shouldResolveEveryRemoteLayerThroughTheGuardedDownloader_whenTheResponseUsesUrls() {
        startServer {
            jsonResponse(
                JSONObject()
                    .put(
                        "data",
                        JSONArray()
                            .put(
                                JSONObject()
                                    .put("name", "layer-0")
                                    .put("z_index", 0)
                                    .put("url", "https://cdn.example.test/base.png")
                            )
                            .put(
                                JSONObject()
                                    .put("name", "person")
                                    .put("z_index", 1)
                                    .put("bounding_box", bounds(0, 0, 4, 4))
                                    .put("url", "https://cdn.example.test/person.png")
                            )
                    )
                    .toString()
            )
        }
        val requested = mutableListOf<String>()
        val provider = provider(downloadLayer = { url, _ ->
            requested += url
            CloudEditResult.Success(imageBytes(), "image/png")
        })

        val result = runBlocking {
            provider.split(ArkSplitRequest(uploadHandle(tempFolder.root, imageBytes()), prompt = ""))
        }

        assertTrue(result is ArkSplitResult.Success)
        assertEquals(
            listOf("https://cdn.example.test/base.png", "https://cdn.example.test/person.png"),
            requested
        )
        assertEquals(1, server!!.requestCount())
    }

    @Test
    fun shouldRefuseACleartextLayerUrl_withoutFetchingIt() {
        startServer {
            jsonResponse(
                JSONObject()
                    .put(
                        "data",
                        JSONArray()
                            .put(
                                JSONObject()
                                    .put("name", "layer-0")
                                    .put("z_index", 0)
                                    .put("url", "http://127.0.0.1:${server!!.port}/base.png")
                            )
                            .put(
                                JSONObject()
                                    .put("name", "person")
                                    .put("z_index", 1)
                                    .put("bounding_box", bounds(0, 0, 4, 4))
                                    .put("b64_json", encodeBase64(imageBytes()))
                            )
                    )
                    .toString()
            )
        }

        val result = runBlocking {
            provider().split(ArkSplitRequest(uploadHandle(tempFolder.root, imageBytes()), prompt = ""))
        }

        assertEquals(
            CloudEditError.EndpointRejected(CloudPolicyRejection.CLEARTEXT_HTTP_FORBIDDEN),
            (result as ArkSplitResult.Failure).error
        )
        assertEquals("An insecure payload URL must not be fetched", 1, server!!.requestCount())
    }

    @Test
    fun shouldReturnTimeoutAfterExactlyOneRequest_whenReadTimesOut() {
        startServer {
            Thread.sleep(1_500)
            jsonResponse("{}")
        }
        val image = uploadHandle(tempFolder.root, imageBytes())

        val result = runBlocking {
            provider(readTimeoutMs = 250).split(ArkSplitRequest(image, prompt = ""))
        }

        assertEquals(
            CloudEditError.Timeout(),
            (result as ArkSplitResult.Failure).error
        )
        assertEquals("A timed-out split must never be retried", 1, server!!.requestCount())
        assertFalse(image.file.exists())
    }

    @Test
    fun shouldMapUnauthorized_whenArkRejectsTheKey() {
        startServer { jsonResponse("""{"error":{"message":"bad key"}}""", status = 401) }

        val result = runBlocking {
            provider().split(ArkSplitRequest(uploadHandle(tempFolder.root, imageBytes()), prompt = ""))
        }

        assertEquals(CloudEditError.Auth, (result as ArkSplitResult.Failure).error)
    }

    @Test
    fun shouldNotContactTheEndpoint_whenNoModelIsConfigured() {
        startServer { jsonResponse("{}") }
        val image = uploadHandle(tempFolder.root, imageBytes())

        val result = runBlocking {
            provider(model = " ").split(ArkSplitRequest(image, prompt = ""))
        }

        val error = (result as ArkSplitResult.Failure).error as CloudEditError.Invalid
        assertEquals(CloudEditIssue.NO_MODEL_CONFIGURED, error.issue)
        assertEquals(0, server!!.requestCount())
        assertFalse(image.file.exists())
    }

    @Test
    fun shouldAbortAndDeleteTheUpload_whenCancelled() {
        startServer {
            Thread.sleep(10_000)
            jsonResponse("{}")
        }
        val image = uploadHandle(tempFolder.root, imageBytes())
        val provider = provider(readTimeoutMs = 30_000)

        val elapsedMs = runBlocking {
            val job = launch(Dispatchers.IO) {
                provider.split(ArkSplitRequest(image, prompt = ""))
            }
            assertTrue("The request never reached the stub", server!!.awaitRequestCount(1))
            val startedAt = System.nanoTime()
            job.cancelAndJoin()
            (System.nanoTime() - startedAt) / 1_000_000
        }

        assertTrue("Cancellation must not wait for the read timeout", elapsedMs < 2_000)
        assertFalse(image.file.exists())
        assertEquals(1, server!!.requestCount())
    }

    private fun successBody(): String {
        val baseBytes = imageBytes(width = 8, height = 6, color = Color.GREEN)
        val personBytes = imageBytes(width = 4, height = 6)
        return JSONObject()
            .put(
                "data",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("name", "layer-0")
                            .put("z_index", 0)
                            .put("b64_json", encodeBase64(baseBytes))
                    )
                    .put(
                        JSONObject()
                            .put("name", "person")
                            .put("z_index", 1)
                            .put("bounding_box", bounds(0, 0, 4, 6))
                            .put("b64_json", encodeBase64(personBytes))
                    )
            )
            .toString()
    }

    @Test
    fun shouldSendTheDeclaredLayerCap_whenTheModelDeclaresOne() {
        lateinit var captured: TestHttpRequest
        startServer { request ->
            captured = request
            jsonResponse(successBody())
        }
        val image = uploadHandle(tempFolder.root, imageBytes(format = Bitmap.CompressFormat.JPEG))

        runBlocking {
            provider().split(
                ArkSplitRequest(image = image, prompt = "", declaredMaxImages = 3)
            )
        }

        server?.throwIfFailed()
        val options = captured.jsonObject().getJSONObject("layer_decomposition_options")
        assertEquals(3, options.getInt("max_images"))
    }

    @Test
    fun shouldClampTheDeclaredLayerCap_whenItFallsOutsideTheDocumentedRange() {
        lateinit var captured: TestHttpRequest
        startServer { request ->
            captured = request
            jsonResponse(successBody())
        }
        val image = uploadHandle(tempFolder.root, imageBytes(format = Bitmap.CompressFormat.JPEG))

        runBlocking {
            provider().split(
                ArkSplitRequest(image = image, prompt = "", declaredMaxImages = 1)
            )
        }

        server?.throwIfFailed()
        assertEquals(
            "a cap below the documented floor must not be sent literally",
            2,
            captured.jsonObject()
                .getJSONObject("layer_decomposition_options")
                .getInt("max_images")
        )
    }

    @Test
    fun shouldSpendRemoteBaseAndMixedLayersExactly_whenTheyExactlyFillTheBudget() {
        startServer { jsonResponse(mixedBody()) }
        val requests = mutableListOf<Pair<String, Long>>()
        val provider = provider(
            compressedBudgetBytes = 12L,
            maxPayloadBytes = 8L,
            downloadLayer = { url, limit ->
                requests += url to limit
                CloudEditResult.Success(ByteArray(4), "image/png")
            }
        )

        val result = runBlocking {
            provider.split(ArkSplitRequest(uploadHandle(tempFolder.root, imageBytes()), prompt = ""))
        }

        assertTrue("Exactly filling the budget must succeed", result is ArkSplitResult.Success)
        assertEquals(
            listOf(
                "https://cdn.example.test/base.png" to 8L,
                "https://cdn.example.test/person.png" to 8L
            ),
            requests
        )
    }

    @Test
    fun shouldStopBeforeTheNextUrl_whenADownloadedPayloadExceedsTheRemainingBudget() {
        startServer { jsonResponse(remoteBody(thirdRemote = true)) }
        val requests = mutableListOf<Pair<String, Long>>()
        val provider = provider(
            compressedBudgetBytes = 10L,
            maxPayloadBytes = 8L,
            downloadLayer = { url, limit ->
                requests += url to limit
                // Deliberately ignores the handed limit: the provider must still refuse the bytes.
                CloudEditResult.Success(ByteArray(6), "image/png")
            }
        )

        val result = runBlocking {
            provider.split(ArkSplitRequest(uploadHandle(tempFolder.root, imageBytes()), prompt = ""))
        }

        assertTrue("An over-budget transfer must fail", result is ArkSplitResult.Failure)
        assertEquals(
            listOf(
                "https://cdn.example.test/base.png" to 8L,
                "https://cdn.example.test/person.png" to 4L
            ),
            requests
        )
        assertFalse(
            "The third URL must never be contacted once the budget is exceeded",
            requests.any { it.first.endsWith("third.png") }
        )
    }

    @Test
    fun shouldStop_whenTheRemoteStreamItselfReportsTooLarge() {
        startServer { jsonResponse(remoteBody(thirdRemote = true)) }
        val requests = mutableListOf<String>()
        val provider = provider(
            compressedBudgetBytes = 10L,
            maxPayloadBytes = 4L,
            downloadLayer = { url, limit ->
                requests += url
                if (limit < 4L || url.endsWith("person.png")) {
                    CloudEditResult.Failure(CloudEditError.TooLarge)
                } else {
                    CloudEditResult.Success(ByteArray(4), "image/png")
                }
            }
        )

        val result = runBlocking {
            provider.split(ArkSplitRequest(uploadHandle(tempFolder.root, imageBytes()), prompt = ""))
        }

        assertTrue(result is ArkSplitResult.Failure)
        assertEquals(
            listOf(
                "https://cdn.example.test/base.png",
                "https://cdn.example.test/person.png"
            ),
            requests
        )
        assertFalse(requests.any { it.endsWith("third.png") })
    }

    @Test
    fun shouldAcceptInlinePayloads_whenTheyExactlyFillTheBudget() {
        startServer { jsonResponse(inlineBody(layerBytes = 4, layers = 2)) }
        var downloads = 0
        val provider = provider(
            compressedBudgetBytes = 12L,
            downloadLayer = { _, _ ->
                downloads++
                CloudEditResult.Success(ByteArray(0), "image/png")
            }
        )

        val result = runBlocking {
            provider.split(ArkSplitRequest(uploadHandle(tempFolder.root, imageBytes()), prompt = ""))
        }

        assertTrue(result is ArkSplitResult.Success)
        assertEquals("An all-inline response needs no download", 0, downloads)
    }

    @Test
    fun shouldRejectInlinePayloads_whenTheyExceedTheBudget_withoutDownloadingAnything() {
        startServer { jsonResponse(inlineBody(layerBytes = 4, layers = 2)) }
        var downloads = 0
        val provider = provider(
            compressedBudgetBytes = 11L,
            downloadLayer = { _, _ ->
                downloads++
                CloudEditResult.Success(ByteArray(0), "image/png")
            }
        )

        val result = runBlocking {
            provider.split(ArkSplitRequest(uploadHandle(tempFolder.root, imageBytes()), prompt = ""))
        }

        assertTrue("One byte over must fail", result is ArkSplitResult.Failure)
        assertEquals(0, downloads)
    }

    /**
     * Base + one remote layer, optionally with a third remote layer that must stay untouched.
     *
     * The inline alternative is used by the budget boundary tests that must not perform any network
     * fetch: base and layers are tiny base64 payloads rather than multi-megabyte images.
     */
    /** Remote base + remote layer + one inline layer, so the budget is filled by all three kinds. */
    private fun mixedBody(): String = JSONObject()
        .put(
            "data",
            JSONArray()
                .put(
                    JSONObject().put("name", "layer-0").put("z_index", 0)
                        .put("url", "https://cdn.example.test/base.png")
                )
                .put(
                    JSONObject().put("name", "person").put("z_index", 1)
                        .put("bounding_box", bounds(0, 0, 4, 4))
                        .put("url", "https://cdn.example.test/person.png")
                )
                .put(
                    JSONObject().put("name", "inline").put("z_index", 2)
                        .put("bounding_box", bounds(4, 4, 8, 8))
                        .put("b64_json", encodeBase64(ByteArray(4)))
                )
        )
        .toString()

    private fun remoteBody(thirdRemote: Boolean = false): String {
        val data = JSONArray()
            .put(JSONObject().put("name", "layer-0").put("z_index", 0)
                .put("url", "https://cdn.example.test/base.png"))
            .put(
                JSONObject().put("name", "person").put("z_index", 1)
                    .put("bounding_box", bounds(0, 0, 4, 4))
                    .put("url", "https://cdn.example.test/person.png")
            )
        if (thirdRemote) {
            data.put(
                JSONObject().put("name", "third").put("z_index", 2)
                    .put("bounding_box", bounds(4, 4, 8, 8))
                    .put("url", "https://cdn.example.test/third.png")
            )
        }
        return JSONObject().put("data", data).toString()
    }

    private fun inlineBody(layerBytes: Int, layers: Int): String {
        val data = JSONArray()
            .put(
                JSONObject().put("name", "layer-0").put("z_index", 0)
                    .put("b64_json", encodeBase64(ByteArray(layerBytes)))
            )
        repeat(layers) { index ->
            data.put(
                JSONObject().put("name", "layer-${index + 1}").put("z_index", index + 1)
                    .put("bounding_box", bounds(0, 0, 4, 4))
                    .put("b64_json", encodeBase64(ByteArray(layerBytes)))
            )
        }
        return JSONObject().put("data", data).toString()
    }

    private fun successBodyBase(): JSONObject =
        JSONObject()
            .put("name", "layer-0")
            .put("b64_json", encodeBase64(imageBytes(width = 8, height = 6, color = Color.GREEN)))
            .put("z_index", 0)
            .put("bounding_box", bounds(0, 0, 8, 6))

    private fun bounds(left: Int, top: Int, right: Int, bottom: Int): JSONObject =
        JSONObject().put("absolute", JSONArray(listOf(left, top, right, bottom)))

    private fun startServer(handler: (TestHttpRequest) -> TestHttpResponse) {
        server = LoopbackHttpServer(handler).also { it.start() }
    }

    private fun provider(
        model: String = "ark-model",
        readTimeoutMs: Int = 5_000,
        compressedBudgetBytes: Long = ArkSplitLimits.TOTAL_COMPRESSED_BYTES_BUDGET,
        maxPayloadBytes: Long = ArkSplitLimits.MAX_REMOTE_PAYLOAD_BYTES,
        downloadLayer: (suspend (String, Long) -> CloudEditResult)? = null
    ) = ArkEditSplitProvider(
        baseUrl = server!!.url(""),
        configuredModel = model,
        credential = ByokCredential("ark-profile", apiKey = "ark-test-key"),
        networkPolicy = CloudNetworkPolicy(allowLanCleartextHttp = true),
        connectTimeoutMs = 2_000,
        readTimeoutMs = readTimeoutMs,
        compressedBudgetBytes = compressedBudgetBytes,
        maxPayloadBytes = maxPayloadBytes,
        downloadLayer = downloadLayer
    )

    private fun encodeBase64(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun imageBytes(
        width: Int = 8,
        height: Int = 6,
        format: Bitmap.CompressFormat = Bitmap.CompressFormat.PNG,
        color: Int = Color.RED
    ): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(color)
            val output = java.io.ByteArrayOutputStream()
            check(bitmap.compress(format, 100, output))
            return output.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }
}
