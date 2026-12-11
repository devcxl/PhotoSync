package cn.devcxl.photosync.editor.cloud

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
import cn.devcxl.photosync.editor.domain.GeometryOps
import cn.devcxl.photosync.editor.domain.LayerRole
import cn.devcxl.photosync.editor.vision.SubjectMask

/**
 * One user-initiated Ark layer decomposition.
 *
 * The command is the same Post-Pass A frame an ordinary edit would send, plus the **fixed subject
 * mask** that binds the returned roles. A split without that mask is refused: the mask is what keeps
 * the final pixels local.
 */
class ArkSplitCommand(
    val prompt: String,
    val geometry: GeometryOps,
    val source: Bitmap,
    val subjectMask: SubjectMask,
    val sourceAspect: Float,
    val fixedMaskRef: String,
    val modelTarget: CloudModelTarget? = null
)

/** Why a split was refused before any photo left the device. */
enum class ArkSplitInputIssue {

    /** The frame was missing or already recycled. */
    MISSING_SOURCE,

    /** The graph has no fixed subject mask, so no role could be protected. */
    MISSING_FIXED_MASK,

    /** The fixed mask belongs to another framing. */
    FIXED_MASK_MISMATCH,

    /** The selected model never declared any capability. */
    CAPABILITY_UNKNOWN,

    /** The selected model does not declare [CloudModelTask.LAYER_DECOMPOSITION]. */
    SPLIT_NOT_DECLARED,

    /** The selected profile is not an Ark profile. */
    PROVIDER_NOT_ARK,

    /** The approved profile or model changed before the request was sent. */
    PROVIDER_CONFIG_CHANGED
}

/** Result of [ArkSplitExecutor.execute]. */
sealed interface ArkSplitOutcome {

    /**
     * Both role layers were persisted.
     *
     * @property subject Layer carrying [LayerRole.SUBJECT].
     * @property background Layer carrying [LayerRole.BACKGROUND].
     * @property decisions Enumerable fate of every native layer.
     */
    class Applied(
        val subject: CloudEditLayerRef,
        val background: CloudEditLayerRef,
        val decisions: List<ArkSplitLayerDecision>
    ) : ArkSplitOutcome {

        val mergedBackgroundLayers: Int
            get() = decisions.count { it.use == ArkSplitUse.BACKGROUND_MERGE }

        val droppedLayers: Int
            get() = decisions.count { it.use == ArkSplitUse.DROPPED }
    }

    /** The provider failed. Nothing is retried and no other endpoint is contacted. */
    class Failed(val error: CloudEditError) : ArkSplitOutcome

    /** The one-time disclosure has not been accepted yet. */
    data object ConsentRequired : ArkSplitOutcome

    /** Cloud is off, no profile is selected or the credential is unreadable. */
    data object ProviderUnavailable : ArkSplitOutcome

    /** The request never left the device. */
    class InvalidInput(val issue: ArkSplitInputIssue) : ArkSplitOutcome
}

/** Runs one Ark layer decomposition and persists the two role layers. */
fun interface ArkSplitExecutor {

    /**
     * @param onStage Provider lifecycle callback; may be invoked from a provider worker thread.
     * @throws kotlinx.coroutines.CancellationException when the caller cancels; staged files are
     *   deleted before it propagates.
     */
    suspend fun execute(
        command: ArkSplitCommand,
        onStage: (CloudJobStage) -> Unit
    ): ArkSplitOutcome
}

/**
 * End-to-end Ark layer decomposition: capability gate, fixed-mask gate, sanitized upload, native
 * layer decode under budget, role mapping, local composition and content-addressed persistence.
 *
 * ## Guarantees
 * - nothing is sent unless the selected **model itself** declares [CloudModelTask.LAYER_DECOMPOSITION]
 *   and the graph carries a readable fixed subject mask;
 * - the upload is the same EXIF-free JPEG an ordinary edit would send, and it is deleted on success,
 *   failure and cancellation alike;
 * - the response is decoded under hard pixel limits and mapped to exactly two roles;
 * - both layers are bound to the generation-time fixed mask and geometry digest, so the renderer
 *   re-pastes them through the local mask — the provider's regenerated base never becomes the final
 *   subject pixels;
 * - a failure returns [ArkSplitOutcome.Failed]; it never re-sends, never switches endpoints and
 *   never falls back to a whole-image edit on its own.
 */
