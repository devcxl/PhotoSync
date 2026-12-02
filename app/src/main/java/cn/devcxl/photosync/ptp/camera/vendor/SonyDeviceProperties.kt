package cn.devcxl.photosync.ptp.camera.vendor

import cn.devcxl.photosync.ptp.camera.PtpSession
import cn.devcxl.photosync.ptp.protocol.PtpByteReader
import cn.devcxl.photosync.ptp.protocol.PtpDeviceException
import cn.devcxl.photosync.ptp.protocol.PtpProtocolException

/**
 * One device-property descriptor from Sony's `SDIO_GetAllExtDevicePropInfo` (0x9209).
 *
 * Only the fields the PC-transfer path acts on are kept: the identity of the property,
 * whether it is writable, and its current scalar value. Enumeration/range details are
 * consumed so the next descriptor stays aligned but are not otherwise used.
 */
internal data class SonyPropertyValue(
    val code: Int,
    val dataType: Int,
    val getSet: Int,
    val isEnabled: Boolean,
    val currentValue: Long,
    val formFlag: Int,
)

/**
 * Parser for Sony's all-properties dataset.
 *
 * The wire layout is the SDK's `SDIDevicePropInfoDataset` sequence:
 * a UINT64 entry count, then for every entry
 * `code(2) type(2) getSet(1) enabled(1) default(T) current(T) form(1)` followed by the
 * form payload. Version 3.00 enumerations carry a second support list; version 2.00 does
 * not, so the negotiated protocol version is required to walk the blob correctly.
 */
internal object SonyDeviceProperties {
    private const val HEADER_BYTES = 8
    private const val MAX_PROPERTIES = 1024
    private const val TYPE_STRING = 0xffff
    private const val TYPE_ARRAY_FIRST = 0x4001
    private const val TYPE_ARRAY_LAST = 0x400a
    private const val FORM_RANGE = 1
    private const val FORM_ENUMERATION = 2

    /** Reads and parses one 0x9209 response. The session must be open. */
    fun read(session: PtpSession, protocolVersion: Int): Map<Int, SonyPropertyValue> {
        val exchange = session.transactForData(SonyOp.GET_ALL_EXTENDED_DEVICE_PROP_INFO)
        if (!exchange.response.isOk) {
            throw PtpDeviceException(
                exchange.response.code,
                "SDIO_GetAllExtDevicePropInfo rejected"
            )
        }
        val payload = exchange.data
            ?: throw PtpProtocolException("SDIO_GetAllExtDevicePropInfo returned no dataset")
        return parse(payload, protocolVersion)
    }

    /** Parses the payload without touching the transport, for tests and diagnostics. */
    fun parse(data: ByteArray, protocolVersion: Int): Map<Int, SonyPropertyValue> {
        if (data.size < HEADER_BYTES) {
            return emptyMap()
        }
        val reader = DatasetReader(data)
        val count = reader.u32AsLong()
        reader.skip(4)
        if (count > MAX_PROPERTIES || count > reader.remaining / 8) {
            throw PtpProtocolException(
                "Sony property dataset declares $count entries in ${data.size} bytes"
            )
        }
        val properties = LinkedHashMap<Int, SonyPropertyValue>(count.toInt())
        repeat(count.toInt()) {
            val code = reader.u16()
            val type = reader.u16()
            val getSet = reader.u8()
            val enabled = reader.u8() != 0
            reader.skipValue(type)
            val current = reader.readValue(type)
            val form = reader.u8()
            when (form) {
                FORM_RANGE -> {
                    val scalar = scalarType(type)
                    reader.skipValue(scalar)
                    reader.skipValue(scalar)
                    reader.skipValue(scalar)
                }

                FORM_ENUMERATION -> {
                    val first = reader.u16()
                    repeat(first) { reader.skipValue(scalarType(type)) }
                    if (protocolVersion >= SonyProtocol.V3) {
                        val second = reader.u16()
                        repeat(second) { reader.skipValue(scalarType(type)) }
                    }
                }
            }
            properties[code] = SonyPropertyValue(code, type, getSet, enabled, current, form)
        }
        return properties
    }

    private fun scalarType(type: Int): Int {
        if (type in TYPE_ARRAY_FIRST..TYPE_ARRAY_LAST) {
            return type - 0x4000
        }
        if (type == TYPE_STRING || type in 0x0001..0x000a) {
            return type
        }
        throw PtpProtocolException("Sony property dataset uses unknown data type 0x%04x".format(type))
    }

    private class DatasetReader(data: ByteArray) {
        private val reader = PtpByteReader(data)

        val remaining: Int get() = reader.remaining

        fun u8(): Int = reader.u8()
        fun u16(): Int = reader.u16()
        fun u32AsLong(): Long = reader.u32AsLong()
        fun skip(count: Int) = reader.skip(count)

        fun readValue(type: Int): Long = when (type) {
            TYPE_STRING -> {
                reader.string()
                0L
            }

            in TYPE_ARRAY_FIRST..TYPE_ARRAY_LAST -> {
                skipArray(type - 0x4000)
                0L
            }

            else -> readScalar(type)
        }

        fun skipValue(type: Int) {
            readValue(type)
        }

        private fun skipArray(scalarType: Int) {
            val count = reader.u32AsLong()
            if (count > remaining) {
                throw PtpProtocolException("Sony property array declares $count elements with $remaining bytes left")
            }
            repeat(count.toInt()) {
                readScalar(scalarType)
            }
        }

        private fun readScalar(type: Int): Long = when (type) {
            0x0001 -> signExtend(reader.u8(), 8)
            0x0002 -> reader.u8().toLong()
            0x0003 -> signExtend(reader.u16(), 16)
            0x0004 -> reader.u16().toLong()
            0x0005 -> signExtend(reader.u32(), 32)
            0x0006 -> reader.u32AsLong()
            0x0007, 0x0008 -> reader.u64()
            0x0009, 0x000a -> {
                reader.skip(16)
                0L
            }

            else -> throw PtpProtocolException(
                "Sony property dataset uses unknown scalar type 0x%04x".format(type)
            )
        }

        private fun signExtend(value: Int, bits: Int): Long {
            val raw = value.toLong() and ((1L shl bits) - 1L)
            val sign = 1L shl (bits - 1)
            return if (raw and sign != 0L) raw - (1L shl bits) else raw
        }
    }
}
