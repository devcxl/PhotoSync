package cn.devcxl.photosync.ptp.manager

/**
 * One suspected photo waiting for the user's decision.
 *
 * [id] is an opaque *session-snapshot instance* identifier. It is only valid while the
 * connected session that produced it is still the current one: after a reconnect, a detach
 * or a new enumeration snapshot the old ids are rejected, so a stale screen can never decide
 * a different object. Within one published snapshot the id of an item that is still pending
 * does not change. The UI must treat it as an opaque string, not parse it.
 *
 * @param name the camera-reported file name, never a local path
 * @param folder the camera-reported folder
 * @param sizeBytes the camera-reported size, or null when the camera did not report one
 * @param actionable whether import/mark can be attempted now. False when the records could
 *   not be read safely (read-only migration view): the list is for information only, and
 *   neither decision may download or write anything.
 * @param downloadedWaitingForRecord the file is already on disk but its record write has not
 *   succeeded yet. A retry records it and does not download it again; the item stays visible
 *   so the queue is never reported as fully handled.
 */
data class PendingPhoto(
    val id: String,
    val name: String,
    val folder: String,
    val sizeBytes: Long?,
    val actionable: Boolean = true,
    val downloadedWaitingForRecord: Boolean = false,
)
