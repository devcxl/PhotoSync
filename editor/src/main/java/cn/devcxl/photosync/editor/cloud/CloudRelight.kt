package cn.devcxl.photosync.editor.cloud

import android.graphics.Bitmap

import cn.devcxl.photosync.editor.domain.CloudEditLayerRef
import cn.devcxl.photosync.editor.domain.GeometryOps
import cn.devcxl.photosync.editor.vision.SubjectMask

/**
 * One extra, user-confirmed relight request that accompanies a background replacement.
 *
 * The command carries the frame and the **fixed subject mask** the request is bound to, plus the
 * subject layer whose pixels are the relight base (`null` means the Post-Pass A frame). The provider
 * response is only used to estimate a [RelightProposal]; the layer that is committed is recomposed
 * locally from [subjectLayer] / [source] pixels.
 *
 * @property geometry Pass A geometry the proposal and the resulting layer are bound to.
 * @property source Post-Pass A frame; the service never recycles it.
 * @property subjectMask Fixed subject mask, i.e. the same asset the background request used.
 * @property subjectLayer Existing subject layer to relight, or `null` to relight the camera frame.
 * @property fixedMaskRef Content-addressed reference of [subjectMask], stored on the layer so the
 *   set compositor can refuse a different mask.
 * @property modelTarget Model resolved when the extra request was confirmed.
 */
class CloudRelightCommand(
    val geometry: GeometryOps,
    val source: Bitmap,
    val subjectMask: SubjectMask,
    val fixedMaskRef: String,
    val subjectLayer: CloudEditLayerRef? = null,
    val modelTarget: CloudModelTarget? = null
) {
    companion object {
        /**
         * Fixed instruction sent with a relight request.
         *
         * It asks only for illumination so a cooperative model produces a comparable light answer.
         * Whatever it returns is reduced to statistics; the instruction is never trusted as a pixel
         * contract.
         */
        const val INSTRUCTION_PROMPT =
            "只调整人物的受光方向、光照强度与色温，使人物与新的背景光线一致；" +
                "保持身份、五官、发型、皮肤纹理、衣物与姿态完全不变，不要重绘或替换任何主体像素。"
    }
}

/** Outcome of one [CloudRelightExecutor.executeRelight] call. */
sealed interface CloudRelightOutcome {

    /**
     * A locally recomposed relit subject layer, ready to preview and to commit atomically with the
     * background candidate. The provider's pixels were not persisted.
     *
     * @property layer Content-addressed subject layer with the relight already applied.
     */
    class Preview(val layer: CloudEditLayerRef) : CloudRelightOutcome

    /** The request never left the device or the provider returned a classified failure. */
    class Failed(val error: CloudEditError) : CloudRelightOutcome

    /** The one-time privacy/cost disclosure has not been accepted yet. */
    data object ConsentRequired : CloudRelightOutcome

    /** Cloud is disabled, no profile is selected or its credential is unreadable. */
    data object ProviderUnavailable : CloudRelightOutcome

    /** The command was incomplete or the endpoint cannot honour a subject-local request. */
    class InvalidInput(val issue: CloudEditInputIssue) : CloudRelightOutcome
}

/**
 * Executes one relight request and returns a local light-only layer.
 *
 * Implemented by [CloudEditService]; the editor flow depends on this seam so its state machine is
 * testable with a fake and no network.
 */
fun interface CloudRelightExecutor {

    /**
     * Runs [command] to completion.
     *
     * @param onStage Provider lifecycle callback; may be invoked from a provider worker thread.
     * @throws kotlinx.coroutines.CancellationException when the caller cancelled the job; staged
     *   uploads are deleted before it propagates.
     */
    suspend fun executeRelight(
        command: CloudRelightCommand,
        onStage: (CloudJobStage) -> Unit
    ): CloudRelightOutcome
}
