package cn.devcxl.photosync.ptp.camera

import java.util.Locale

import cn.devcxl.photosync.BuildConfig

/**
 * Explicit single-photo acceptance mode, selected only by the standalone debug build.
 *
 * It never enables events, automatic polling/import, remote capture, deletion or camera
 * configuration writes. The only allowed write is the user's choice of exactly one JPEG from
 * the pending list, one at a time. This object is deliberately a build constant, not a
 * runtime setting, so a normal app can never enter it by mistake.
 */
internal object CameraManualMode {
    val enabled: Boolean get() = BuildConfig.GPHOTO2_MANUAL_DEVICE

    fun isJpeg(fileName: String?): Boolean {
        val lower = fileName?.lowercase(Locale.US) ?: return false
        return lower.endsWith(".jpg") || lower.endsWith(".jpeg")
    }
}
