package cn.devcxl.photosync.editor.cloud

/**
 * Readiness check before enabling a cloud-template preset as the live tether preset.
 *
 * Kept as a narrow seam so the preset panel can be tested without touching SharedPreferences,
 * Keystore or real provider construction. The production check follows the same contract as a
 * cloud edit request: the global switch must be on and the active provider must build.
 */
fun interface TetherCloudGate {

    /** True only when the global cloud switch is on and the active provider configuration builds. */
    fun isReady(): Boolean
}

/** Production gate backed by the persisted BYOK provider store. Call off the main thread. */
class ConfigStoreTetherCloudGate(
    private val store: CloudProviderConfigStore
) : TetherCloudGate {

    override fun isReady(): Boolean = store.createProvider().isSuccess
}
