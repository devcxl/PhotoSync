package cn.devcxl.photosync.editor.cloud

/**
 * One Ark layer-decomposition request.
 *
 * Ark only accepts a **single** input image for `layer_decomposition`, so no mask and no second
 * reference image travel with it. The image is the sanitized Post-Pass A frame.
 *
 * @property image Staged sanitized upload; the provider deletes it in a `finally` block.
 * @property prompt User description of the split, or blank to use the decomposition prompt alone.
 * @property model Per-request model override; `null` uses the configured model.
 */
class ArkSplitRequest(
    val image: SanitizedUploadHandle,
    val prompt: String,
    val model: String? = null,
    /**
     * Layer cap the user declared for this model, or `null` to omit the option entirely.
     *
     * `layer_decomposition_options` is documented only for the version described in §5.5 of the
     * provider guide. Sending it because the model merely *supports* decomposition would assert a
     * limit for versions that have no such option, so the default is to omit it and let the server
     * apply its own default.
     */
    val declaredMaxImages: Int? = null
)

/** Result of one Ark layer-decomposition request. */
sealed interface ArkSplitResult {

    /**
     * Parsed native layers with every remote payload already downloaded.
     *
     * @property parse One base plus placed layers, all payloads [ArkSplitPayload.Inline].
     */
    class Success(val parse: ArkSplitParse.Ok) : ArkSplitResult

    /** The request failed with a classified error. Never retried automatically. */
    data class Failure(val error: CloudEditError) : ArkSplitResult
}

/**
 * Transport seam of the Ark layer-decomposition call.
 *
 * Kept as an interface so [ArkSplitEditService] is testable without a socket, exactly like
 * [CloudEditProvider] is for ordinary edits.
 */
interface ArkSplitProvider {

    /**
     * Runs one decomposition.
     *
     * @param onStage Progress callback, invoked from the provider worker thread.
     * @throws kotlinx.coroutines.CancellationException when the caller cancels; the staged upload is
     *   deleted before it propagates.
     */
    suspend fun split(request: ArkSplitRequest, onStage: (CloudJobStage) -> Unit = {}): ArkSplitResult
}
