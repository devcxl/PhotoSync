package cn.devcxl.photosync.editor.cloud

import java.io.File
import java.util.UUID

import kotlin.math.abs

import android.content.Context
import android.graphics.Bitmap

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.editor.domain.AiAssetKind
import cn.devcxl.photosync.editor.domain.AiAssetStore
import cn.devcxl.photosync.editor.domain.CloudEditLayerRef
import cn.devcxl.photosync.editor.domain.GeometryMath
import cn.devcxl.photosync.editor.domain.Mat3
import cn.devcxl.photosync.editor.vision.SubjectMask

/**
 * End-to-end preparation, transport and persistence of one BYOK cloud edit.
 *
 * ## Request shapes
 * - [CloudEditMode.WHOLE_IMAGE]: the sanitized Post-Pass A frame alone.
 * - [CloudEditMode.PAINTED_MASK]: the sanitized frame plus a same-size editable PNG mask whose
 *   transparent pixels are the painted region.
 * - [CloudEditMode.SUBJECT_BACKGROUND]: the sanitized frame plus the **inverted** `SubjectMask`
 *   (background editable, foreground preserved).
 *
 * ## Guarantees
 * - no request is built before the one-time consent flag is accepted;
 * - a model that never declared its capability is refused before any upload is staged;
 * - every upload is re-encoded from pixels by [CloudUploadSanitizer], so EXIF, GPS and thumbnails
 *   cannot leave the device;
 * - the provider response is decoded defensively and committed through [AiAssetStore], which
 *   content-addresses the PNG under `filesDir/edits/<photoId>/`;
 * - staged files are deleted on success, failure and cancellation alike.
 *
 * The returned [CloudEditLayerRef] is bound to the current `geometryDigest`, starts fully opaque and
 * records the provider family plus the feather used by the persisted blend mask. All blocking work
 * runs on [Dispatchers.IO]; providers additionally do their own socket work off the caller thread.
 */
