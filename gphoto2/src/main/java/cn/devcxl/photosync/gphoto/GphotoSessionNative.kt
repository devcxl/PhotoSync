package cn.devcxl.photosync.gphoto

/** Test seam over the JNI session functions; production uses [Gphoto2SessionNative]. */
internal interface GphotoSessionNative {
    fun open(fd: Int, camlibDirectory: String, homeDirectory: String): String
    fun describe(): String
    fun close(): String

    fun enumerate(refresh: Boolean): String =
        throw UnsupportedOperationException("this session native does not enumerate files")

    fun listObjectHandles(storageFolder: String?): String =
        throw UnsupportedOperationException("this session native does not list object handles")

    fun listObjectHandleRefs(storageFolder: String?): String =
        throw UnsupportedOperationException("this session native does not list lightweight handle refs")

    fun getObjectHandleDetail(storageId: Long, handle: Long): String =
        throw UnsupportedOperationException("this session native does not read object handle details")

    fun download(
        folder: String,
        name: String,
        stagingPath: String,
        listener: GphotoTransferListener?,
    ): String = throw UnsupportedOperationException("this session native does not download files")

    fun downloadByHandle(
        handle: Long,
        storageId: Long,
        objectFormat: Int,
        sizeBytes: Long,
        modifiedEpochSeconds: Long,
        nameHex: String,
        stagingPath: String,
        listener: GphotoTransferListener?,
    ): String = throw UnsupportedOperationException("this session native cannot download by handle")

    fun deleteObjectByHandle(
        handle: Long,
        storageId: Long,
        objectFormat: Int,
        sizeBytes: Long,
        modifiedEpochSeconds: Long,
        nameHex: String,
        folderHex: String,
    ): String = throw UnsupportedOperationException("this session native cannot delete by handle")

    fun cancelDownload(): String =
        throw UnsupportedOperationException("this session native cannot cancel a download")
}

internal object Gphoto2SessionNative : GphotoSessionNative {
    override fun open(fd: Int, camlibDirectory: String, homeDirectory: String): String =
        Gphoto2Native.sessionOpen(fd, camlibDirectory, homeDirectory)

    override fun describe(): String = Gphoto2Native.sessionDescribe()

    override fun close(): String = Gphoto2Native.sessionClose()

    override fun enumerate(refresh: Boolean): String = Gphoto2Native.sessionEnumerate(refresh)

    override fun listObjectHandles(storageFolder: String?): String =
        Gphoto2Native.sessionListObjectHandles(storageFolder)

    override fun listObjectHandleRefs(storageFolder: String?): String =
        Gphoto2Native.sessionListObjectHandleRefs(storageFolder)

    override fun getObjectHandleDetail(storageId: Long, handle: Long): String =
        Gphoto2Native.sessionGetObjectHandleDetail(storageId, handle)

    override fun download(
        folder: String,
        name: String,
        stagingPath: String,
        listener: GphotoTransferListener?,
    ): String = Gphoto2Native.sessionDownload(folder, name, stagingPath, listener)

    override fun downloadByHandle(
        handle: Long,
        storageId: Long,
        objectFormat: Int,
        sizeBytes: Long,
        modifiedEpochSeconds: Long,
        nameHex: String,
        stagingPath: String,
        listener: GphotoTransferListener?,
    ): String = Gphoto2Native.sessionDownloadByHandle(
        handle, storageId, objectFormat, sizeBytes, modifiedEpochSeconds,
        nameHex, stagingPath, listener,
    )

    override fun deleteObjectByHandle(
        handle: Long,
        storageId: Long,
        objectFormat: Int,
        sizeBytes: Long,
        modifiedEpochSeconds: Long,
        nameHex: String,
        folderHex: String,
    ): String = Gphoto2Native.sessionDeleteObjectByHandle(
        handle, storageId, objectFormat, sizeBytes, modifiedEpochSeconds, nameHex, folderHex,
    )

    override fun cancelDownload(): String = Gphoto2Native.sessionCancelDownload()
}
