package cn.devcxl.photosync.ptp.manager

/**
 * One suspected photo waiting for the user's decision.
 *
 * [id] is an opaque *session-snapshot instance* identifier. It is only valid while the
 * connected session that produced it is still the current one: after a reconnect, a detach
 * or a new enumeration snapshot the old ids are rejected, so a stale screen can never decide
 * a different object. The UI must treat it as an opaque string, not parse it.
 *
 * @param name the camera-reported file name, never a local path
 * @param folder the camera-reported folder
 * @param sizeBytes the camera-reported size, or null when the camera did not report one
 */
data class PendingPhoto(
    val id: String,
    val name: String,
    val folder: String,
    val sizeBytes: Long?,
)
