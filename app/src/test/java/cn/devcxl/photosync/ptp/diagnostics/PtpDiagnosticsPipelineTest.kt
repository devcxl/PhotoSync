package cn.devcxl.photosync.ptp.diagnostics

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream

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
    fun shouldCapture14FieldDeviceInfoRecoveryAnd0x201eParamsInExportedZip() = runBlocking {
        val logDir = tempFolder.newFolder("ptp_diagnostics")
        val saltStore = InMemoryDiagnosticSaltStore("fixed-test-salt")
        val store = RollingPtpDiagnosticStore(
            directory = logDir,
            saltStore = saltStore,
            writerDispatcher = Dispatchers.Unconfined
        )
        val rawSerial = "PANASONIC-SECRET-99887766"
        val transport = DiagnosticFakeTransport(
            deviceInfoPayload = full14FieldDeviceInfoPayload(
                manufacturer = "Panasonic",
                model = "DC-S5",
                deviceVersion = "2.9",
                serialNumber = rawSerial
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
            bundler.writeZip(out, minimalEnvSnapshot()) { logText }
        }.toByteArray()

        val entries = unzipUtf8(zipBytes)
        val ptpLog = entries.getValue("ptp-log.txt")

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
        assertTrue("0x201E response code must be logged", ptpLog.contains("code=0x201e"))
        assertTrue("0x201E response param (SessionID) must be logged", ptpLog.contains("0x00000007"))
        assertTrue("Transaction timing must be logged", ptpLog.contains("ms="))
        assertTrue("Recovery retry must be logged", ptpLog.contains("init_retry"))

        val diskContents = logDir.listFiles().orEmpty().joinToString("\n") { it.readText() }
        assertFalse("Raw serial must never exist on disk", diskContents.contains(rawSerial))
    }

    @Test
    fun shouldRollTwoFilesUnderCapAndSurviveProcessRestart() = runBlocking {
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

        // Simulate a fresh process opening the same directory.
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
    fun shouldIsolateIoFailuresWithoutBreakingPtpConnect() = runBlocking {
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
        val manualDispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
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

        val currentFile = File(logDir, "ptp-current.log")
        val text = currentFile.readText(Charsets.UTF_8)
        assertTrue("Overflow must record dropped count=3: $text", text.contains("queue_dropped count=3"))
        assertTrue("Latest records must be retained", text.contains("seq=6"))
        assertFalse("Oldest records must be evicted under backpressure", text.contains("seq=0"))
    }

    private fun minimalEnvSnapshot() = DiagnosticEnvironmentSnapshot(
        appVersionName = "0.3.1",
        appVersionCode = 4L,
        buildType = "debug",
        androidSdkInt = 35,
        androidRelease = "15",
        deviceManufacturer = "Test",
        deviceModel = "Model",
        primaryAbi = "arm64-v8a",
        libRawVersion = "0.21.2",
        autoFollowEnabled = true,
        deleteOnCamera = false,
        keepScreenOn = true,
        livePresetEnabled = true,
        livePresetApplyAi = true,
        usbDevices = emptyList(),
        generatedAtUtc = "2026-11-30T15:00:00Z"
    )

    private fun full14FieldDeviceInfoPayload(
        manufacturer: String,
        model: String,
        deviceVersion: String,
        serialNumber: String
    ): ByteArray {
        val writer = PtpByteWriter(256)
        fun ptpString(value: String?) {
            if (value.isNullOrEmpty()) {
                writer.u8(0)
                return
            }
            writer.u8(value.length + 1)
            writer.bytes(value.toByteArray(Charsets.UTF_16LE))
            writer.u16(0)
        }
        fun u16Array(vararg values: Int) {
            writer.u32(values.size)
            values.forEach { writer.u16(it) }
        }
        writer.u16(100) // 1. standardVersion
        writer.u32(0x0000_000B) // 2. vendorExtensionId
        writer.u16(100) // 3. vendorExtensionVersion
        ptpString("panasonic.com: 1.0") // 4. vendorExtensionDesc
        writer.u16(0) // 5. functionalMode
        u16Array(PtpOp.GET_DEVICE_INFO, PtpOp.OPEN_SESSION, PtpOp.CLOSE_SESSION) // 6. operationsSupported
        u16Array(0x4002) // 7. eventsSupported
        u16Array(0x5001) // 8. devicePropertiesSupported
        u16Array(0x3801) // 9. captureFormats
        u16Array(0x3801, 0x3808) // 10. imageFormats
        ptpString(manufacturer) // 11. manufacturer
        ptpString(model) // 12. model
        ptpString(deviceVersion) // 13. deviceVersion
        ptpString(serialNumber) // 14. serialNumber
        return writer.build()
    }

    private fun unzipUtf8(bytes: ByteArray): Map<String, String> {
        val result = linkedMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                result[entry.name] = zis.readBytes().toString(Charsets.UTF_8)
                zis.closeEntry()
            }
        }
        return result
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

        override fun readBody(length: Int): ByteArray {
            if (length == 0) return ByteArray(0)
            return bodies.removeFirst()
        }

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
