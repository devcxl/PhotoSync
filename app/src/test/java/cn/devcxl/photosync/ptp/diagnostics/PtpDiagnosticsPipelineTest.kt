package cn.devcxl.photosync.ptp.diagnostics

import java.io.ByteArrayOutputStream
import java.io.File

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

import cn.devcxl.photosync.ptp.camera.PtpCamera
import cn.devcxl.photosync.ptp.protocol.PtpByteWriter
import cn.devcxl.photosync.ptp.protocol.PtpContainer
import cn.devcxl.photosync.ptp.protocol.PtpContainerHeader
import cn.devcxl.photosync.ptp.protocol.PtpOp
import cn.devcxl.photosync.ptp.protocol.PtpStatus
import cn.devcxl.photosync.ptp.transport.PtpBody
import cn.devcxl.photosync.ptp.transport.PtpTransport

/**
 * Seam under test: end-to-end pure-JVM pipeline from [PtpCamera] + [PtpTransport] through
 * [RollingPtpDiagnosticStore] into the exported `.zip` bundle via [DiagnosticReportBundler].
 */
class PtpDiagnosticsPipelineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun shouldCapture14FieldDeviceInfoRecoveryAnd0x201eParams_whenExportingZip() = runBlocking {
        val logDir = tempFolder.newFolder("ptp_diagnostics")
        val saltStore = InMemoryDiagnosticSaltStore("fixed-test-salt")
        val store = RollingPtpDiagnosticStore(
            directory = logDir,
            saltStore = saltStore,
            writerDispatcher = Dispatchers.Unconfined
        )
        val rawSerial = "PANASONIC-SECRET-99887766"
        val manyOps = IntArray(80) { 0x9000 + it } + intArrayOf(
            PtpOp.GET_DEVICE_INFO,
            PtpOp.OPEN_SESSION,
            PtpOp.CLOSE_SESSION
        )
        val transport = DiagnosticFakeTransport(
            deviceInfoPayload = full14FieldDeviceInfoPayload(
                manufacturer = "Panasonic",
                model = "DC-S5",
                deviceVersion = "2.9",
                serialNumber = rawSerial,
                operations = manyOps
            ),
            injectStaleHeaderOnce = true,
            injectSessionAlreadyOpenParam = 0x0000_0007
        )

        val camera = PtpCamera.connectWithTransport(
            usbDevice = null,
            transport = transport,
            ioDispatcher = Dispatchers.Unconfined,
            settleDelaysMs = longArrayOf(0L, 0L, 0L),
            diagnosticSink = store
        )
        camera.openSession()
        camera.close()

        val logText = store.readMergedLog()
        assertNotNull("Rolling diagnostic store must record session activity", logText)

        val bundler = DiagnosticReportBundler(DiagnosticSanitizer(saltStore))
        val zipBytes = ByteArrayOutputStream().also { out ->
            bundler.writeZip(out, DiagnosticTestFixtures.minimalEnvSnapshot()) { logText }
        }.toByteArray()

        val ptpLog = DiagnosticTestFixtures.unzipUtf8(zipBytes).getValue("ptp-log.txt")

        assertFalse("Raw serial must never reach disk or zip", ptpLog.contains(rawSerial))
        assertTrue(ptpLog.contains("serial=${store.sanitizer.fingerprintSerial(rawSerial)}"))
        assertTrue(ptpLog.contains("manufacturer=Panasonic"))
        assertTrue(ptpLog.contains("model=DC-S5"))
        assertTrue(ptpLog.contains("fw=2.9"))
        assertTrue(ptpLog.contains("standard_ver=100"))
        assertTrue(ptpLog.contains("vendor_ext=0x0000000b"))
        assertTrue(ptpLog.contains("functional_mode=0"))
        assertTrue(ptpLog.contains("props=0x5001"))
        assertTrue(ptpLog.contains("capture_formats=0x3801"))
        assertTrue(ptpLog.contains("image_formats=0x3801,0x3808"))
        assertTrue("80+ opcode table must not be truncated at 240 chars", ptpLog.contains("0x904f"))
        assertTrue("0x201E response code must be logged", ptpLog.contains("code=0x201e"))
        assertTrue("0x201E response param (SessionID) must be logged", ptpLog.contains("0x00000007"))
        assertTrue("Transaction timing must be logged", ptpLog.contains("ms="))
        assertTrue("Initial probe phase must be logged", ptpLog.contains("phase=probe"))
        assertTrue("Recovery phase must be logged", ptpLog.contains("phase=recovery"))
        assertTrue("Recovery retry must be logged", ptpLog.contains("init_retry"))

