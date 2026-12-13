package cn.devcxl.photosync.gphoto

/** Test seam over the JNI session functions; production uses [Gphoto2SessionNative]. */
internal interface GphotoSessionNative {
    fun open(fd: Int, camlibDirectory: String, homeDirectory: String): String
    fun describe(): String
    fun close(): String
}

internal object Gphoto2SessionNative : GphotoSessionNative {
    override fun open(fd: Int, camlibDirectory: String, homeDirectory: String): String =
        Gphoto2Native.sessionOpen(fd, camlibDirectory, homeDirectory)

    override fun describe(): String = Gphoto2Native.sessionDescribe()

    override fun close(): String = Gphoto2Native.sessionClose()
}
