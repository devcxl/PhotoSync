package cn.devcxl.photosync.ptp.diagnostics

import java.io.ByteArrayOutputStream

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

import cn.devcxl.photosync.ptp.camera.CameraSyncEngine
import cn.devcxl.photosync.ptp.camera.PtpCamera
import cn.devcxl.photosync.ptp.camera.vendor.CameraEvent
import cn.devcxl.photosync.ptp.camera.vendor.CameraEventChannel
import cn.devcxl.photosync.ptp.camera.vendor.GenericProfile
import cn.devcxl.photosync.ptp.camera.vendor.VendorProfile
import cn.devcxl.photosync.ptp.protocol.PtpByteWriter
import cn.devcxl.photosync.ptp.protocol.PtpContainer
import cn.devcxl.photosync.ptp.protocol.PtpContainerHeader
import cn.devcxl.photosync.ptp.protocol.PtpDeviceException
import cn.devcxl.photosync.ptp.protocol.PtpOp
import cn.devcxl.photosync.ptp.protocol.PtpStatus
import cn.devcxl.photosync.ptp.protocol.PtpStorageUnavailableException
import cn.devcxl.photosync.ptp.transport.PtpBody
import cn.devcxl.photosync.ptp.transport.PtpTransport

/**
 * Seam under test: end-to-end pure-JVM sync loop diagnostics from [CameraSyncEngine] + [PtpCamera]
 * into [RollingPtpDiagnosticStore] and `.zip` output, verifying storage/fallback/import logging,
 * idle-poll coalescing, progress exclusion and privacy invariants.
 */
class SyncEngineDiagnosticsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun shouldLogStorageFallbackAndSanitizedImport_whenEventChannelDegradesAndTransfersFile() = runBlocking {
        val logDir = tempFolder.newFolder("sync_diag_logs")
        val downloadDir = tempFolder.newFolder("sync_downloads")
        val saltStore = InMemoryDiagnosticSaltStore("sync-salt")
        val store = RollingPtpDiagnosticStore(
            directory = logDir,
            saltStore = saltStore,
            writerDispatcher = Dispatchers.Unconfined
        )

        val secretVolumeLabel = "CLIENT_SECRET_CARD"
        val secretDescription = "John Doe SD"
        val secretFilename = "VIP_WEDDING_001.ARW"
        val objectBytes = ByteArray(600 * 1024) { 0x5A } // > 256 KB so multiple progress ticks fire

        val transport = SyncFakeTransport(
            storageVolumeLabel = secretVolumeLabel,
            storageDescription = secretDescription,
            objectFilename = secretFilename,
            objectPayload = objectBytes
        )
        val failingEventProfile = object : VendorProfile {
            override val name: String = "TestEventCamera"
            override val eventChannelOperation: Int = 0x9116
            override fun createEventChannel(session: cn.devcxl.photosync.ptp.camera.PtpSession): CameraEventChannel =
                object : CameraEventChannel {
                    override val description: String = "TestEventChannel(0x9116)"
                    override fun prepare() = Unit
                    override fun poll(): List<CameraEvent> {
                        throw PtpDeviceException(PtpStatus.OPERATION_NOT_SUPPORTED, "not supported")
                    }
                }
        }

        val camera = PtpCamera.connectWithTransport(
            usbDevice = null,
            transport = transport,
            profile = failingEventProfile,
            ioDispatcher = Dispatchers.Unconfined,
            settleDelaysMs = longArrayOf(0L),
            diagnosticSink = store
        )
        camera.openSession()

        var progressTicks = 0
        var downloadedHandle: Int? = null
        val engine = CameraSyncEngine(
            camera = camera,
            downloadDirectory = { downloadDir },
            transferListener = { _, _, _ -> progressTicks++ },
            downloadedListener = { handle, _, _ -> downloadedHandle = handle },
            pollIntervalMs = 5L,
            eventPollFastMs = 5L,
            eventPollIdleMs = 5L
        )

        val job = launch(Dispatchers.Unconfined) { engine.run() }
        // Advance transport to introduce one new photo after baseline + fallback to poll loop
        val deadline = System.currentTimeMillis() + 3_000L
        while (downloadedHandle == null && System.currentTimeMillis() < deadline) {
            kotlinx.coroutines.delay(10L)
        }
        job.cancel()
        assertEquals(0x1002, downloadedHandle)
        assertTrue("Multiple 256KB progress ticks should have occurred", progressTicks >= 2)

        camera.deleteObject(0x1002)
        camera.close()

