package cn.devcxl.photosync.ptp.interfaces

/**
 * Signals that one object transfer attempt has left the active transfer state.
 *
 * Unlike [FileDownloadedListener], this is emitted for every exit (success, failure and
 * cancellation) and never commits the downloaded file. The new stack already ingests through
 * its own journal transaction, so this callback only ends UI transfer state.
 */
fun interface FileTransferFinishedListener {
    /**
     * @param success true only when the object transfer completed successfully; false for
     * failure or cancellation.
     */
    fun onFileTransferFinished(success: Boolean)
}
