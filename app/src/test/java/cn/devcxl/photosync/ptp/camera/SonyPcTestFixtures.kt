package cn.devcxl.photosync.ptp.camera

import cn.devcxl.photosync.ptp.protocol.PtpByteWriter
import cn.devcxl.photosync.ptp.protocol.PtpContainer
import cn.devcxl.photosync.ptp.protocol.PtpContainerHeader
import cn.devcxl.photosync.ptp.protocol.PtpOp
import cn.devcxl.photosync.ptp.protocol.PtpStatus
import cn.devcxl.photosync.ptp.transport.PtpBody
import cn.devcxl.photosync.ptp.transport.PtpTransport

internal data class SonyExchange(
    val opcode: Int,
    val params: List<Int>,
    var data: ByteArray? = null,
)

internal data class SonyPropertySpec(
    val code: Int,
    val dataType: Int,
    val current: Long,
    val default: Long = 0L,
)

/**
 * A scripted Sony PC Remote body.
 *
 * It answers the SDIO handshake, the all-properties blob and the fixed PC-transfer handle.
 * `shootingFileInfo` is mutable so a test can drive the ready edge; a successful `GetObject`
 * clears it, matching the camera releasing the RAM object after the host has read it.
 */
internal fun sonyPropertyBlob(vararg specs: SonyPropertySpec): ByteArray =
    sonyPropertyBlob(0x012c, *specs)

internal fun sonyPropertyBlob(protocolVersion: Int, vararg specs: SonyPropertySpec): ByteArray {
    val writer = PtpByteWriter(512)
    writer.u32(specs.size).u32(0)
    specs.forEach { spec ->
        writer.u16(spec.code).u16(spec.dataType).u8(1).u8(1)
        writeSonyScalar(writer, spec.dataType, spec.default)
        writeSonyScalar(writer, spec.dataType, spec.current)
        writer.u8(2)
        writer.u16(0)
        if (protocolVersion >= 0x012c) {
            writer.u16(0)
        }
    }
    return writer.build()
}

private fun writeSonyScalar(writer: PtpByteWriter, dataType: Int, value: Long) {
    when (dataType) {
        0x0002 -> writer.u8(value.toInt())
        0x0004 -> writer.u16(value.toInt())
        0x0006 -> writer.u32(value.toInt())
        else -> error("Unsupported test scalar 0x%04x".format(dataType))
    }
}

