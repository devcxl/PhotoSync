package cn.devcxl.photosync.ptp.detect

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice

/**
 * The USB descriptors that decide whether a device looks like a camera.
 *
 * Held separately from [UsbDevice] so the decision can be unit tested on the JVM.
 */
internal data class UsbDeviceTraits(
    val deviceClass: Int,
    val interfaceClasses: List<Int>,
    val vendorId: Int
)

internal fun UsbDevice.toUsbDeviceTraits(): UsbDeviceTraits {
    return UsbDeviceTraits(
        deviceClass = deviceClass,
        interfaceClasses = (0 until interfaceCount).map { getInterface(it).interfaceClass },
        vendorId = vendorId
    )
}

/**
 * Whether the device is a camera we may speak PTP to.
 *
 * When interface descriptors are present, interface classes are authoritative so a device with
 * vendor-specific device class (255) but only Mass Storage / UVC interfaces cannot slip through.
 * Non-PTP modes such as Mass Storage (8), Video/UVC (14) or Audio (1) are rejected even for
 * known camera vendors.
 */
internal fun isSupportedCamera(traits: UsbDeviceTraits): Boolean {
    if (traits.interfaceClasses.isNotEmpty()) {
        if (UsbConstants.USB_CLASS_STILL_IMAGE in traits.interfaceClasses) {
            return true
        }
        return traits.vendorId in CameraDetector.supportedVendorIds &&
            UsbConstants.USB_CLASS_VENDOR_SPEC in traits.interfaceClasses
    }
    if (traits.deviceClass == UsbConstants.USB_CLASS_STILL_IMAGE) {
        return true
    }
    return traits.vendorId in CameraDetector.supportedVendorIds &&
        traits.deviceClass == UsbConstants.USB_CLASS_VENDOR_SPEC
}

/**
 * Explains why a device from a known camera vendor was rejected as a non-PTP USB mode,
 * or returns `null` when the device is a supported camera or not from a known camera vendor.
 */
internal fun nonPtpRejectionReason(traits: UsbDeviceTraits): String? {
    if (isSupportedCamera(traits) || traits.vendorId !in CameraDetector.supportedVendorIds) {
        return null
    }
    val classes = traits.interfaceClasses + traits.deviceClass
    return when {
        UsbConstants.USB_CLASS_MASS_STORAGE in classes -> "non_ptp_mass_storage"
        UsbConstants.USB_CLASS_VIDEO in classes -> "non_ptp_usb_streaming"
        UsbConstants.USB_CLASS_AUDIO in classes -> "non_ptp_audio"
        else -> "non_ptp_usb_mode"
    }
}

/** Descriptor summary for one USB interface considered as a PTP bulk carrier. */
internal data class PtpInterfaceCandidate(
    val index: Int,
    val interfaceClass: Int,
    val hasBulkOut: Boolean,
    val hasBulkIn: Boolean
)

/**
 * Picks the interface index that carries PTP traffic.
 *
 * Still-Image (class 6) always wins when present; otherwise only a Vendor-Specific (class 255)
 * interface with both bulk directions is accepted. Non-PTP bulk interfaces such as Mass Storage
 * (class 8) are never selected as a fallback.
 */
internal fun selectPtpInterfaceIndex(candidates: List<PtpInterfaceCandidate>): Int? {
    var vendorFallback: Int? = null
    for (candidate in candidates) {
        if (!candidate.hasBulkOut || !candidate.hasBulkIn) {
            continue
        }
        if (candidate.interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE) {
            return candidate.index
        }
        if (candidate.interfaceClass == UsbConstants.USB_CLASS_VENDOR_SPEC && vendorFallback == null) {
            vendorFallback = candidate.index
        }
    }
    return vendorFallback
}
