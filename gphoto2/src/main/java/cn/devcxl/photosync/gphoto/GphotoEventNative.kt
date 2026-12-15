package cn.devcxl.photosync.gphoto

/**
 * Native seam for the shared libgphoto2 event source.
 *
 * The production implementation calls the public `gp_camera_wait_for_event` entry point and
 * serialises one typed frame. Tests substitute a fake frame producer so the wire contract can
 * be pinned without a camera or the native library.
 */
internal interface GphotoEventNative {
    /** Waits up to [timeoutMs] for one camera event and returns its typed frame. */
    fun waitForEvent(timeoutMs: Int): String
}

/**
 * JNI implementation backed by `gphoto2_session.c`.
 *
 * The driver probe module also loads this library; `System.loadLibrary` is idempotent, so the
 * session and event entry points can share the same process-level native image.
 */
internal object Gphoto2EventNative : GphotoEventNative {
    init {
        System.loadLibrary("gphoto2_driver_probe")
    }

    override fun waitForEvent(timeoutMs: Int): String = sessionWaitEvent(timeoutMs)

    @JvmStatic
    private external fun sessionWaitEvent(timeoutMs: Int): String
}
