package cn.devcxl.photosync.data.sync

/**
 * The new stack's bookkeeping, kept in its own Room tables next to the legacy `sync_device`
 * row rather than inside it.
 *
 * The legacy record stores old-stack PTP handles: a handle is only meaningful inside the
 * session that produced it, cameras reuse them, and the new stack cannot translate one into
 * an object. It is therefore read-only here and never used to decide what a camera object
 * is. The new tables carry their own [SYNC_RECORD_FORMAT_VERSION] so a later row-semantics
 * change is detected instead of guessed at, and so the old stack can keep reading its own
 * record after a switch or a rollback.
 *
 * Identity is graded and the grade gates the action:
 * - [SyncIdentityEvidence.STRONG] is a verified stable, unique, non-reused identifier within
 *   one device and storage. Only this grade may skip an object as already handled or let a
 *   genuinely new one download on its own.
 * - [SyncIdentityEvidence.HANDLE] is a real PTP object handle reported by the current stack.
 *   It is not a stable file identity (devices reuse handles), but the upgrade path keeps the
 *   old stack's "already handled" set, so the automatic path matches it against the ledger.
 *   It is never a deletion authorization and is never derived from a path or file name.
 * - [SyncIdentityEvidence.WEAK] is `folder + name + size + modification time`. The migration
 *   spec forbids using it to skip automatically, even when this stack recorded that exact
 *   tuple itself: a camera that reuses a file name would otherwise silently lose a photo.
 *   Weak objects wait in the pending queue.
 * - [SyncIdentityEvidence.PARTIAL] is a weak tuple with a hole, which can only ask too.
 *
 * Nothing here can delete a camera original, and nothing here is the import journal: a
 * photo row and its success marker must commit in one transaction owned by ingestion (see
 * [SyncRecordEntryKind.IMPORTED]); rows written here are migration decisions, never proof
 * that a photo exists in the library.
 *
 * A user's confirmation is only honored where the same object can be proven: through a
 * strong identifier, or within the exact enumeration snapshot the user was looking at.
 * A confirmation targets one instance key and never clears a neighbour, and a confirmation
 * that can no longer be tied to a proven object leaves the queue row in place.
 */

/** Bumped whenever the meaning of the rows below changes; older rows then read as unreadable. */
internal const val SYNC_RECORD_FORMAT_VERSION = 1

/** Internal entry source that records "a complete baseline was established". */
internal const val BASELINE_MARKER_SOURCE = "baseline_marker"

internal enum class SyncIdentityEvidence {
    STRONG,

    /** A real per-device PTP handle; see [PtpHandleIdentity] for its limits. */
    HANDLE,

    WEAK,
    PARTIAL,
}

internal enum class SyncRecordEntryKind {
    /** The object was imported; recorded by the ingestion transaction or a user's decision. */
    IMPORTED,

    /** The object was already on the card when the camera was first seen. */
    BASELINE,

    /** A user decided this object needs no download. */
    MARKED_HANDLED,
}

internal enum class SyncPendingReason {
    /** The legacy record says the device synced before, but its handles cannot address objects. */
    LEGACY_RECORD_PRESENT,

    /** The legacy record exists but holds no handle at all. */
    LEGACY_RECORD_EMPTY,

    /** The legacy record exists but its content does not parse. */
    LEGACY_RECORD_CORRUPT,

    /** No identifier excludes a collision, so neither skipping nor downloading is safe. */
    INSUFFICIENT_EVIDENCE,

    /** Nothing recorded for this storage is still visible: another card or a counter reset. */
    SCOPE_CHANGED,

    /** The new records could not be read, so no object can be confirmed. */
    LEDGER_UNREADABLE,

    /** An earlier session queued a decision for this device; the queue stays unanswered. */
    QUEUE_REMAINS,

    /**
     * The device key does not identify one camera (missing or placeholder serial), so its
     * records cannot be shared and no object may be decided automatically.
     */
    DEVICE_IDENTITY_UNSTABLE,
}

/**
 * One camera object as the new stack can address it.
 *
 * @param storageKey the camera-reported storage descriptor, or null when it has none; never
 *   a fabricated fingerprint
 * @param strongId a verified stable, unique and non-reused identifier, or an explicitly
 *   encoded [PtpHandleIdentity] handle, or null
 * @param folder the camera-reported folder, used only inside a weak tuple
 * @param fileName the camera-reported file name
 * @param sizeBytes the camera-reported size
 * @param modifiedAtEpochSeconds the camera-reported modification time
 * @param objectFormat the camera-reported object format code, when known
 */
internal data class SyncObjectDescriptor(
    val storageKey: String? = null,
    val strongId: String? = null,
    val folder: String? = null,
    val fileName: String? = null,
    val sizeBytes: Long? = null,
    val modifiedAtEpochSeconds: Long? = null,
    val objectFormat: Int? = null,
) {
    /** How safely this object can be recognized. */
    val evidence: SyncIdentityEvidence
        get() = when {
            ptpHandle != null -> SyncIdentityEvidence.HANDLE
            // A reserved/invalid handle must never fall through to being treated as a stable
            // strong id merely because it uses the handle namespace.
            PtpHandleIdentity.isHandleNamespace(strongId) -> SyncIdentityEvidence.PARTIAL
            !strongId.isNullOrBlank() -> SyncIdentityEvidence.STRONG
            fileName.isNullOrBlank() || sizeBytes == null || modifiedAtEpochSeconds == null ->
                SyncIdentityEvidence.PARTIAL
            else -> SyncIdentityEvidence.WEAK
        }
}

/**
 * One object *instance*.
 *
 * [occurrenceIndex] is the position among visible objects that share the exact same
 * descriptor, in camera order. It keeps two objects with the same name, size and timestamp
 * distinguishable, so resolving one never clears the other and a re-scan reuses the same
 * queue rows instead of growing the queue.
 */
internal data class SyncRecordKey(
    val descriptor: SyncObjectDescriptor,
    val occurrenceIndex: Int = 0,
)

/** One remembered decision, with the evidence that produced it. */
internal data class SyncLedgerEntry(
    val key: SyncRecordKey,
    val kind: SyncRecordEntryKind,
    val recordedAt: Long,
    val source: String,
    val stale: Boolean = false,
    /** Local photo row this imported camera object belongs to; null for older/baseline rows. */
    val photoId: Long? = null,
)

/** One object instance waiting for the user's decision. */
internal data class SyncPendingEntry(
    val key: SyncRecordKey,
    val reason: SyncPendingReason,
    val queuedAt: Long,
)

/** The whole record view for one device. */
internal data class SyncLedger(
    val deviceKey: String = "",
    val formatVersion: Int = SYNC_RECORD_FORMAT_VERSION,
    /**
     * True once a complete first scan was explicitly recorded, even when it had no objects.
     *
     * Without this flag an empty first card is indistinguishable from "no baseline yet", and
     * the first photo after a reconnect would be baselined instead of imported.
     */
    val baselineEstablished: Boolean = false,
    val entries: List<SyncLedgerEntry> = emptyList(),
    val pending: List<SyncPendingEntry> = emptyList(),
) {
    /** Entries that may still be trusted; stale ones survive only as history. */
    fun activeEntries(): List<SyncLedgerEntry> = entries.filterNot { it.stale }
}