class ArkSplitEditService internal constructor(
    private val photoId: Long,
    private val providers: CloudProviderSource,
    private val splitProviders: ArkSplitProviderSource,
    private val consent: CloudConsentStore,
    private val uploads: CloudUploadSanitizer,
    private val assets: AiAssetStore,
    private val codec: CloudLayerCodec = CloudLayerCodec()
) : ArkSplitExecutor {

    /** Creates a service backed by the app cache and `filesDir/edits`. */
    constructor(
        context: Context,
        photoId: Long,
        providers: CloudProviderSource,
        splitProviders: ArkSplitProviderSource
    ) : this(
        photoId = photoId,
        providers = providers,
        splitProviders = splitProviders,
        consent = CloudConsentStore(context),
        uploads = CloudUploadSanitizer(context),
        assets = AiAssetStore(context.filesDir)
    )

    /**
     * Re-resolves the approved model against the live configuration, so a split can never be sent to
     * a profile that was deleted, re-pointed or switched to another provider family.
     *
     * The re-resolution itself is [CloudRequestPreflight.checkTarget], shared with the ordinary edit
     * and the extra relight, so the three send paths cannot drift apart on what "the approved target
     * still holds" means.
     */
    private val preflight = CloudRequestPreflight(providers)

    override suspend fun execute(
        command: ArkSplitCommand,
        onStage: (CloudJobStage) -> Unit
    ): ArkSplitOutcome = withContext(Dispatchers.IO) {
        if (!providers.isCloudEnabled()) return@withContext ArkSplitOutcome.ProviderUnavailable
        if (!consent.isAccepted()) return@withContext ArkSplitOutcome.ConsentRequired
        validate(command)?.let { return@withContext ArkSplitOutcome.InvalidInput(it) }
        val requested = command.modelTarget ?: providers.selectedModelTarget()
            ?: return@withContext ArkSplitOutcome.InvalidInput(
                ArkSplitInputIssue.CAPABILITY_UNKNOWN
            )
        val target = when (val checked = preflight.checkTarget(requested)) {
            is CloudTargetCheck.Rejected ->
                return@withContext ArkSplitOutcome.InvalidInput(checked.issue.toSplitIssue())
            // `requested` is non-null, so the shared gate resolves a live entry here; a null target
            // would mean nothing was approved, which the split cannot run without.
            is CloudTargetCheck.Ok -> checked.target
                ?: return@withContext ArkSplitOutcome.InvalidInput(
                    ArkSplitInputIssue.CAPABILITY_UNKNOWN
                )
        }
        val capability = target.capability
            ?: return@withContext ArkSplitOutcome.InvalidInput(
                ArkSplitInputIssue.CAPABILITY_UNKNOWN
            )
        if (!capability.supports(CloudModelTask.LAYER_DECOMPOSITION)) {
            return@withContext ArkSplitOutcome.InvalidInput(ArkSplitInputIssue.SPLIT_NOT_DECLARED)
        }
        if (target.kind != CloudProviderKind.ARK) {
            return@withContext ArkSplitOutcome.InvalidInput(ArkSplitInputIssue.PROVIDER_NOT_ARK)
        }
        val provider = splitProviders.create(target.profileId).getOrElse { error ->
            Timber.i("Ark split unavailable: %s", error.javaClass.simpleName)
            return@withContext ArkSplitOutcome.ProviderUnavailable
        }
        val upload = try {
            uploads.createUpload(command.source)
        } catch (error: CloudSanitizationException) {
            Timber.e(error, "Ark split upload sanitization failed")
            return@withContext ArkSplitOutcome.Failed(
                CloudEditError.Invalid(CloudEditIssue.GENERIC)
            )
        }
        try {
            val result = provider.split(
                ArkSplitRequest(
                    image = upload,
                    prompt = command.prompt,
                    model = target.modelName.takeIf { it.isNotBlank() },
                    // Only a declared cap is forwarded; a model that merely supports decomposition
                    // must not assert a version-specific option it was never configured for.
                    declaredMaxImages = target.capability?.maxLayerImages
                ),
                onStage
            )
            when (result) {
                is ArkSplitResult.Failure -> ArkSplitOutcome.Failed(result.error)
                is ArkSplitResult.Success -> {
                    currentCoroutineContext().ensureActive()
                    commit(command, upload, result.parse)
                }
            }
        } finally {
            // Providers close their upload too; repeating is idempotent and keeps this service safe
            // against a provider that violates that contract.
            upload.close()
        }
    }

    private fun validate(command: ArkSplitCommand): ArkSplitInputIssue? {
        if (command.source.isRecycled || command.source.width <= 0 || command.source.height <= 0) {
            return ArkSplitInputIssue.MISSING_SOURCE
        }
        if (command.subjectMask.width <= 0 || command.subjectMask.height <= 0) {
            return ArkSplitInputIssue.MISSING_FIXED_MASK
        }
        if (!CloudBlendMask.isCompatibleSourceAspect(
                command.subjectMask.width,
                command.subjectMask.height,
                command.sourceAspect
            )
        ) {
            return ArkSplitInputIssue.FIXED_MASK_MISMATCH
        }
        if (command.fixedMaskRef.isBlank()) return ArkSplitInputIssue.MISSING_FIXED_MASK
        return null
    }

    /**
     * Projects a shared pre-flight rejection onto the split's own UI issue.
     *
     * [CloudRequestPreflight.checkTarget] only rejects with `PROVIDER_CONFIG_CHANGED` today. The
     * projection still enumerates the near neighbours instead of relying on a cast: if the shared
     * gate ever reports an undeclared capability, the split must say so; any other rejection is
     * about the approved target no longer holding, so the user is asked to re-pick the model rather
     * than have the refusal dropped.
     */
    private fun CloudEditInputIssue.toSplitIssue(): ArkSplitInputIssue = when (this) {
        CloudEditInputIssue.UNKNOWN_MODEL_CAPABILITY -> ArkSplitInputIssue.CAPABILITY_UNKNOWN
        else -> ArkSplitInputIssue.PROVIDER_CONFIG_CHANGED
    }

    private fun commit(
        command: ArkSplitCommand,
        upload: SanitizedUploadHandle,
        parse: ArkSplitParse.Ok
    ): ArkSplitOutcome {
        val frameWidth = upload.width
        val frameHeight = upload.height
        val decoded = when (
            val result = ArkSplitDecoder(
                frameLongEdgePx = maxOf(frameWidth, frameHeight),
                framePixels = frameWidth.toLong() * frameHeight
            ).decode(parse)
        ) {
            is ArkSplitDecode.Failed -> return ArkSplitOutcome.Failed(
                CloudEditError.MalformedResponse(result.defect.name)
            )
            is ArkSplitDecode.Ok -> result
        }
        try {
            if (!frameAspectMatches(decoded, frameWidth, frameHeight)) {
                // A base of another aspect would be stretched by the composer and would make the
                // bounds mapping lie; it is an unexpected output, not a usable split.
                Timber.w("Ark split rejected: base aspect does not match the uploaded frame")
                return ArkSplitOutcome.Failed(
                    CloudEditError.MalformedResponse(ArkSplitDefect.UNEXPECTED_LAYER_SIZE.name)
                )
            }
            val inverse = GeometryMath.buildPassAInverseMatrix(
                command.geometry,
                command.sourceAspect
            )
            val coverage = CloudBlendMask.subjectCoverage(
                command.subjectMask,
                frameWidth,
                frameHeight,
                inverse
            )
            val plan = ArkSplitRoleMapper.plan(decoded) { u, v ->
                coverage[indexOf(u, v, frameWidth, frameHeight)]
            } ?: return ArkSplitOutcome.Failed(
                CloudEditError.MalformedResponse(ArkSplitDefect.NO_SUBJECT_LAYER.name)
            )
            val composed = ArkSplitComposer.compose(plan, frameWidth, frameHeight)
                ?: return ArkSplitOutcome.Failed(CloudEditError.Unknown(null))
            return try {
                persist(command, composed, plan.decisions)
            } finally {
                composed.subject.recycle()
                composed.background.recycle()
            }
        } finally {
            recycle(decoded)
        }
    }

    private fun persist(
        command: ArkSplitCommand,
        composed: ArkSplitComposed,
        decisions: List<ArkSplitLayerDecision>
    ): ArkSplitOutcome {
        val subjectPng = codec.encodePng(composed.subject)
            ?: return ArkSplitOutcome.Failed(CloudEditError.Unknown(null))
        val backgroundPng = codec.encodePng(composed.background)
            ?: return ArkSplitOutcome.Failed(CloudEditError.Unknown(null))
        val subjectAsset = assets.write(photoId, AiAssetKind.CLOUD_LAYER, subjectPng)
            ?: return ArkSplitOutcome.Failed(CloudEditError.Unknown(null))
        val backgroundAsset = assets.write(photoId, AiAssetKind.CLOUD_LAYER, backgroundPng)
            ?: return ArkSplitOutcome.Failed(CloudEditError.Unknown(null))
        val digest = CloudGeometryDigest.digest(command.geometry)
        val subject = CloudEditLayerRef(
            imageRelPath = subjectAsset.relativePath,
            sha256 = subjectAsset.sha256,
            opacity = DEFAULT_OPACITY,
            featherPx = 0.0f,
            geometryDigest = digest,
            providerTag = PROVIDER_TAG,
            role = LayerRole.SUBJECT,
            fixedMaskRef = command.fixedMaskRef
        )
        val background = CloudEditLayerRef(
            imageRelPath = backgroundAsset.relativePath,
            sha256 = backgroundAsset.sha256,
            opacity = DEFAULT_OPACITY,
            featherPx = 0.0f,
            geometryDigest = digest,
            providerTag = PROVIDER_TAG,
            role = LayerRole.BACKGROUND,
            fixedMaskRef = command.fixedMaskRef
        )
        return ArkSplitOutcome.Applied(subject, background, decisions)
    }

    /** The base must keep the uploaded frame's aspect; a stretched base would make bounds lie. */
    private fun frameAspectMatches(
        decoded: ArkSplitDecode.Ok,
        frameWidth: Int,
        frameHeight: Int
    ): Boolean {
        val baseAspect = decoded.base.sourceWidth.toFloat() / decoded.base.sourceHeight
        val frameAspect = frameWidth.toFloat() / frameHeight
        return relativeAspectDrift(baseAspect, frameAspect) <= ASPECT_DRIFT_TOLERANCE
    }

    private fun indexOf(u: Float, v: Float, width: Int, height: Int): Int {
        val column = (u.coerceIn(0.0f, 1.0f) * (width - 1)).toInt().coerceIn(0, width - 1)
        val row = (v.coerceIn(0.0f, 1.0f) * (height - 1)).toInt().coerceIn(0, height - 1)
        return row * width + column
    }

    private fun recycle(decoded: ArkSplitDecode.Ok) {
        if (!decoded.base.bitmap.isRecycled) decoded.base.bitmap.recycle()
        decoded.layers.forEach { layer ->
            if (!layer.bitmap.isRecycled) layer.bitmap.recycle()
        }
    }

    private companion object {
        /** Distinguishes native decomposition layers from ordinary single-image edits. */
        const val PROVIDER_TAG = "ark-split"
    }
}
