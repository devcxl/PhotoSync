package cn.devcxl.photosync.gphoto

/** Test seam over the JNI session functions; production uses [Gphoto2SessionNative]. */
internal interface GphotoSessionNative {
    fun open(fd: Int, camlibDirectory: String, homeDirectory: String): String
    fun describe(): String
    fun close(): String

    fun enumerate(refresh: Boolean): String =
        throw UnsupportedOperationException("this session native does not enumerate files")

    fun download(
        folder: String,
        name: String,
        stagingPath: String,
        listener: GphotoTransferListener?,
    ): String = throw UnsupportedOperationException("this session native does not download files")

    fun cancelDownload(): String =
        throw UnsupportedOperationException("this session native cannot cancel a download")
}

internal object Gphoto2SessionNative : GphotoSessionNative {
    override fun open(fd: Int, camlibDirectory: String, homeDirectory: String): String =
        Gphoto2Native.sessionOpen(fd, camlibDirectory, homeDirectory)

    override fun describe(): String = Gphoto2Native.sessionDescribe()

    override fun close(): String = Gphoto2Native.sessionClose()

    override fun enumerate(refresh: Boolean): String = Gphoto2Native.sessionEnumerate(refresh)

    override fun download(
        folder: String,
        name: String,
        stagingPath: String,
        listener: GphotoTransferListener?,
    ): String = Gphoto2Native.sessionDownload(folder, name, stagingPath, listener)

    override fun cancelDownload(): String = Gphoto2Native.sessionCancelDownload()
}