        val logText = store.readMergedLog().orEmpty()
        val bundler = DiagnosticReportBundler(DiagnosticSanitizer(saltStore))
        val zipBytes = ByteArrayOutputStream().also { out ->
            bundler.writeZip(out, DiagnosticTestFixtures.minimalEnvSnapshot()) { logText }
        }.toByteArray()
        val ptpLog = DiagnosticTestFixtures.unzipUtf8(zipBytes).getValue("ptp-log.txt")

        assertTrue("Storage metadata must be recorded", ptpLog.contains("storage_info"))
        assertTrue("Storage ID must be logged", ptpLog.contains("storage=0x00010001"))
        assertTrue("Trigger selection must be recorded", ptpLog.contains("trigger_selected"))
        assertTrue("Event fallback to poll must be recorded", ptpLog.contains("event_fallback_to_poll"))
        assertTrue("Import start must be recorded", ptpLog.contains("import_start"))
        assertTrue("Sanitized import summary must be recorded", ptpLog.contains("import_done"))
        assertTrue("Streaming tx must retain request handle param", ptpLog.contains("req_params=0x00001002"))
        assertTrue("Only safe lowercase extension may appear", ptpLog.contains("ext=.arw"))
        assertTrue("Delete result must be recorded", ptpLog.contains("delete_object"))