internal class SonyPcTestTransport(
    private val objectPayload: ByteArray,
    private val objectFilename: String = "DSC0001.JPG",
    var shootingFileInfo: Int = 0x8000,
    private val includeImageId: Boolean = false,
    var imageId: Long = 1L,
    queuedObjects: List<Pair<String, ByteArray>>? = null,
) : PtpTransport {

    private val objectQueue = ArrayDeque<Pair<String, ByteArray>>(
        queuedObjects ?: listOf(objectFilename to objectPayload)
    )
    private var currentObject: Pair<String, ByteArray> = objectQueue.first()

    val exchanges = mutableListOf<SonyExchange>()
    var downloads: Int = 0
        private set

    private val headers = ArrayDeque<PtpContainerHeader>()
    private val bodies = ArrayDeque<ByteArray>()
    private var pendingExchange: SonyExchange? = null

    override fun writeContainer(bytes: ByteArray) {
        val header = PtpContainerHeader.parse(bytes)
        if (header.type != PtpContainer.TYPE_COMMAND) {
            if (header.type == PtpContainer.TYPE_DATA) {
                pendingExchange?.data = bytes.copyOfRange(PtpContainer.HEADER_BYTES, header.length)
                pendingExchange = null
            }
            return
        }
        val params = readParams(bytes, header)
        val exchange = SonyExchange(header.code, params)
        exchanges += exchange
        pendingExchange = exchange

        when (header.code) {
            PtpOp.GET_DEVICE_INFO -> enqueueDataAndOk(header.code, header.transactionId, deviceInfoBytes())
            PtpOp.OPEN_SESSION, PtpOp.CLOSE_SESSION -> enqueueResponse(PtpStatus.OK, header.transactionId)
            SonyVendor.SDIO_CONNECT ->
                enqueueDataAndOk(header.code, header.transactionId, ByteArray(8))

            SonyVendor.GET_EXTENDED_DEVICE_INFO -> enqueueDataAndOk(
                header.code,
                header.transactionId,
                PtpByteWriter().u16(0x012c).u32(0).u32(0).build(),
            )

            SonyVendor.SET_EXTENDED_DEVICE_PROP_VALUE, SonyVendor.CONTROL_DEVICE ->
                enqueueResponse(PtpStatus.OK, header.transactionId)

            SonyVendor.GET_ALL_EXTENDED_DEVICE_PROP_INFO ->
                enqueueDataAndOk(header.code, header.transactionId, propertyBlob())

            PtpOp.GET_OBJECT_INFO -> {
                currentObject = objectQueue.firstOrNull() ?: (objectFilename to objectPayload)
                enqueueDataAndOk(header.code, header.transactionId, objectInfoBytes(currentObject.first, currentObject.second.size))
            }

            PtpOp.GET_OBJECT -> {
                downloads++
                val downloaded = if (objectQueue.isNotEmpty()) objectQueue.removeFirst() else currentObject
                shootingFileInfo = if (objectQueue.isEmpty()) 0 else (0x8000 or objectQueue.size)
                enqueueDataAndOk(header.code, header.transactionId, downloaded.second)
            }

            else -> enqueueResponse(PtpStatus.OPERATION_NOT_SUPPORTED, header.transactionId)
        }
    }

    override fun readHeader(): PtpContainerHeader = headers.removeFirst()

    override fun readBody(length: Int): ByteArray =
        if (length == 0) ByteArray(0) else bodies.removeFirst()

    override fun openBody(length: Int): PtpBody {
        val data = bodies.removeFirst()
        var offset = 0
        return object : PtpBody {
            override val remaining: Int get() = data.size - offset
            override fun read(dest: ByteArray, destOffset: Int, count: Int): Int {
                val toRead = minOf(count, remaining)
                System.arraycopy(data, offset, dest, destOffset, toRead)
                offset += toRead
                return toRead
            }
        }
    }

    override fun resetDevice() = Unit
    override fun close() = Unit

    private fun propertyBlob(): ByteArray {
        val specs = mutableListOf(
            SonyPropertySpec(0x5013, 0x0006, 1L),
            SonyPropertySpec(0xd215, 0x0004, shootingFileInfo.toLong()),
            SonyPropertySpec(0xd222, 0x0004, 0x0011L),
        )
        if (includeImageId) {
            specs += SonyPropertySpec(0xd04b, 0x0006, imageId)
        }
        return sonyPropertyBlob(*specs.toTypedArray())
    }

    private fun readParams(bytes: ByteArray, header: PtpContainerHeader): List<Int> {
        val count = (header.length - PtpContainer.HEADER_BYTES) / 4
        val values = mutableListOf<Int>()
        var offset = PtpContainer.HEADER_BYTES
        repeat(count) {
            values += (bytes[offset].toInt() and 0xff) or
                ((bytes[offset + 1].toInt() and 0xff) shl 8) or
                ((bytes[offset + 2].toInt() and 0xff) shl 16) or
                ((bytes[offset + 3].toInt() and 0xff) shl 24)
            offset += 4
        }
        return values
    }

    private fun enqueueDataAndOk(opcode: Int, tid: Int, payload: ByteArray) {
        headers.addLast(
            PtpContainerHeader(
                length = PtpContainer.HEADER_BYTES + payload.size,
                type = PtpContainer.TYPE_DATA,
                code = opcode,
                transactionId = tid,
            )
        )
        bodies.addLast(payload)
        enqueueResponse(PtpStatus.OK, tid)
    }

    private fun enqueueResponse(code: Int, tid: Int) {
        headers.addLast(
            PtpContainerHeader(
                length = PtpContainer.HEADER_BYTES,
                type = PtpContainer.TYPE_RESPONSE,
                code = code,
                transactionId = tid,
            )
        )
    }

    private fun deviceInfoBytes(): ByteArray {
        val w = PtpByteWriter(256)
        fun str(s: String?) {
            if (s.isNullOrEmpty()) {
                w.u8(0)
                return
            }
            w.u8(s.length + 1)
            w.bytes(s.toByteArray(Charsets.UTF_16LE))
            w.u16(0)
        }

        fun arr(vararg values: Int) {
            w.u32(values.size)
            values.forEach { w.u16(it) }
        }

        w.u16(100).u32(0x0000_0011).u16(100)
        str("Sony PTP Extensions")
        w.u16(0)
        arr(
            PtpOp.GET_DEVICE_INFO,
            PtpOp.OPEN_SESSION,
            PtpOp.CLOSE_SESSION,
            PtpOp.GET_OBJECT_INFO,
            PtpOp.GET_OBJECT,
            0x101b,
            SonyVendor.SDIO_CONNECT,
            SonyVendor.GET_EXTENDED_DEVICE_INFO,
            SonyVendor.SET_EXTENDED_DEVICE_PROP_VALUE,
            SonyVendor.CONTROL_DEVICE,
            SonyVendor.GET_ALL_EXTENDED_DEVICE_PROP_INFO,
        )
        arr(0xc201)
        arr()
        arr()
        arr()
        str("Sony Corporation")
        str("ZV-E10")
        str("2.00")
        str("TEST-SERIAL")
        return w.build()
    }

    private fun objectInfoBytes(filename: String, size: Int): ByteArray {
        val w = PtpByteWriter(128)
        fun str(s: String?) {
            if (s.isNullOrEmpty()) {
                w.u8(0)
                return
            }
            w.u8(s.length + 1)
            w.bytes(s.toByteArray(Charsets.UTF_16LE))
            w.u16(0)
        }

        w.u32(0).u16(0x3801).u16(0).u32(size)
        w.u16(0).u32(0).u32(0).u32(0)
        w.u32(100).u32(100).u32(24)
        w.u32(0).u16(0).u32(0).u32(1)
        str(filename)
        str(null)
        str(null)
        return w.build()
    }

    private object SonyVendor {
        const val SDIO_CONNECT = 0x9201
        const val GET_EXTENDED_DEVICE_INFO = 0x9202
        const val SET_EXTENDED_DEVICE_PROP_VALUE = 0x9205
        const val CONTROL_DEVICE = 0x9207
        const val GET_ALL_EXTENDED_DEVICE_PROP_INFO = 0x9209
    }
}
