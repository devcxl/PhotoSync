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

/** Model and storage information read once during a gphoto2 session open. */
data class GphotoSessionInfo(
    val model: String,
    val storages: List<GphotoStorageInfo>,
)

/** Typed failure from the native session boundary. */
class GphotoSessionException(
    val code: Int,
    message: String,
) : Exception(message)
