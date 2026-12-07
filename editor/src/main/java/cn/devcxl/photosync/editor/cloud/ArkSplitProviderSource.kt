package cn.devcxl.photosync.editor.cloud

/** Builds the Ark decomposition transport of one profile. */
fun interface ArkSplitProviderSource {

    /**
     * @param profileId Profile to build, or `null` for the selected one.
     * @return failure while cloud is disabled, the profile is missing/not Ark, or has no model.
     */
    fun create(profileId: String?): Result<ArkSplitProvider>
}

/** Adapts the persisted BYOK store to [ArkSplitProviderSource]. */
class ConfigStoreArkSplitProviderSource(
    private val store: CloudProviderConfigStore
) : ArkSplitProviderSource {

    override fun create(profileId: String?): Result<ArkSplitProvider> =
        store.createSplitProvider(profileId)
}
