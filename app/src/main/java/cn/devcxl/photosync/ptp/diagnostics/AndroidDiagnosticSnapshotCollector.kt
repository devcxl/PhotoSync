package cn.devcxl.photosync.ptp.diagnostics

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbManager
import android.os.Build

import androidx.core.content.edit
import androidx.core.content.pm.PackageInfoCompat
import timber.log.Timber

import cn.devcxl.photosync.data.settings.AppSettings
import cn.devcxl.photosync.ptp.detect.isSupportedCamera
import cn.devcxl.photosync.ptp.detect.toUsbDeviceTraits
import cn.devcxl.photosync.wrapper.RawWrapper

/**
 * Installation-scoped [DiagnosticSaltStore] persisted in private `SharedPreferences`.
 */
class SharedPrefsDiagnosticSaltStore(context: Context) : DiagnosticSaltStore {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    override fun getSalt(): String {
        val existing = prefs.getString(KEY_SALT, null)
        if (!existing.isNullOrBlank()) return existing
        return rotateSalt()
    }

    @Synchronized
    override fun rotateSalt(): String {
        val fresh = generateDiagnosticSalt()
        prefs.edit { putString(KEY_SALT, fresh) }
        return fresh
    }

    companion object {
        const val PREFS_NAME = "photosync_ptp_diag_meta"
        private const val KEY_SALT = "serial_salt"
    }
}

/**
 * Collects the whitelisted static environment snapshot and live mounted USB device topology from
 * Android framework services without touching cloud credentials, user asset names or unauthorized
 * serial numbers.
 */
class AndroidDiagnosticSnapshotCollector(
    private val context: Context,
    private val appSettings: AppSettings
) {

    /** Captures a fresh [DiagnosticEnvironmentSnapshot] on the caller's thread. */
    fun collect(): DiagnosticEnvironmentSnapshot {
        val appContext = context.applicationContext
        val (versionName, versionCode) = readPackageVersion(appContext)
        val isDebuggable = (appContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        val tether = appSettings.snapshot()
        return DiagnosticEnvironmentSnapshot(
            appVersionName = versionName,
            appVersionCode = versionCode,
            buildType = if (isDebuggable) "debug" else "release",
            androidSdkInt = Build.VERSION.SDK_INT,
            androidRelease = Build.VERSION.RELEASE.orEmpty(),
            deviceManufacturer = Build.MANUFACTURER.orEmpty(),
            deviceModel = Build.MODEL.orEmpty(),
            primaryAbi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty(),
            libRawVersion = readLibRawVersion(),
            autoFollowEnabled = tether.autoFollowEnabled,
            deleteOnCamera = tether.deleteOnCamera,
            keepScreenOn = tether.keepScreenOn,
            livePresetEnabled = tether.livePresetEnabled,
            livePresetApplyAi = tether.livePresetApplyAi,
            usbDevices = collectMountedUsbDevices(appContext),
            generatedAtUtc = DiagnosticReportBundler.currentIsoUtc()
        )
    }

    /** Captures the current `UsbManager.deviceList` including unsupported devices. */
    fun collectMountedUsbDevices(appContext: Context = context.applicationContext): List<UsbDeviceSnapshot> {
        val manager = appContext.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return emptyList()
        return manager.deviceList.values
            .sortedBy { it.deviceName }
            .map { device -> snapshotUsbDevice(manager, device) }
    }

    /** Reads the app `versionName` for report headers and archive filenames. */
    fun readVersionName(): String = readPackageVersion(context.applicationContext).first

    private fun readPackageVersion(appContext: Context): Pair<String, Long> = try {
        val info = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
        val name = info.versionName?.takeIf { it.isNotBlank() } ?: "unknown"
        name to PackageInfoCompat.getLongVersionCode(info)
    } catch (error: PackageManager.NameNotFoundException) {
        Timber.w(error, "Package info unavailable while collecting diagnostic snapshot")
        "unknown" to 0L
    }

    private fun readLibRawVersion(): String = try {
        RawWrapper.version().takeIf { it.isNotBlank() } ?: "unknown"
    } catch (error: LinkageError) {
        Timber.d(error, "LibRaw native library unavailable in current runtime")
        "unavailable"
    }

    companion object {
        /** Builds a safe [UsbDeviceSnapshot], reading `serialNumber` only when permission is held. */
        internal fun snapshotUsbDevice(manager: UsbManager, device: UsbDevice): UsbDeviceSnapshot {
            val hasPermission = try {
                manager.hasPermission(device)
            } catch (error: SecurityException) {
                Timber.w(error, "UsbManager.hasPermission failed for diagnostic snapshot")
                false
            }
            val serial = if (hasPermission) {
                try {
                    device.serialNumber
                } catch (error: SecurityException) {
                    Timber.w(error, "serialNumber rejected despite hasPermission")
                    null
                }
            } else {
                null
            }
            val interfaces = (0 until device.interfaceCount).map { idx ->
                val usbInterface = device.getInterface(idx)
                val endpoints = (0 until usbInterface.endpointCount).map { epIdx ->
                    snapshotEndpoint(usbInterface.getEndpoint(epIdx))
                }
                UsbInterfaceSnapshot(
                    id = usbInterface.id,
                    interfaceClass = usbInterface.interfaceClass,
                    interfaceSubclass = usbInterface.interfaceSubclass,
                    interfaceProtocol = usbInterface.interfaceProtocol,
                    endpoints = endpoints
                )
            }
            return UsbDeviceSnapshot(
                busName = device.deviceName,
                vendorId = device.vendorId,
                productId = device.productId,
                bcdVersion = device.version,
                deviceClass = device.deviceClass,
                deviceSubclass = device.deviceSubclass,
                deviceProtocol = device.deviceProtocol,
                manufacturerName = device.manufacturerName,
                productName = device.productName,
                hasPermission = hasPermission,
                isSupportedCamera = isSupportedCamera(device.toUsbDeviceTraits()),
                serialNumber = serial,
                interfaces = interfaces
            )
        }

        private fun snapshotEndpoint(endpoint: UsbEndpoint): UsbEndpointSnapshot {
            val direction = if (endpoint.direction == UsbConstants.USB_DIR_IN) "IN" else "OUT"
            val type = when (endpoint.type) {
                UsbConstants.USB_ENDPOINT_XFER_BULK -> "BULK"
                UsbConstants.USB_ENDPOINT_XFER_INT -> "INT"
                UsbConstants.USB_ENDPOINT_XFER_ISOC -> "ISOC"
                UsbConstants.USB_ENDPOINT_XFER_CONTROL -> "CONTROL"
                else -> "TYPE_${endpoint.type}"
            }
            return UsbEndpointSnapshot(
                address = endpoint.address,
                direction = direction,
                type = type,
                maxPacketSize = endpoint.maxPacketSize
            )
        }
    }
}
