package cn.devcxl.photosync.editor.cloud

import cn.devcxl.photosync.editor.domain.GeometryMath
import cn.devcxl.photosync.editor.domain.GeometryOps
import cn.devcxl.photosync.editor.domain.Mat3
import cn.devcxl.photosync.editor.vision.SubjectMask

/** Outcome of re-resolving the approved model against the live configuration. */
internal sealed interface CloudTargetCheck {

    /** [target] is the live entry; `null` when the source has no model catalogue. */
    class Ok(val target: CloudModelTarget?) : CloudTargetCheck

    /** The approved profile or model no longer matches what is stored. */
    class Rejected(val issue: CloudEditInputIssue) : CloudTargetCheck
}

/**
 * The one safety pre-flight every cloud request goes through, main edit and extra relight alike.
 *
 * ## Why one object
 * The relight request is a second upload of the same photo. If it re-implemented the checks, a
 * profile renamed after the confirmation sheet, a model that only declares whole-image work or an
 * upload above the declared byte ceiling could still leave the device through the second path. Both
 * [CloudEditService] and [CloudRelightService] therefore resolve the confirmed target, run the
 * capability/format/size checks and derive the Pass A mask mapping from this class.
 *
 * ## Rules
 * - A confirmed target is re-resolved by id: a deleted profile, a moved endpoint, a changed provider
 *   family or a renamed model is `PROVIDER_CONFIG_CHANGED`, never a fallback to the active profile.
 * - A declared capability is not a licence to upload: the task, mask channel, input/output formats
 *   and declared long-edge/byte ceilings are checked before staging and again with the real staged
 *   upload.
 * - The uploaded mask and the local composition share one Pass A inverse built from the upright
 *   pre-crop source aspect, never from the mask's own aspect.
 */
internal class CloudRequestPreflight(private val providers: CloudProviderSource) {

    /** Re-resolves [confirmed] against the live configuration. */
    fun checkTarget(confirmed: CloudModelTarget?): CloudTargetCheck {
        if (confirmed == null) return CloudTargetCheck.Ok(null)
        val profile = providers.profile(confirmed.profileId)
            ?: return CloudTargetCheck.Rejected(CloudEditInputIssue.PROVIDER_CONFIG_CHANGED)
        if (profile.kind != confirmed.kind || profile.baseUrl != confirmed.baseUrl) {
            return CloudTargetCheck.Rejected(CloudEditInputIssue.PROVIDER_CONFIG_CHANGED)
        }
        val live = CloudModelCatalog.target(profile, confirmed.modelId)
            ?: return CloudTargetCheck.Rejected(CloudEditInputIssue.PROVIDER_CONFIG_CHANGED)
        if (live.modelName != confirmed.modelName) {
            return CloudTargetCheck.Rejected(CloudEditInputIssue.PROVIDER_CONFIG_CHANGED)
        }
        return CloudTargetCheck.Ok(live)
    }

    /**
     * Task, mask and declared shape/size checks against the frame that would be uploaded.
     *
     * @return The first blocking reason, or `null` when the request may be staged.
     */
    fun issueFor(
        capability: CloudModelCapability?,
        mode: CloudEditMode,
        frameWidth: Int,
        frameHeight: Int
    ): CloudEditInputIssue? {
        val (width, height) = CloudEditConfirmations.uploadSize(frameWidth, frameHeight)
        return CloudModelPreflight.issueFor(
            CloudModelPreflight.blockersOf(
                capability = capability,
                mode = mode,
                uploadLongEdgePx = maxOf(width, height)
            )
        )
    }

    /**
     * Re-runs the same checks on the **real** staged upload: its actual dimensions, bytes and JPEG
     * MIME type. A mismatch is rejected before any provider call.
     */
    fun stagedIssueFor(
        capability: CloudModelCapability?,
        mode: CloudEditMode,
        upload: SanitizedUploadHandle
    ): CloudEditInputIssue? = CloudModelPreflight.issueFor(
        CloudModelPreflight.blockersOf(
            capability = capability,
            mode = mode,
            uploadLongEdgePx = maxOf(upload.width, upload.height),
            uploadBytes = upload.file.length()
        )
    )

    /**
     * Fails closed when the fixed mask was drawn for another framing than [sourceAspect].
     *
     * Only masked modes carry a fixed mask; a whole-image request has nothing to map.
     */
    fun aspectIssueFor(
        mode: CloudEditMode,
        subjectMask: SubjectMask?,
        sourceAspect: Float?
    ): CloudEditInputIssue? {
        if (mode == CloudEditMode.WHOLE_IMAGE) return null
        val mask = subjectMask ?: return null
        return if (CloudBlendMask.isCompatibleSourceAspect(mask.width, mask.height, sourceAspect)) {
            null
        } else {
            CloudEditInputIssue.MASK_SOURCE_MISMATCH
        }
    }

    /**
     * The single Pass A inverse used by both the uploaded mask and the local composition.
     *
     * @return `null` when the caller cannot supply the verified source aspect; callers must not
     *   guess one, because a crop or rotation would then warp the mask.
     */
    fun maskInverseFor(
        geometry: GeometryOps,
        subjectMask: SubjectMask?,
        sourceAspect: Float?
    ): Mat3? {
        if (subjectMask == null) return null
        val aspect = sourceAspect?.takeIf { it.isFinite() && it > 0.0f } ?: return null
        return GeometryMath.buildPassAInverseMatrix(geometry, aspect)
    }

}
