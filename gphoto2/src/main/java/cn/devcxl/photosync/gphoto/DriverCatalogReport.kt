package cn.devcxl.photosync.gphoto

/**
 * Outcome of inspecting the libgphoto2 modules bundled in this installation.
 *
 * A failed inspection is data, not an exception: the connection gateway records it as a
 * diagnostic event and keeps working with the legacy protocol stack.
 */
data class DriverCatalogReport(
    val status: Status,
    val libraryVersion: String? = null,
    val cameraDriverCount: Int = 0,
    val portDriverCount: Int = 0,
    val cameraModels: List<String> = emptyList(),
    val camlibModules: List<String> = emptyList(),
    val iolibModules: List<String> = emptyList(),
    /** True only after the native probe independently loaded the approved usb1 iolib. */
    val iolibLoaded: Boolean = false,

    /** True only after the native probe disabled libusb device discovery for the no-device case. */
    val usbDiscoveryDisabled: Boolean = false,
    val detail: String? = null,
) {
    enum class Status(val wireName: String) {
        /** The pinned modules were present and the native probe enumerated them. */
        AVAILABLE("available"),

        /** The APK does not contain the expected native module set. */
        MODULES_MISSING("modules_missing"),

        /** The modules exist but loading or enumeration failed inside libgphoto2. */
        LOAD_FAILED("load_failed"),
    }
}
