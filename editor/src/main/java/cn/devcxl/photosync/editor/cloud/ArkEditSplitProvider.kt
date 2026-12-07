package cn.devcxl.photosync.editor.cloud

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection

import android.util.Base64

import kotlinx.coroutines.CancellationException

import org.json.JSONException
import org.json.JSONObject

/**
 * Ark `layer_decomposition` transport: `POST {baseUrl}/api/v3/images/generations`.
 *
 * The request is deliberately the **split** shape, never a transparent-background generation:
 * - `layer_decomposition: true` with exactly one input image;
 * - `background` is absent (Ark rejects it for decomposition) and `watermark` is left at the
 *   platform default instead of being overridden;
 * - no mask field exists in this API; the local fixed subject mask never leaves the device.
 *
 * Every remote result URL is fetched without the API key, over verified HTTPS only, so a provider
 * cannot move the credential to another host.
 */
internal class ArkEditSplitProvider(
    private val baseUrl: String,
    private val configuredModel: String,
    private val credential: ByokCredential,
    private val networkPolicy: CloudNetworkPolicy,
    private val connectTimeoutMs: Int = CloudNetworkPolicy.DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
    /** Test seam; production uses the shared HTTPS-only result downloader. */
    private val downloadLayer: (suspend (String) -> CloudEditResult)? = null
) : ArkSplitProvider {

    private val downloader = CloudImageResultDownloader(
        networkPolicy,
        connectTimeoutMs,
        readTimeoutMs
    )

    override suspend fun split(
        request: ArkSplitRequest,
        onStage: (CloudJobStage) -> Unit
    ): ArkSplitResult = try {
        submit(request, onStage)
    } catch (e: CancellationException) {
        throw e
    } catch (e: CloudHttpFailure) {
        ArkSplitResult.Failure(e.error)
    } catch (e: IOException) {
        ArkSplitResult.Failure(e.toCloudEditError())
    } catch (e: JSONException) {
        ArkSplitResult.Failure(
            CloudEditError.MalformedResponse("The response was not valid JSON")
        )
    } finally {
        request.image.close()
    }

    private suspend fun submit(
        request: ArkSplitRequest,
        onStage: (CloudJobStage) -> Unit
    ): ArkSplitResult {
        val model = (request.model ?: configuredModel).trim()
        if (model.isEmpty()) {
            return ArkSplitResult.Failure(CloudEditError.Invalid(CloudEditIssue.NO_MODEL_CONFIGURED))
        }
        val image = request.image.file
        if (!image.isFile || !image.canRead()) {
            return ArkSplitResult.Failure(
                CloudEditError.Invalid(CloudEditIssue.STAGED_UPLOAD_MISSING)
            )
        }
        if (image.length() > MAX_IMAGE_BYTES) {
            return ArkSplitResult.Failure(CloudEditError.TooLarge)
        }
        val endpoint = resolveCloudEndpoint(networkPolicy, baseUrl, IMAGES_PATH)
        when (endpoint) {
            null -> return ArkSplitResult.Failure(
                CloudEditError.EndpointRejected(CloudPolicyRejection.MALFORMED_URL)
            )
            is EndpointResolution.Rejected -> return ArkSplitResult.Failure(
                CloudEditError.EndpointRejected(endpoint.reason)
            )
            is EndpointResolution.Allowed -> Unit
        }
        val payload = buildPayload(request, model)
        onStage(CloudJobStage.SUBMITTING)
        val body = withPinnedConnection(
            policy = networkPolicy,
            endpoint = (endpoint as EndpointResolution.Allowed).check,
            headers = authHeaders().plus("Content-Type" to "application/json"),
            connectTimeoutMs = connectTimeoutMs,
            readTimeoutMs = readTimeoutMs
        ) { connection ->
            writeJson(connection, payload)
            readResponse(connection)
        }
        return when (val parsed = ArkSplitResponseParser.parse(body)) {
            is ArkSplitParse.Failed -> ArkSplitResult.Failure(defectError(parsed))
            is ArkSplitParse.Ok -> downloadRemotePayloads(parsed, onStage)
        }
    }

    private fun buildPayload(request: ArkSplitRequest, model: String): JSONObject {
        val prompt = request.prompt.trim()
        val text = if (prompt.isEmpty()) DECOMPOSITION_PROMPT else "$prompt\n\n$DECOMPOSITION_PROMPT"
        return JSONObject()
            .put("model", model)
            .put("prompt", text)
            .put("image", dataUrl(request.image.file))
            .put("layer_decomposition", true)
            .put(
                "layer_decomposition_options",
                JSONObject().put("max_images", MAX_LAYERS_REQUESTED)
            )
            .put("response_format", RESPONSE_FORMAT)
    }

    private suspend fun downloadRemotePayloads(
        parsed: ArkSplitParse.Ok,
        onStage: (CloudJobStage) -> Unit
    ): ArkSplitResult {
        if (parsed.layers.none { it.payload is ArkSplitPayload.Remote } &&
            parsed.base.payload !is ArkSplitPayload.Remote
        ) {
            return ArkSplitResult.Success(parsed)
        }
        onStage(CloudJobStage.DOWNLOADING)
        val base = when (val resolved = resolvePayload(parsed.base)) {
            is Resolved.Failed -> return ArkSplitResult.Failure(resolved.error)
            is Resolved.Ok -> resolved.layer
        }
        val layers = mutableListOf<ArkSplitLayerDescriptor>()
        for (layer in parsed.layers) {
            when (val resolved = resolvePayload(layer)) {
                is Resolved.Failed -> return ArkSplitResult.Failure(resolved.error)
                is Resolved.Ok -> layers += resolved.layer
            }
        }
        return ArkSplitResult.Success(ArkSplitParse.Ok(base, layers))
    }

    private suspend fun resolvePayload(layer: ArkSplitLayerDescriptor): Resolved {
        val remote = layer.payload as? ArkSplitPayload.Remote ?: return Resolved.Ok(layer)
        val downloaded = downloadLayer?.invoke(remote.url) ?: downloader.downloadHttps(remote.url)
        val bytes = when (downloaded) {
            is CloudEditResult.Failure -> return Resolved.Failed(downloaded.error)
            is CloudEditResult.Success -> downloaded.imageBytes
        }
        return Resolved.Ok(layer.copy(payload = ArkSplitPayload.Inline(bytes)))
    }

    private fun defectError(parsed: ArkSplitParse.Failed): CloudEditError =
        when (parsed.defect) {
            ArkSplitDefect.RESPONSE_NOT_JSON ->
                CloudEditError.MalformedResponse("The split response was not JSON")
            ArkSplitDefect.EMPTY_PAYLOAD ->
                CloudEditError.MalformedResponse("A split layer carried no image")
            else -> CloudEditError.MalformedResponse(parsed.message ?: parsed.defect.name)
        }

    private fun dataUrl(imageFile: File): String =
        "data:$IMAGE_MIME;base64," +
            Base64.encodeToString(imageFile.readBytes(), Base64.NO_WRAP)

    private fun writeJson(connection: HttpURLConnection, payload: JSONObject) {
        val body = payload.toString().toByteArray()
        connection.doOutput = true
        connection.requestMethod = "POST"
        connection.setFixedLengthStreamingMode(body.size)
        connection.outputStream.use { it.write(body) }
    }

    private fun readResponse(connection: HttpURLConnection): ByteArray {
        val status = networkPolicy.requireNonRedirectResponse(connection)
        if (status !in 200..299) {
            val body = runCatching { networkPolicy.readResponseBody(connection) }.getOrNull()
            throw CloudHttpFailure(
                statusToCloudError(status, retryAfterSeconds(connection), providerErrorMessage(body))
            )
        }
        return networkPolicy.readResponseBody(connection)
    }

    private fun authHeaders(): Map<String, String> {
        val headers = LinkedHashMap<String, String>(2)
        val customName = credential.customAuthHeaderName
        val customValue = credential.customAuthHeaderValue
        if (isSafeHeader(customName, customValue)) {
            headers[checkNotNull(customName)] = checkNotNull(customValue)
        } else if (credential.apiKey.isNotBlank()) {
            headers["Authorization"] = "Bearer ${credential.apiKey.trim()}"
        }
        headers["Accept"] = "application/json"
        return headers
    }

    private sealed interface Resolved {
        class Ok(val layer: ArkSplitLayerDescriptor) : Resolved

        class Failed(val error: CloudEditError) : Resolved
    }

    private companion object {
        const val IMAGES_PATH = "/api/v3/images/generations"
        const val IMAGE_MIME = "image/jpeg"
        const val RESPONSE_FORMAT = "b64_json"
        const val MAX_IMAGE_BYTES = 30L * 1024 * 1024

        /** Within the documented `[2, 100]` range of `layer_decomposition_options.max_images`. */
        const val MAX_LAYERS_REQUESTED = ArkSplitLimits.MAX_LAYERS

        /** Ark has no dedicated decomposition prompt; this states the product's two-role intent. */
        const val DECOMPOSITION_PROMPT =
            "将画面拆分为图层：把人物/主体整体作为一个图层拆出，其余内容保留在底图；" +
                "保持输入图的构图、宽高比与透视不变。"

        const val DEFAULT_READ_TIMEOUT_MS = 120_000
    }
}