        val diskContents = logDir.listFiles().orEmpty().joinToString("\n") { it.readText() }
        assertFalse("Raw serial must never exist on disk", diskContents.contains(rawSerial))
    }

    @Test
    fun shouldRecordAllObservedStatusCodesPollsStalledEndpointsAndClearHalt_whenRecoveryRuns() =
        runBlocking {
            val logDir = tempFolder.newFolder("ptp_recovery_diag")
            val saltStore = InMemoryDiagnosticSaltStore("recovery-diag-salt")
            val store = RollingPtpDiagnosticStore(
                directory = logDir,
                saltStore = saltStore,
                writerDispatcher = Dispatchers.Unconfined
            )
            val replies = ArrayDeque(
                listOf(
                    byteArrayOf(
                        0x0c, 0x00, 0x1f, 0x20,
                        0x81.toByte(), 0x00, 0x00, 0x00,
                        0x02, 0x00, 0x00, 0x00
                    ),
                    byteArrayOf(0x04, 0x00, 0x01, 0x20)
                )
            )
            val control = cn.devcxl.photosync.ptp.transport.PtpRecoveryControl(
                controlTransfer = cn.devcxl.photosync.ptp.transport.PtpControlTransfer { _, req, buf, _, _ ->
                    if (req == 0x67) {
                        val reply = replies.removeFirst()
                        reply.copyInto(buf)
                        reply.size
                    } else {
                        -1
                    }
                },
                delay = {}
            )
            val cleared = mutableListOf<Int>()
            val recovery = cn.devcxl.photosync.ptp.transport.PtpUsbRecovery(
                recoveryControl = control,
                drain = {},
                reset = {},
                clearHalt = { ep ->
                    cleared += ep
                    0
                },
                diagnosticSink = store
            )

            recovery.resetDevice()

            val merged = store.readMergedLog()
            val bundler = DiagnosticReportBundler(DiagnosticSanitizer(saltStore))
            val zipBytes = ByteArrayOutputStream().also { out ->
                bundler.writeZip(out, DiagnosticTestFixtures.minimalEnvSnapshot()) { merged }
            }.toByteArray()
            val ptpLog = DiagnosticTestFixtures.unzipUtf8(zipBytes).getValue("ptp-log.txt")

            assertEquals(listOf(0x81, 0x02), cleared)
            assertTrue("Missing poll count: $ptpLog", ptpLog.contains("polls=2"))
            assertTrue("Missing observed status codes: $ptpLog", ptpLog.contains("codes=0x201f,0x2001"))
            assertTrue("Missing last status code: $ptpLog", ptpLog.contains("last_code=0x2001"))
            assertTrue("Missing stalled endpoints: $ptpLog", ptpLog.contains("stalled_eps=0x81,0x02"))
            assertTrue(
                "Missing clear_halt for 0x81: $ptpLog",
                ptpLog.contains("clear_halt") && ptpLog.contains("ep=0x81")
            )
            assertTrue(
                "Missing clear_halt for 0x02: $ptpLog",
                ptpLog.contains("clear_halt") && ptpLog.contains("ep=0x02")
            )
            assertTrue("Missing clear_halt result: $ptpLog", ptpLog.contains("result=0"))
        }

    @Test
    fun shouldRollTwoFilesUnderCapAndSurviveRestart_whenLogsExceedSingleFileLimit() = runBlocking {
        val logDir = tempFolder.newFolder("rolling_cap")
        val saltStore = InMemoryDiagnosticSaltStore("roll-salt")
        val store = RollingPtpDiagnosticStore(
            directory = logDir,
            saltStore = saltStore,
            maxFileBytes = 512L,
            writerDispatcher = Dispatchers.Unconfined
        )

        repeat(40) { index ->
            store.record(
                tag = "ptp",
                event = "tx",
                fields = mapOf("seq" to index, "opcode" to "0x1001", "path" to "/data/user/0/secret/file_$index.arw")
            )
        }

        val totalOnDisk = store.recordedBytes()
        assertTrue("Disk usage must be positive", totalOnDisk > 0L)
        assertTrue("Disk usage must never exceed 2 * maxFileBytes (1024), was $totalOnDisk", totalOnDisk <= 1024L)
        val files = logDir.listFiles().orEmpty().filter { it.isFile }
        assertTrue("At most two rolling files may exist, found ${files.size}", files.size <= 2)

        val restartedStore = RollingPtpDiagnosticStore(
            directory = logDir,
            saltStore = saltStore,
            maxFileBytes = 512L,
            writerDispatcher = Dispatchers.Unconfined
        )
        val merged = restartedStore.readMergedLog().orEmpty()
        assertTrue("Latest events must survive process restart", merged.contains("seq=39"))
        assertFalse("Local paths must be sanitized on disk", merged.contains("/data/user/0"))
    }

    @Test
    fun shouldIsolateIoFailures_whenDiagnosticDirectoryIsUnwritable() = runBlocking {
        val blockedFile: File = tempFolder.newFile("not_a_directory")
        val store = RollingPtpDiagnosticStore(
            directory = blockedFile,
            saltStore = InMemoryDiagnosticSaltStore("io-err-salt"),
            writerDispatcher = Dispatchers.Unconfined
        )
        val transport = DiagnosticFakeTransport(
            deviceInfoPayload = full14FieldDeviceInfoPayload("Nikon", "Z8", "2.0", "NK-12345"),
            injectStaleHeaderOnce = false,
            injectSessionAlreadyOpenParam = null
        )

        val camera = PtpCamera.connectWithTransport(
            usbDevice = null,
            transport = transport,
            ioDispatcher = Dispatchers.Unconfined,
            settleDelaysMs = longArrayOf(0L),
            diagnosticSink = store
        )
        camera.openSession()
        assertEquals("Nikon", camera.info?.manufacturer)
        assertEquals("Z8", camera.info?.model)
        camera.close()
    }

    @Test
    fun shouldRecordDroppedCount_whenBoundedQueueOverflows() = runBlocking {
        val logDir = tempFolder.newFolder("overflow_test")
        val pendingTasks = ArrayDeque<Runnable>()
        val manualDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                pendingTasks.addLast(block)
            }
        }
        val store = RollingPtpDiagnosticStore(
            directory = logDir,
            saltStore = InMemoryDiagnosticSaltStore("drop-salt"),
            queueCapacity = 4,
            writerDispatcher = manualDispatcher
        )

        repeat(7) { idx ->
            store.record(tag = "ptp", event = "burst", fields = mapOf("seq" to idx))
        }
        while (pendingTasks.isNotEmpty()) {
            pendingTasks.removeFirst().run()
        }

        val text = File(logDir, "ptp-current.log").readText(Charsets.UTF_8)
        assertTrue("Overflow must record dropped count=3: $text", text.contains("queue_dropped count=3"))
        assertTrue("Latest records must be retained", text.contains("seq=6"))
        assertFalse("Oldest records must be evicted under backpressure", text.contains("seq=0"))
    }

    private fun full14FieldDeviceInfoPayload(
        manufacturer: String,
        model: String,
        deviceVersion: String,
        serialNumber: String,
        operations: IntArray = intArrayOf(PtpOp.GET_DEVICE_INFO, PtpOp.OPEN_SESSION, PtpOp.CLOSE_SESSION)
    ): ByteArray {
        val writer = PtpByteWriter(512)
        fun ptpString(value: String?) {
            if (value.isNullOrEmpty()) {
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
        writer.u32(0x0000_000B)
        writer.u16(100)
        ptpString("panasonic.com: 1.0")
        writer.u16(0)
        u16Array(operations)
        u16Array(intArrayOf(0x4002))
        u16Array(intArrayOf(0x5001))
        u16Array(intArrayOf(0x3801))
        u16Array(intArrayOf(0x3801, 0x3808))
        ptpString(manufacturer)
        ptpString(model)
        ptpString(deviceVersion)
        ptpString(serialNumber)
        return writer.build()
    }

    private class DiagnosticFakeTransport(
        private val deviceInfoPayload: ByteArray,
        private var injectStaleHeaderOnce: Boolean,
        private var injectSessionAlreadyOpenParam: Int?
    ) : PtpTransport {

        private val headers = ArrayDeque<PtpContainerHeader>()
        private val bodies = ArrayDeque<ByteArray>()

        override fun writeContainer(bytes: ByteArray) {
            val header = PtpContainerHeader.parse(bytes)
            if (header.code == PtpOp.GET_DEVICE_INFO && injectStaleHeaderOnce) {
                injectStaleHeaderOnce = false
                headers.addLast(PtpContainerHeader(length = 64, type = 25088, code = 0, transactionId = 0))
                return
            }
            when (header.code) {
                PtpOp.GET_DEVICE_INFO -> {
                    headers.addLast(
                        PtpContainerHeader(
                            length = PtpContainer.HEADER_BYTES + deviceInfoPayload.size,
                            type = PtpContainer.TYPE_DATA,
                            code = PtpOp.GET_DEVICE_INFO,
                            transactionId = header.transactionId
                        )
                    )
                    bodies.addLast(deviceInfoPayload)
                    enqueueResponse(PtpStatus.OK, header.transactionId)
                }

                PtpOp.OPEN_SESSION -> {
                    val param = injectSessionAlreadyOpenParam
                    if (param != null) {
                        injectSessionAlreadyOpenParam = null
                        enqueueResponse(PtpStatus.SESSION_ALREADY_OPEN, header.transactionId, param)
                    } else {
                        enqueueResponse(PtpStatus.OK, header.transactionId)
                    }
                }

                PtpOp.CLOSE_SESSION -> enqueueResponse(PtpStatus.OK, header.transactionId)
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
