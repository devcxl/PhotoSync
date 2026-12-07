package cn.devcxl.photosync.editor.cloud

/**
 * A task the editor may ask a cloud model to perform.
 *
 * Tasks are the only routing key: candidates are never filtered by brand or model name, because
 * hosted model names retire faster than the app ships.
 */
enum class CloudModelTask {

    /** Natural-language edit over the whole Post-Pass A frame. */
    WHOLE_IMAGE_EDIT,

    /** Edit restricted to a painted region. */
    PAINTED_MASK_EDIT,

    /** Replace everything outside the local subject mask. */
    BACKGROUND_REPLACE,

    /**
     * Ask the endpoint to decompose one image into a base frame plus stacked layers.
     *
     * This is a routing gate, not a user-visible object list: the result is mapped back onto the
     * fixed subject/background roles. A model must declare it explicitly; it is never derived from
     * the provider brand.
     */
    LAYER_DECOMPOSITION
}

/** Maps the editor's request shape onto the capability task it needs. */
fun CloudEditMode.modelTask(): CloudModelTask = when (this) {
    CloudEditMode.WHOLE_IMAGE -> CloudModelTask.WHOLE_IMAGE_EDIT
    CloudEditMode.PAINTED_MASK -> CloudModelTask.PAINTED_MASK_EDIT
    CloudEditMode.SUBJECT_BACKGROUND -> CloudModelTask.BACKGROUND_REPLACE
}

/**
 * Capabilities one model declares independently of its provider brand.
 *
 * A model is only ever *described* here; the endpoint still enforces its own limits. `null` bounds
 * mean "not declared", never "unlimited": the provider timeout/size guards keep applying.
 *
 * @property tasks Tasks this model may be asked to perform.
 * @property maskMode Mask semantics the model honours.
 * @property maxLongEdgePx Declared input long-edge ceiling in pixels.
 * @property maxUploadBytes Declared input byte ceiling.
 * @property inputFormats Accepted input MIME types.
 * @property outputFormats MIME types the model can return.
 * @property supportsTransparentOutput True when the result may keep an alpha channel.
 * @property safetyRequirement Free-form provider moderation/retention requirement.
 * @property workflowRequirement Free-form workflow precondition (ComfyUI and similar).
 */
data class CloudModelCapability(
    val tasks: Set<CloudModelTask>,
    val maskMode: CloudMaskMode,
    val maxLongEdgePx: Int? = null,
    val maxUploadBytes: Long? = null,
    val inputFormats: Set<String> = DEFAULT_MODEL_FORMATS,
    val outputFormats: Set<String> = DEFAULT_MODEL_FORMATS,
    val supportsTransparentOutput: Boolean = false,
    val safetyRequirement: String = "",
    val workflowRequirement: String = "",
    /**
     * Layer cap the user declared for this model's native decomposition, or `null` to omit it.
     *
     * The `layer_decomposition_options.max_images` option exists only for the provider version
     * documented in §5.5 of the guide. Declaring nothing keeps the request free of version-specific
     * limits, which is the safe default for upgraded or self-hosted endpoints.
     */
    val maxLayerImages: Int? = null
) {

    /** True when this model may be asked to perform [task]. */
    fun supports(task: CloudModelTask): Boolean = task in tasks
}

/** Image MIME types the editor can produce and decode. */
val DEFAULT_MODEL_FORMATS: Set<String> = setOf("image/jpeg", "image/png")

/**
 * One model entry under a provider profile.
 *
 * @property modelId Stable id inside the profile; never sent to the provider.
 * @property displayName Name shown in the settings page and the editor picker.
 * @property modelName Provider-side model identifier; blank for workflow-only providers.
 * @property capability Declared capability, or `null` while the user has not declared one. A model
 *   without a declaration may be stored and shown, but is never used for a task.
 */
data class CloudModel(
    val modelId: String,
    val displayName: String,
    val modelName: String,
    val capability: CloudModelCapability? = null
) {

    /** True once the user (or the legacy mapping) declared what this model can do. */
    val capabilityKnown: Boolean
        get() = capability != null
}

/**
 * One resolved profile + model pair, ready to be shown in a confirmation sheet or used in a request.
 *
 * @property profileId Owning provider profile, which also owns the endpoint and the credential.
 * @property profileName Provider display name, shown next to the endpoint.
 * @property kind Provider family.
 * @property baseUrl Endpoint root that would receive the photo.
 * @property model The selected model entry.
 */
data class CloudModelTarget(
    val profileId: String,
    val profileName: String,
    val kind: CloudProviderKind,
    val baseUrl: String,
    val model: CloudModel
) {

    val modelId: String
        get() = model.modelId

    val modelName: String
        get() = model.modelName

    val displayName: String
        get() = model.displayName

    val capability: CloudModelCapability?
        get() = model.capability

    val capabilityKnown: Boolean
        get() = model.capabilityKnown
}

/**
 * A cross-provider model pick that only lasts for the current editor session.
 *
 * Deliberately not persisted: restarting the app must fall back to the stored default instead of
 * silently keeping an experiment.
 */
data class CloudModelSessionSelection(
    val profileId: String,
    val modelId: String
)

/**
 * Read-side logic of the provider -> models -> capabilities hierarchy.
 *
 * Kept as pure functions over already-loaded profiles so the settings page, the editor and the
 * service share one definition of "which model may run this task" without touching storage.
 */
object CloudModelCatalog {

