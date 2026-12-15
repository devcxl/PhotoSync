package cn.devcxl.photosync.ptp.manager

import android.content.Context
import android.hardware.usb.UsbManager

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.data.AppDatabase
import cn.devcxl.photosync.data.sync.LegacySyncRecord
import cn.devcxl.photosync.data.sync.RoomSyncRecordStore
import cn.devcxl.photosync.data.sync.SyncDeviceIdentity
import cn.devcxl.photosync.data.sync.SyncRecordStore
import cn.devcxl.photosync.data.sync.classifyLegacySyncRecord
import cn.devcxl.photosync.data.sync.isPlaceholderSerial
import cn.devcxl.photosync.data.sync.syncDeviceIdentity
import cn.devcxl.photosync.ptp.camera.SessionSyncRecords
import cn.devcxl.photosync.ptp.camera.SyncRecordBook

/**
 * Resolves the new stack's record handling for a device that just connected.
 *
 * The seam exists so the connection controller never learns how a device key or the legacy
 * row is found, and so tests can drive the first-connect flow without Android USB.
 */
internal interface DeviceSyncRecords {
    /**
     * Resolves records for [deviceId].
     *
     * [ptpSerial] is the active session's PTP DeviceInfo.SerialNumber when the stack can
     * report it. It is only a fallback for a missing/placeholder USB serial.
     */
    suspend fun forDevice(deviceId: UsbPtpDeviceId, ptpSerial: String? = null): SessionSyncRecords?
}

private const val PTP_SERIAL_KEY_HEX = "0123456789abcdef"

/**
 * Encodes a PTP serial into a distinct key namespace.
 *
 * USB-derived keys keep the old `${manufacturer}_${product}_<usb serial>` format so existing
 * rows stay readable. A PTP serial is hex-encoded under an explicit `ptp:` prefix, so the
 * same string arriving from two different sources can never map to one persistent ledger.
 */
internal fun ptpSerialKeyToken(serial: String): String {
    val bytes = serial.toByteArray(Charsets.UTF_8)
    return buildString(bytes.size * 2 + 4) {
        append("ptp:")
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            append(PTP_SERIAL_KEY_HEX[value ushr 4])
            append(PTP_SERIAL_KEY_HEX[value and 0x0F])
        }
    }
}

/**
 * Chooses the camera identity used for the sync ledger.
 *
 * A real USB descriptor serial always wins and keeps the legacy key format. When it is
 * unavailable (permission denied, absent, blank, or an all-zero/placeholder value), a real
 * PTP DeviceInfo serial is used instead under the separate `ptp:<hex>` key namespace so the
 * same string from USB and PTP sources cannot share one ledger. If neither is usable the
 * identity stays unstable and the legacy fallback key format is retained.
 */
internal fun resolveSyncDeviceIdentity(
    manufacturer: String?,
    product: String?,
    usbSerial: String?,
    usbSerialFailed: Boolean,
    vendorId: Int,
    productId: Int,
    ptpSerial: String?,
): SyncDeviceIdentity {
    val usableUsb = usbSerial?.takeUnless { isPlaceholderSerial(it) }
    if (usableUsb != null) {
        return syncDeviceIdentity(
            deviceKey = "${manufacturer}_${product}_${usableUsb}",
            serial = usableUsb,
        )
    }
    val usablePtp = ptpSerial?.takeUnless { isPlaceholderSerial(it) }
    if (usablePtp != null) {
        return syncDeviceIdentity(
            deviceKey = "${manufacturer}_${product}_${ptpSerialKeyToken(usablePtp)}",
            serial = usablePtp,
        )
    }
    val fallbackToken = if (usbSerialFailed) {
        "no-permission-${vendorId}:${productId}"
    } else {
        usbSerial.toString()
    }
    return syncDeviceIdentity(
        deviceKey = "${manufacturer}_${product}_${fallbackToken}",
        serial = null,
    )
}

/**
 * Production [DeviceSyncRecords]: the legacy device key and row from the current stack, the
 * new records from the app database.
 *
 * A device key that cannot be derived means "no records", not "no record": baselining a
 * device we failed to identify would silently accept the card. The same holds for a legacy
 * row that cannot be read — it is reported as corrupt so the first connect asks.
 */
internal class AndroidDeviceSyncRecords(
    context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    store: SyncRecordStore? = null,
) : DeviceSyncRecords {
    private val appContext = context.applicationContext
    private val usbManager = appContext.getSystemService(Context.USB_SERVICE) as UsbManager
    private val book: SyncRecordBook by lazy {
        SyncRecordBook(
            store ?: RoomSyncRecordStore(AppDatabase.getInstance(appContext).syncRecordDao())
        )
    }

    override suspend fun forDevice(deviceId: UsbPtpDeviceId, ptpSerial: String?): SessionSyncRecords? =
        withContext(ioDispatcher) {
            val device = usbManager.deviceList.values
                .firstOrNull { it.toUsbPtpDeviceId() == deviceId }
                ?: return@withContext null
            var usbSerialFailed = false
            val usbSerial = try {
                device.serialNumber
            } catch (e: SecurityException) {
                usbSerialFailed = true
                Timber.w(e, "No permission to read the USB camera serial; trying the PTP serial")
                null
            }
            val identity = try {
                resolveSyncDeviceIdentity(
                    manufacturer = device.manufacturerName,
                    product = device.productName,
                    usbSerial = usbSerial,
                    usbSerialFailed = usbSerialFailed,
                    vendorId = device.vendorId,
                    productId = device.productId,
                    ptpSerial = ptpSerial,
                )
            } catch (e: SecurityException) {
                Timber.w(e, "Unable to read the camera identity; sync records stay unavailable")
                return@withContext null
            }
            SessionSyncRecords(identity, readLegacyRecord(device), book)
        }

    private fun readLegacyRecord(device: android.hardware.usb.UsbDevice): LegacySyncRecord = try {
        classifyLegacySyncRecord(SyncDeviceManager(device).getSyncDevice(device))
    } catch (e: Exception) {
        // Asking is always safe; baselining on a failed read would swallow the card.
        Timber.w(e, "Unable to read the legacy sync record; treating it as unreadable")
        LegacySyncRecord.Corrupt("read_failed")
    }
}
