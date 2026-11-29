package cn.devcxl.photosync.ptp.diagnostics

/** Snapshot of one USB endpoint attached to a [UsbInterfaceSnapshot]. */
data class UsbEndpointSnapshot(
    val address: Int,
    val direction: String,
    val type: String,
    val maxPacketSize: Int
)

/** Snapshot of one USB interface descriptor attached to a [UsbDeviceSnapshot]. */
data class UsbInterfaceSnapshot(
    val id: Int,
    val interfaceClass: Int,
    val interfaceSubclass: Int,
    val interfaceProtocol: Int,
    val endpoints: List<UsbEndpointSnapshot>
)

/**
 * Snapshot of one mounted USB device, including devices not recognized as supported cameras.
 *
 * [serialNumber] must remain `null` whenever [hasPermission] is `false` so API 29+ never touches
 * `UsbDevice.serialNumber` without USB permission.
 */
data class UsbDeviceSnapshot(
    val busName: String,
    val vendorId: Int,
    val productId: Int,
    val bcdVersion: String?,
    val deviceClass: Int,
    val deviceSubclass: Int,
    val deviceProtocol: Int,
    val manufacturerName: String?,
    val productName: String?,
    val hasPermission: Boolean,
    val isSupportedCamera: Boolean,
    val serialNumber: String?,
    val interfaces: List<UsbInterfaceSnapshot>
)

/**
 * Explicit whitelist of static environment facts included in `environment.txt` at export time.
 *
 * Cloud credentials, user asset filenames and photo library records are intentionally absent.
 */
data class DiagnosticEnvironmentSnapshot(
    val appVersionName: String,
    val appVersionCode: Long,
    val buildType: String,
    val androidSdkInt: Int,
    val androidRelease: String,
    val deviceManufacturer: String,
    val deviceModel: String,
    val primaryAbi: String,
    val libRawVersion: String,
    val autoFollowEnabled: Boolean,
    val deleteOnCamera: Boolean,
    val keepScreenOn: Boolean,
    val livePresetEnabled: Boolean,
    val livePresetApplyAi: Boolean,
    val usbDevices: List<UsbDeviceSnapshot>,
    val generatedAtUtc: String
)
