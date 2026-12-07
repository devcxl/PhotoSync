package cn.devcxl.photosync.editor.ui

import android.graphics.Bitmap

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.cloud.CloudBlendMask
import cn.devcxl.photosync.editor.cloud.CloudEditCommand
import cn.devcxl.photosync.editor.cloud.CloudEditMode
import cn.devcxl.photosync.editor.cloud.CloudMaskMode
import cn.devcxl.photosync.editor.cloud.CloudMaskPngEncoder
import cn.devcxl.photosync.editor.cloud.CloudModelTarget
import cn.devcxl.photosync.editor.cloud.CloudProviderKind
import cn.devcxl.photosync.editor.cloud.CloudProviderProfile
import cn.devcxl.photosync.editor.cloud.CloudProviderSource
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.GeometryMath
import cn.devcxl.photosync.editor.domain.GeometryOps

/**
 * Builds one [CloudEditCommand] from the current canvas and panel state.
 *
 * Kept apart from [EditorCloudController] so the request-shape validation of the three modes stays
 * a pure, individually testable step and the controller's state machine keeps its size.
 */
internal class CloudEditCommandFactory(
    private val host: EditorCloudHost,
    private val graphProvider: () -> EditGraph,
    private val providers: CloudProviderSource
) {

    /**
     * Builds the request for [mode], or `null` after showing the reason it cannot be sent.
     *
     * @param featherPx Blend-mask feather of the next local request, in upload pixels.
     * @param subjectMaskAsPainted When true, a [CloudEditMode.PAINTED_MASK] request uses the fixed
     *   subject mask as its editable region, which is the subject-role request semantics.
     * @param geometryOverride Framing snapshotted when the request started; keeps a mid-request
     *   geometry change from being baked into the result.
     */
    fun build(
        mode: CloudEditMode,
        prompt: String,
        featherPx: Float,
        subjectMaskAsPainted: Boolean = false,
        geometryOverride: GeometryOps? = null
    ): CloudEditCommand? {
        val source = host.currentPostPassABitmap()?.takeIf { !it.isRecycled }
        if (source == null || source.width <= 0 || source.height <= 0) {
            host.showToast(R.string.editor_cloud_source_unavailable)
            return null
        }
        val geometry = geometryOverride ?: graphProvider().geometry
        val target = modelTarget()
        return when (mode) {
            CloudEditMode.WHOLE_IMAGE -> CloudEditCommand(
                mode = mode,
                prompt = prompt,
                geometry = geometry,
                source = source,
                modelTarget = target
            )
            CloudEditMode.PAINTED_MASK ->
                paintedMaskCommand(
                    mode,
                    prompt,
                    geometry,
                    source,
                    featherPx,
                    subjectMaskAsPainted,
                    target
                )
            CloudEditMode.SUBJECT_BACKGROUND ->
                subjectBackgroundCommand(mode, prompt, geometry, source, featherPx, target)
        }
    }

    /** The model the panel currently shows; `null` when the source has no model catalogue. */
    fun modelTarget(): CloudModelTarget? = providers.selectedModelTarget()

    private fun paintedMaskCommand(
        mode: CloudEditMode,
        prompt: String,
        geometry: GeometryOps,
        source: Bitmap,
        featherPx: Float,
        subjectMaskAsPainted: Boolean,
        target: CloudModelTarget?
    ): CloudEditCommand? {
        if (maskMode() == CloudMaskMode.NONE) {
            host.showToast(R.string.editor_cloud_mask_unsupported)
            return null
        }
        val subject = if (subjectMaskAsPainted) {
            host.subjectMask() ?: run {
                host.showToast(R.string.editor_cloud_subject_mask_missing)
                return null
            }
        } else {
            null
        }
        val uploadAspect = subject?.let { resolved ->
            // The uploaded mask and the local composition must be mapped through one aspect: the
            // upright pre-crop source the mask was drawn from. The mask's own aspect differs from it
            // only by downscale rounding; anything larger means the mask belongs to another framing
            // (a pre-EXIF-upright or cropped shape) and must not be uploaded at all.
            val aspect = host.sourceFrameAspect()
            if (!CloudBlendMask.isCompatibleSourceAspect(resolved.width, resolved.height, aspect)) {
                host.showToast(R.string.editor_cloud_mask_source_mismatch)
                return null
            }
            aspect
        }
        val mask = if (subject != null) {
            val aspect = uploadAspect ?: return null
            CloudMaskPngEncoder.createSubjectPaintedBitmap(
                subject,
                source.width,
                source.height,
                GeometryMath.buildPassAInverseMatrix(geometry, aspect)
            )
        } else {
            host.paintedMaskBitmap()?.takeIf { !it.isRecycled }
        }
        if (mask == null) {
            host.showToast(R.string.editor_cloud_painted_mask_missing)
            return null
        }
        return CloudEditCommand(
            mode = mode,
            prompt = prompt,
            geometry = geometry,
            source = source,
            paintedMask = mask,
            featherPx = featherPx,
            modelTarget = target,
            sourceAspect = uploadAspect
        )
    }

    private fun subjectBackgroundCommand(
        mode: CloudEditMode,
        prompt: String,
        geometry: GeometryOps,
        source: Bitmap,
        featherPx: Float,
        target: CloudModelTarget?
    ): CloudEditCommand? {
        if (maskMode() == CloudMaskMode.NONE) {
            host.showToast(R.string.editor_cloud_mask_unsupported)
            return null
        }
        val subject = host.subjectMask()
        if (subject == null) {
            host.showToast(R.string.editor_cloud_subject_mask_missing)
            return null
        }
        val uploadAspect = host.sourceFrameAspect()
        if (!CloudBlendMask.isCompatibleSourceAspect(subject.width, subject.height, uploadAspect)) {
            // Same rule as the subject-role shape: a mask drawn for another framing is never uploaded.
            host.showToast(R.string.editor_cloud_mask_source_mismatch)
            return null
        }
        return CloudEditCommand(
            mode = mode,
            prompt = prompt,
            geometry = geometry,
            source = source,
            subjectMask = subject,
            featherPx = featherPx,
            modelTarget = target,
            sourceAspect = uploadAspect
        )
    }

    /**
     * Advisory mask capability of the selected model, used for chip availability and the Gemini
     * warning. The authoritative contract remains
     * [cn.devcxl.photosync.editor.cloud.CloudEditProvider.capabilities] inside the service.
     */
    fun maskMode(): CloudMaskMode {
        modelTarget()?.capability?.let { return it.maskMode }
        val profile: CloudProviderProfile = providers.activeProfile() ?: return CloudMaskMode.NONE
        return when (profile.kind) {
            CloudProviderKind.GEMINI -> CloudMaskMode.SOFT
            CloudProviderKind.OPENAI_COMPATIBLE -> CloudMaskMode.HARD
            CloudProviderKind.COMFY_UI -> {
                if (profile.maskNodeId.isNotBlank()) CloudMaskMode.HARD else CloudMaskMode.NONE
            }
            CloudProviderKind.ARK -> CloudMaskMode.SOFT
        }
    }
}
