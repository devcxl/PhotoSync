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
import cn.devcxl.photosync.data.sync.SyncRecordStore
import cn.devcxl.photosync.data.sync.classifyLegacySyncRecord
import cn.devcxl.photosync.data.sync.syncDeviceIdentity
import cn.devcxl.photosync.ptp.camera.SessionSyncRecords
import cn.devcxl.photosync.ptp.camera.SyncRecordBook
import cn.devcxl.photosync.ptp.detect.CameraDetector

/**
 * Resolves the new stack's record handling for a device that just connected.
 *
 * The seam exists so the connection controller never learns how a device key or the legacy
 * row is found, and so tests can drive the first-connect flow without Android USB.
 */
internal interface DeviceSyncRecords {
    suspend fun forDevice(deviceId: UsbPtpDeviceId): SessionSyncRecords?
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

    override suspend fun forDevice(deviceId: UsbPtpDeviceId): SessionSyncRecords? =
        withContext(ioDispatcher) {
            val device = usbManager.deviceList.values
                .firstOrNull { it.toUsbPtpDeviceId() == deviceId }
                ?: return@withContext null
            val serial = try {
                device.serialNumber
            } catch (e: SecurityException) {
                Timber.w(e, "No permission to read the camera serial; records stay device-agnostic")
                null
            }
            val deviceKey = try {
                CameraDetector(device).getDeviceUniqName()
            } catch (e: SecurityException) {
                Timber.w(e, "Unable to read the camera identity; sync records stay unavailable")
                return@withContext null
            }
            SessionSyncRecords(syncDeviceIdentity(deviceKey, serial), readLegacyRecord(device), book)
        }

    private fun readLegacyRecord(device: android.hardware.usb.UsbDevice): LegacySyncRecord = try {
        classifyLegacySyncRecord(SyncDeviceManager(device).getSyncDevice(device))
    } catch (e: Exception) {
        // Asking is always safe; baselining on a failed read would swallow the card.
        Timber.w(e, "Unable to read the legacy sync record; treating it as unreadable")
        LegacySyncRecord.Corrupt("read_failed")
    }
}
