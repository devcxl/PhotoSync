package cn.devcxl.photosync.editor.cloud

import kotlin.math.roundToInt

/**
 * What the user approves before any photo leaves the device.
 *
 * Built from the already-staged command description and the resolved [CloudModelTarget], so the
 * sheet can never show a different endpoint or model than the request that follows it.
 *
 * @property profileId Provider profile the approved request is bound to. A send must fail closed
 *   when this profile was deleted or its endpoint/kind changed after the sheet was shown.
 * @property providerName Provider profile name shown next to the endpoint.
 * @property endpoint Credential-free, query-free form of the base URL that receives the upload.
 * @property modelName Provider-side model identifier, or the model display name when blank.
 * @property capabilityKnown False when the selected model has no declared capability.
 * @property mode Request shape that will be sent.
 * @property uploadLongEdgePx Long edge of the sanitized upload in pixels.
 * @property uploadShortEdgePx Short edge of the sanitized upload in pixels.
 * @property maskWidthPx Mask width when a mask travels with the request.
 * @property maskHeightPx Mask height when a mask travels with the request.
 * @property requestCount Requests this confirmation covers; never more than one.
 * @property extraCostNotice True when the provider may bill the request separately.
 */
data class CloudEditConfirmation(
    val profileId: String,
    val providerName: String,
    val endpoint: String,
    val modelName: String,
    val capabilityKnown: Boolean,
    val mode: CloudEditMode,
    val uploadLongEdgePx: Int,
    val uploadShortEdgePx: Int,
    val maskWidthPx: Int?,
    val maskHeightPx: Int?,
    val requestCount: Int,
    val extraCostNotice: Boolean
)

/**
 * Builds the pre-send confirmation of one cloud edit.
 *
 * Upload dimensions replicate [CloudUploadSanitizer]'s policy (bounded long edge, rounded short
 * edge) so the numbers on the sheet are the numbers that will be uploaded.
 */
object CloudEditConfirmations {

    /** Requests one confirmation can authorise. */
    const val REQUESTS_PER_CONFIRMATION = 1

    /**
     * Describes the request the editor is about to send.
     *
     * @param command Built command whose uploads are about to be staged.
     * @param target Resolved model, or `null` when the source has no model catalogue.
     */
    fun of(command: CloudEditCommand, target: CloudModelTarget?): CloudEditConfirmation {
        val (width, height) = uploadSize(command.source.width, command.source.height)
        val sendsMask = command.mode != CloudEditMode.WHOLE_IMAGE
        return CloudEditConfirmation(
            profileId = target?.profileId.orEmpty(),
            providerName = target?.profileName.orEmpty(),
            endpoint = CloudEndpointDisplay.of(target?.baseUrl.orEmpty()),
            modelName = target?.let { selectedName(it) }.orEmpty(),
            capabilityKnown = target?.capabilityKnown ?: true,
            mode = command.mode,
            uploadLongEdgePx = maxOf(width, height),
            uploadShortEdgePx = minOf(width, height),
            maskWidthPx = if (sendsMask) width else null,
            maskHeightPx = if (sendsMask) height else null,
            requestCount = REQUESTS_PER_CONFIRMATION,
            extraCostNotice = true
        )
    }

    /**
     * Describes the **extra** relight request of a background replacement.
     *
     * It is a separate confirmation with its own request count and cost notice, so the user can
     * refuse the relight without losing the background result they already confirmed.
     *
     * @param command Relight command whose frame and mask are about to be uploaded.
     * @param target Resolved model, or `null` when the source has no model catalogue.
     */
    fun ofRelight(command: CloudRelightCommand, target: CloudModelTarget?): CloudEditConfirmation {
        val (width, height) = uploadSize(command.source.width, command.source.height)
        return CloudEditConfirmation(
            profileId = target?.profileId.orEmpty(),
            providerName = target?.profileName.orEmpty(),
            endpoint = CloudEndpointDisplay.of(target?.baseUrl.orEmpty()),
            modelName = target?.let { selectedName(it) }.orEmpty(),
            capabilityKnown = target?.capabilityKnown ?: true,
            mode = CloudEditMode.PAINTED_MASK,
            uploadLongEdgePx = maxOf(width, height),
            uploadShortEdgePx = minOf(width, height),
            maskWidthPx = width,
            maskHeightPx = height,
            requestCount = REQUESTS_PER_CONFIRMATION,
            extraCostNotice = true
        )
    }

    /** Upright upload size after sanitization, matching [CloudUploadSanitizer]'s scaling. */
    fun uploadSize(sourceWidth: Int, sourceHeight: Int): Pair<Int, Int> {
        val maxEdge = CloudUploadSanitizer.DEFAULT_MAX_LONG_EDGE_PX
        val longEdge = maxOf(sourceWidth, sourceHeight)
        if (longEdge <= maxEdge) return sourceWidth to sourceHeight
        val scale = maxEdge.toDouble() / longEdge
        val width = (sourceWidth * scale).roundToInt().coerceIn(1, maxEdge)
        val height = (sourceHeight * scale).roundToInt().coerceIn(1, maxEdge)
        return width to height
    }

    private fun selectedName(target: CloudModelTarget): String =
        target.modelName.ifBlank { target.displayName }
}
