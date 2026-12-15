package cn.devcxl.photosync.gphoto

/**
 * One real PTP object handle read from the active card session.
 *
 * [handle] is the 32-bit PTP `ObjectHandle`, not a path hash and not a camera file index.
 * Duplicate folder/name pairs remain separate rows; callers must use [handle] to
 * disambiguate them.
 */
data class GphotoObjectHandle(
    val handle: Long,
    val storageId: Long,
    val objectFormat: Int,
    val flags: Long,
    val sizeBytes: Long,
    val modifiedEpochSeconds: Long,
    val folder: String,
    val name: String,
    /** Exact raw folder bytes as hex; never a path hash. */
    val folderHex: String,
    /** Exact raw object-name bytes as hex; used for handle-based comparison. */
    val nameHex: String,
    /** PTP ObjectInfo ProtectionStatus, or 0 when the frame omitted it. */
    val protectionStatus: Int = 0,
) {
    val isFolder: Boolean
        get() = flags and FLAG_FOLDER != 0L

    val isCardObject: Boolean
        get() = flags and FLAG_CARD != 0L

    val isProtected: Boolean
        get() = protectionStatus != 0 || flags and FLAG_PROTECTED != 0L

    companion object {
        const val FLAG_FOLDER = 1L
        const val FLAG_CARD = 2L
        const val FLAG_PROTECTED = 4L
    }
}

/** Outcome of deleting one exact object handle in the active session. */
enum class GphotoObjectDeleteResult {
    DELETED,
    NOT_FOUND,
    PROTECTED,
    READ_ONLY,
    NOT_SUPPORTED,
    UNKNOWN,
    IDENTITY_MISMATCH,
    FOLDER,
}

/**
 * One lightweight active-session handle reference: only the real 32-bit PTP ObjectHandle
 * and the StorageID that returned it. No name/path/format/size is fetched for this row.
 */
data class GphotoObjectHandleRef(
    val handle: Long,
    val storageId: Long,
)

/**
 * One lightweight `GetObjectHandles` re-enumeration of real card storages.
 *
 * [complete] carries the same meaning as [GphotoObjectHandleListing.complete]: a partial
 * result keeps the rows that were read but must never be used to decide that an absent
 * handle is new or gone.
 */
data class GphotoObjectHandleRefListing(
    val apiVersion: Int,
    val objects: List<GphotoObjectHandleRef>,
    val complete: Boolean,
    val failures: Int,
    val firstError: Int,
) {
    fun byStorage(storageId: Long): List<GphotoObjectHandleRef> =
        objects.filter { it.storageId == storageId }
}

/**
 * One read-only re-enumeration of real card object handles from the active session.
 *
 * [complete] is false when any selected storage or object could not be read. A partial
 * listing still carries the rows that were read, but callers must not treat absent handles
 * as deleted and must not persist it as a complete baseline.
 */
data class GphotoObjectHandleListing(
    val apiVersion: Int,
    val objects: List<GphotoObjectHandle>,
    val complete: Boolean,
    val failures: Int,
    val firstError: Int,
) {
    /**
     * All handles for one camera path.
     *
     * A camera may legitimately expose duplicate folder/name pairs; this returns every
     * matching handle rather than silently selecting one.
     */
    fun byPath(folder: String, name: String): List<GphotoObjectHandle> =
        objects.filter { it.folder == folder && it.name == name }
}

/** The pinned libgphoto2 was built without the versioned object-handle extension. */
class GphotoObjectHandlesUnavailableException(message: String) : Exception(message)
