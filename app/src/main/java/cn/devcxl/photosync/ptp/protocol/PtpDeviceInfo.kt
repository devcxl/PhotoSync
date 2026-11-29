package cn.devcxl.photosync.ptp.protocol

/**
 * The `DeviceInfo` dataset a camera returns for `GetDeviceInfo` (PIMA 15740 section 5.1.1).
 *
 * All 14 PIMA fields are retained so both the sync trigger policy and the USB/PTP diagnostic report
 * observe the complete camera capability declaration without re-reading the wire.
 */
internal class PtpDeviceInfo private constructor(
    val standardVersion: Int,
    val vendorExtensionId: Int,
    val vendorExtensionVersion: Int,
    val vendorExtensionDesc: String?,
    val functionalMode: Int,
    val operationsSupported: Set<Int>,
    val eventsSupported: Set<Int>,
    val devicePropertiesSupported: Set<Int>,
    val captureFormats: Set<Int>,
    val imageFormats: Set<Int>,
    val manufacturer: String?,
    val model: String?,
    val deviceVersion: String?,
    val serialNumber: String?,
) {
    fun supportsOperation(opcode: Int): Boolean = opcode in operationsSupported

    override fun toString(): String =
        "DeviceInfo(manufacturer=$manufacturer, model=$model, version=$deviceVersion)"

    companion object {
        fun parse(bytes: ByteArray): PtpDeviceInfo {
            val reader = PtpByteReader(bytes)
            val standardVersion = reader.u16()
            val vendorExtensionId = reader.u32()
            val vendorExtensionVersion = reader.u16()
            val vendorExtensionDesc = reader.string()
            val functionalMode = reader.u16()
            val operations = reader.u16Array()
            val events = reader.u16Array()
            val properties = reader.u16Array()
            val captureFormats = reader.u16Array()
            val imageFormats = reader.u16Array()
            val manufacturer = reader.string()
            val model = reader.string()
            val deviceVersion = reader.string()
            val serialNumber = if (reader.remaining > 0) reader.string() else null
            return PtpDeviceInfo(
                standardVersion = standardVersion,
                vendorExtensionId = vendorExtensionId,
                vendorExtensionVersion = vendorExtensionVersion,
                vendorExtensionDesc = vendorExtensionDesc,
                functionalMode = functionalMode,
                operationsSupported = operations.toSet(),
                eventsSupported = events.toSet(),
                devicePropertiesSupported = properties.toSet(),
                captureFormats = captureFormats.toSet(),
                imageFormats = imageFormats.toSet(),
                manufacturer = manufacturer,
                model = model,
                deviceVersion = deviceVersion,
                serialNumber = serialNumber,
            )
        }
    }
}
