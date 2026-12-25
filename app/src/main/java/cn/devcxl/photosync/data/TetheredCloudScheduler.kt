package cn.devcxl.photosync.data

/**
 * Enqueues the automatic remote AI edit of a freshly committed tethered photo.
 *
 * Implementations must return immediately without holding the ingest mutex: the local preset preview
 * is already committed and the camera's next download must not wait for the cloud request.
 */
fun interface TetheredCloudScheduler {

    /**
     * Schedules the whole-image cloud edit for [photoId].
     *
     * @param templateId Stable id of the prompt template carried by the active live preset.
     * @param sourcePath Path of the original downloaded photo.
     * @param isRaw True when the downloaded file is a RAW decoded through `:libraw`.
     */
    fun schedule(photoId: Long, templateId: String, sourcePath: String, isRaw: Boolean)
}
