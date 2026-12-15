package cn.devcxl.photosync.gphoto

/** One event delivered by the camera driver through `gp_camera_wait_for_event`. */
enum class GphotoEventType {
    /** No event arrived before the bounded wait expired. This is not a failure. */
    TIMEOUT,

    /** A file appeared on camera storage or in the driver's transient capture area. */
    FILE_ADDED,

    /** An existing file's metadata or content changed. */
    FILE_CHANGED,

    /** A folder appeared. */
    FOLDER_ADDED,

    /** The last capture finished; the driver reports no path. */
    CAPTURE_COMPLETE,

    /** Any other event the driver did not classify. */
    UNKNOWN,
}

/**
 * Where an event path lives.
 *
 * libgphoto2's `ptp2` driver uses folder `/` for capture/transfer objects it synthesizes in
 * memory (Sony PC Remote `0xFFFFC001`, Nikon SDRAM, Canon EOS object transfer) and a
 * `/store_*` folder for objects that really exist on a card. Only [STORAGE] paths are
 * persistent camera objects suitable for the dedupe ledger and `DeleteOnCamera`.
 */
enum class GphotoObjectScope {
    /** A real object under a storage folder (`/store_*`). */
    STORAGE,

    /**
     * A transient capture/transfer object under `/`.
     *
     * The driver may already have materialized its bytes in the virtual filesystem before the
     * event was returned. It has no stable storage path, so it must not be persisted in the
     * dedupe ledger and must never be deleted on the camera.
     */
    TRANSIENT,

    /** The event does not carry an object path. */
    NONE,
}

/**
 * One typed camera event.
 *
 * [folderBytes] and [nameBytes] are the exact bytes reported by the driver. They are kept
 * separate from [folder]/[name] because camera filenames are not guaranteed to be valid UTF-8
 * and may contain separators. This type deliberately exposes no object handle: the native
 * source only reads `CameraFilePath` data, so a Sony `PTP_EC_Sony_ObjectAdded` handle can
 * never be turned into a download request.
 */
class GphotoCameraEvent(
    val type: GphotoEventType,
    val objectScope: GphotoObjectScope,
    val folderBytes: ByteArray,
    val nameBytes: ByteArray,
    val detailBytes: ByteArray?,
) {
    /** UTF-8 decoding of [folderBytes]; invalid sequences are replaced, the bytes are not. */
    val folder: String
        get() = String(folderBytes, Charsets.UTF_8)

    /** UTF-8 decoding of [nameBytes]; invalid sequences are replaced, the bytes are not. */
    val name: String
        get() = String(nameBytes, Charsets.UTF_8)

    /** UTF-8 decoding of [detailBytes] for an [GphotoEventType.UNKNOWN] event. */
    val detail: String?
        get() = detailBytes?.let { String(it, Charsets.UTF_8) }

    /** True only for a transient capture/transfer object. */
    val isTransient: Boolean
        get() = objectScope == GphotoObjectScope.TRANSIENT
}

/** Typed failure from the native event boundary. */
class GphotoEventException(
    val code: Int,
    message: String,
) : Exception(message)
