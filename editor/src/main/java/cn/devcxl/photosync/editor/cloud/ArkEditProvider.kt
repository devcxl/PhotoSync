package cn.devcxl.photosync.editor.cloud

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection

import android.util.Base64

import kotlinx.coroutines.CancellationException

import org.json.JSONException
import org.json.JSONObject

/**
 * 火山方舟 (Ark) image provider: `POST {baseUrl}/api/v3/images/generations`.
 *
 * Ark is **not** OpenAI-shaped, so it gets its own adapter instead of being squeezed into
 * [OpenAiEditProvider]:
 * - the body is JSON (`model`, `prompt`, `image` as a base64 data URL) rather than multipart;
 * - the image endpoint lives under `/api/v3`, so the configured base URL is the host root
 *   (`https://ark.cn-beijing.volces.com`) exactly like the other providers;
 * - there is **no mask parameter** at all. A painted region is turned into a normalized
 *   `<bbox>x1 y1 x2 y2</bbox>` marker inside the prompt (see [ArkRegionMarker]), which makes local
 *   edits *semantic* — [CloudMaskMode.SOFT], never a pixel contract;
 * - Seedance and the other Ark video models are asynchronous video tasks; this static-image adapter
 *   deliberately has no route, field or setting that could reach them.
 *
 * @param baseUrl Ark host root, for example `https://ark.cn-beijing.volces.com`.
 * @param configuredModel Model id copied from the Ark console; never compiled in, because image
 *   models are not on the LTS list and retire on the EOM/EOS schedule.
 * @param credential API key stored by [ByokSecretStore].
 * @param networkPolicy Endpoint guard that enforces HTTPS and the LAN cleartext opt-in.
 *
 * All methods perform network I/O and **must be called off the main thread**.
 */
