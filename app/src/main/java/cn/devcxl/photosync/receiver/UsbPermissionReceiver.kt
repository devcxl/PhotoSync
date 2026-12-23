package cn.devcxl.photosync.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import cn.devcxl.photosync.App
import cn.devcxl.photosync.ptp.manager.ACTION_USB_PERMISSION
import timber.log.Timber

/**
 * Broadcast receiver that wakes the connection controller after a USB permission dialog.
 */
class UsbPermissionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_USB_PERMISSION) return
        // The extras are dropped by the immutable permission PendingIntent, so this
        // broadcast only wakes the controller, which re-checks UsbManager.hasPermission().
        Timber.d("USB permission result received, re-checking device permission")
        val app = context.applicationContext as? App
        app?.ptpDiagnosticStore?.record(tag = "usb", event = "permission_broadcast")
        app?.usbPtpConnectionController?.onUsbPermissionResult()
    }

}