        assertFalse("Volume label must never leak", ptpLog.contains(secretVolumeLabel))
        assertFalse("Storage description must never leak", ptpLog.contains(secretDescription))
        assertFalse("Original filename stem must never leak", ptpLog.contains("VIP_WEDDING_001"))
        assertFalse("Local download directory must never leak", ptpLog.contains(downloadDir.absolutePath))
        assertFalse("Progress callbacks must not emit diagnostic rows", ptpLog.contains("progress"))
    }

    @Test
    fun shouldCoalesceSteadyStateIdlePollsIntoSingleSummary_whenNoNewObjectsArrive() = runBlocking {
        val logDir = tempFolder.newFolder("idle_coalesce_logs")
        val store = RollingPtpDiagnosticStore(
            directory = logDir,
            saltStore = InMemoryDiagnosticSaltStore("idle-salt"),
            writerDispatcher = Dispatchers.Unconfined
        )
        var clockMs = 1_000L
        val coalescer = IdlePollCoalescer(
            sink = store,
            windowMs = 60_000L,
            nowMs = { clockMs }
        )

        repeat(26) { index ->
            clockMs += 2_000L
            coalescer.onIdlePoll(channel = "poll_list", elapsedMs = 4L)
            if (index == 25) {
                coalescer.flush(reason = "session_end")
            }
        }

        val logText = store.readMergedLog().orEmpty()
        val lines = logText.lines().filter { it.isNotBlank() }
        assertEquals("Expected only first-ok + one coalesced summary, got:\n$logText", 2, lines.size)
        assertTrue(lines[0].contains("poll_first_ok"))
        assertTrue(lines[1].contains("poll_idle_summary"))
        assertTrue(lines[1].contains("count=25"))
    }

    @Test
    fun shouldRecordPartialTransferBytesAndStreamError_whenDownloadAbortsMidBody() = runBlocking {
        val logDir = tempFolder.newFolder("abort_diag_logs")
        val downloadDir = tempFolder.newFolder("abort_downloads")
        val store = RollingPtpDiagnosticStore(
            directory = logDir,
            saltStore = InMemoryDiagnosticSaltStore("abort-salt"),
            writerDispatcher = Dispatchers.Unconfined
        )
        val transport = SyncFakeTransport(
            storageVolumeLabel = "SECRET_LABEL",
            storageDescription = "SECRET_DESC",
            objectFilename = "CLIENT_RAW_01.CR3",
            objectPayload = ByteArray(600 * 1024) { 0x33 },
            failStreamAfterBytes = 300 * 1024
        )
        val camera = PtpCamera.connectWithTransport(
            usbDevice = null,
            transport = transport,
            ioDispatcher = Dispatchers.Unconfined,
            settleDelaysMs = longArrayOf(0L),
            diagnosticSink = store
        )
        camera.openSession()

        val engine = CameraSyncEngine(
            camera = camera,
            downloadDirectory = { downloadDir },
            transferListener = null,
            downloadedListener = null,
            pollIntervalMs = 5L
        )
        var caught: Throwable? = null
        try {
            engine.run()
        } catch (error: cn.devcxl.photosync.ptp.protocol.PtpTransportException) {
            caught = error
        }
        assertTrue("Mid-body abort must propagate PtpTransportException", caught != null)
        camera.close()

        val ptpLog = store.readMergedLog().orEmpty()
        assertTrue("import_failed must record transferred_bytes", ptpLog.contains("transferred_bytes="))
        assertTrue("import_failed must record total_bytes", ptpLog.contains("total_bytes=${600 * 1024}"))
        assertTrue("Aborted streaming tx must record tx_error with actual_bytes", ptpLog.contains("tx_error"))
        assertTrue("Aborted streaming tx must record actual_bytes", ptpLog.contains("actual_bytes="))
        assertFalse("Filename stem must never leak on abort", ptpLog.contains("CLIENT_RAW_01"))
    }

    @Test
    fun shouldReportStorageUnavailable_whenGetStorageIdsReturnsStoreNotAvailable() = runBlocking {
        val logDir = tempFolder.newFolder("storage_unavailable_logs")
        val saltStore = InMemoryDiagnosticSaltStore("storage-unavailable-salt")
        val store = RollingPtpDiagnosticStore(
            directory = logDir,
            saltStore = saltStore,
            writerDispatcher = Dispatchers.Unconfined
        )
        val transport = SyncFakeTransport(
            storageVolumeLabel = "unused",
            storageDescription = "unused",
            objectFilename = "unused.jpg",
            objectPayload = ByteArray(0),
            storageIdsStatusCode = PtpStatus.STORE_NOT_AVAILABLE
        )
        val camera = PtpCamera.connectWithTransport(
            usbDevice = null,
            transport = transport,
            profile = GenericProfile,
            ioDispatcher = Dispatchers.Unconfined,
            settleDelaysMs = longArrayOf(0L),
            diagnosticSink = store
        )
        camera.openSession()

        val failure = try {
            CameraSyncEngine(
                camera = camera,
                downloadDirectory = { null },
                transferListener = null,
                downloadedListener = null,
            ).run()
            null
        } catch (error: PtpStorageUnavailableException) {
            error
        } finally {
            camera.close()
        }

        assertTrue("GetStorageIDs StoreNotAvailable must surface the dedicated exception", failure != null)
        assertTrue(
            "Exception must name the PTP status",
            failure?.message.orEmpty().contains("StoreNotAvailable")
        )
        val ptpLog = store.readMergedLog().orEmpty()
        assertTrue("storage_unavailable must be recorded: $ptpLog", ptpLog.contains("storage_unavailable"))
        assertTrue("StoreNotAvailable code must be recorded: $ptpLog", ptpLog.contains("code=0x2013"))
        assertTrue("Profile must be recorded: $ptpLog", ptpLog.contains("profile=\"PTP standard\""))
    }

    private class SyncFakeTransport(
        private val storageVolumeLabel: String,
        private val storageDescription: String,
        private val objectFilename: String,
        private val objectPayload: ByteArray,
        private val failStreamAfterBytes: Int? = null,
        private val storageIdsStatusCode: Int = PtpStatus.OK
    ) : PtpTransport {

        private val headers = ArrayDeque<PtpContainerHeader>()
        private val bodies = ArrayDeque<ByteArray>()
        private var handlesCallCount = 0

        override fun writeContainer(bytes: ByteArray) {
            val header = PtpContainerHeader.parse(bytes)
            when (header.code) {
                PtpOp.GET_DEVICE_INFO ->
                    enqueueDataAndOk(PtpOp.GET_DEVICE_INFO, header.transactionId, deviceInfoBytes())
                PtpOp.OPEN_SESSION, PtpOp.CLOSE_SESSION, PtpOp.DELETE_OBJECT ->
                    enqueueResponse(PtpStatus.OK, header.transactionId)

                PtpOp.GET_STORAGE_IDS -> {
                    if (storageIdsStatusCode == PtpStatus.OK) {
                        val data = PtpByteWriter().u32(1).u32(0x0001_0001).build()
                        enqueueDataAndOk(PtpOp.GET_STORAGE_IDS, header.transactionId, data)
                    } else {
                        enqueueResponse(storageIdsStatusCode, header.transactionId)
                    }
                }

                PtpOp.GET_STORAGE_INFO -> {
                    val data = storageInfoBytes(storageDescription, storageVolumeLabel)
                    enqueueDataAndOk(PtpOp.GET_STORAGE_INFO, header.transactionId, data)
                }

                PtpOp.GET_OBJECT_HANDLES -> {
                    handlesCallCount++
                    // First call is baseline (empty); subsequent calls expose handle 0x1002
                    val writer = PtpByteWriter()
                    if (handlesCallCount <= 1) {
                        writer.u32(0)
                    } else {
                        writer.u32(1).u32(0x1002)
                    }
                    enqueueDataAndOk(PtpOp.GET_OBJECT_HANDLES, header.transactionId, writer.build())
                }

                PtpOp.GET_OBJECT_INFO -> {
                    enqueueDataAndOk(PtpOp.GET_OBJECT_INFO, header.transactionId, objectInfoBytes())
                }

                PtpOp.GET_OBJECT -> {
                    enqueueDataAndOk(PtpOp.GET_OBJECT, header.transactionId, objectPayload)
                }

                else -> enqueueResponse(PtpStatus.OPERATION_NOT_SUPPORTED, header.transactionId)
            }
        }

        override fun readHeader(): PtpContainerHeader = headers.removeFirst()

        override fun readBody(length: Int): ByteArray = if (length == 0) ByteArray(0) else bodies.removeFirst()

        override fun openBody(length: Int): PtpBody {
            val data = bodies.removeFirst()
            var offset = 0
            return object : PtpBody {
                override val remaining: Int get() = data.size - offset
                override fun read(dest: ByteArray, destOffset: Int, count: Int): Int {
                    if (failStreamAfterBytes != null && offset >= failStreamAfterBytes) {
                        throw cn.devcxl.photosync.ptp.protocol.PtpTransportException("simulated mid-transfer drop")
                    }
                    val toRead = minOf(count, remaining)
                    System.arraycopy(data, offset, dest, destOffset, toRead)
                    offset += toRead
                    return toRead
                }
            }
        }

        override fun resetDevice() = Unit
        override fun close() = Unit

        private fun enqueueDataAndOk(opcode: Int, tid: Int, payload: ByteArray) {
            headers.addLast(
                PtpContainerHeader(
                    length = PtpContainer.HEADER_BYTES + payload.size,
                    type = PtpContainer.TYPE_DATA,
                    code = opcode,
                    transactionId = tid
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
                    transactionId = tid
                )
            )
        }

        private fun deviceInfoBytes(): ByteArray {
            val w = PtpByteWriter(128)
            fun str(s: String?) {
                if (s.isNullOrEmpty()) { w.u8(0); return }
                w.u8(s.length + 1); w.bytes(s.toByteArray(Charsets.UTF_16LE)); w.u16(0)
            }
            fun arr(vararg v: Int) { w.u32(v.size); v.forEach { w.u16(it) } }
            w.u16(100).u32(0).u16(100); str(""); w.u16(0)
            arr(
                PtpOp.GET_DEVICE_INFO, PtpOp.OPEN_SESSION, PtpOp.CLOSE_SESSION,
                PtpOp.GET_STORAGE_IDS, PtpOp.GET_STORAGE_INFO, PtpOp.GET_OBJECT_HANDLES,
                PtpOp.GET_OBJECT_INFO, PtpOp.GET_OBJECT, PtpOp.DELETE_OBJECT, 0x9116
            )
            arr(); arr(); arr(); arr()
            str("Canon"); str("EOS R5"); str("1.8"); str("SN-SYNC")
            return w.build()
        }

        private fun storageInfoBytes(desc: String, label: String): ByteArray {
            val w = PtpByteWriter(128)
            fun str(s: String) { w.u8(s.length + 1); w.bytes(s.toByteArray(Charsets.UTF_16LE)); w.u16(0) }
            fun u64(v: Long) { w.u32(v.toInt()); w.u32((v ushr 32).toInt()) }
            w.u16(4).u16(2).u16(0)
            u64(64L * 1024 * 1024 * 1024)
            u64(32L * 1024 * 1024 * 1024)
            w.u32(500)
            str(desc)
            str(label)
            return w.build()
        }

        private fun objectInfoBytes(): ByteArray {
            val w = PtpByteWriter(128)
            fun str(s: String?) {
                if (s.isNullOrEmpty()) { w.u8(0); return }
                w.u8(s.length + 1); w.bytes(s.toByteArray(Charsets.UTF_16LE)); w.u16(0)
            }
            w.u32(0x0001_0001).u16(0xB101).u16(0).u32(objectPayload.size)
            w.u16(0).u32(0).u32(0).u32(0)
            w.u32(6000).u32(4000).u32(24)
            w.u32(0).u16(0).u32(0).u32(1)
            str(objectFilename); str(null); str(null)
            return w.build()
        }
    }
}
