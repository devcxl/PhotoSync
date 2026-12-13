package cn.devcxl.photosync.gphoto

/** The Android-owned USB descriptor and its lifetime. */
interface GphotoFdHandle {
    val fd: Int
    fun close()
}

/**
 * Owns the strict cleanup order: native `gp_camera_exit` must finish before the Android
 * `UsbDeviceConnection` is closed, because upstream deliberately skips libusb release/close
 * when an external sys device is set.
 */
class GphotoSessionRuntime internal constructor(
    private val session: GphotoSession,
    private val fdHandle: GphotoFdHandle,
    private val camlibDirectory: String,
    private val homeDirectory: String,
) : GphotoFileAccess {
    fun open(): GphotoSessionInfo = session.open(fdHandle.fd, camlibDirectory, homeDirectory)

    fun describe(): GphotoSessionInfo? = session.describe()

    override fun enumerate(refresh: Boolean): GphotoEnumeration = session.enumerate(refresh)

    override fun download(
        request: GphotoDownloadRequest,
        listener: GphotoTransferListener?,
    ): GphotoDownloadResult = session.download(request, listener)

    override fun cancelDownload() = session.cancelDownload()

    /** Returns the native close error, if any; the fd is always released afterwards. */
    fun close(): String? {
        var error: String? = null
        try {
            error = session.close()
        } finally {
            fdHandle.close()
        }
        return error
    }

    companion object {
        fun create(
            fdHandle: GphotoFdHandle,
            camlibDirectory: String,
            homeDirectory: String,
        ): GphotoSessionRuntime =
            GphotoSessionRuntime(GphotoSession(), fdHandle, camlibDirectory, homeDirectory)
    }
}
