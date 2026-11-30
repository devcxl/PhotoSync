package cn.devcxl.photosync.ptp.diagnostics

import java.util.Locale

import cn.devcxl.photosync.ptp.detect.UsbDeviceTraits
import cn.devcxl.photosync.ptp.detect.nonPtpRejectionReason

/**
 * Pure-JVM explicit sink for structured USB/PTP diagnostic events.
 *
 * Kept completely decoupled from `Timber` so unrelated application logs or legacy debug lines
 * cannot bypass the sanitize-on-write privacy gate. Callers outside production default to [NoOp].
 */
interface PtpDiagnosticSink {

    /** Sanitizer bound to the active installation salt, used when pre-fingerprinting serials. */
    val sanitizer: DiagnosticSanitizer

    /** Allocates a monotonically increasing connection session label (`s1`, `s2`, ...). */
    fun nextSessionTag(): String

    /**
     * Records one structured diagnostic event after applying sanitize-on-write formatting.
     *
     * Must never block the caller on disk I/O and must never throw on storage errors.
     */
    fun record(
        tag: String,
        event: String,
        fields: Map<String, Any?> = emptyMap(),
        error: Throwable? = null
    )

    /** Zero-overhead sink used by default in pure-JVM tests. */
    object NoOp : PtpDiagnosticSink {
        override val sanitizer: DiagnosticSanitizer = DiagnosticSanitizer(InMemoryDiagnosticSaltStore("noop"))
        override fun nextSessionTag(): String = "s0"
        override fun record(
            tag: String,
            event: String,
            fields: Map<String, Any?>,
            error: Throwable?
        ) = Unit
    }
}

/**
 * Records a full mounted-USB device enumeration (including unsupported devices, interfaces and
 * endpoints) into [this] diagnostic sink.
 */
internal fun PtpDiagnosticSink.recordUsbEnumeration(
    trigger: String,
    devices: List<UsbDeviceSnapshot>
) {
    record("usb", "enum", mapOf("trigger" to trigger, "count" to devices.size))
    devices.forEach { device ->
        val bus = sanitizer.sanitizeUsbBusName(device.busName)
        recordEnumeratedDevice(bus, device)
        device.interfaces.forEach { iface -> recordEnumeratedInterface(bus, iface) }
        if (!device.isSupportedCamera) {
            val traits = UsbDeviceTraits(
                deviceClass = device.deviceClass,
                interfaceClasses = device.interfaces.map { it.interfaceClass },
                vendorId = device.vendorId
            )
            val reason = nonPtpRejectionReason(traits)
            if (reason != null) {
                recordNonPtpDevice(
                    event = "camera_rejected",
                    sanitizedBus = bus,
                    vendorId = device.vendorId,
                    productId = device.productId,
                    reason = reason,
                    interfaceClasses = traits.interfaceClasses
                )
            }
        }
    }
}

/** Records a rejected or unusable non-PTP USB device with sanitized bus, VID/PID and classes. */
internal fun PtpDiagnosticSink.recordNonPtpDevice(
    event: String,
    sanitizedBus: String,
    vendorId: Int,
    productId: Int,
    reason: String,
    interfaceClasses: List<Int>,
) {
    val classes = interfaceClasses.joinToString(",") { it.toString() }.ifEmpty { "none" }
    record(
        tag = "usb",
        event = event,
        fields = linkedMapOf(
            "bus" to sanitizedBus,
            "vid" to "0x%04x".format(Locale.US, vendorId),
            "pid" to "0x%04x".format(Locale.US, productId),
            "reason" to reason,
            "iface_classes" to classes
        )
    )
}

private fun PtpDiagnosticSink.recordEnumeratedDevice(bus: String, device: UsbDeviceSnapshot) {
    record(
        tag = "usb",
        event = "enum_device",
        fields = linkedMapOf(
            "bus" to bus,
            "vid" to "0x%04x".format(Locale.US, device.vendorId),
            "pid" to "0x%04x".format(Locale.US, device.productId),
            "bcd" to device.bcdVersion,
            "class" to "${device.deviceClass}/${device.deviceSubclass}/${device.deviceProtocol}",
            "manufacturer" to device.manufacturerName,
            "product" to device.productName,
            "perm" to device.hasPermission,
            "camera" to device.isSupportedCamera,
            "serial" to sanitizer.formatSerialToken(device.hasPermission, device.serialNumber),
            "ifaces" to device.interfaces.size
        )
    )
}

private fun PtpDiagnosticSink.recordEnumeratedInterface(bus: String, iface: UsbInterfaceSnapshot) {
    val endpoints = iface.endpoints.joinToString(",") { ep ->
        "0x%02x:%s:%s:%d".format(Locale.US, ep.address, ep.direction, ep.type, ep.maxPacketSize)
    }.ifEmpty { "none" }
    record(
        tag = "usb",
        event = "enum_iface",
        fields = linkedMapOf(
            "bus" to bus,
            "id" to iface.id,
            "class" to "${iface.interfaceClass}/${iface.interfaceSubclass}/${iface.interfaceProtocol}",
            "endpoints" to endpoints
        )
    )
}
