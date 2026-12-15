package cn.devcxl.photosync.gphoto

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Internal, session-scoped lease for the real libgphoto2 event boundary.
 *
 * A lease is issued only by [GphotoSessionRuntime] after a successful open, carries the
 * generation allocated by [GphotoSession], and can be claimed by exactly one consumer. It is
 * intentionally internal: there is no public owner implementation, no public channel factory
 * and no public way to obtain the real event native. Tests must use a fake lease and can never
 * reach [Gphoto2EventNative] through this seam.
 *
 * [waitForEvent] must be called while [withNativeLock] is held. The block must not suspend:
 * libgphoto2 has one Camera/GPContext for the process, and holding this monitor across a
 * coroutine suspension would block a concurrent close or a new session.
 */
internal interface GphotoEventLease {
    val generation: Long

    fun isActive(): Boolean

    fun <T> withNativeLock(block: () -> T): T

    fun waitForEvent(timeoutMs: Int): String

    /** Allows exactly one consumer to own this lease; a second claim must fail. */
    fun tryClaim(): Boolean
}

/** Real lease issued by [GphotoSessionRuntime]; never construct it outside the runtime. */
internal class GphotoRuntimeEventLease private constructor(
    private val session: GphotoSession,
    private val eventNative: GphotoEventNative,
    override val generation: Long,
) : GphotoEventLease {
    private val claimed = AtomicBoolean(false)

    override fun isActive(): Boolean = session.isActiveGeneration(generation)

    override fun <T> withNativeLock(block: () -> T): T = session.withNativeLock(block)

    override fun waitForEvent(timeoutMs: Int): String {
        if (!isActive()) {
            throw GphotoEventException(
                GphotoEventChannel.SESSION_INACTIVE,
                "camera session is no longer active",
            )
        }
        return eventNative.waitForEvent(timeoutMs)
    }

    override fun tryClaim(): Boolean = claimed.compareAndSet(false, true)

    companion object {
        internal fun create(
            session: GphotoSession,
            eventNative: GphotoEventNative,
            generation: Long,
        ): GphotoRuntimeEventLease = GphotoRuntimeEventLease(session, eventNative, generation)
    }
}
