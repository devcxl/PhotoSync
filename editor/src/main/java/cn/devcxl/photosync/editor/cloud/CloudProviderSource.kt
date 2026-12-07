package cn.devcxl.photosync.editor.cloud

/**
 * The editor's view of the BYOK provider catalogue.
 *
 * [CloudEditService] and [cn.devcxl.photosync.editor.ui.EditorCloudController] depend on this small
 * contract instead of the concrete [CloudProviderConfigStore], so both the HTTP adapters and the
 * Keystore-backed store stay replaceable and the controller is unit-testable without Android
 * preferences or a network stack.
 *
 * The model-selection methods are defaulted so a source that models nothing (older fakes, tests)
 * keeps the pre-model behaviour instead of silently losing its only profile.
 */
interface CloudProviderSource {

    /** True only while the global P4 switch is on. */
    fun isCloudEnabled(): Boolean

    /**
     * True when the user opted into experimental layered editing.
     *
     * Closed by default, and independent of [isCloudEnabled]: an enabled BYOK endpoint only unlocks
     * whole-image and painted edits. The subject/background targets, the native split entry and the
     * relight entry must not appear, and must not be reachable, while this is `false`. Already
     * persisted role layers keep rendering, reopening and exporting regardless.
     */
    fun isLayeredEditingEnabled(): Boolean = false

    /** The profile the editor should use, or `null` before the user picks one. */
    fun activeProfile(): CloudProviderProfile?

    /**
     * Creates the provider for the active profile.
     *
     * @return failure when cloud is disabled, no profile is selected, or its credential cannot be
     *   read. The editor treats every failure as "entry unavailable" and never retries by itself.
     */
    fun createProvider(): Result<CloudEditProvider>

    /**
     * The model the next request would use, including a live cross-provider session pick.
     *
     * `null` means this source has no model catalogue; callers then fall back to the pre-model
     * behaviour of [createProvider].
     */
    fun selectedModelTarget(): CloudModelTarget? = null

    /** Every stored model, so a manual pick can cross provider boundaries. */
    fun allModelTargets(): List<CloudModelTarget> = emptyList()

    /**
     * Models that may run [task] by their own declaration and a same-provider preference.
     *
     * The picker uses this to mark recommendations; it never replaces the explicit per-model
     * usability check, because candidates say nothing about the current frame size.
     */
    fun modelCandidates(task: CloudModelTask): List<CloudModelTarget> = emptyList()

    /** Records a manual pick for this session only. The default does nothing. */
    fun selectModelForSession(profileId: String, modelId: String) = Unit

    /**
     * Creates the provider of [profileId] (or the active profile when `null`).
     *
     * Needed for a cross-provider session pick, which must not change the stored active profile.
     */
    fun createProviderFor(profileId: String?): Result<CloudEditProvider> = createProvider()

    /**
     * Reads one profile by id, so a request can re-check the configuration the user approved.
     *
     * The default only resolves the active profile; sources without a catalogue therefore keep the
     * pre-model behaviour instead of reporting a false "configuration changed".
     */
    fun profile(profileId: String): CloudProviderProfile? =
        activeProfile()?.takeIf { it.profileId == profileId }

    /** Drops the session-only model pick, returning to the stored default. */
    fun clearSessionModelSelection() = Unit
}

/** Adapts the persisted BYOK store to the editor-side [CloudProviderSource]. */
class ConfigStoreCloudProviderSource(
    private val store: CloudProviderConfigStore
) : CloudProviderSource {

    override fun isCloudEnabled(): Boolean = store.isCloudEnabled()

    override fun isLayeredEditingEnabled(): Boolean = store.isLayeredEditingEnabled()

    override fun activeProfile(): CloudProviderProfile? = store.activeProfile()

    override fun createProvider(): Result<CloudEditProvider> = store.createProvider()

    override fun selectedModelTarget(): CloudModelTarget? = store.selectedModelTarget()

    override fun allModelTargets(): List<CloudModelTarget> = store.allModelTargets()

    override fun modelCandidates(task: CloudModelTask): List<CloudModelTarget> =
        store.modelCandidates(task)

    override fun selectModelForSession(profileId: String, modelId: String) =
        store.selectModelForSession(profileId, modelId)

    override fun createProviderFor(profileId: String?): Result<CloudEditProvider> =
        store.createProvider(profileId)

    override fun profile(profileId: String): CloudProviderProfile? = store.findProfile(profileId)

    override fun clearSessionModelSelection() = store.clearSessionModelSelection()
}
