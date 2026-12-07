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
import cn.devcxl.photosync.editor.domain.LayerRole
import cn.devcxl.photosync.editor.render.CloudLayerBlender
import cn.devcxl.photosync.editor.render.CloudLayerLoad
import cn.devcxl.photosync.editor.vision.SubjectMaskCodec

/**
 * Executes the **extra** relight request of a background replacement.
 *
 * ## Why this is not [CloudEditService]
 * A relight answer must never become a layer: it is reduced to a [RelightProposal] and the committed
 * subject pixels are recomposed locally from the original subject pixels. Keeping the extra request
 * in its own service makes that guarantee structural instead of a flag inside the main path, and the
 * existing whole-image / painted / background requests stay untouched.
 *
 * ## Guarantees
 * - no request before the one-time consent is accepted and before the user confirmed this extra send;
 * - the same sanitized upload, model capability gate and mask channel rules as the main request;
 * - the provider answer is only read for regional statistics; its pixels are discarded after decode;
 * - the persisted layer is bound to the generation-time fixed mask and geometry digest, and starts
 *   fully opaque so the layer-set compositor weights it by the fixed mask;
 * - staged files are deleted on success, failure and cancellation alike.
 *
 * All blocking work runs on [Dispatchers.IO].
 */
class CloudRelightService internal constructor(
    private val photoId: Long,
    private val providers: CloudProviderSource,
    private val consent: CloudConsentStore,
    private val uploads: CloudUploadSanitizer,
    private val assets: AiAssetStore,
    private val maskDirectory: File,
    private val codec: CloudLayerCodec = CloudLayerCodec()
) : CloudRelightExecutor {

    /** Creates a relight service backed by the app cache and `filesDir/edits`. */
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

    override suspend fun executeRelight(
        command: CloudRelightCommand,
        onStage: (CloudJobStage) -> Unit
    ): CloudRelightOutcome = withContext(Dispatchers.IO) {
        if (!providers.isCloudEnabled()) return@withContext CloudRelightOutcome.ProviderUnavailable
        if (!consent.isAccepted()) return@withContext CloudRelightOutcome.ConsentRequired
        if (command.source.isRecycled || command.source.width <= 0 || command.source.height <= 0) {
            return@withContext CloudRelightOutcome.InvalidInput(CloudEditInputIssue.MISSING_SOURCE)
        }
        if (command.fixedMaskRef.isBlank() ||
            SubjectMaskCodec.digestFromRef(command.fixedMaskRef) == null
        ) {
            return@withContext CloudRelightOutcome.InvalidInput(
                CloudEditInputIssue.MISSING_SUBJECT_MASK
            )
        }
        val target = command.modelTarget ?: providers.selectedModelTarget()
        if (target != null && !target.capabilityKnown) {
            return@withContext CloudRelightOutcome.InvalidInput(
                CloudEditInputIssue.UNKNOWN_MODEL_CAPABILITY
            )
        }
        val provider = providers.createProviderFor(target?.profileId).getOrElse { error ->
            Timber.i("Relight unavailable: %s", error.javaClass.simpleName)
            return@withContext CloudRelightOutcome.ProviderUnavailable
        }
        if (provider.capabilities.maskMode == CloudMaskMode.NONE ||
            target?.capability?.maskMode == CloudMaskMode.NONE
        ) {
            return@withContext CloudRelightOutcome.InvalidInput(CloudEditInputIssue.MASK_NOT_SUPPORTED)
        }
        val width = command.source.width
        val height = command.source.height
        val base = subjectBasePixels(command, width, height)
            ?: return@withContext CloudRelightOutcome.Failed(
                CloudEditError.Invalid(CloudEditIssue.GENERIC, "relight base is unavailable")
            )
        val coverage = command.subjectMask.resampled(width, height).alpha
        val request = stage(command, target)
            ?: return@withContext CloudRelightOutcome.Failed(
                CloudEditError.Invalid(CloudEditIssue.GENERIC, "relight staging failed")
            )
        val result = try {
            provider.edit(request, onStage)
        } finally {
            request.releaseUploads()
        }
        when (result) {
            is CloudEditResult.Failure -> CloudRelightOutcome.Failed(result.error)
            is CloudEditResult.Success -> {
                currentCoroutineContext().ensureActive()
                publish(
                    command = command,
                    width = width,
                    height = height,
                    base = base,
                    coverage = coverage,
                    kind = provider.kind,
                    imageBytes = result.imageBytes
                )
            }
        }
    }

    /** Pixels the relight is applied to: the existing subject layer, or the camera frame. */
    private fun subjectBasePixels(
        command: CloudRelightCommand,
        width: Int,
        height: Int
    ): IntArray? {
        val layer = command.subjectLayer
        if (layer == null) {
            val pixels = IntArray(width * height)
            command.source.getPixels(pixels, 0, width, 0, 0, width, height)
            return pixels
        }
        return when (
            val loaded = CloudLayerBlender(assets).prepareImage(layer, command.geometry, width, height)
        ) {
            is CloudLayerLoad.Ready -> loaded.pixels.argb
            is CloudLayerLoad.NotApplied -> {
                Timber.w("Relight base layer skipped: %s", loaded.status)
                null
            }
        }
    }

    private fun stage(
        command: CloudRelightCommand,
        target: CloudModelTarget?
    ): CloudEditRequest? {
        val image = try {
            uploads.createUpload(command.source)
        } catch (error: CloudSanitizationException) {
            Timber.e(error, "Relight upload sanitization failed")
            return null
        }
        var mask: CloudUploadHandle? = null
        try {
            val painted = CloudMaskPngEncoder.createSubjectPaintedBitmap(
                command.subjectMask,
                image.width,
                image.height
            )
            mask = try {
                writeEditableMask(painted, image.width, image.height)
            } finally {
                painted.recycle()
            }
            return CloudEditRequest(
                image = image,
                mask = mask,
                prompt = CloudRelightCommand.INSTRUCTION_PROMPT,
                model = target?.modelName?.takeIf { it.isNotBlank() }
            )
        } catch (error: CloudSanitizationException) {
            Timber.e(error, "Relight staging failed")
            image.close()
            mask?.close()
            return null
        } catch (error: Throwable) {
            image.close()
            mask?.close()
            throw error
        }
    }

    private fun writeEditableMask(mask: Bitmap, width: Int, height: Int): CloudUploadHandle {
        val file = File(maskDirectory, "cloud_mask_${UUID.randomUUID()}.png")
        CloudMaskPngEncoder.writePng(mask, width, height, file)
        return CloudUploadHandle(file, width, height)
    }

    private fun publish(
        command: CloudRelightCommand,
        width: Int,
        height: Int,
        base: IntArray,
        coverage: FloatArray,
        kind: CloudProviderKind,
        imageBytes: ByteArray
    ): CloudRelightOutcome {
        val decoded = codec.decodeImage(imageBytes)
            ?: return CloudRelightOutcome.Failed(CloudEditError.MalformedResponse(null))
        val proposed = try {
            if (!aspectMatches(command.source, decoded)) {
                Timber.w("Relight result rejected: returned frame aspect does not match the request")
                return CloudRelightOutcome.Failed(
                    CloudEditError.Invalid(
                        CloudEditIssue.GENERIC,
                        "returned image aspect does not match the request"
                    )
                )
            }
            resamplePixels(decoded, width, height)
        } finally {
            if (!decoded.isRecycled) decoded.recycle()
        }
        // The answer is reduced to light only; its pixels are deliberately discarded here.
        val proposal = RelightEstimator.estimate(base, proposed, coverage, width, height)
            ?: return CloudRelightOutcome.Failed(
                CloudEditError.Invalid(
                    CloudEditIssue.GENERIC,
                    "the relight answer could not be reduced to a light proposal"
                )
            )
        val relit = RelightComposer.compose(base, coverage, proposal, width, height)
        val layer = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            layer.setPixels(relit, 0, width, 0, 0, width, height)
            val png = codec.encodePng(layer)
                ?: return CloudRelightOutcome.Failed(CloudEditError.Unknown(null))
            val asset = assets.write(photoId, AiAssetKind.CLOUD_LAYER, png)
                ?: return CloudRelightOutcome.Failed(CloudEditError.Unknown(null))
            CloudRelightOutcome.Preview(
                CloudEditLayerRef(
                    imageRelPath = asset.relativePath,
                    maskRelPath = command.fixedMaskRef,
                    sha256 = asset.sha256,
                    opacity = DEFAULT_OPACITY,
                    featherPx = 0.0f,
                    geometryDigest = CloudGeometryDigest.digest(command.geometry),
                    providerTag = providerTag(kind),
                    role = LayerRole.SUBJECT
                )
            )
        } finally {
            layer.recycle()
        }
    }

    private fun resamplePixels(bitmap: Bitmap, width: Int, height: Int): IntArray {
        val scaled = if (bitmap.width == width && bitmap.height == height) {
            bitmap
        } else {
            Bitmap.createScaledBitmap(bitmap, width, height, true)
        }
        return try {
            val pixels = IntArray(width * height)
            scaled.getPixels(pixels, 0, width, 0, 0, width, height)
            pixels
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }

    /** Same aspect contract as the main request: a stretched answer is never persisted. */
    private fun aspectMatches(source: Bitmap, result: Bitmap): Boolean {
        val sourceAspect = source.width.toFloat() / source.height.toFloat()
        val resultAspect = result.width.toFloat() / result.height.toFloat()
        if (!sourceAspect.isFinite() || !resultAspect.isFinite()) return false
        if (sourceAspect <= 0.0f || resultAspect <= 0.0f) return false
        return abs(sourceAspect - resultAspect) / sourceAspect <= MAX_ASPECT_DRIFT
    }

    private fun providerTag(kind: CloudProviderKind): String = when (kind) {
        CloudProviderKind.OPENAI_COMPATIBLE -> "openai"
        CloudProviderKind.GEMINI -> "gemini"
        CloudProviderKind.COMFY_UI -> "comfyui"
    }

    private companion object {
        /** One upload mask staging folder under `cacheDir`, shared with the main request path. */
        const val MASK_DIR_NAME = "cloud_masks"

        /** A freshly generated layer is fully applied; the user may lower it with the slider. */
        const val DEFAULT_OPACITY = 100

        /** Relative aspect drift tolerated between the request frame and the returned image. */
        const val MAX_ASPECT_DRIFT = 0.02f
    }
}
