package cn.devcxl.photosync.editor.settings

/**
 * Runtime policy of the ORT session owner, re-read before every inference.
 *
 * The settings page may change any of these while the process is alive; reading them per call is what
 * lets a thread-count or idle-policy change apply to the next AI action without restarting the app.
 *
 * @property tier Effective memory tier; [DeviceMemoryTier.LOW] always releases after inference.
 * @property intraOpThreads ORT/XNNPACK intra-op thread count, clamped to
 *   [MIN_INTRA_OP_THREADS]..[MAX_INTRA_OP_THREADS].
 * @property idleTimeoutMs Idle lifetime of a warm session, or `null` to release right after inference.
 */
data class OrtSessionRuntimeConfig(
    val tier: DeviceMemoryTier = DeviceMemoryTier.STANDARD,
    val intraOpThreads: Int = DEFAULT_INTRA_OP_THREADS,
    val idleTimeoutMs: Long? = STANDARD_IDLE_TIMEOUT_MS
) {

    /** True when the session must be closed as soon as `OrtSessionManager.withSession` returns. */
    val releasesImmediately: Boolean
        get() = tier == DeviceMemoryTier.LOW || idleTimeoutMs == null

    companion object {

        const val MIN_INTRA_OP_THREADS = 1
        const val MAX_INTRA_OP_THREADS = 4

        /** Default thread count that keeps one inference from starving the UI thread. */
        const val DEFAULT_INTRA_OP_THREADS = 2

        /** Idle lifetime of a warm session on [DeviceMemoryTier.STANDARD] devices. */
        const val STANDARD_IDLE_TIMEOUT_MS: Long = 30_000L
    }
}
