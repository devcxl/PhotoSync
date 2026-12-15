package cn.devcxl.photosync.ptp.camera

import java.io.File

import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncRecordKey

/** What one listed object is, as far as this import loop may act on it. */
internal enum class CameraMediaKind {
    JPEG,
    RAW,
    OTHER,
}

/**
 * One file the connected camera currently shows.
 *
 * [mediaKind] comes from the stack adapter (format code / extension), never from the sync
 * policy: the polling import only takes JPEGs in this issue, while RAW stays available for a
 * later media capability.
 */
internal data class CameraDirectoryEntry(
    val descriptor: SyncObjectDescriptor,
    val mediaKind: CameraMediaKind,
)

/**
 * One directory read.
 *
 * @param complete whether every storage answered. A partial read may only add: absence from a
 *   partial read is never evidence that an object is new or gone.
 */
internal data class CameraObjectListing(
    val entries: List<CameraDirectoryEntry>,
    val complete: Boolean,
    /**
     * True when this snapshot is the best available view but no trusted new walk can be
     * produced without a side effect. The polling loop must stop after processing it and
     * keep the pending queue/manual import available; it must not present the snapshot as a
     * fresh result or tear the session down.
     */
    val refreshUnavailable: Boolean = false,
)

/** The adapter cannot produce a trusted new listing without restarting the PTP session. */
internal class CameraRefreshUnavailableException(message: String) : Exception(message)

/**
 * Narrow directory/stream seam that the debug gphoto adapter maps onto libgphoto2.
 *
 * It lists objects in camera order and streams exactly one object at a time. It holds no
 * retry, naming, dedupe or database policy — those stay in [IncrementalJpegImportLoop] and the
 * records layer. Folders are filtered by the adapter; entries must be files.
 */
internal interface CameraObjectSource {
    /** @throws CameraLinkLostException when the session can no longer be trusted */
    suspend fun listObjects(): CameraObjectListing

    /**
     * Streams one object to [destination].
     *
     * [CameraDownloadResult.Complete] means the whole object was written. Anything else leaves
     * a partial file the caller removes; [CameraDownloadResult.LinkLost] additionally ends the
     * session.
     */
    suspend fun downloadObject(key: SyncRecordKey, destination: File): CameraDownloadResult

    /**
     * Resolves the import metadata for a candidate just before it is considered for download.
     *
     * Listing may carry only an identity (for example a real handle without metadata). A source
     * that needs one extra lookup can enrich the entry here and return null to skip the object
     * without downloading it. The default returns the listed entry unchanged, so existing
     * directory sources keep their exact behavior.
     */
    suspend fun prepareEntry(
        key: SyncRecordKey,
        listed: CameraDirectoryEntry,
    ): CameraDirectoryEntry? = listed
}

/** What one streaming download produced. */
internal sealed interface CameraDownloadResult {
    /** The whole object was written to the destination. */
    data object Complete : CameraDownloadResult

    /** The camera is temporarily busy; a bounded backoff may retry the same object. */
    data class Busy(val retryAfterMs: Long? = null) : CameraDownloadResult

    /** The object no longer exists on the camera; do not retry it. */
    data object Missing : CameraDownloadResult

    /** The link/session is no longer trustworthy; the loop must fail closed. */
    data object LinkLost : CameraDownloadResult

    /** Any other transfer failure; the partial file is removed and the next poll may retry. */
    data class Failed(val detail: String? = null) : CameraDownloadResult
}

/** The camera link is no longer trustworthy; the session must end and wait for a manual reconnect. */
internal class CameraLinkLostException(cause: Throwable? = null) :
    Exception("camera link is no longer trustworthy", cause)

/**
 * Commits a completed staged file into the photo library.
 *
 * Implementations must return only after the photo row (and any preset work) is durable;
 * the import loop records the object as imported only after a true result. Returning false
 * means the file was not registered and must not be recorded as imported.
 */
internal fun interface CameraPhotoIngest {
    suspend fun ingest(
        stagedFile: File,
        descriptor: SyncObjectDescriptor,
        mediaKind: CameraMediaKind,
    ): Boolean

    /**
     * Same ingest, plus the recorder that must commit the success marker with the photo row.
     *
     * The default ignores the recorder and delegates to [ingest]; the app's adapter threads it
     * into the Room transaction. An implementation that cannot honour the recorder should not
     * claim success, because recovery relies on the marker.
     */
    suspend fun ingestTagged(
        stagedFile: File,
        descriptor: SyncObjectDescriptor,
        mediaKind: CameraMediaKind,
        recorder: CameraSuccessRecorder?,
    ): Boolean = ingest(stagedFile, descriptor, mediaKind)
}

/** Marks one import committed inside the photo-row transaction. */
internal fun interface CameraSuccessRecorder {
    suspend fun markCommitted(photoId: Long)
}

/**
 * Recovery seam for the transfer/ingest edge cases owned by the interruption-recovery work.
 *
 * The loop itself only removes partial files and refuses to record a failed ingest. A later
 * issue can plug in crash-window classification and idempotent re-registration here without
 * changing the polling loop.
 */
internal interface CameraImportRecovery {
    /** A transfer failed and its partial file was removed. */
    suspend fun onTransferFailed(key: SyncRecordKey) = Unit

    /** The file was registered but its record write did not land; the row stays queued. */
    suspend fun onIngestSucceededWithoutRecord(key: SyncRecordKey, file: File) = Unit

    object None : CameraImportRecovery
}

/**
 * Optional trigger seam for vendor event channels.
 *
 * The generic path polls; a vendor adapter (Canon/Nikon/Sony) can implement this later and a
 * future loop variant can wait on it instead of sleeping. Deliberately not wired here: this
 * issue must not depend on any private event channel.
 */
internal interface CameraEventSource {
    /** Waits for the next event, or returns null when the channel is unavailable. */
    suspend fun awaitNextEvent(timeoutMs: Long): Boolean? = null
}
