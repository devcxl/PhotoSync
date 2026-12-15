package cn.devcxl.photosync.data

/**
 * Durable success marker for one new-stack import.
 *
 * [markCommitted] is invoked by [RoomTetheredPhotoCommitter] inside the same Room transaction
 * as the photo row (and its preset edit). An implementation that writes the import journal
 * therefore commits the photo and its success marker together: a rollback leaves neither, and
 * a committed photo always has a marker recovery can trust.
 */
fun interface ImportSuccessMarker {
    suspend fun markCommitted(photoId: Long)
}
