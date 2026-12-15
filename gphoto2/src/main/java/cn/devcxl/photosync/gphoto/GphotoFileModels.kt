package cn.devcxl.photosync.gphoto

import java.io.File

/**
 * Identity of one camera object.
 *
 * The public libgphoto2 API exposes folders and file names, not PTP object handles. A folder,
 * name, size and mtime combination is a weak candidate and must never be promoted to
 * [Stable]. Callers that obtain a strong identifier through a separate, verified channel can
 * pass it to [fromStrongIdentifier]; everything else stays explicitly [Unknown].
 */
sealed interface GphotoObjectIdentity {

    data class Stable internal constructor(val identifier: String) : GphotoObjectIdentity

    data class Unknown(val reason: GphotoIdentityUnknownReason) : GphotoObjectIdentity

    companion object {
        fun fromStrongIdentifier(identifier: String?): GphotoObjectIdentity =
            if (identifier.isNullOrBlank()) {
                Unknown(GphotoIdentityUnknownReason.NO_STABLE_OBJECT_IDENTIFIER)
            } else {
                Stable(identifier)
            }
    }
}

enum class GphotoIdentityUnknownReason {
    /** libgphoto2 does not expose a stable, non-reusable per-object identifier. */
    NO_STABLE_OBJECT_IDENTIFIER,
}

/** One file discovered by walking the camera's storages. */
data class GphotoFileEntry(
    val storageIndex: Int?,
    val storageLabel: String?,
    val storageBaseDirectory: String?,
    val folder: String,
    val name: String,
    val sizeBytes: Long?,
    val modifiedEpochSeconds: Long?,
    val mimeType: String?,
    val identity: GphotoObjectIdentity,
) {
    /** Camera path assembled for diagnostics and requests, not an object identity. */
    val path: String
        get() = if (folder.endsWith('/')) folder + name else "$folder/$name"
}

/** Where an enumeration failed; successful entries are still returned. */
enum class GphotoEnumerationStage {
    STORAGE_ROOT,
    FOLDER_FILES,
    FOLDER_FOLDERS,
    FILE_INFO,
    REFRESH,
}

data class GphotoEnumerationFailure(
    val stage: GphotoEnumerationStage,
    val storageIndex: Int?,
    val folder: String,
    val fileName: String?,
    val code: Int,
    val message: String,
)

/**
 * One refreshable view of the camera.
 *
 * Entries keep the order emitted by libgphoto2: storage order from the camera, then depth-first
 * folder order, with each folder's files before its subfolders. [complete] is false whenever at
 * least one failure was reported, even if the camera library claimed success.
 */
data class GphotoEnumeration(
    val entries: List<GphotoFileEntry>,
    val failures: List<GphotoEnumerationFailure>,
    val complete: Boolean,
    val usedRootFallback: Boolean,
)

/** A single original requested for transfer. */
data class GphotoDownloadRequest(
    val entry: GphotoFileEntry,
    val stagingFile: File,
)

/** Semantics of a failed native download, used by the import loop's retry policy. */
enum class GphotoDownloadFailureKind {
    BUSY,
    MISSING,
    LINK_LOST,
    LOCAL_IO,
    CANCELLED,
    OTHER,
}

sealed interface GphotoDownloadResult {
    data class Success(val bytesWritten: Long, val totalBytes: Long?) : GphotoDownloadResult

    data class Cancelled(
        val bytesWritten: Long,
        val stagingFileRemoved: Boolean,
    ) : GphotoDownloadResult

    data class Failure(
        val code: Int,
        val message: String,
        val bytesWritten: Long,
        val stagingFileRemoved: Boolean,
        val kind: GphotoDownloadFailureKind = GphotoDownloadFailureKind.OTHER,
    ) : GphotoDownloadResult
}

/**
 * Progress is reported as raw byte counters so the native bridge needs no object allocation.
 *
 * The callback runs on the download thread inside the serial session lock. It must only hand
 * the counters to the UI: calling [GphotoFileAccess.enumerate] or
 * [GphotoFileAccess.download] from here is rejected as a nested camera call.
 */
fun interface GphotoTransferListener {
    fun onProgress(bytesWritten: Long, totalBytes: Long)
}

/**
 * Typed file surface of one connected session. Every call is serialised behind the session
 * lock; [cancelDownload] is deliberately the only operation that does not wait for it.
 */
interface GphotoFileAccess {
    /**
     * Returns the current snapshot by default. `refresh = true` asks for a trusted new walk;
     * when the native library cannot provide one, it throws [GphotoRefreshUnavailableException]
     * and leaves the snapshot untouched instead of presenting cached data as new.
     */
    fun enumerate(refresh: Boolean = false): GphotoEnumeration

    fun download(
        request: GphotoDownloadRequest,
        listener: GphotoTransferListener? = null,
    ): GphotoDownloadResult

    fun cancelDownload()
}
