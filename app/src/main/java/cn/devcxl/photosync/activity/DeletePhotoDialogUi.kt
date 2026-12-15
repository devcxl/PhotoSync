package cn.devcxl.photosync.activity

import androidx.annotation.StringRes

import cn.devcxl.photosync.R
import cn.devcxl.photosync.data.entity.PhotoEntity
import cn.devcxl.photosync.ptp.manager.CameraDeleteBlocker
import cn.devcxl.photosync.ptp.manager.CameraDeleteResult

/**
 * Explains why "delete on camera" cannot be offered for this photo.
 */
@StringRes
internal fun cameraDeleteBlockerMessage(blocker: CameraDeleteBlocker): Int {
    return when (blocker) {
        CameraDeleteBlocker.NotConnected -> R.string.delete_on_camera_unavailable_not_connected
        CameraDeleteBlocker.NotSupported -> R.string.delete_on_camera_unavailable_not_supported
        CameraDeleteBlocker.NoHandle -> R.string.delete_on_camera_unavailable_no_handle
    }
}

/**
 * Resolves the initial checked state of the "delete on camera" checkbox.
 *
 * Only pre-checks when camera deletion is actually available ([canDeleteOnCamera]);
 * otherwise stays unchecked so a disabled checkbox never displays a misleading check.
 */
internal fun initialDeleteOnCameraChecked(
    canDeleteOnCamera: Boolean,
    rememberedDeleteOnCamera: Boolean
): Boolean = canDeleteOnCamera && rememberedDeleteOnCamera

/**
 * Turns a camera delete outcome into the message to show.
 *
 * @return the message to show, or null when the camera really deleted the object.
 */
@StringRes
internal fun cameraDeleteFailureMessage(result: CameraDeleteResult): Int? {
    return when (result) {
        CameraDeleteResult.Deleted -> null
        CameraDeleteResult.NotConnected -> R.string.camera_delete_failed_not_connected
        CameraDeleteResult.NotSupported -> R.string.camera_delete_failed_not_supported
        CameraDeleteResult.NotFound -> R.string.camera_delete_failed_not_found
        CameraDeleteResult.Protected -> R.string.camera_delete_failed_protected
        CameraDeleteResult.ReadOnly -> R.string.camera_delete_failed_read_only
        is CameraDeleteResult.Failed -> R.string.camera_delete_failed
    }
}


/**
 * Immutable identity captured when the delete dialog opens.
 *
 * The positive button must resolve the photo by this id/identity, not by the pager position,
 * because the list can change while the dialog is open.
 */
internal data class PendingPhotoDelete(
    val photoId: Long,
    val path: String,
    val name: String?,
    val objectHandle: Int?,
) {
    companion object {
        fun from(entity: PhotoEntity): PendingPhotoDelete = PendingPhotoDelete(
            photoId = entity.id,
            path = entity.path,
            name = entity.name,
            objectHandle = entity.objectHandle,
        )
    }
}

/**
 * Re-resolves the current photo row by the captured id and rejects if its identity changed.
 *
 * A moved index with the same id/path/name/handle is allowed; a missing row or a different
 * row that reused the path/handle is refused so confirmation can never delete another photo.
 */
internal fun resolvePendingPhotoDelete(
    photos: List<PhotoEntity>,
    pending: PendingPhotoDelete,
): PhotoEntity? {
    val current = photos.firstOrNull { it.id == pending.photoId } ?: return null
    if (current.path != pending.path ||
        current.name != pending.name ||
        current.objectHandle != pending.objectHandle
    ) {
        return null
    }
    return current
}

/** Rejects duplicate/concurrent delete taps for the same photo id. */
internal class PhotoDeleteGate {
    private val lock = Any()
    private val active = mutableSetOf<Long>()

    fun tryBegin(photoId: Long): Boolean = synchronized(lock) { active.add(photoId) }

    fun finish(photoId: Long) {
        synchronized(lock) { active.remove(photoId) }
    }

    fun isActive(photoId: Long): Boolean = synchronized(lock) { photoId in active }
}
