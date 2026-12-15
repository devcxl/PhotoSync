package cn.devcxl.photosync.gphoto

import java.io.File

/**
 * Session-level camera mode used to gate event consumption.
 *
 * The mode alone does not grant permission: side-effect modes also need their explicit policy
 * flag. The default is [STORAGE], and event consumption itself is denied by default.
 */
enum class GphotoEventCameraMode {
    /** Storage-backed camera; event polling has no known vendor side effect. */
    STORAGE,

    /** Canon EOS; the first event wait may enter the driver's remote/event mode. */
    CANON_EOS_REMOTE,

    /** Sony PC Remote; no storage, only the transient PC transfer object. */
    SONY_CARDLESS,
}

/**
 * What the open session can actually deliver before any event wait happens.
 *
 * This is a caller/session fact, not a path heuristic. [UNKNOWN] is deliberately the default
 * and must not be treated as storage: upstream may prefetch a RAM object during the wait, and
 * an unknown model cannot prove that transient staging is unnecessary.
 */
enum class GphotoEventObjectCapability {
    /** Proved that the driver cannot synthesize or prefetch transient capture objects. */
    STORAGE_ONLY,

    /** The driver may emit or prefetch a transient capture object; staging must be ready. */
    TRANSIENT_CAPABLE,

    /** Not proven either way; the consumer must not call wait. */
    UNKNOWN,
}

/** Capability snapshot of the current open session, supplied before the first wait. */
data class GphotoEventSessionCapability(
    val eventChannelAvailable: Boolean = false,
    val objectCapability: GphotoEventObjectCapability = GphotoEventObjectCapability.UNKNOWN,
    val model: String? = null,
)

/**
 * Explicit permissions and finite limits for one event-consuming session.
 *
 * Every capability is denied by default. In particular:
 * - [allowEventChannel] must be true before the first wait;
 * - [GphotoEventCameraMode.CANON_EOS_REMOTE] also requires [allowCanonEosPrepare];
 * - [GphotoEventCameraMode.SONY_CARDLESS] also requires [allowSonyCardlessEvents];
 * - transient handoff requires [allowTransientHandoff] *and* a ready staging callback before
 *   the first wait can happen.
 *
 * [timeoutMs] is only the `gp_camera_wait_for_event` wait parameter. It is not a bound on the
 * whole call: upstream may transfer a capture object into its virtual filesystem and, on Canon
 * EOS, may change the camera mode before returning. Event polling is an explicit tethered
 * mode, not a pure read.
 */
data class GphotoEventPolicy(
    val allowEventChannel: Boolean = false,
    val mode: GphotoEventCameraMode = GphotoEventCameraMode.STORAGE,
    val allowCanonEosPrepare: Boolean = false,
    val allowSonyCardlessEvents: Boolean = false,
    val allowTransientHandoff: Boolean = false,
    val allowObjectListFallback: Boolean = true,
    val failureThreshold: Int = 3,
    val timeoutMs: Int = GphotoEventChannel.DEFAULT_TIMEOUT_MS,
) {
    init {
        require(failureThreshold > 0) { "failureThreshold must be positive" }
        require(timeoutMs in 0..GphotoEventChannel.MAX_TIMEOUT_MS) {
            "timeoutMs must be between 0 and ${GphotoEventChannel.MAX_TIMEOUT_MS}"
        }
    }
}

/**
 * Vendor-shaped identity evidence for one event.
 *
 * The event's folder/name is never proof of persistent identity. Only [Persistent] may be used
 * for the session dedupe ledger, and its token must be stable and non-reused within the
 * storage scope.
 */
sealed interface GphotoEventIdentity {
    /**
     * Stable, storage-scoped identity (for example storage id + object handle or vendor image
     * id). Folder/name alone is never sufficient.
     */
    data class Persistent(val token: String) : GphotoEventIdentity

    /**
     * Transient capture identity. [token] is the vendor's non-reused capture token (Sony image
     * id, transfer-property rising edge, Nikon SDRAM sequence). A null token means the vendor
     * cannot distinguish captures, so every event must be treated as a new photo.
     */
    data class Transient(val token: String?) : GphotoEventIdentity

    /** No trustworthy identity evidence; path alone is not permanent proof. */
    data object Unknown : GphotoEventIdentity
}

/** One event plus the identity evidence captured in the same serial turn. */
data class GphotoEventEnvelope(
    val generation: Long,
    val event: GphotoCameraEvent,
    val identity: GphotoEventIdentity = GphotoEventIdentity.Unknown,
)

/**
 * Internal event source seam.
 *
 * The implementation wraps an owner-bound [GphotoEventChannel]. It must throw
 * [GphotoEventException] for a driver failure. It is a blocking call and is always invoked
 * inside [GphotoEventLease.withNativeLock]; it must not suspend. This type is internal so
 * callers cannot inject a source into the production path and bypass policy or staging.
 */
internal fun interface GphotoEventSource {
    fun awaitEvent(timeoutMs: Int): GphotoEventEnvelope
}

