package cn.devcxl.photosync.activity

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

import cn.devcxl.photosync.ptp.manager.PendingPhoto
import cn.devcxl.photosync.ptp.manager.UsbPtpConnectionController

/**
 * Reads the confirmation queue straight from the process-owned controller.
 *
 * There is no cached copy and no global binding: the activity resolves the controller from `App`,
 * maps the manager-layer entries at this boundary, and delegates both decisions unchanged.
 */
internal class ControllerPendingPhotosSource(
    private val controller: UsbPtpConnectionController
) : PendingPhotosSource {

    override val pendingPhotos: Flow<List<PendingPhotoItem>> =
        controller.pendingPhotos.map { photos -> photos.map(::toPendingPhotoItem) }

    override fun currentPendingIds(): Set<String> =
        controller.pendingPhotos.value.mapTo(LinkedHashSet()) { it.id }

    override suspend fun importPendingPhotos(ids: Set<String>): Boolean =
        controller.importPendingPhotos(ids)

    override suspend fun markPendingPhotosHandled(ids: Set<String>): Boolean =
        controller.markPendingPhotosHandled(ids)
}

/** Maps a manager-layer queue entry to the screen's presentation model. */
internal fun toPendingPhotoItem(photo: PendingPhoto): PendingPhotoItem = PendingPhotoItem(
    id = photo.id,
    name = photo.name,
    folder = photo.folder,
    sizeBytes = photo.sizeBytes,
    actionable = photo.actionable,
    downloadedWaitingForRecord = photo.downloadedWaitingForRecord
)
