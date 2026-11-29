package cn.devcxl.photosync.receiver

import java.util.Locale

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.widget.Toast

import timber.log.Timber

import cn.devcxl.photosync.App
import cn.devcxl.photosync.R
import cn.devcxl.photosync.ptp.detect.isSupportedCamera
import cn.devcxl.photosync.ptp.detect.toUsbDeviceTraits
import cn.devcxl.photosync.ptp.diagnostics.AndroidDiagnosticSnapshotCollector
import cn.devcxl.photosync.ptp.diagnostics.recordUsbEnumeration

/**
 * Broadcast receiver that listens for USB device attach/detach events.
 *
 * Attaching a camera only refreshes the attached-camera list: opening a session is the
 * user's call, so this receiver never connects.
 */
class UsbReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
        val app = context.applicationContext as? App
        val controller = app?.usbPtpConnectionController
        // Stay quiet for devices this app cannot open: a hub or a card reader is not
        // PhotoSync's business.
        val isCamera = device != null && isSupportedCamera(device.toUsbDeviceTraits())
        when (intent.action) {
            UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                Timber.d("USB device attached: %s", intent)
                recordUsbBroadcast(context, app, "attached", device, isCamera)
                controller?.refreshAvailableCameras()
                if (isCamera) {
                    Toast.makeText(context, context.getString(R.string.usb_inserted), Toast.LENGTH_SHORT).show()
                }
            }
            UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                Timber.d("USB device detached: %s", intent)
                recordUsbBroadcast(context, app, "detached", device, isCamera)
                controller?.onUsbDetached(device)
                if (isCamera) {
                    Toast.makeText(context, context.getString(R.string.usb_removed), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun recordUsbBroadcast(
        context: Context,
        app: App?,
        action: String,
        device: UsbDevice?,
        isCamera: Boolean
    ) {
        val sink = app?.ptpDiagnosticStore ?: return
        val fields = linkedMapOf<String, Any?>(
            "action" to action,
            "camera" to isCamera
        )
        if (device != null) {
            fields["bus"] = sink.sanitizer.sanitizeUsbBusName(device.deviceName)
            fields["vid"] = "0x%04x".format(Locale.US, device.vendorId)
            fields["pid"] = "0x%04x".format(Locale.US, device.productId)
            fields["class"] = "${device.deviceClass}/${device.deviceSubclass}/${device.deviceProtocol}"
        }
        sink.record(tag = "usb", event = "broadcast", fields = fields)
        val manager = context.applicationContext.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return
        val mounted = manager.deviceList.values
            .sortedBy { it.deviceName }
            .map { AndroidDiagnosticSnapshotCollector.snapshotUsbDevice(manager, it) }
        sink.recordUsbEnumeration("broadcast_$action", mounted)
    }
}
