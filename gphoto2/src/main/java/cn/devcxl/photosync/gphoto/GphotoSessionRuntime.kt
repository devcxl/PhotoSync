package cn.devcxl.photosync.gphoto

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** The Android-owned USB descriptor and its lifetime. */
interface GphotoFdHandle {
    val fd: Int
    fun close()
}

/**
 * Owns the strict cleanup order: native `gp_camera_exit` must finish before the Android
 * `UsbDeviceConnection` is closed, because upstream deliberately skips libusb release/close
 * when an external sys device is set.
 */
class GphotoSessionRuntime internal constructor(
    private val session: GphotoSession,
    private val fdHandle: GphotoFdHandle,
    private val camlibDirectory: String,
    private val homeDirectory: String,
    private val eventNativeOverride: GphotoEventNative? = null,
) : GphotoFileAccess {
    private val closed = AtomicBoolean(false)
    private var eventSessionIssued = false

    fun open(): GphotoSessionInfo = session.open(fdHandle.fd, camlibDirectory, homeDirectory)

    fun describe(): GphotoSessionInfo? = session.describe()

    /** True only for the exact session generation that issued an event lease. */
    fun isActiveGeneration(generation: Long): Boolean = session.isActiveGeneration(generation)

    /** Current open native session generation, or throws when the session is closed. */
    fun currentSessionGeneration(): Long = session.generationForLease()

    override fun enumerate(refresh: Boolean): GphotoEnumeration = session.enumerate(refresh)

    override fun download(
        request: GphotoDownloadRequest,
        listener: GphotoTransferListener?,
    ): GphotoDownloadResult = session.download(request, listener)

    /** Re-enumerates real card object handles in this active session. */
    fun listObjectHandles(storageFolder: String? = null): GphotoObjectHandleListing =
        session.listObjectHandles(storageFolder)

    /** Re-enumerates only lightweight (handle, storage_id) references for this session. */
    fun listObjectHandleRefs(storageFolder: String? = null): GphotoObjectHandleRefListing =
        session.listObjectHandleRefs(storageFolder)

    /** Reads one object's full metadata by its exact (storage_id, handle). */
    fun getObjectHandleDetail(storageId: Long, handle: Long): GphotoObjectHandle =
        session.getObjectHandleDetail(storageId, handle)

    /** Streams one object by its exact handle from the active session, never by name. */
    fun downloadByHandle(
        handle: GphotoObjectHandle,
        stagingFile: File,
        listener: GphotoTransferListener? = null,
    ): GphotoDownloadResult = session.downloadByHandle(handle, stagingFile, listener)

    /** Deletes one exact object by handle after native revalidates its metadata. */
    fun deleteObjectByHandle(handle: GphotoObjectHandle): GphotoObjectDeleteResult =
        session.deleteObjectByHandle(handle)

    override fun cancelDownload() = session.cancelDownload()

    /**
     * Issues the single event session for this camera session.
     *
     * Capability is derived from the real open session info, and the policy is verified against
     * that model/storage shape before any lease or wait. Callers cannot supply or override the
     * model, mode or capability. Unknown models fail closed; they are not treated as storage.
     */
    fun startEventSession(
        policy: GphotoEventPolicy,
        transientHandoff: GphotoTransientHandoff,
        transientIngest: GphotoTransientIngest,
        storageSink: GphotoStorageCandidateSink,
        identityResolver: GphotoEventIdentityResolver = GphotoEventIdentityResolver {
            GphotoEventIdentity.Unknown
        },
    ): GphotoEventSession {
        val info = session.describe()
            ?: throw GphotoSessionException(0, "no open camera session")
        val capability = GphotoEventSessionPolicy.derive(info)
        GphotoEventSessionPolicy.verify(info, policy)
        return startEventSessionInternal(
            policy = policy,
            sessionCapability = capability,
            transientHandoff = transientHandoff,
            transientIngest = transientIngest,
            storageSink = storageSink,
            identityResolver = identityResolver,
            eventNative = eventNativeOverride ?: Gphoto2EventNative,
        )
    }

    /**
     * Test-only entry that may inject a capability for a fake session.
     *
     * Internal, so app callers cannot use it to bypass the real-session derivation above.
     */
    internal fun startEventSessionForTest(
        policy: GphotoEventPolicy,
        sessionCapability: GphotoEventSessionCapability,
        transientHandoff: GphotoTransientHandoff,
        transientIngest: GphotoTransientIngest,
        storageSink: GphotoStorageCandidateSink,
        identityResolver: GphotoEventIdentityResolver = GphotoEventIdentityResolver {
            GphotoEventIdentity.Unknown
        },
    ): GphotoEventSession {
        val eventNative = eventNativeOverride
            ?: throw IllegalStateException(
                "test event session requires an injected fake event native",
            )
        return startEventSessionInternal(
            policy = policy,
            sessionCapability = sessionCapability,
            transientHandoff = transientHandoff,
            transientIngest = transientIngest,
            storageSink = storageSink,
            identityResolver = identityResolver,
            eventNative = eventNative,
        )
    }

    private fun startEventSessionInternal(
        policy: GphotoEventPolicy,
        sessionCapability: GphotoEventSessionCapability,
        transientHandoff: GphotoTransientHandoff,
        transientIngest: GphotoTransientIngest,
        storageSink: GphotoStorageCandidateSink,
        identityResolver: GphotoEventIdentityResolver,
        eventNative: GphotoEventNative,
    ): GphotoEventSession {
        val generation = session.generationForLease()
        synchronized(this) {
            check(!eventSessionIssued) {
                "an event session is already issued for this camera session"
            }
            eventSessionIssued = true
        }
        val lease = GphotoRuntimeEventLease.create(session, eventNative, generation)
        val channel = GphotoEventChannel.create(lease)
        val source = GphotoLeaseEventSource(channel, generation, identityResolver)
        val consumer = GphotoEventConsumer.create(
            lease = lease,
            policy = policy,
            sessionCapability = sessionCapability,
            source = source,
            transientHandoff = transientHandoff,
            transientIngest = transientIngest,
            storageSink = storageSink,
        )
        return GphotoEventSession.wrap(consumer)
    }

    /**
     * Returns the native close error, if any; the fd is always released afterwards.
     *
     * Close is idempotent: a second call never enters native code or closes the fd twice.
     * Neither failure source is swallowed. If the fd close also fails, the session error is
     * attached as suppressed so a caller inspecting the thrown exception still sees it.
     */
    fun close(): String? {
        if (!closed.compareAndSet(false, true)) {
            return null
        }
        var sessionError: String? = null
        var failure: Throwable? = null
        try {
            sessionError = session.close()
        } catch (error: Throwable) {
            failure = error
        }
        try {
            fdHandle.close()
        } catch (error: Throwable) {
            if (failure == null) {
                failure = error
            } else {
                failure.addSuppressed(error)
            }
        }
        val closeFailure = failure
        if (closeFailure != null) {
            sessionError?.let { closeFailure.addSuppressed(GphotoSessionException(0, it)) }
            throw closeFailure
        }
        return sessionError
    }

    companion object {
        fun create(
            fdHandle: GphotoFdHandle,
            camlibDirectory: String,
            homeDirectory: String,
        ): GphotoSessionRuntime =
            GphotoSessionRuntime(GphotoSession(), fdHandle, camlibDirectory, homeDirectory)
    }
}
