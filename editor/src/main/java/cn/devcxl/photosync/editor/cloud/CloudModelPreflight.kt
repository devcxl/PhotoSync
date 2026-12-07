package cn.devcxl.photosync.editor.cloud

/**
 * Why a declared model may not run the request the editor built.
 *
 * Capability is not a binary "known / unknown" flag: a model that declares three tasks can still be
 * the wrong choice for the current mode, for the current frame size or for the upload the sanitizer
 * produces. Every blocker is decided from the model's own declaration, never from its brand.
 */
enum class CloudModelBlocker {

    /** The model never declared a capability. */
    CAPABILITY_UNKNOWN,

    /** The current request shape is not one of the model's declared tasks. */
    TASK_NOT_SUPPORTED,

    /** The request needs a mask but the model declares no mask channel. */
    MASK_NOT_SUPPORTED,

    /** The sanitized upload is larger than the model's declared long-edge ceiling. */
    LONG_EDGE_EXCEEDED,

    /** The sanitized upload is larger than the model's declared byte ceiling. */
    UPLOAD_BYTES_EXCEEDED,

    /** The sanitized upload MIME type is not one the model declares it accepts. */
    INPUT_FORMAT_UNSUPPORTED,

    /** The model declares no output shape this app can decode. */
    OUTPUT_FORMAT_UNSUPPORTED
}

/**
 * Pre-flight check of one model against one request.
 *
 * The editor runs it before building a command (so a blocked model never even produces a dialog),
 * [CloudEditService] runs it again before staging and once more with the real staged byte count, so
 * "the capability is declared" can never be mistaken for "this request may be uploaded".
 */
object CloudModelPreflight {

    /** Output MIME types this app can decode and persist. */
    val DECODABLE_OUTPUT_FORMATS: Set<String> = setOf(
        "image/png",
        "image/jpeg",
        "image/webp",
        "image/gif"
    )

    /** MIME type [CloudUploadSanitizer] always produces. */
    const val SANITIZED_UPLOAD_MIME: String = "image/jpeg"

    /**
     * Returns every reason [capability] cannot serve [mode] at the given upload size.
     *
     * @param capability Declared capability, or `null` when the model is undeclared.
     * @param mode Request shape the editor would send.
     * @param uploadLongEdgePx Long edge of the **sanitized** upload, not of the source frame.
     * @param uploadBytes Staged upload size, or `null` when staging has not happened yet.
     * @param uploadMime MIME type of the staged upload.
     */
    fun blockersOf(
        capability: CloudModelCapability?,
        mode: CloudEditMode,
        uploadLongEdgePx: Int,
        uploadBytes: Long? = null,
        uploadMime: String = SANITIZED_UPLOAD_MIME
    ): List<CloudModelBlocker> {
        if (capability == null) return listOf(CloudModelBlocker.CAPABILITY_UNKNOWN)
        val blockers = mutableListOf<CloudModelBlocker>()
        if (!capability.supports(mode.modelTask())) blockers += CloudModelBlocker.TASK_NOT_SUPPORTED
        if (mode != CloudEditMode.WHOLE_IMAGE && capability.maskMode == CloudMaskMode.NONE) {
            blockers += CloudModelBlocker.MASK_NOT_SUPPORTED
        }
        val maxEdge = capability.maxLongEdgePx
        if (maxEdge != null && uploadLongEdgePx > maxEdge) {
            blockers += CloudModelBlocker.LONG_EDGE_EXCEEDED
        }
        val maxBytes = capability.maxUploadBytes
        if (uploadBytes != null && maxBytes != null && uploadBytes > maxBytes) {
            blockers += CloudModelBlocker.UPLOAD_BYTES_EXCEEDED
        }
        if (capability.inputFormats.isNotEmpty() && uploadMime !in capability.inputFormats) {
            blockers += CloudModelBlocker.INPUT_FORMAT_UNSUPPORTED
        }
        if (capability.outputFormats.intersect(DECODABLE_OUTPUT_FORMATS).isEmpty()) {
            blockers += CloudModelBlocker.OUTPUT_FORMAT_UNSUPPORTED
        }
        return blockers
    }

    /**
     * Additional gate for the **extra relight** request.
     *
     * Relight needs a subject-local masked edit to produce a comparable light answer. A model that
     * only declares whole-image work, has no mask channel or returns no decodable format cannot be
     * asked for it, even when the background request that preceded it was allowed. Size, byte and
     * input-format limits are still enforced by the staged pre-flight.
     */
    fun relightIssueFor(capability: CloudModelCapability?): CloudEditInputIssue? {
        if (capability == null) return CloudEditInputIssue.UNKNOWN_MODEL_CAPABILITY
        if (!capability.supports(CloudModelTask.PAINTED_MASK_EDIT)) {
            return CloudEditInputIssue.MODEL_TASK_NOT_SUPPORTED
        }
        if (capability.maskMode == CloudMaskMode.NONE) {
            return CloudEditInputIssue.MASK_NOT_SUPPORTED
        }
        if (capability.outputFormats.intersect(DECODABLE_OUTPUT_FORMATS).isEmpty()) {
            return CloudEditInputIssue.MODEL_FORMAT_UNSUPPORTED
        }
        if (capability.inputFormats.isNotEmpty() && SANITIZED_UPLOAD_MIME !in capability.inputFormats) {
            return CloudEditInputIssue.MODEL_FORMAT_UNSUPPORTED
        }
        return null
    }

    /**
     * Maps the first blocker to the typed reason the editor localizes.
     *
     * The order is the order [blockersOf] returns, so the message always names the most fundamental
     * problem (unknown capability before size, task before format).
     */
    fun issueFor(blockers: List<CloudModelBlocker>): CloudEditInputIssue? =
        blockers.firstOrNull()?.let { blocker ->
            when (blocker) {
                CloudModelBlocker.CAPABILITY_UNKNOWN ->
                    CloudEditInputIssue.UNKNOWN_MODEL_CAPABILITY
                CloudModelBlocker.TASK_NOT_SUPPORTED ->
                    CloudEditInputIssue.MODEL_TASK_NOT_SUPPORTED
                CloudModelBlocker.MASK_NOT_SUPPORTED -> CloudEditInputIssue.MASK_NOT_SUPPORTED
                CloudModelBlocker.LONG_EDGE_EXCEEDED,
                CloudModelBlocker.UPLOAD_BYTES_EXCEEDED -> CloudEditInputIssue.UPLOAD_LIMIT_EXCEEDED
                CloudModelBlocker.INPUT_FORMAT_UNSUPPORTED,
                CloudModelBlocker.OUTPUT_FORMAT_UNSUPPORTED ->
                    CloudEditInputIssue.MODEL_FORMAT_UNSUPPORTED
            }
        }
}
