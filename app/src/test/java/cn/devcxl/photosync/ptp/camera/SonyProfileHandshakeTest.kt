package cn.devcxl.photosync.ptp.camera

import java.io.ByteArrayOutputStream

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

import cn.devcxl.photosync.ptp.camera.vendor.SonyProfile
import cn.devcxl.photosync.ptp.diagnostics.DiagnosticReportBundler
import cn.devcxl.photosync.ptp.diagnostics.DiagnosticSanitizer
import cn.devcxl.photosync.ptp.diagnostics.DiagnosticTestFixtures
import cn.devcxl.photosync.ptp.diagnostics.InMemoryDiagnosticSaltStore
import cn.devcxl.photosync.ptp.diagnostics.RollingPtpDiagnosticStore
import cn.devcxl.photosync.ptp.protocol.PtpByteReader
import cn.devcxl.photosync.ptp.protocol.PtpByteWriter
import cn.devcxl.photosync.ptp.protocol.PtpContainer
import cn.devcxl.photosync.ptp.protocol.PtpContainerHeader
import cn.devcxl.photosync.ptp.protocol.PtpOp
import cn.devcxl.photosync.ptp.protocol.PtpStatus
import cn.devcxl.photosync.ptp.transport.PtpBody
import cn.devcxl.photosync.ptp.transport.PtpTransport

/**
 * Seam under test: [PtpCamera] + [SonyProfile] handshake driven over a scripted [PtpTransport]
 * and observed through [RollingPtpDiagnosticStore] + [DiagnosticReportBundler].
 */
class SonyProfileHandshakeTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun shouldSendThreeParamSdioHandshakeInOrderAndRecordDiagnostics_whenCameraSupports0x9201And0x9202() =
        runBlocking {
            val logDir = tempFolder.newFolder("sony_pc_remote")
            val saltStore = InMemoryDiagnosticSaltStore("sony-salt")
            val store = RollingPtpDiagnosticStore(
                directory = logDir,
                saltStore = saltStore,
                writerDispatcher = Dispatchers.Unconfined
            )
            val rawSerial = "00000000000000003285281006121086"
            val transport = SonyHandshakeFakeTransport(
                deviceInfoPayload = sonyDeviceInfoPayload(
                    model = "ZV-E10",
                    serial = rawSerial,
                    operations = intArrayOf(
                        PtpOp.GET_DEVICE_INFO,
                        PtpOp.OPEN_SESSION,
                        PtpOp.CLOSE_SESSION,
                        PtpOp.GET_STORAGE_IDS,
                        SonyProfile.OP_SDIO_CONNECT,
                        SonyProfile.OP_GET_EXTENDED_DEVICE_INFO
                    )
                ),
                extDeviceInfoRespParam = 0x0000_012c
            )

            connectAndOpenSonySession(transport, store)

            val vendorCommands = transport.recordedCommands.filter {
                it.opcode == SonyProfile.OP_SDIO_CONNECT ||
                    it.opcode == SonyProfile.OP_GET_EXTENDED_DEVICE_INFO
            }
            assertEquals(
                listOf(
                    RecordedCommand(SonyProfile.OP_SDIO_CONNECT, containerLength = 24, params = listOf(1, 0, 0)),
                    RecordedCommand(SonyProfile.OP_SDIO_CONNECT, containerLength = 24, params = listOf(2, 0, 0)),
                    RecordedCommand(
                        SonyProfile.OP_GET_EXTENDED_DEVICE_INFO,
                        containerLength = 20,
                        params = listOf(0x12c, 1)
                    ),
                    RecordedCommand(SonyProfile.OP_SDIO_CONNECT, containerLength = 24, params = listOf(3, 0, 0)),
                ),
                vendorCommands
            )

            val ptpLog = exportPtpLogFromZip(store, saltStore)
            assertTrue("Missing sony_handshake: $ptpLog", ptpLog.contains("sony_handshake"))
            assertTrue("Missing phase 1 params: $ptpLog", ptpLog.contains("params=1,0,0"))
            assertTrue("Missing phase 2 params: $ptpLog", ptpLog.contains("params=2,0,0"))
            assertTrue("Missing phase 3 params: $ptpLog", ptpLog.contains("params=3,0,0"))
            assertTrue("Missing 0x9202 response param: $ptpLog", ptpLog.contains("0x0000012c"))
            assertFalse("Raw serial must never leak into exported zip", ptpLog.contains(rawSerial))
        }

    @Test
    fun shouldSkipSdioHandshakeAndLogReason_whenDeviceInfoDoesNotSupport0x9201() = runBlocking {
        val logDir = tempFolder.newFolder("sony_mtp")
        val saltStore = InMemoryDiagnosticSaltStore("sony-mtp-salt")
        val store = RollingPtpDiagnosticStore(
            directory = logDir,
            saltStore = saltStore,
            writerDispatcher = Dispatchers.Unconfined
        )
        val transport = SonyHandshakeFakeTransport(
            deviceInfoPayload = sonyDeviceInfoPayload(
                model = "ZV-E10",
                serial = "SONY-MTP-SECRET-999",
                operations = intArrayOf(
                    PtpOp.GET_DEVICE_INFO,
                    PtpOp.OPEN_SESSION,
                    PtpOp.CLOSE_SESSION,
                    PtpOp.GET_STORAGE_IDS,
                    PtpOp.GET_OBJECT_HANDLES
                )
            )
        )

        connectAndOpenSonySession(transport, store)

        val vendorCommands = transport.recordedCommands.filter {
            it.opcode == SonyProfile.OP_SDIO_CONNECT ||
                it.opcode == SonyProfile.OP_GET_EXTENDED_DEVICE_INFO
        }
        assertTrue("MTP mode must not issue 0x9201/0x9202 commands", vendorCommands.isEmpty())

        val ptpLog = exportPtpLogFromZip(store, saltStore)
        assertTrue("Missing sony_sdio_skipped: $ptpLog", ptpLog.contains("sony_sdio_skipped"))
        assertTrue("Missing skip reason: $ptpLog", ptpLog.contains("reason=op_9201_unsupported"))
    }

    @Test
    fun shouldSkipSdioHandshakeFailClosed_whenDeviceInfoIsMissing() = runBlocking {
        val logDir = tempFolder.newFolder("sony_null_info")
        val saltStore = InMemoryDiagnosticSaltStore("sony-null-salt")
        val store = RollingPtpDiagnosticStore(
            directory = logDir,
            saltStore = saltStore,
            writerDispatcher = Dispatchers.Unconfined
        )
        val transport = SonyHandshakeFakeTransport(
            deviceInfoPayload = sonyDeviceInfoPayload("ZV-E10", "SN", intArrayOf(PtpOp.OPEN_SESSION))
        )
        val session = PtpSession(transport, store)
        session.open(supportsCloseSession = false)

        SonyProfile().onSessionStart(session, deviceInfo = null, diagnosticSink = store)

        val vendorCommands = transport.recordedCommands.filter {
            it.opcode == SonyProfile.OP_SDIO_CONNECT ||
                it.opcode == SonyProfile.OP_GET_EXTENDED_DEVICE_INFO
        }
        assertTrue("Missing DeviceInfo must fail closed without issuing Sony opcodes", vendorCommands.isEmpty())
        val ptpLog = exportPtpLogFromZip(store, saltStore)
        assertTrue("Missing device_info_missing reason: $ptpLog", ptpLog.contains("reason=device_info_missing"))
    }

    @Test
    fun shouldKeepSessionOpenAndRecordRejection_whenExtDeviceInfoStepReturnsError() = runBlocking {
        val logDir = tempFolder.newFolder("sony_rejected_step")
        val saltStore = InMemoryDiagnosticSaltStore("sony-reject-salt")
        val store = RollingPtpDiagnosticStore(
            directory = logDir,
            saltStore = saltStore,
            writerDispatcher = Dispatchers.Unconfined
        )
        val transport = SonyHandshakeFakeTransport(
            deviceInfoPayload = sonyDeviceInfoPayload(
                model = "ZV-E10",
                serial = "SONY-REJECT-SECRET",
                operations = intArrayOf(
                    PtpOp.GET_DEVICE_INFO,
                    PtpOp.OPEN_SESSION,
                    PtpOp.CLOSE_SESSION,
                    SonyProfile.OP_SDIO_CONNECT,
                    SonyProfile.OP_GET_EXTENDED_DEVICE_INFO
                )
            ),
            extDeviceInfoStatusCode = PtpStatus.OPERATION_NOT_SUPPORTED
        )

        connectAndOpenSonySession(transport, store)

        val phase3Sent = transport.recordedCommands.any {
            it.opcode == SonyProfile.OP_SDIO_CONNECT && it.params == listOf(3, 0, 0)
        }
        assertTrue("Phase 3 SDIOConnect must still run after 0x9202 rejection", phase3Sent)

        val ptpLog = exportPtpLogFromZip(store, saltStore)
        assertTrue("Missing 0x9202 rejection: $ptpLog", ptpLog.contains("op=0x9202") && ptpLog.contains("code=0x2005"))
    }

    @Test
    fun shouldFallbackToSdioV2_whenV3ExtDeviceInfoIsRejectedWithInvalidParameter() = runBlocking {
        val logDir = tempFolder.newFolder("sony_v2_fallback")
        val saltStore = InMemoryDiagnosticSaltStore("sony-v2-salt")
        val store = RollingPtpDiagnosticStore(
            directory = logDir,
            saltStore = saltStore,
            writerDispatcher = Dispatchers.Unconfined
        )
        val transport = SonyHandshakeFakeTransport(
            deviceInfoPayload = sonyDeviceInfoPayload(
                model = "ILCE-7M3",
                serial = "SONY-A7M3-SECRET",
                operations = intArrayOf(
                    PtpOp.GET_DEVICE_INFO,
                    PtpOp.OPEN_SESSION,
                    PtpOp.CLOSE_SESSION,
                    SonyProfile.OP_SDIO_CONNECT,
                    SonyProfile.OP_GET_EXTENDED_DEVICE_INFO
                )
            ),
            extDeviceInfoStatusCode = 0x201d,
            acceptV2Fallback = true,
        )

        connectAndOpenSonySession(transport, store)

        val extInfoCalls = transport.recordedCommands.filter {
            it.opcode == SonyProfile.OP_GET_EXTENDED_DEVICE_INFO
        }
        assertEquals(
            listOf(
                RecordedCommand(SonyProfile.OP_GET_EXTENDED_DEVICE_INFO, containerLength = 20, params = listOf(0x12c, 1)),
                RecordedCommand(SonyProfile.OP_GET_EXTENDED_DEVICE_INFO, containerLength = 16, params = listOf(0x00c8)),
            ),
            extInfoCalls,
        )
    }

    private suspend fun connectAndOpenSonySession(
        transport: SonyHandshakeFakeTransport,
        store: RollingPtpDiagnosticStore
    ) {
        val camera = PtpCamera.connectWithTransport(
            usbDevice = null,
            transport = transport,
            profile = SonyProfile(),
            ioDispatcher = Dispatchers.Unconfined,
            settleDelaysMs = longArrayOf(0L),
            diagnosticSink = store
        )
        camera.openSession()
        camera.close()
    }

    private suspend fun exportPtpLogFromZip(
        store: RollingPtpDiagnosticStore,
        saltStore: InMemoryDiagnosticSaltStore
    ): String {
        val merged = store.readMergedLog()
        val bundler = DiagnosticReportBundler(DiagnosticSanitizer(saltStore))
        val zipBytes = ByteArrayOutputStream().also { out ->
            bundler.writeZip(out, DiagnosticTestFixtures.minimalEnvSnapshot()) { merged }
        }.toByteArray()
        return DiagnosticTestFixtures.unzipUtf8(zipBytes).getValue("ptp-log.txt")
    }

    private fun sonyDeviceInfoPayload(model: String, serial: String, operations: IntArray): ByteArray {
        val writer = PtpByteWriter(256)
        fun ptpString(value: String) {
            if (value.isEmpty()) {
                writer.u8(0)
                return
            }
            writer.u8(value.length + 1)
            writer.bytes(value.toByteArray(Charsets.UTF_16LE))
            writer.u16(0)
        }
        fun u16Array(values: IntArray) {
            writer.u32(values.size)
            values.forEach { writer.u16(it) }
        }
        writer.u16(100)
        writer.u32(0x0000_0011)
        writer.u16(100)
        ptpString("Sony PTP Extensions")
        writer.u16(0)
        u16Array(operations)
        u16Array(intArrayOf(0xc201))
        u16Array(intArrayOf(0xd215))
        u16Array(intArrayOf())
        u16Array(intArrayOf(0x3801, 0xb101))
        ptpString("Sony Corporation")
        ptpString(model)
        ptpString("2.00")
        ptpString(serial)
        return writer.build()
    }

    private data class RecordedCommand(
        val opcode: Int,
        val containerLength: Int,
        val params: List<Int>
    )

    private class SonyHandshakeFakeTransport(
        private val deviceInfoPayload: ByteArray,
        private val extDeviceInfoStatusCode: Int = PtpStatus.OK,
        private val extDeviceInfoRespParam: Int? = null,
        private val acceptV2Fallback: Boolean = false,
    ) : PtpTransport {

        val recordedCommands = mutableListOf<RecordedCommand>()
        private val headers = ArrayDeque<PtpContainerHeader>()
        private val bodies = ArrayDeque<ByteArray>()

        override fun writeContainer(bytes: ByteArray) {
            val header = PtpContainerHeader.parse(bytes)
            if (header.type != PtpContainer.TYPE_COMMAND) {
                return
            }
            val paramCount = (header.length - PtpContainer.HEADER_BYTES) / 4
            val reader = PtpByteReader(bytes, start = PtpContainer.HEADER_BYTES, end = header.length)
            val params = List(paramCount) { reader.u32() }
            recordedCommands += RecordedCommand(header.code, header.length, params)

            when (header.code) {
                PtpOp.GET_DEVICE_INFO -> enqueueDataAndResponse(header.code, header.transactionId, deviceInfoPayload)
                PtpOp.OPEN_SESSION, PtpOp.CLOSE_SESSION -> enqueueResponse(PtpStatus.OK, header.transactionId)
                SonyProfile.OP_SDIO_CONNECT -> enqueueDataAndResponse(header.code, header.transactionId, ByteArray(8))
                SonyProfile.OP_GET_EXTENDED_DEVICE_INFO -> {
                    val isV2Request = params == listOf(0x00c8)
                    if (extDeviceInfoStatusCode == PtpStatus.OK || (acceptV2Fallback && isV2Request)) {
                        val version = if (isV2Request) 0x00c8 else 0x012c
                        val payload = PtpByteWriter()
                            .u16(version)
                            .u32(0)
                            .u32(0)
                            .build()
                        enqueueDataAndResponse(
                            header.code,
                            header.transactionId,
                            payload,
                            respParams = extDeviceInfoRespParam?.let { intArrayOf(it) } ?: IntArray(0)
                        )
                    } else {
                        enqueueResponse(extDeviceInfoStatusCode, header.transactionId)
                    }
                }
                else -> enqueueResponse(PtpStatus.OPERATION_NOT_SUPPORTED, header.transactionId)
            }
        }

        override fun readHeader(): PtpContainerHeader = headers.removeFirst()

        override fun readBody(length: Int): ByteArray = if (length == 0) ByteArray(0) else bodies.removeFirst()

        override fun openBody(length: Int): PtpBody = object : PtpBody {
            override val remaining: Int = 0
            override fun read(dest: ByteArray, offset: Int, count: Int): Int = 0
        }

        override fun resetDevice() = Unit

        override fun close() = Unit

        private fun enqueueDataAndResponse(
            opcode: Int,
            tid: Int,
            data: ByteArray,
            respParams: IntArray = IntArray(0)
        ) {
            headers.addLast(
                PtpContainerHeader(
                    length = PtpContainer.HEADER_BYTES + data.size,
                    type = PtpContainer.TYPE_DATA,
                    code = opcode,
                    transactionId = tid
                )
            )
            bodies.addLast(data)
            enqueueResponse(PtpStatus.OK, tid, *respParams)
        }

        private fun enqueueResponse(code: Int, tid: Int, vararg params: Int) {
            val writer = PtpByteWriter(params.size * 4)
            params.forEach { writer.u32(it) }
            val payload = writer.build()
            headers.addLast(
                PtpContainerHeader(
                    length = PtpContainer.HEADER_BYTES + payload.size,
                    type = PtpContainer.TYPE_RESPONSE,
                    code = code,
                    transactionId = tid
                )
            )
            if (payload.isNotEmpty()) {
                bodies.addLast(payload)
            }
        }
    }
}