/**
 * Internal source over a leased [GphotoEventChannel].
 *
 * The default resolver deliberately returns [GphotoEventIdentity.Unknown], so a caller that
 * has not implemented vendor evidence cannot accidentally dedupe by folder/name. The resolver
 * must be cheap and synchronous: it runs inside the session's serial turn and must not issue
 * another camera command or re-enter the queue.
 */
fun interface GphotoEventIdentityResolver {
    fun resolve(event: GphotoCameraEvent): GphotoEventIdentity
}

/** Binds a leased channel to the session generation; internal so callers cannot supply one. */
internal class GphotoLeaseEventSource(
    private val channel: GphotoEventChannel,
    private val generation: Long,
    private val identityResolver: GphotoEventIdentityResolver = GphotoEventIdentityResolver {
        GphotoEventIdentity.Unknown
    },
) : GphotoEventSource {
    override fun awaitEvent(timeoutMs: Int): GphotoEventEnvelope {
        val event = channel.awaitEvent(timeoutMs)
        return GphotoEventEnvelope(generation, event, identityResolver.resolve(event))
    }
}

/** A transient object handed to staging before the consumer is allowed to wait again. */
data class GphotoTransientItem(
    val generation: Long,
    /** Session-wide order; use it to give same-name captures distinct staging names. */
    val sequence: Long,
    val event: GphotoCameraEvent,
    /** Vendor capture token, or null when the vendor cannot distinguish captures. */
    val identityToken: String?,
    /** Retry attempt for a partial/failed staging target; 0 is the first attempt. */
    val attempt: Int = 0,
)

/** A storage event submitted as a candidate; path alone is not persistent identity. */
data class GphotoStorageCandidate(
    val generation: Long,
    val sequence: Long,
    val event: GphotoCameraEvent,
    val identity: GphotoEventIdentity,
)

/**
 * Result of the blocking transient stage phase.
 *
 * [Staged] is returned only after the complete file exists. A [Failed] result may carry a
 * retained file; the caller must not delete a complete file and must stop the event loop
 * instead of waiting again.
 */
sealed interface GphotoTransientStageResult {
    data class Staged(val stagingFile: File) : GphotoTransientStageResult

    data class Failed(
        val stagingFile: File?,
        val completeFileRetained: Boolean,
        val reason: String,
    ) : GphotoTransientStageResult

    data object NotReady : GphotoTransientStageResult
}

/**
 * Blocking stage phase of transient handling.
 *
 * [isReady] is checked before every wait when the session is transient-capable. [stagingTarget]
 * resolves the exact target before any stream starts, so an exception, failure or cancellation
 * still leaves the consumer a file clue. [stage] runs inside
 * [GphotoEventLease.withNativeLock] and must not suspend: it streams exactly one transient
 * object into the supplied target and returns [GphotoTransientStageResult.Staged] only after
 * the complete file exists. Ingest is a separate suspend step so the native monitor is never
 * held across a coroutine suspension.
 */
interface GphotoTransientHandoff {
    fun isReady(): Boolean

    /** Resolves the exact staging file before [stage] starts; null when it cannot be built. */
    fun stagingTarget(item: GphotoTransientItem): File?

    fun stage(item: GphotoTransientItem, stagingFile: File): GphotoTransientStageResult
}

/** Narrow sink for storage events; later wiring owns confirmation and ingest policy. */
fun interface GphotoStorageCandidateSink {
    suspend fun submit(candidate: GphotoStorageCandidate)
}

/** Registers a fully staged transient file; must be idempotent for a retried handoff. */
fun interface GphotoTransientIngest {
    suspend fun ingest(stagingFile: File, item: GphotoTransientItem): Boolean
}

/**
 * Result of streaming one transient original into a staging file.
 *
 * This mirrors the 0ed478f `GphotoDownloadResult` contract. `stagingFileRemoved` reports the
 * native cleanup result; the event layer never deletes a file itself.
 */
sealed interface GphotoTransientStreamResult {
    data class Success(val bytesWritten: Long, val totalBytes: Long?) : GphotoTransientStreamResult

    data class Cancelled(
        val bytesWritten: Long,
        val stagingFileRemoved: Boolean,
    ) : GphotoTransientStreamResult

    data class Failure(
        val code: Int,
        val message: String,
        val bytesWritten: Long,
        val stagingFileRemoved: Boolean,
    ) : GphotoTransientStreamResult
}

/**
 * Event-side port over the 0ed478f file streaming surface.
 *
 * The later wiring adapts `GphotoFileAccess.download(GphotoDownloadRequest(...))` to this
 * method. It must stream exactly one original into [stagingFile], must not enumerate, reset or
 * re-list camera folders, and must remove only the partial file on failure or cancellation.
 *
 * Folder and name stay as raw bytes all the way to this port. That is deliberate: the 0ed478f
 * API is String-based, so its adapter must either use a byte-preserving native path or
 * round-trip-check the bytes before calling it; it must never silently decode and re-encode.
 * This method is blocking and runs under the native owner lock; it must not suspend.
 */
