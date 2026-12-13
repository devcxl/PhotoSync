package cn.devcxl.photosync.gphoto

import android.content.Context

import cn.devcxl.photosync.ptp.manager.CameraDriverCatalogProbe

/**
 * Debug/test implementation of the gateway's optional driver-catalog seam.
 *
 * This class is only present in debug builds, and only debug builds depend on the `:gphoto2`
 * module. Release builds have neither the class nor the native modules.
 */
class GphotoDriverCatalogProbe : CameraDriverCatalogProbe {

    override fun inspect(context: Context): Map<String, Any?> {
        val report = GphotoDriverCatalog.probe(context)
        return linkedMapOf(
            "status" to report.status.wireName,
            "version" to report.libraryVersion,
            "camera_drivers" to report.cameraDriverCount,
            "port_drivers" to report.portDriverCount,
            "iolib_loaded" to report.iolibLoaded,
            "usb_discovery" to if (report.usbDiscoveryDisabled) "disabled" else "enabled",
            "camlibs" to report.camlibModules.joinToString(","),
            "iolibs" to report.iolibModules.joinToString(","),
            "detail" to report.detail,
        )
    }
}
