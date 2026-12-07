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
import cn.devcxl.photosync.editor.domain.Mat3
import cn.devcxl.photosync.editor.render.CloudFixedMaskLoader
import cn.devcxl.photosync.editor.render.CloudLayerBlender
import cn.devcxl.photosync.editor.render.CloudLayerLoad
import cn.devcxl.photosync.editor.render.CloudLayerPixels
import cn.devcxl.photosync.editor.render.CloudLayerSetCompositor
import cn.devcxl.photosync.editor.vision.SubjectMaskCodec

/**
 * Executes the **extra** relight request of a background replacement.
 *
 * ## Why this is not [CloudEditService]
 * A relight answer must never become a layer: it is reduced to a [RelightProposal] and the committed
 * subject pixels are recomposed locally from the original subject pixels. Keeping the extra request
 * in its own service makes that guarantee structural instead of a flag inside the main path.
 *
 * ## What the provider sees
 * The staged image is the **candidate composite**: the Post-Pass A frame with the background
 * candidate (and an existing subject layer) blended through the fixed mask — the same pixels the
 * preview shows and the user is about to accept. The uploaded mask and the statistics coverage are
 * both derived from the graph's fixed mask through the one Pass A inverse, so a crop or rotation
 * keeps the silhouette aligned.
 *
 * ## Safety
 * The extra request runs through the same [CloudRequestPreflight] as the main edit: a deleted
 * profile, a moved endpoint, a renamed model, an undeclared/whole-image-only model, a missing mask
 * channel, an incompatible input/output format or an upload above the declared long-edge/byte ceiling
 * is refused before anything is staged or sent. On top of that, [CloudRequestPreflight.relightTaskIssueFor]
 * requires a subject-local masked task for a relight at all.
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

    private val preflight = CloudRequestPreflight(providers)
    private val maskLoader = CloudFixedMaskLoader(assets)
    private val blender = CloudLayerBlender(assets)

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
        preflight.aspectIssueFor(
            mode = CloudEditMode.PAINTED_MASK,
            subjectMask = command.subjectMask,
            sourceAspect = command.sourceAspect
        )?.let { return@withContext CloudRelightOutcome.InvalidInput(it) }
        // The same live-configuration and capability gate as the main edit; the relight task check is
        // the extra gate that a whole-image-only model cannot pass.
        val confirmed = command.modelTarget ?: providers.selectedModelTarget()
        val liveTarget = when (val checked = preflight.checkTarget(confirmed)) {
            is CloudTargetCheck.Rejected ->
                return@withContext CloudRelightOutcome.InvalidInput(checked.issue)
            is CloudTargetCheck.Ok -> checked.target
        }
        CloudModelPreflight.relightIssueFor(liveTarget?.capability)?.let {
            return@withContext CloudRelightOutcome.InvalidInput(it)
        }
        preflight.issueFor(
            capability = liveTarget?.capability,
            mode = CloudEditMode.PAINTED_MASK,
            frameWidth = command.source.width,
            frameHeight = command.source.height
        )?.let { return@withContext CloudRelightOutcome.InvalidInput(it) }
        val provider = providers.createProviderFor(liveTarget?.profileId).getOrElse { error ->
            Timber.i("Relight unavailable: %s", error.javaClass.simpleName)
            return@withContext CloudRelightOutcome.ProviderUnavailable
        }
        if (provider.capabilities.maskMode == CloudMaskMode.NONE) {
            return@withContext CloudRelightOutcome.InvalidInput(CloudEditInputIssue.MASK_NOT_SUPPORTED)
        }
        val width = command.source.width
        val height = command.source.height
        val inverse = preflight.maskInverseFor(
            geometry = command.geometry,
            subjectMask = command.subjectMask,
            sourceAspect = command.sourceAspect
        ) ?: return@withContext CloudRelightOutcome.InvalidInput(
            CloudEditInputIssue.MASK_SOURCE_MISMATCH
        )
        val coverage = maskLoader.coverage(
            maskRef = command.fixedMaskRef,
            geometry = command.geometry,
            width = width,
            height = height,
            sourceAspect = command.sourceAspect
        ) ?: return@withContext CloudRelightOutcome.Failed(
            CloudEditError.Invalid(CloudEditIssue.GENERIC, "the fixed mask cannot be mapped")
        )
        val candidate = candidateFrame(command, coverage, width, height)
            ?: return@withContext CloudRelightOutcome.Failed(
                CloudEditError.Invalid(CloudEditIssue.GENERIC, "the background candidate is unavailable")
            )
        val request = stage(command, liveTarget, candidate, inverse)
            ?: return@withContext CloudRelightOutcome.Failed(
                CloudEditError.Invalid(CloudEditIssue.GENERIC, "relight staging failed")
            )
        val stagedIssue = preflight.stagedIssueFor(
            capability = liveTarget?.capability,
            mode = CloudEditMode.PAINTED_MASK,
            upload = request.image
        )
        if (stagedIssue != null) {
            request.releaseUploads()
            return@withContext CloudRelightOutcome.InvalidInput(stagedIssue)
        }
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
                    base = candidate,
                    coverage = coverage,
                    kind = provider.kind,
                    imageBytes = result.imageBytes
                )
            }
        }
    }

    /**
     * Composes the frame the user is about to accept: the Post-Pass A frame with the background
     * candidate and any existing subject layer blended through the fixed mask.
     *
     * @return Packed `ARGB_8888` pixels, or `null` when a role asset cannot be loaded for [geometry].
     */
    private fun candidateFrame(
        command: CloudRelightCommand,
        coverage: FloatArray,
        width: Int,
        height: Int
    ): IntArray? {
        val background = prepareRole(command.backgroundLayer, command, width, height) ?: return null
        val subject = command.subjectLayer?.let { layer ->
            prepareRole(layer, command, width, height) ?: return null
        }
        val fused = CloudLayerSetCompositor.compose(subject, background, coverage, width, height)
            ?: return null
        val frame = IntArray(width * height)
        command.source.getPixels(frame, 0, width, 0, 0, width, height)
        blender.blendPrepared(frame, width, height, fused)
        return frame
    }

    private fun prepareRole(
        layer: CloudEditLayerRef,
        command: CloudRelightCommand,
        width: Int,
        height: Int
    ): CloudLayerPixels? =
        when (val loaded = blender.prepareImage(layer, command.geometry, width, height)) {
            is CloudLayerLoad.Ready -> loaded.pixels
            is CloudLayerLoad.NotApplied -> {
                Timber.w("Relight candidate skipped a role layer: %s", loaded.status)
                null
            }
        }

    private fun stage(
        command: CloudRelightCommand,
        target: CloudModelTarget?,
        candidate: IntArray,
        inverse: Mat3
    ): CloudEditRequest? {
        val image = try {
            uploads.createUpload(compositeBitmap(command, candidate))
        } catch (error: CloudSanitizationException) {
            Timber.e(error, "Relight upload sanitization failed")
            return null
        }
        var mask: CloudUploadHandle? = null
        try {
            val painted = CloudMaskPngEncoder.createSubjectPaintedBitmap(
                command.subjectMask,
                image.width,
                image.height,
                inverse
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

    /** Encodes the candidate composite once so the sanitizer receives exactly those pixels. */
    private fun compositeBitmap(command: CloudRelightCommand, pixels: IntArray): Bitmap {
        val width = command.source.width
        val height = command.source.height
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
            bitmap
        } catch (error: Throwable) {
            bitmap.recycle()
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
            if (!aspectsMatch(command.source, decoded)) {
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
                    // The relight layer is frame-space subject pixels: it carries no provider blend
                    // mask, and its fixed-mask binding lives in its own field.
                    maskRelPath = null,
                    sha256 = asset.sha256,
                    opacity = DEFAULT_OPACITY,
                    featherPx = 0.0f,
                    geometryDigest = CloudGeometryDigest.digest(command.geometry),
                    providerTag = providerTag(kind),
                    role = LayerRole.SUBJECT,
                    fixedMaskRef = command.fixedMaskRef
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
    private fun aspectsMatch(source: Bitmap, result: Bitmap): Boolean {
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
