package cn.devcxl.photosync.gphoto

/**
 * JNI bridge to the probe built by `scripts/build-gphoto-android.sh`.
 *
 * The native call sets `CAMLIBS`/`CAMLIBS_PREFIX` and `IOLIBS`/`IOLIBS_PREFIX` before asking
 * libgphoto2 to enumerate the flat `nativeLibraryDir`.
 */
internal object Gphoto2Native {
    init {
        System.loadLibrary("gphoto2_driver_probe")
    }

    @JvmStatic
    external fun probe(camlibDirectory: String): String

    @JvmStatic
    external fun sessionOpen(fd: Int, camlibDirectory: String, homeDirectory: String): String

    @JvmStatic
    external fun sessionDescribe(): String

    @JvmStatic
    external fun sessionClose(): String

    @JvmStatic
    external fun sessionEnumerate(refresh: Boolean): String

    @JvmStatic
    external fun sessionListObjectHandles(storageFolder: String?): String

    @JvmStatic
    external fun sessionListObjectHandleRefs(storageFolder: String?): String

    @JvmStatic
    external fun sessionGetObjectHandleDetail(storageId: Long, handle: Long): String

    @JvmStatic
    external fun sessionDownload(
        folder: String,
        name: String,
        stagingPath: String,
        listener: GphotoTransferListener?,
    ): String

    @JvmStatic
    external fun sessionDownloadByHandle(
        handle: Long,
        storageId: Long,
        objectFormat: Int,
        sizeBytes: Long,
        modifiedEpochSeconds: Long,
        nameHex: String,
        stagingPath: String,
        listener: GphotoTransferListener?,
    ): String

    @JvmStatic
    external fun sessionDeleteObjectByHandle(
        handle: Long,
        storageId: Long,
        objectFormat: Int,
        sizeBytes: Long,
        modifiedEpochSeconds: Long,
        nameHex: String,
        folderHex: String,
    ): String

    @JvmStatic
    external fun sessionCancelDownload(): String
}