    /** Id of the model synthesized for a profile saved before models existed. */
    const val LEGACY_MODEL_ID = "legacy-default-model"

    /**
     * Models of [profile], synthesizing the legacy single-model entry when nothing was stored.
     *
     * The synthesized entry is derived from the provider kind, so an old profile keeps the exact
     * behaviour it had before models existed instead of silently becoming unusable.
     */
    fun modelsOf(profile: CloudProviderProfile): List<CloudModel> {
        if (profile.models.isNotEmpty()) return profile.models
        val modelName = profile.model
        if (modelName.isBlank() && profile.kind != CloudProviderKind.COMFY_UI) return emptyList()
        return listOf(
            CloudModel(
                modelId = LEGACY_MODEL_ID,
                displayName = modelName.ifBlank { profile.displayName },
                modelName = modelName,
                capability = legacyCapability(profile)
            )
        )
    }

    /** The default model of [profile]: the stored active model, else the first entry. */
    fun defaultModel(profile: CloudProviderProfile): CloudModel? {
        val models = modelsOf(profile)
        return models.firstOrNull { it.modelId == profile.activeModelId } ?: models.firstOrNull()
    }

    /** Resolves one model of [profile] by id. */
    fun target(profile: CloudProviderProfile, modelId: String): CloudModelTarget? {
        val model = modelsOf(profile).firstOrNull { it.modelId == modelId } ?: return null
        return targetOf(profile, model)
    }

    /**
     * Targets that may automatically take [task], preferred profile first.
     *
     * Models without a declared capability never appear here: "looks like it supports it" is not a
     * candidate.
     */
    fun candidates(
        profiles: List<CloudProviderProfile>,
        task: CloudModelTask,
        preferredProfileId: String?
    ): List<CloudModelTarget> = ordered(profiles, preferredProfileId)
        .flatMap { profile ->
            modelsOf(profile)
                .filter { model -> model.capability?.supports(task) == true }
                .map { model -> targetOf(profile, model) }
        }

    /** Every stored model, preferred profile first; unknown capabilities included. */
    fun allTargets(
        profiles: List<CloudProviderProfile>,
        preferredProfileId: String?
    ): List<CloudModelTarget> = ordered(profiles, preferredProfileId).flatMap { profile ->
        modelsOf(profile).map { model -> targetOf(profile, model) }
    }

    /**
     * The model the next request would use.
     *
     * A [session] pick wins while it still resolves, so a manual cross-provider choice applies to
     * this run only. Otherwise the preferred profile's default model is used.
     */
    fun resolve(
        profiles: List<CloudProviderProfile>,
        preferredProfileId: String?,
        session: CloudModelSessionSelection?
    ): CloudModelTarget? {
        if (session != null) {
            profiles.firstOrNull { it.profileId == session.profileId }
                ?.let { profile -> target(profile, session.modelId) }
                ?.let { return it }
        }
        val preferred = profiles.firstOrNull { it.profileId == preferredProfileId }
            ?: profiles.firstOrNull()
        return preferred?.let(::defaultModel)?.let { targetOf(preferred, it) }
    }

    private fun ordered(
        profiles: List<CloudProviderProfile>,
        preferredProfileId: String?
    ): List<CloudProviderProfile> = profiles.sortedBy { profile ->
        if (profile.profileId == preferredProfileId) 0 else 1
    }

    private fun targetOf(profile: CloudProviderProfile, model: CloudModel) = CloudModelTarget(
        profileId = profile.profileId,
        profileName = profile.displayName,
        kind = profile.kind,
        baseUrl = profile.baseUrl,
        model = model
    )

    /**
     * Capability of a profile saved before models existed.
     *
     * Only what the provider **protocol** proves is claimed: an OpenAI-compatible edit request
     * carries a real `mask` part, so masked tasks are provable; the Gemini Interactions protocol has
     * no mask channel, so a legacy Gemini profile may only run the whole-image task (claiming masked
     * tasks there would silently rewrite the whole frame); ComfyUI proves mask support only through
     * the configured mask node. A legacy entry therefore never becomes "the whole brand".
     */
    private fun legacyCapability(profile: CloudProviderProfile): CloudModelCapability {
        val maskTasks = setOf(
            CloudModelTask.PAINTED_MASK_EDIT,
            CloudModelTask.BACKGROUND_REPLACE
        )
        val wholeImageOnly = setOf(CloudModelTask.WHOLE_IMAGE_EDIT)
        return when (profile.kind) {
            CloudProviderKind.OPENAI_COMPATIBLE -> CloudModelCapability(
                tasks = wholeImageOnly + maskTasks,
                maskMode = CloudMaskMode.HARD
            )
            CloudProviderKind.GEMINI -> CloudModelCapability(
                tasks = wholeImageOnly,
                maskMode = CloudMaskMode.SOFT
            )
            CloudProviderKind.COMFY_UI -> CloudModelCapability(
                tasks = if (profile.maskNodeId.isNotBlank()) {
                    wholeImageOnly + maskTasks
                } else {
                    wholeImageOnly
                },
                maskMode = if (profile.maskNodeId.isNotBlank()) {
                    CloudMaskMode.HARD
                } else {
                    CloudMaskMode.NONE
                }
            )
            CloudProviderKind.ARK -> CloudModelCapability(
                // Ark has no mask field, but its prompt carries a normalized bbox, so masked tasks
                // are provable semantics on top of a SOFT contract.
                tasks = wholeImageOnly + maskTasks,
                maskMode = CloudMaskMode.SOFT
            )
        }
    }
}
