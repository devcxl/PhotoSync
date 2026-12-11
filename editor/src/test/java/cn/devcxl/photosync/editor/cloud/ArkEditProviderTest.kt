package cn.devcxl.photosync.editor.cloud

import android.graphics.Bitmap
import android.graphics.Color

import java.io.File
import java.util.Collections

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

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
 * Seam under test: [ArkEditProvider] against a loopback endpoint — the request that leaves the device
 * has the Ark image-generation shape (JSON body, Bearer auth, no mask field) and the loopback reply
 * becomes a usable image.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArkEditProviderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private var server: LoopbackHttpServer? = null

    @After
    fun tearDown() {
        server?.close()
    }

    @Test
    fun shouldPostJsonToTheArkImageEndpoint_whenEditing() {
        val uploadBytes = imageBytes(format = Bitmap.CompressFormat.JPEG)
        val resultBytes = imageBytes(color = Color.GREEN)
        lateinit var captured: TestHttpRequest
        startServer { request ->
            captured = request
            jsonResponse(
                """{"model":"ark-user-model","created":1,""" +
                    """"data":[{"b64_json":"${encodeBase64(resultBytes)}"}],""" +
                    """"usage":{"generated_images":1}}"""
            )
        }
        val image = uploadHandle(tempFolder.root, uploadBytes)

        val result = runBlocking {
            provider().edit(CloudEditRequest(image = image, prompt = "  replace the sky  "))
        }

        server?.throwIfFailed()
        val success = result as CloudEditResult.Success
        assertArrayEquals(resultBytes, success.imageBytes)
        assertEquals("The MIME type must come from the returned bytes", "image/png", success.mimeType)
        assertEquals("POST", captured.method)
        assertEquals("/api/v3/images/generations", captured.path)
        assertEquals("Bearer ark-test-key", captured.header("authorization"))
        assertTrue(
            "The body must be JSON, not multipart",
            captured.header("content-type").orEmpty().startsWith("application/json")
        )
        val body = captured.jsonObject()
        assertEquals("ark-user-model", body.getString("model"))
        assertEquals("replace the sky", body.getString("prompt"))
        assertEquals(
            "data:image/jpeg;base64," + encodeBase64(uploadBytes),
            body.getString("image")
        )
        assertEquals("b64_json", body.getString("response_format"))
        assertFalse(
            "The request must not set a watermark flag; the server default applies",
            body.has("watermark")
        )
        assertFalse("Ark has no mask input", body.has("mask"))
        assertFalse("The sanitized upload must be deleted", image.file.exists())
    }

    @Test
    fun shouldDescribeThePaintedRegionAsABboxMarker_whenAMaskIsStaged() {
        val resultBytes = imageBytes()
        lateinit var captured: TestHttpRequest
        startServer { request ->
            captured = request
            jsonResponse("""{"data":[{"b64_json":"${encodeBase64(resultBytes)}"}]}""")
        }
        val image = uploadHandle(tempFolder.root, imageBytes(), width = 8, height = 6)
        val mask = editableMaskHandle(tempFolder.root, width = 8, height = 6)
        val prompt = "把左半边的天空换成傍晚"

        val result = runBlocking {
            provider().edit(CloudEditRequest(image = image, mask = mask, prompt = prompt))
        }

        server?.throwIfFailed()
        assertTrue(result is CloudEditResult.Success)
        val body = captured.jsonObject()
        val sentPrompt = body.getString("prompt")
        assertTrue("The user prompt must survive", sentPrompt.startsWith(prompt))
        assertTrue(
            "The editable half must be expressed as a normalized 0-999 box, not a mask",
            sentPrompt.contains("<bbox>0 0 428 999</bbox>")
        )
        assertFalse("Ark has no mask field to carry the PNG", body.has("mask"))
        assertFalse("The staged mask must be deleted", mask.file.exists())
        assertFalse("The sanitized upload must be deleted", image.file.exists())
    }

    @Test
    fun shouldMapUnauthorizedResponse_whenArkRejectsTheKey() {
        startServer {
            jsonResponse("""{"error":{"code":"AuthenticationError","message":"bad key"}}""", status = 401)
        }

        val result = runBlocking { provider().edit(newRequest()) }

        assertEquals(CloudEditError.Auth, (result as CloudEditResult.Failure).error)
    }

    @Test
    fun shouldForwardTheProviderMessage_whenArkRejectsTheRequest() {
        startServer {
            jsonResponse(
                """{"error":{"code":"ModelNotOpen","message":"the model is not activated"}}""",
                status = 404
            )
        }

        val result = runBlocking { provider().edit(newRequest()) }

        val error = (result as CloudEditResult.Failure).error as CloudEditError.Invalid
        assertEquals("the model is not activated", error.providerMessage)
    }

    @Test
    fun shouldSurfaceAPerImageError_whenArkReturnsOneInsideADataItem() {
        startServer {
            jsonResponse(
                """{"data":[{"error":{"code":"InputImageSensitiveContentDetected",""" +
                    """"message":"input image may contain a real person"}}]}"""
            )
        }

        val result = runBlocking { provider().edit(newRequest()) }

        val error = (result as CloudEditResult.Failure).error as CloudEditError.Invalid
        assertEquals("input image may contain a real person", error.providerMessage)
    }

    @Test
    fun shouldReturnTimeoutAfterExactlyOneRequest_whenReadTimesOut() {
        startServer {
            Thread.sleep(1_500)
            jsonResponse("{}")
        }
        val image = uploadHandle(tempFolder.root, imageBytes())

        val result = runBlocking {
            provider(readTimeoutMs = 250).edit(
                CloudEditRequest(image = image, prompt = "remove the sign")
            )
        }

        assertEquals(CloudEditError.Timeout(), (result as CloudEditResult.Failure).error)
        assertEquals("A timed-out POST must never be retried", 1, server!!.requestCount())
        assertFalse(image.file.exists())
    }

    @Test
    fun shouldAbortAndDeleteUploads_whenTheCoroutineIsCancelled() {
        startServer {
            Thread.sleep(10_000)
            jsonResponse("{}")
        }
        val image = uploadHandle(tempFolder.root, imageBytes())
        val mask = editableMaskHandle(tempFolder.root)
        val provider = provider(readTimeoutMs = 30_000)
        val request = CloudEditRequest(image = image, mask = mask, prompt = "clean the wall")

        val elapsedMs = runBlocking {
            val job = launch(Dispatchers.IO) { provider.edit(request) }
            assertTrue("The request never reached the stub", server!!.awaitRequestCount(1))
            val startedAt = System.nanoTime()
            job.cancelAndJoin()
            (System.nanoTime() - startedAt) / 1_000_000
        }

        assertTrue("Cancellation must not wait for the read timeout", elapsedMs < 2_000)
        assertFalse(image.file.exists())
        assertFalse(mask.file.exists())
        assertEquals(1, server!!.requestCount())
    }

    @Test
    fun shouldRefuseACleartextResultUrl_whenArkReturnsOne() {
        startServer {
            jsonResponse("""{"data":[{"url":"http://127.0.0.1:${server!!.port}/result.png"}]}""")
        }

        val result = runBlocking { provider().edit(newRequest()) }

        assertEquals(
            CloudEditError.EndpointRejected(CloudPolicyRejection.CLEARTEXT_HTTP_FORBIDDEN),
            (result as CloudEditResult.Failure).error
        )
        assertEquals("The insecure result URL must not be fetched", 1, server!!.requestCount())
    }

    @Test
    fun shouldProbeTheModelsRoute_whenTestingTheConnection() {
        startServer { jsonResponse("""{"object":"list","data":[]}""") }

        val result = runBlocking { provider().testConnection() }

        assertTrue(result is CloudConnectionResult.Reachable)
        val request = server!!.requests.single()
        assertEquals("GET", request.method)
        assertEquals("/api/v3/models", request.path)
        assertEquals("Bearer ark-test-key", request.header("authorization"))
    }

    @Test
    fun shouldSendTheSelectedModel_whenTheRequestCarriesAnOverride() {
        val models = Collections.synchronizedList(mutableListOf<String>())
        startServer { request ->
            models += request.jsonObject().getString("model")
            jsonResponse("""{"data":[{"b64_json":"${encodeBase64(imageBytes())}"}]}""")
        }

        val configured = runBlocking { provider(model = "configured-model").edit(newRequest()) }
        val overridden = runBlocking {
            provider(model = "configured-model").edit(
                CloudEditRequest(
                    image = uploadHandle(tempFolder.root, imageBytes()),
                    prompt = "make it warm",
                    model = "confirmed-model"
                )
            )
        }

        assertTrue(configured is CloudEditResult.Success)
        assertTrue(overridden is CloudEditResult.Success)
        assertEquals(listOf("configured-model", "confirmed-model"), models)
    }

    @Test
    fun shouldNotContactTheEndpoint_whenNoModelIsConfigured() {
        startServer { jsonResponse("{}") }

        val result = runBlocking { provider(model = "  ").edit(newRequest()) }

        val error = (result as CloudEditResult.Failure).error as CloudEditError.Invalid
        assertEquals(CloudEditIssue.NO_MODEL_CONFIGURED, error.issue)
        assertEquals(0, server!!.requestCount())
    }

    @Test
    fun shouldNotContainAnyVideoTaskRouteOrHardcodedModelId() {
        val source = File(SOURCE_PATH).readText()

        assertFalse(
            "Ark video tasks must never be reachable from the static-image path",
            source.contains("contents/generations")
        )
        assertFalse("Ark task polling routes are asynchronous video only", source.contains("/tasks"))
        assertFalse("Image model ids retire; they must be user supplied", source.contains("doubao-"))
        assertTrue(
            "The static-image route must stay the documented one",
            source.contains("/api/v3/images/generations")
        )
    }

    private fun newRequest(prompt: String = "remove the sign") = CloudEditRequest(
        image = uploadHandle(tempFolder.root, imageBytes()),
        prompt = prompt
    )

    private fun startServer(handler: (TestHttpRequest) -> TestHttpResponse) {
        server = LoopbackHttpServer(handler).also { it.start() }
    }

    private fun provider(
        model: String = "ark-user-model",
        readTimeoutMs: Int = 5_000
    ) = ArkEditProvider(
        baseUrl = server!!.url(""),
        configuredModel = model,
        credential = ByokCredential("ark-profile", apiKey = "ark-test-key"),
        networkPolicy = CloudNetworkPolicy(allowLanCleartextHttp = true),
        connectTimeoutMs = 2_000,
        readTimeoutMs = readTimeoutMs
    )

    private fun encodeBase64(bytes: ByteArray): String =
        android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)

    private companion object {
        const val SOURCE_PATH =
            "src/main/java/cn/devcxl/photosync/editor/cloud/ArkEditProvider.kt"
    }
}
