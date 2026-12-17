package cn.devcxl.photosync.gallery

import java.io.File

import android.app.Activity
import android.view.View
import android.widget.CheckBox
import android.widget.TextView

import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.R
import cn.devcxl.photosync.data.PhotoDao
import cn.devcxl.photosync.data.entity.PhotoEntity
import cn.devcxl.photosync.data.settings.AppSettings
import cn.devcxl.photosync.databinding.ActivityMainBinding
import cn.devcxl.photosync.editor.storage.AiAssetStore
import cn.devcxl.photosync.ptp.manager.CameraDeleteRequest
import cn.devcxl.photosync.ptp.manager.UsbPtpConnectionController
import cn.devcxl.photosync.ptp.manager.UsbPtpConnectionState
import cn.devcxl.photosync.ptp.manager.cameraDeleteBlockedBy

/**
 * Owns the gallery's delete confirmation dialog and the local/camera delete flow for [Activity].
 *
 * The dialog keeps the original view, wording and camera-blocker rules; `MainActivity` only routes
 * the delete button here and supplies the currently visible photos and connection state.
 */
internal class PhotoDeleteController(
    private val activity: Activity,
    private val binding: ActivityMainBinding,
    private val scope: CoroutineScope,
    private val dao: PhotoDao,
    private val appSettings: AppSettings,
    private val connectionController: UsbPtpConnectionController,
    private val connectionState: () -> UsbPtpConnectionState,
    private val photoCount: () -> Int,
    private val photoAt: (Int) -> PhotoEntity?,
    private val onInvalidatePreviewCaches: (String) -> Unit,
    private val showFeedback: (String) -> Unit,
) {

    private val photoDeleteGate = PhotoDeleteGate()

    /**
     * Shows confirmation dialog before deleting current photo.
     *
     * The camera's copy is only offered when it can actually be deleted: a session is
     * open, the camera implements DeleteObject, and this photo recorded a handle when it
     * was imported.
     */
    fun showDeleteConfirmDialog() {
        if (photoCount() == 0) {
            showFeedback(activity.getString(R.string.toast_no_deletable_photos))
            return
        }

        val index = binding.viewPager.currentItem.coerceIn(0, photoCount() - 1)
        val entity = photoAt(index) ?: return
        val pendingDelete = PendingPhotoDelete.from(entity)

        val blocker = cameraDeleteBlockedBy(
            connected = connectionState() is UsbPtpConnectionState.Connected,
            cameraSupportsDelete = connectionController.canDeleteOnCamera(),
            hasObjectHandle = entity.objectHandle != null
        )
        val displayName = entity.name ?: activity.getString(R.string.photo_default_name)
        val dialogView = activity.layoutInflater.inflate(R.layout.dialog_delete_photo, null)
        val cameraDeleteBox = dialogView.findViewById<View>(R.id.cameraDeleteBox)
        val deleteOnCameraCheck = dialogView.findViewById<CheckBox>(R.id.deleteOnCameraCheck)
        val blockerHint = dialogView.findViewById<TextView>(R.id.cameraDeleteHint)
        val canDeleteOnCamera = blocker == null
        val rememberedDeleteOnCamera = appSettings.deleteOnCamera
        deleteOnCameraCheck.isChecked = initialDeleteOnCameraChecked(
            canDeleteOnCamera = canDeleteOnCamera,
            rememberedDeleteOnCamera = rememberedDeleteOnCamera
        )
        deleteOnCameraCheck.isEnabled = canDeleteOnCamera
        if (canDeleteOnCamera) {
            cameraDeleteBox.setBackgroundResource(R.drawable.bg_camera_delete_box)
            deleteOnCameraCheck.setTextColor(ContextCompat.getColor(activity, R.color.danger_text))
            blockerHint.visibility = View.GONE
        } else {
            cameraDeleteBox.setBackgroundResource(R.drawable.bg_camera_delete_box_disabled)
            deleteOnCameraCheck.setTextColor(
                ContextCompat.getColor(activity, R.color.darkroom_text_muted)
            )
            blockerHint.setText(cameraDeleteBlockerMessage(blocker))
            blockerHint.visibility = View.VISIBLE
        }

        AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.dialog_delete_title_named, displayName))
            .setView(dialogView)
            .setPositiveButton(activity.getString(R.string.dialog_delete_confirm)) { _, _ ->
                if (canDeleteOnCamera) {
                    appSettings.deleteOnCamera = deleteOnCameraCheck.isChecked
                }
                deleteCurrent(pendingDelete, deleteOnCameraCheck.isChecked)
            }
            .setNegativeButton(activity.getString(R.string.dialog_cancel), null)
            .show()
    }

    /**
     * Deletes the photo captured when the confirmation dialog opened.
     *
     * The pager index is never trusted after the dialog opens: the current list is re-resolved
     * by photoId and the row identity is checked again. If the list changed so the selected
     * photo is gone or another row now occupies that id/path/handle, nothing is deleted.
     * Duplicate/concurrent confirmations for the same photo id are ignored.
     *
     * When [deleteOnCamera] is set the camera's copy goes first: if the camera refuses,
     * nothing is deleted locally and the reason is shown, so the user can retry instead of
     * losing the only copy they can still see.
     */
    private fun deleteCurrent(pendingDelete: PendingPhotoDelete, deleteOnCamera: Boolean) {
        if (!photoDeleteGate.tryBegin(pendingDelete.photoId)) return
        val currentPhotos = (0 until photoCount()).mapNotNull { photoAt(it) }
        val entity = resolvePendingPhotoDelete(currentPhotos, pendingDelete)
        if (entity == null) {
            photoDeleteGate.finish(pendingDelete.photoId)
            showFeedback(activity.getString(R.string.toast_delete_failed))
            return
        }
        val displayName = entity.name ?: activity.getString(R.string.photo_default_name)

        showFeedback(activity.getString(R.string.toast_deleting, displayName))

        scope.launch {
            try {
                if (deleteOnCamera) {
                    val objectHandle = entity.objectHandle
                    if (objectHandle == null) {
                        showFeedback(activity.getString(R.string.camera_delete_failed_not_found))
                        return@launch
                    }
                    val localFile = java.io.File(entity.path)
                    val request = CameraDeleteRequest(
                        photoId = entity.id,
                        objectHandle = objectHandle,
                        localPath = entity.path,
                        localName = entity.name,
                        localSizeBytes = if (localFile.isFile) localFile.length() else null,
                    )
                    val result = connectionController.deleteOnCamera(request)
                    val failureMessage = cameraDeleteFailureMessage(result)
                    if (failureMessage != null) {
                        Timber.w("deleteOnCamera refused: %s", result)
                        showFeedback(activity.getString(failureMessage))
                        return@launch
                    }
                }
                deleteLocalCopy(entity, displayName)
            } finally {
                photoDeleteGate.finish(pendingDelete.photoId)
            }
        }
    }

    /**
     * Removes one photo from the cache, the filesystem and the library.
     */
    private suspend fun deleteLocalCopy(entity: PhotoEntity, displayName: String) {
        withContext(Dispatchers.IO) {
            try {
                // Remove from cache
                onInvalidatePreviewCaches(entity.path)

                // Delete physical file and any rendered editor preview caches
                val file = File(entity.path)
                val fileDeleted = if (file.exists()) file.delete() else true
                clearPhotoEditCacheDir(activity.cacheDir, entity.id)
                // The Room cascade below removes the edit row without going through
                // RoomEditStore.deleteEditForPhoto, so the external AI payloads are cleared here.
                AiAssetStore(activity.filesDir).deletePhotoAssets(entity.id)

                // Remove from database
                dao.delete(entity)

                withContext(Dispatchers.Main) {
                    if (fileDeleted) {
                        showFeedback(activity.getString(R.string.toast_deleted, displayName))
                    } else {
                        showFeedback(activity.getString(R.string.toast_delete_failed))
                    }
                }
            } catch (e: Exception) {
                Timber.e(e, "deleteLocalCopy failed")
                withContext(Dispatchers.Main) {
                    showFeedback(activity.getString(R.string.toast_delete_failed))
                }
            }
        }
    }
}
