package cn.devcxl.photosync.gphoto

/** One storage reported by the camera session. */
data class GphotoStorageInfo(
    val label: String,
    val description: String,
    val readOnly: Boolean,
    val capacityKb: Long,
    val freeKb: Long,
    /** Camera folder that roots this storage; empty when upstream did not report one. */
    val baseDirectory: String = "",
)

/** Model, serial and storage information read once during a gphoto2 session open. */
data class GphotoSessionInfo(
    val model: String,
    val storages: List<GphotoStorageInfo>,
    /** Raw PTP DeviceInfo.SerialNumber reported by the camera, or null when absent/empty. */
    val serialNumber: String? = null,
)

/** Typed failure from the native session boundary. */
class GphotoSessionException(
    val code: Int,
    message: String,
) : Exception(message)

/**
 * The native library cannot produce a trusted new listing without restarting the session.
 *
 * This is a capability result, not a camera failure: the caller should keep the current
 * snapshot, stop polling for new objects, and leave the pending queue and manual import
 * available instead of disconnecting.
 */
class GphotoRefreshUnavailableException(message: String) : Exception(message)