fun interface GphotoTransientObjectStream {
    fun download(folder: ByteArray, name: ByteArray, stagingFile: File): GphotoTransientStreamResult
}

/** Staging file name strategy; the result must stay one safe path component. */
fun interface GphotoTransientStagingName {
    fun nameFor(item: GphotoTransientItem): String
}

/** One typed consumer result. */
sealed interface GphotoEventOutcome {
    val generation: Long

    /** Bounded wait expired normally; not a failure. */
    data class Idle(override val generation: Long) : GphotoEventOutcome

    /** Another worker is already inside [GphotoEventConsumer.consumeNext]; this call did nothing. */
    data class Busy(override val generation: Long) : GphotoEventOutcome

    /** Event-channel failure below the configured threshold; the caller may retry. */
    data class Failure(
        override val generation: Long,
        val consecutiveFailures: Int,
        val code: Int,
        val reason: String,
    ) : GphotoEventOutcome

    /** Event type that does not add a photo (change/folder/capture-complete/unknown). */
    data class Ignored(
        override val generation: Long,
        val type: GphotoEventType,
    ) : GphotoEventOutcome

    /** A token the current session already consumed; no callback was invoked. */
    data class DuplicateSuppressed(
        override val generation: Long,
        val scope: GphotoObjectScope,
    ) : GphotoEventOutcome

    /** Transient bytes were staged and ingest accepted them. */
    data class TransientStaged(
        override val generation: Long,
        val sequence: Long,
        val hadIdentityToken: Boolean,
        val stagingFile: File,
    ) : GphotoEventOutcome

    /**
     * The wait already produced a transient object, but staging is not ready yet.
     *
     * The consumer keeps the original item and owns it. The next [GphotoEventConsumer.consumeNext]
     * retries staging only; it does not perform another native wait.
     */
    data class TransientStagePending(
        override val generation: Long,
        val sequence: Long,
    ) : GphotoEventOutcome

    /**
     * A failed/cancelled transient handoff still owns its item and file clue.
     *
     * [GphotoEventConsumer.consumeNext] will not wait while this exists; the caller must use
     * the explicit, no-wait retry entry to resolve it.
     */
    data class TransientRetained(
        override val generation: Long,
        val sequence: Long,
    ) : GphotoEventOutcome

    /**
     * Staging or ingest failed after the wait. The consumer is stopped and will not wait again.
     * When [completeFileRetained] is true, the complete staging file must be recovered rather
     * than deleted.
     */
    data class TransientStagingFailed(
        override val generation: Long,
        val sequence: Long,
        val stagingFile: File?,
        val completeFileRetained: Boolean,
        val reason: String,
    ) : GphotoEventOutcome

    /** A storage candidate was submitted; [persistentIdentityConfirmed] is false for Unknown. */
    data class StorageCandidateSubmitted(
        override val generation: Long,
        val sequence: Long,
        val persistentIdentityConfirmed: Boolean,
    ) : GphotoEventOutcome

    /** Threshold reached; the caller must switch to object-list polling for this session. */
    data class FallbackToPolling(
        override val generation: Long,
        val consecutiveFailures: Int,
        val code: Int,
        val reason: String,
    ) : GphotoEventOutcome

    /** Terminal stop; further calls return the same reason without touching the source. */
    data class Stopped(
        override val generation: Long,
        val reason: GphotoEventStopReason,
    ) : GphotoEventOutcome
}

/** Why the consumer stopped. */
enum class GphotoEventStopReason {
    EVENTS_NOT_PERMITTED,
    EVENT_CHANNEL_UNAVAILABLE,
    CANON_EOS_PREPARE_NOT_PERMITTED,
    SONY_CARDLESS_NOT_PERMITTED,
    CAPABILITY_UNKNOWN,
    CAPABILITY_MODE_MISMATCH,
    TRANSIENT_HANDOFF_NOT_PERMITTED,
    STAGING_NOT_READY,
    TRANSIENT_HANDOFF_FAILED,
    INGEST_CANCELLED,
    NOTHING_TO_RETRY,
    IDENTITY_SCOPE_MISMATCH,
    IDENTITY_INVALID,
    STALE_GENERATION,
    DEGRADED_TO_POLLING,
    CARDLESS_MODE_REQUIRES_EVENTS,
    CONSUMER_STOPPED,
}

/** Observable state for driving, preserving and closing a session safely. */
data class GphotoEventSessionStatus(
    val generation: Long,
    /** True for the whole serial step, including a suspend ingest/sink callback. */
    val running: Boolean,
    val stopped: GphotoEventStopReason?,
    /** A transient object already delivered by a wait and still owned by the consumer. */
    val pendingTransient: GphotoTransientItem?,
    /** Exact staging target reserved for [pendingTransient], when known. */
    val pendingStagingTarget: File?,
    /** Staging file clue retained after a failure, cancellation or pending stage. */
    val retainedStagingFile: File?,
    val retainedTransientItem: GphotoTransientItem?,
    /** True only when the retained file came from a verified complete stream. */
    val completeFileRetained: Boolean,
)