class CloudEditService internal constructor(
    private val photoId: Long,
    private val providers: CloudProviderSource,
    private val consent: CloudConsentStore,
    private val uploads: CloudUploadSanitizer,
    private val assets: AiAssetStore,
    private val maskDirectory: File,
    private val codec: CloudLayerCodec = CloudLayerCodec()
) : CloudEditExecutor {

    /** Creates a service backed by the app cache and `filesDir/edits`. */
    constructor(
        context: Context,
        photoId: Long,
        providers: CloudProviderSource
    ) : this(
        photoId = photoId,
        providers = providers,
        consent = CloudConsentStore(context),
        uploads = CloudUploadSanitizer(context),
        assets = AiAssetStore(context.filesDir),
        maskDirectory = File(context.cacheDir, MASK_DIR_NAME)
    )

    override suspend fun execute(
        command: CloudEditCommand,
        onStage: (CloudJobStage) -> Unit
    ): CloudEditOutcome = withContext(Dispatchers.IO) {
        if (!providers.isCloudEnabled()) return@withContext CloudEditOutcome.ProviderUnavailable
        if (!consent.isAccepted()) return@withContext CloudEditOutcome.ConsentRequired
        validate(command)?.let { return@withContext CloudEditOutcome.InvalidInput(it) }
        aspectIssue(command)?.let { return@withContext CloudEditOutcome.InvalidInput(it) }
        val target = command.modelTarget ?: providers.selectedModelTarget()
        val liveTarget = when (val checked = checkTarget(target)) {
            is TargetCheck.Rejected -> return@withContext CloudEditOutcome.InvalidInput(checked.issue)
            is TargetCheck.Ok -> checked.target
        }
        preflightIssue(command, liveTarget)?.let {
            return@withContext CloudEditOutcome.InvalidInput(it)
        }
        val provider = providers.createProviderFor(liveTarget?.profileId).getOrElse { error ->
            Timber.i("Cloud edit unavailable: %s", error.javaClass.simpleName)
            return@withContext CloudEditOutcome.ProviderUnavailable
        }
        if (command.mode != CloudEditMode.WHOLE_IMAGE &&
            (
                provider.capabilities.maskMode == CloudMaskMode.NONE ||
                    liveTarget?.capability?.maskMode == CloudMaskMode.NONE
                )
        ) {
            return@withContext CloudEditOutcome.InvalidInput(CloudEditInputIssue.MASK_NOT_SUPPORTED)
        }
        val staged = when (val staging = stage(command, liveTarget)) {
            is Staging.Rejected -> return@withContext staging.outcome
            is Staging.Ready -> staging.edit
        }
        val result = try {
            provider.edit(staged.request, onStage)
        } finally {
            // Providers release their uploads in a finally block; repeating it is idempotent and
            // keeps this service safe against a provider that violates that contract.
            staged.request.releaseUploads()
        }
        when (result) {
            is CloudEditResult.Success -> {
                currentCoroutineContext().ensureActive()
                publish(command, staged, provider.kind, result.imageBytes)
            }
            is CloudEditResult.Failure -> CloudEditOutcome.Failed(result.error)
        }
    }

    /**
     * Re-resolves the confirmed target against the **live** configuration.
     *
     * A profile that was deleted, renamed to another endpoint, switched to another provider family,
     * or whose model was removed/renamed between the confirmation sheet and the send must fail
     * closed: the request is never re-routed to whatever profile happens to be active now.
     */
    private fun checkTarget(confirmed: CloudModelTarget?): TargetCheck {
        if (confirmed == null) return TargetCheck.Ok(null)
        val profile = providers.profile(confirmed.profileId)
            ?: return TargetCheck.Rejected(CloudEditInputIssue.PROVIDER_CONFIG_CHANGED)
        if (profile.kind != confirmed.kind || profile.baseUrl != confirmed.baseUrl) {
            return TargetCheck.Rejected(CloudEditInputIssue.PROVIDER_CONFIG_CHANGED)
        }
        val live = CloudModelCatalog.target(profile, confirmed.modelId)
            ?: return TargetCheck.Rejected(CloudEditInputIssue.PROVIDER_CONFIG_CHANGED)
        if (live.modelName != confirmed.modelName) {
            return TargetCheck.Rejected(CloudEditInputIssue.PROVIDER_CONFIG_CHANGED)
        }
        return TargetCheck.Ok(live)
    }

    /**
     * Size- and task-based pre-flight, run before staging so an unusable model produces no file I/O.
     *
     * @param target Live target, or `null` when the source has no model catalogue at all.
     */
    private fun preflightIssue(
        command: CloudEditCommand,
        target: CloudModelTarget?
    ): CloudEditInputIssue? {
        if (target == null) {
            // A source without a model catalogue keeps the pre-model contract; it has nothing to
            // check against and must not be reported as "capability unknown".
            return null
        }
        val (width, height) = CloudEditConfirmations.uploadSize(
            command.source.width,
            command.source.height
        )
        return CloudModelPreflight.issueFor(
            CloudModelPreflight.blockersOf(
                capability = target.capability,
                mode = command.mode,
                uploadLongEdgePx = maxOf(width, height)
            )
        )
    }

    private fun validate(command: CloudEditCommand): CloudEditInputIssue? {
        if (command.prompt.isBlank()) return CloudEditInputIssue.BLANK_PROMPT
        if (command.source.isRecycled || command.source.width <= 0 || command.source.height <= 0) {
            return CloudEditInputIssue.MISSING_SOURCE
        }
        return when (command.mode) {
            CloudEditMode.WHOLE_IMAGE -> null
            CloudEditMode.PAINTED_MASK -> {
                val mask = command.paintedMask
                if (mask == null || mask.isRecycled) {
                    CloudEditInputIssue.MISSING_PAINTED_MASK
                } else {
                    null
                }
            }
            CloudEditMode.SUBJECT_BACKGROUND -> {
                if (command.subjectMask == null) CloudEditInputIssue.MISSING_SUBJECT_MASK else null
            }
        }
    }

    /**
     * Re-checks the mask/source aspect agreement before staging, so a mask for another framing never
     * produces an upload.
     *
     * The editor already refuses one, but a command can also arrive from a caller that built it by
     * hand; the service must not trust it.
     */
    private fun aspectIssue(command: CloudEditCommand): CloudEditInputIssue? {
        if (command.mode == CloudEditMode.WHOLE_IMAGE) return null
        val mask = command.subjectMask ?: return null
        val aspect = command.sourceAspect
        return if (CloudBlendMask.isCompatibleSourceAspect(mask.width, mask.height, aspect)) {
            null
        } else {
            CloudEditInputIssue.MASK_SOURCE_MISMATCH
        }
    }

    private fun stage(command: CloudEditCommand, target: CloudModelTarget?): Staging {
        val image = try {
            uploads.createUpload(command.source)
        } catch (error: CloudSanitizationException) {
            Timber.e(error, "Cloud upload sanitization failed")
            return Staging.Rejected(
                CloudEditOutcome.Failed(CloudEditError.Invalid(CloudEditIssue.GENERIC))
            )
        }
        // The staged file is what the provider would receive: re-check the declared limits against
        // its real dimensions and byte count before anything is sent.
        val stagedIssue = target?.let { live ->
            CloudModelPreflight.issueFor(
                CloudModelPreflight.blockersOf(
                    capability = live.capability,
                    mode = command.mode,
                    uploadLongEdgePx = maxOf(image.width, image.height),
                    uploadBytes = image.file.length()
                )
            )
        }
        if (stagedIssue != null) {
            image.close()
            return Staging.Rejected(CloudEditOutcome.InvalidInput(stagedIssue))
        }
        // The fixed subject mask lives in pre-crop source space; map it through the same Pass A
        // inverse the frame used so the uploaded provider mask lines up with the upload. The aspect
        // is the verified upright source aspect the command carries, never the mask's own aspect.
        val maskInverse = command.subjectMask?.let { subject ->
            command.sourceAspect?.let { aspect ->
                GeometryMath.buildPassAInverseMatrix(command.geometry, aspect)
            }
        }
        var mask: CloudUploadHandle? = null
        try {
            val featherPx = if (command.mode == CloudEditMode.WHOLE_IMAGE) {
                0.0f
            } else {
                command.featherPx.takeIf { it.isFinite() && it > 0.0f } ?: 0.0f
            }
            mask = createProviderMask(command, image.width, image.height, maskInverse)
            val blendMask = buildBlendMask(command, image.width, image.height, featherPx, maskInverse)
            if (mask != null && blendMask == null) {
                throw CloudSanitizationException("Blend mask encoding failed")
            }
            val request = CloudEditRequest(
                image = image,
                mask = mask,
                prompt = command.prompt.trim(),
                negativePrompt = command.negativePrompt?.trim()?.takeIf { it.isNotEmpty() },
                model = target?.modelName?.takeIf { it.isNotBlank() }
            )
            // Ownership of both handles moved into the request before this point.
            return Staging.Ready(StagedEdit(request, blendMask, featherPx))
        } catch (error: CloudSanitizationException) {
            Timber.e(error, "Cloud edit staging failed")
            image.close()
            mask?.close()
            return Staging.Rejected(
                CloudEditOutcome.Failed(CloudEditError.Invalid(CloudEditIssue.GENERIC))
            )
        } catch (error: Throwable) {
            image.close()
            mask?.close()
            throw error
        }
    }

    private fun createProviderMask(
        command: CloudEditCommand,
        width: Int,
        height: Int,
        subjectInverse: Mat3?
    ): CloudUploadHandle? = when (command.mode) {
        CloudEditMode.WHOLE_IMAGE -> null
        CloudEditMode.PAINTED_MASK -> writeEditableMask(
            command.paintedMask ?: throw CloudSanitizationException("Missing painted mask"),
            width,
            height
        )
        CloudEditMode.SUBJECT_BACKGROUND -> writeSubjectMask(
            command.subjectMask ?: throw CloudSanitizationException("Missing subject mask"),
            width,
            height,
            subjectInverse ?: throw CloudSanitizationException("Missing subject mask mapping")
        )
    }

    private fun buildBlendMask(
        command: CloudEditCommand,
        width: Int,
        height: Int,
        featherPx: Float,
        subjectInverse: Mat3?
    ): ByteArray? {
        val coverage = when (command.mode) {
            CloudEditMode.WHOLE_IMAGE -> return null
            CloudEditMode.PAINTED_MASK -> command.paintedMask?.let { mask ->
                CloudBlendMask.paintedCoverage(mask, width, height)
            }
            CloudEditMode.SUBJECT_BACKGROUND -> command.subjectMask?.let { subject ->
                subjectInverse?.let { CloudBlendMask.backgroundCoverage(subject, width, height, it) }
            }
        } ?: return null
        val feathered = CloudBlendMask.feather(coverage, width, height, featherPx)
        return CloudBlendMask.encode(feathered, width, height)
    }

    private fun writeEditableMask(mask: Bitmap, width: Int, height: Int): CloudUploadHandle {
        val file = File(maskDirectory, "cloud_mask_${UUID.randomUUID()}.png")
        CloudMaskPngEncoder.writePng(mask, width, height, file)
        return CloudUploadHandle(file, width, height)
    }

    private fun writeSubjectMask(
        subject: SubjectMask,
        width: Int,
        height: Int,
        inverse: Mat3
    ): CloudUploadHandle {
        val bitmap = CloudMaskPngEncoder.createBackgroundEditableMaskBitmap(
            subject,
            width,
            height,
            inverse
        )
        return try {
            val file = File(maskDirectory, "cloud_mask_${UUID.randomUUID()}.png")
            CloudMaskPngEncoder.writePreservingAlphaPng(bitmap, file)
            CloudUploadHandle(file, width, height)
        } finally {
            bitmap.recycle()
        }
    }

    private fun publish(
        command: CloudEditCommand,
        staged: StagedEdit,
        kind: CloudProviderKind,
        imageBytes: ByteArray
    ): CloudEditOutcome {
        val decoded = codec.decodeImage(imageBytes)
            ?: return CloudEditOutcome.Failed(CloudEditError.MalformedResponse(null))
        if (!aspectsMatch(command.source, decoded)) {
            // A returned frame of another aspect would be stretched by the renderer; it must never be
            // persisted or reported as a successful edit.
            Timber.w("Cloud result rejected: returned frame aspect does not match the request")
            decoded.recycle()
            return CloudEditOutcome.Failed(
                CloudEditError.Invalid(
                    CloudEditIssue.GENERIC,
                    "returned image aspect does not match the request"
                )
            )
        }
        return try {
            val png = codec.encodePng(decoded)
                ?: return CloudEditOutcome.Failed(CloudEditError.Unknown(null))
            val layerAsset = assets.write(photoId, AiAssetKind.CLOUD_LAYER, png)
                ?: return CloudEditOutcome.Failed(CloudEditError.Unknown(null))
            val maskAsset = staged.blendMaskPng?.let {
                assets.write(photoId, AiAssetKind.CLOUD_MASK, it)
            }
            if (staged.blendMaskPng != null && maskAsset == null) {
                Timber.e("The cloud blend mask could not be persisted")
                return CloudEditOutcome.Failed(CloudEditError.Unknown(null))
            }
            CloudEditOutcome.Applied(
                CloudEditLayerRef(
                    imageRelPath = layerAsset.relativePath,
                    maskRelPath = maskAsset?.relativePath,
                    sha256 = layerAsset.sha256,
                    opacity = DEFAULT_OPACITY,
                    featherPx = staged.featherPx,
                    geometryDigest = CloudGeometryDigest.digest(command.geometry),
                    providerTag = providerTag(kind)
                )
            )
        } finally {
            if (!decoded.isRecycled) decoded.recycle()
        }
    }

    private fun providerTag(kind: CloudProviderKind): String = when (kind) {
        CloudProviderKind.OPENAI_COMPATIBLE -> "openai"
        CloudProviderKind.GEMINI -> "gemini"
        CloudProviderKind.COMFY_UI -> "comfyui"
        CloudProviderKind.ARK -> "ark"
    }

    /** True when the returned frame keeps the request's aspect within [MAX_ASPECT_DRIFT]. */
    private fun aspectsMatch(source: Bitmap, result: Bitmap): Boolean {
        val sourceAspect = source.width.toFloat() / source.height.toFloat()
        val resultAspect = result.width.toFloat() / result.height.toFloat()
        if (!sourceAspect.isFinite() || !resultAspect.isFinite()) return false
        if (sourceAspect <= 0.0f || resultAspect <= 0.0f) return false
        return abs(sourceAspect - resultAspect) / sourceAspect <= MAX_ASPECT_DRIFT
    }

    /** Outcome of re-resolving the model the user approved against the live configuration. */
    private sealed interface TargetCheck {
        /** [target] is the live entry; `null` when the source has no model catalogue. */
        class Ok(val target: CloudModelTarget?) : TargetCheck

        /** The approved profile or model no longer matches what is stored. */
        class Rejected(val issue: CloudEditInputIssue) : TargetCheck
    }

    private sealed interface Staging {
        class Ready(val edit: StagedEdit) : Staging
        class Rejected(val outcome: CloudEditOutcome) : Staging
    }

    private class StagedEdit(
        val request: CloudEditRequest,
        val blendMaskPng: ByteArray?,
        val featherPx: Float
    )

    private companion object {
        /** One upload mask staging folder under `cacheDir`. */
        const val MASK_DIR_NAME = "cloud_masks"

        /** A freshly generated layer is fully applied; the user may lower it with the slider. */
        const val DEFAULT_OPACITY = 100

        /** Relative aspect drift tolerated between the request frame and the returned image. */
        const val MAX_ASPECT_DRIFT = 0.02f
    }
}