class ArkEditProvider(
    private val baseUrl: String,
    private val configuredModel: String,
    private val credential: ByokCredential,
    private val networkPolicy: CloudNetworkPolicy,
    private val connectTimeoutMs: Int = CloudNetworkPolicy.DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS
) : CloudEditProvider {

    override val kind: CloudProviderKind = CloudProviderKind.ARK

    private val downloader = CloudImageResultDownloader(
        networkPolicy,
        connectTimeoutMs,
        readTimeoutMs
    )

    override val capabilities = CloudProviderCapabilities(
        maskMode = CloudMaskMode.SOFT,
        maxImages = 1,
        maxUploadBytes = MAX_IMAGE_BYTES,
        supportsNegativePrompt = false,
        supportsSeed = false,
        blocking = true
    )

    override suspend fun edit(
        request: CloudEditRequest,
        onStage: (CloudJobStage) -> Unit
    ): CloudEditResult = try {
        submit(request, onStage)
    } catch (e: CancellationException) {
        throw e
    } catch (e: CloudHttpFailure) {
        CloudEditResult.Failure(e.error)
    } catch (e: IOException) {
        CloudEditResult.Failure(e.toCloudEditError())
    } catch (e: JSONException) {
        CloudEditResult.Failure(CloudEditError.MalformedResponse("The response was not valid JSON"))
    } finally {
        request.releaseUploads()
    }

    override suspend fun testConnection(): CloudConnectionResult {
        val endpoint = resolveCloudEndpoint(networkPolicy, baseUrl, MODELS_PATH)
            ?: return CloudConnectionResult.Failed(
                CloudEditError.EndpointRejected(CloudPolicyRejection.MALFORMED_URL)
            )
        if (endpoint is EndpointResolution.Rejected) {
            return CloudConnectionResult.Failed(CloudEditError.EndpointRejected(endpoint.reason))
        }
        val allowed = (endpoint as EndpointResolution.Allowed).check
        val startedAt = System.nanoTime()
        val error = probeStatus(networkPolicy, allowed, authHeaders(), connectTimeoutMs, readTimeoutMs)
        return if (error == null) {
            CloudConnectionResult.Reachable((System.nanoTime() - startedAt) / NANOS_PER_MILLI)
        } else {
            CloudConnectionResult.Failed(error)
        }
    }

    private suspend fun submit(
        request: CloudEditRequest,
        onStage: (CloudJobStage) -> Unit
    ): CloudEditResult {
        val model = (request.model ?: configuredModel).trim()
        if (model.isEmpty()) {
            return CloudEditResult.Failure(CloudEditError.Invalid(CloudEditIssue.NO_MODEL_CONFIGURED))
        }
        val prompt = request.prompt.trim()
        if (prompt.isEmpty()) {
            return CloudEditResult.Failure(CloudEditError.Invalid(CloudEditIssue.EMPTY_PROMPT))
        }
        if (prompt.length > MAX_PROMPT_CHARS) {
            return CloudEditResult.Failure(CloudEditError.Invalid(CloudEditIssue.PROMPT_TOO_LONG))
        }
        validateUpload(request)?.let { return CloudEditResult.Failure(it) }
        val endpoint = resolveCloudEndpoint(networkPolicy, baseUrl, IMAGES_PATH)
        when (endpoint) {
            null -> return CloudEditResult.Failure(
                CloudEditError.EndpointRejected(CloudPolicyRejection.MALFORMED_URL)
            )
            is EndpointResolution.Rejected -> return CloudEditResult.Failure(
                CloudEditError.EndpointRejected(endpoint.reason)
            )
            is EndpointResolution.Allowed -> Unit
        }
        val payload = buildPayload(request, model, prompt)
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
        return interpret(body)
    }

    private fun validateUpload(request: CloudEditRequest): CloudEditError? {
        val image = request.image.file
        if (!image.isFile || !image.canRead()) {
            return CloudEditError.Invalid(CloudEditIssue.STAGED_UPLOAD_MISSING)
        }
        if (image.length() > MAX_IMAGE_BYTES) return CloudEditError.TooLarge
        request.mask?.let { mask ->
            if (!mask.file.isFile || !mask.file.canRead()) {
                return CloudEditError.Invalid(CloudEditIssue.STAGED_MASK_MISSING)
            }
        }
        return null
    }

    private fun buildPayload(
        request: CloudEditRequest,
        model: String,
        prompt: String
    ): JSONObject {
        val payload = JSONObject()
            .put("model", model)
            .put("prompt", ArkRegionMarker.localizedPrompt(prompt, request))
            .put("image", dataUrl(request.image.file))
            .put("response_format", RESPONSE_FORMAT)
            // The console default adds an "AI generated" watermark; a layered edit must stay clean.
            .put("watermark", false)
        request.size?.trim()?.takeIf { it.isNotEmpty() }?.let { payload.put("size", it) }
        return payload
    }

    private fun dataUrl(imageFile: File): String {
        val encoded = Base64.encodeToString(imageFile.readBytes(), Base64.NO_WRAP)
        return "data:$IMAGE_MIME;base64,$encoded"
    }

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

    private suspend fun interpret(body: ByteArray): CloudEditResult {
        val json = parseJsonObject(body)
            ?: return CloudEditResult.Failure(
                CloudEditError.MalformedResponse("The response was not JSON")
            )
        val first = json.optJSONArray("data")?.optJSONObject(0)
            ?: return CloudEditResult.Failure(
                CloudEditError.MalformedResponse("The response contained no image")
            )
        // Ark can answer 200 with a per-image failure (moderation, deepfake, risk control).
        first.optJSONObject("error")?.let { imageError ->
            val message = imageError.optString("message").ifBlank {
                imageError.optString("code")
            }.takeIf { it.isNotBlank() }
            return CloudEditResult.Failure(
                CloudEditError.Invalid(CloudEditIssue.GENERIC, message)
            )
        }
        val encoded = first.optString("b64_json").takeIf { it.isNotBlank() }
        if (encoded != null) {
            val bytes = try {
                Base64.decode(encoded, Base64.DEFAULT)
            } catch (e: IllegalArgumentException) {
                return CloudEditResult.Failure(
                    CloudEditError.MalformedResponse("The base64 image was malformed")
                )
            }
            return imageResult(bytes)
        }
        val rawUrl = first.optString("url").takeIf { it.isNotBlank() }
            ?: return CloudEditResult.Failure(
                CloudEditError.MalformedResponse("The response contained no image")
            )
        return downloader.downloadHttps(rawUrl)
    }

    private fun imageResult(bytes: ByteArray): CloudEditResult =
        if (looksLikeImage(bytes)) {
            CloudEditResult.Success(bytes, mimeTypeFromMagic(bytes))
        } else {
            CloudEditResult.Failure(
                CloudEditError.MalformedResponse("The provider returned a non-image payload")
            )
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

    private companion object {
        /** Ark image generation route, appended to the host root. */
        const val IMAGES_PATH = "/api/v3/images/generations"

        /** Read-only authenticated probe; proves the host and key, not the model entitlement. */
        const val MODELS_PATH = "/api/v3/models"

        const val IMAGE_MIME = "image/jpeg"
        const val RESPONSE_FORMAT = "b64_json"
        const val MAX_PROMPT_CHARS = 32_000

        /** Ark accepts input images up to 30 MB. */
        const val MAX_IMAGE_BYTES = 30L * 1024 * 1024
        const val NANOS_PER_MILLI = 1_000_000L

        /** Image generation is synchronous; a slow edit still needs a generous read timeout. */
        const val DEFAULT_READ_TIMEOUT_MS = 120_000
    }
}
