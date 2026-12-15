package cn.devcxl.photosync.gphoto

import java.io.File
import java.util.ArrayDeque

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

import cn.devcxl.photosync.data.sync.InMemorySyncRecordStore
import cn.devcxl.photosync.data.sync.LegacySyncRecord
import cn.devcxl.photosync.data.sync.PtpHandleIdentity
import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.data.sync.SyncRecordEntryKind
import cn.devcxl.photosync.data.sync.ptpHandle
import cn.devcxl.photosync.data.sync.syncDeviceIdentity
import cn.devcxl.photosync.ptp.camera.CameraDownloadResult
import cn.devcxl.photosync.ptp.camera.CameraEnumeration
import cn.devcxl.photosync.ptp.camera.CameraImportJournal
import cn.devcxl.photosync.ptp.camera.CameraMediaKind
import cn.devcxl.photosync.ptp.camera.CameraObjectSource
import cn.devcxl.photosync.ptp.camera.CameraPhotoIngest
import cn.devcxl.photosync.ptp.camera.InMemoryCameraImportJournal
import cn.devcxl.photosync.ptp.camera.IncrementalJpegImportLoop
import cn.devcxl.photosync.ptp.camera.SessionSyncRecords
import cn.devcxl.photosync.ptp.camera.SyncImportMode
import cn.devcxl.photosync.ptp.camera.SyncReconcilePlan
import cn.devcxl.photosync.ptp.camera.SyncRecordBook
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink
import cn.devcxl.photosync.ptp.interfaces.FileTransferFinishedListener
import cn.devcxl.photosync.ptp.interfaces.FileTransferListener
import cn.devcxl.photosync.ptp.manager.CameraSession
import cn.devcxl.photosync.ptp.manager.CameraSyncEnvironment
import cn.devcxl.photosync.ptp.manager.DeviceSyncRecords
import cn.devcxl.photosync.ptp.manager.ScriptedCameraSession
import cn.devcxl.photosync.ptp.manager.ScriptedUsbCameraGateway
import cn.devcxl.photosync.ptp.manager.UsbCameraGateway
import cn.devcxl.photosync.ptp.manager.UsbPermission
import cn.devcxl.photosync.ptp.manager.UsbPtpConnectionController
import cn.devcxl.photosync.ptp.manager.UsbPtpConnectionState
import cn.devcxl.photosync.ptp.manager.UsbPtpDeviceId
import cn.devcxl.photosync.ptp.manager.testCameraId

/**
 * Scripted real-handle auto-sync chain.
 *
 * Listing is the lightweight active-session handle reference seam; per-object detail is only
 * requested when a new handle is prepared for download. Downloads are addressed by the exact
 * 32-bit handle. First connect must baseline the whole card with zero per-object detail and
 * zero downloads; later complete polls only import handles absent from that baseline.
 */
class GphotoHandleGatewayTest {

    private val deviceKey = "canon-r100-handle"
    private val store = InMemorySyncRecordStore()
    private lateinit var directory: File

    @Before
    fun setUp() {
        directory = File.createTempFile("gphoto-handle", "").let { probe ->
            probe.delete()
            probe.mkdirs()
            probe
        }
    }

    @After
    fun tearDown() {
        directory.deleteRecursively()
    }

    @Test
    fun shouldBaseline1117Objects_withLightweightListingOnly() = runBlocking {
        val initial = rows(1117)
        val access = ScriptedHandleAccess(listOf(initial, initial))
        val records = records()
        val ingest = RecordingIngest()
        val loop = loop(access, records, ingest)
        loop.seed(initial.toCameraEnumeration(), records.reconcile(initial.toCameraEnumeration()))

        val first = loop.pollOnce()

        assertTrue(first.imported.isEmpty())
        assertTrue(access.downloads.isEmpty())
        assertTrue(access.detailCalls.isEmpty())
        assertTrue(ingest.calls.isEmpty())
        assertTrue(records.pendingEntries().isEmpty())
        assertEquals(1, access.listCalls)
        val stored = requireNotNull(store.ledger(deviceKey))
        assertEquals(1117, stored.entries.size)
        assertTrue(
            stored.entries.all {
                it.key.descriptor.storageKey == "/store_00010001" &&
                    it.key.descriptor.folder == null &&
                    it.key.descriptor.fileName == null &&
                    it.key.descriptor.sizeBytes == null &&
                    it.key.descriptor.modifiedAtEpochSeconds == null &&
                    it.key.descriptor.strongId == PtpHandleIdentity.strongId(
                        requireNotNull(it.key.descriptor.ptpHandle),
                    )
            },
        )
    }

    @Test
    fun shouldPollWithoutAnyPerObjectDetailOrDownload() = runBlocking {
        val initial = rows(1117)
        val access = ScriptedHandleAccess(listOf(initial, initial, initial))
        val records = records()
        val ingest = RecordingIngest()
        val loop = loop(access, records, ingest)
        loop.seed(initial.toCameraEnumeration(), records.reconcile(initial.toCameraEnumeration()))

        loop.pollOnce()
        loop.pollOnce()
        val third = loop.pollOnce()

        assertTrue(third.imported.isEmpty())
        assertEquals(3, access.listCalls)
        assertTrue(access.detailCalls.isEmpty())
        assertTrue(access.downloads.isEmpty())
        assertTrue(ingest.calls.isEmpty())
    }

    @Test
    fun shouldImportOnlyOneNewJpegOnTheNextPoll_withOneDetailAndOneDownload() = runBlocking {
        val initial = rows(1117)
        val next = rows(1118)
        val access = ScriptedHandleAccess(listOf(initial, next))
        val records = records()
        val ingest = RecordingIngest()
        val loop = loop(access, records, ingest)
        loop.seed(initial.toCameraEnumeration(), records.reconcile(initial.toCameraEnumeration()))

        loop.pollOnce()
        val second = loop.pollOnce()

        assertEquals(listOf(1118L), second.imported.map { it.descriptor.ptpHandle?.toLong() })
        assertEquals(listOf(1118L), access.detailCalls)
        assertEquals(listOf(1118L), access.downloads.map { it.handle })
        assertEquals(listOf("IMG_1118.JPG"), ingest.calls.map { it.stagedFile.name })
        assertEquals(1, ingest.calls.size)
        assertEquals(2, access.listCalls)
    }

    @Test
    fun shouldBaselineThroughTheRealController_withAcceptanceAndRealInitialPlan() = runBlocking {
        val camera = testCameraId()
        val initial = rows(1117)
        val access = ScriptedHandleAccess(listOf(initial))
        val diagnostics = RecordingDiagnosticSink()
        val records = fixedRecords()
        val session = ScriptedCameraSession(camera).apply {
            handleCatalogue = initial.toCameraEnumeration()
        }
        val gateway = AcceptanceCameraGateway(
            camera = camera,
            sessions = ArrayDeque(
                listOf(AcceptanceCameraSession(session, access)),
            ),
        )
        val controller = UsbPtpConnectionController(
            gateway = gateway,
            ioDispatcher = Dispatchers.Unconfined,
            diagnosticSink = diagnostics,
            deviceSyncRecords = records,
        ).apply {
            setFileDownloadPath(directory.absolutePath)
            setCameraImportJournal(InMemoryCameraImportJournal())
            setPhotoIngest(RecordingIngest())
        }

        controller.connectToAvailableCamera()

        assertEquals(UsbPtpConnectionState.Connected(camera), controller.connectionState.value)
        assertTrue(access.downloads.isEmpty())
        assertTrue(access.detailCalls.isEmpty())
        assertTrue(
            diagnostics.events.any { (event, fields) ->
                event == "handle_acceptance_baseline_ready" && fields["count"] == 1117
            },
        )
        assertTrue(
            diagnostics.events.none { (event, _) -> event == "handle_acceptance_rejected" },
        )
    }

    @Test
    fun shouldBaselineThenDownloadOneNewHandleOnce_throughTheRealController() = runBlocking {
        val camera = testCameraId()
        val initial = rows(1117)
        val next = rows(1118)
        val firstAccess = ScriptedHandleAccess(listOf(initial))
        val secondAccess = ScriptedHandleAccess(listOf(next))
        var catalogue: CameraEnumeration = initial.toCameraEnumeration()
        var source: CameraObjectSource? = handleSource(firstAccess)
        val gateway = ScriptedUsbCameraGateway()
        val ingest = RecordingIngest()
        val controller = UsbPtpConnectionController(
            gateway = gateway,
            ioDispatcher = Dispatchers.Unconfined,
            diagnosticSink = PtpDiagnosticSink.NoOp,
            deviceSyncRecords = fixedRecords(),
        ).apply {
            setFileDownloadPath(directory.absolutePath)
            setCameraImportJournal(InMemoryCameraImportJournal())
            setPhotoIngest(ingest)
        }
        gateway.grant(camera)
        gateway.configureSession = { session ->
            session.handleCatalogue = catalogue
            session.objectSource = source
        }

        controller.connectToAvailableCamera()

        assertEquals(UsbPtpConnectionState.Connected(camera), controller.connectionState.value)
        assertTrue(firstAccess.downloads.isEmpty())
        assertTrue(firstAccess.detailCalls.isEmpty())
        assertTrue(ingest.calls.isEmpty())
        assertEquals(1, firstAccess.listCalls)

        controller.disconnect()
        catalogue = next.toCameraEnumeration()
        source = handleSource(secondAccess)
        controller.connectToAvailableCamera()

        assertEquals(UsbPtpConnectionState.Connected(camera), controller.connectionState.value)
        assertEquals(listOf(1118L), secondAccess.detailCalls)
        assertEquals(listOf(1118L), secondAccess.downloads.map { it.handle })
        assertEquals(listOf("IMG_1118.JPG"), ingest.calls.map { it.stagedFile.name })
        assertEquals(1, secondAccess.listCalls)
    }

    @Test
    fun shouldKeepSameNameObjectsDistinctByHandle() = runBlocking {
        val initial = rows(1117)
        val sameNameNewHandle = rows(1118)
        val access = ScriptedHandleAccess(
            listings = listOf(initial, sameNameNewHandle),
            detailRows = mapOf(1118L to row(1118, name = "IMG_0001.JPG")),
        )
        val records = records()
        val ingest = RecordingIngest()
        val loop = loop(access, records, ingest)
        loop.seed(initial.toCameraEnumeration(), records.reconcile(initial.toCameraEnumeration()))

        loop.pollOnce()
        val second = loop.pollOnce()

        assertEquals(listOf(1118L), access.downloads.map { it.handle })
        assertEquals(
            PtpHandleIdentity.strongId(1118),
            ingest.calls.single().descriptor.strongId,
        )
        assertEquals("IMG_0001.JPG", ingest.calls.single().stagedFile.name)
        assertEquals(1, second.imported.size)
    }

    @Test
    fun shouldNotBaselineOrImportFromAPartialListing_thenImportAfterCompleteScan() = runBlocking {
        val partial = rows(1117, complete = false)
        val complete = rows(1117)
        val next = rows(1118)
        val access = ScriptedHandleAccess(listOf(partial, complete, next))
        val records = records()
        val ingest = RecordingIngest()
        val loop = loop(access, records, ingest)
        loop.seed(partial.toCameraEnumeration(), records.reconcile(partial.toCameraEnumeration()))

        val first = loop.pollOnce()
        val second = loop.pollOnce()
        val third = loop.pollOnce()

        assertTrue(first.imported.isEmpty())
        assertTrue(second.imported.isEmpty())
        assertTrue(access.detailCalls == listOf(1118L))
        assertEquals(listOf("IMG_1118.JPG"), ingest.calls.map { it.stagedFile.name })
        assertEquals(listOf(1118L), access.downloads.map { it.handle })
        assertEquals(1, third.imported.size)
    }

    @Test
    fun shouldImportRawDetailOnceAndRecordLedger() = runBlocking {
        val initial = rows(1117)
        val next = rows(1118)
        val access = ScriptedHandleAccess(
            listings = listOf(initial, next, next),
            detailRows = mapOf(1118L to row(1118, name = "IMG_1118.CR3")),
        )
        val records = records()
        val ingest = RecordingIngest()
        val journal = InMemoryCameraImportJournal()
        val progress = mutableListOf<Pair<Int, Int>>()
        var finished = 0
        val loop = loop(
            access,
            records,
            ingest,
            journal = journal,
            transferListener = FileTransferListener { _, total, transferred ->
                progress += total to transferred
            },
            transferFinishedListener = FileTransferFinishedListener { _ -> finished++ },
        )
        loop.seed(initial.toCameraEnumeration(), records.reconcile(initial.toCameraEnumeration()))

        loop.pollOnce()
        val raw = loop.pollOnce()
        val again = loop.pollOnce()

        assertEquals(listOf(1118L), raw.imported.map { it.descriptor.ptpHandle?.toLong() })
        assertTrue(again.imported.isEmpty())
        assertEquals(listOf(1118L), access.detailCalls)
        assertEquals(listOf(1118L), access.downloads.map { it.handle })
        assertEquals(listOf("IMG_1118.CR3"), ingest.calls.map { it.stagedFile.name })
        assertEquals(listOf(CameraMediaKind.RAW), ingest.calls.map { it.mediaKind })
        assertEquals(1, ingest.calls.size)
        assertTrue(File(directory, "IMG_1118.CR3").exists())
        assertEquals(listOf(100 to 100), progress)
        assertEquals(1, finished)
        assertTrue(
            store.ledger(deviceKey)!!.entries.any {
                it.key.descriptor.ptpHandle?.toLong() == 1118L &&
                    it.kind == SyncRecordEntryKind.IMPORTED
            },
        )
        assertTrue(journal.snapshot.isEmpty())
    }

    @Test
    fun shouldSkipOtherDetailWithoutDownloadingOrRepeatingTheLookup() = runBlocking {
        val initial = rows(1117)
        val next = rows(1118)
        val access = ScriptedHandleAccess(
            listings = listOf(initial, next, next),
            detailRows = mapOf(1118L to row(1118, name = "IMG_1118.TXT")),
        )
        val records = records()
        val ingest = RecordingIngest()
        val loop = loop(access, records, ingest)
        loop.seed(initial.toCameraEnumeration(), records.reconcile(initial.toCameraEnumeration()))

        loop.pollOnce()
        val other = loop.pollOnce()
        val again = loop.pollOnce()

        assertTrue(other.imported.isEmpty())
        assertTrue(again.imported.isEmpty())
        assertEquals(listOf(1118L), access.detailCalls)
        assertTrue(access.downloads.isEmpty())
        assertTrue(ingest.calls.isEmpty())
        assertTrue(
            store.ledger(deviceKey)!!.entries.none {
                it.key.descriptor.ptpHandle?.toLong() == 1118L &&
                    it.kind == SyncRecordEntryKind.IMPORTED
            },
        )
    }

    @Test
    fun shouldSkipUnsupportedOrInvalidDetailWithoutDownloadingOrRepeatingTheLookup() = runBlocking {
        for (failure in listOf(
            GphotoObjectHandlesUnavailableException("detail unavailable"),
            GphotoSessionException(0, "object name is not valid UTF-8"),
        )) {
            val initial = rows(1117)
            val next = rows(1118)
            val access = ScriptedHandleAccess(
                listings = listOf(initial, next, next),
                detailFailures = mapOf(1118L to failure),
            )
            val records = records()
            val ingest = RecordingIngest()
            val loop = loop(access, records, ingest)
            loop.seed(initial.toCameraEnumeration(), records.reconcile(initial.toCameraEnumeration()))

            loop.pollOnce()
            loop.pollOnce()
            val again = loop.pollOnce()

            assertTrue(again.imported.isEmpty())
            assertEquals(listOf(1118L), access.detailCalls)
            assertTrue(access.downloads.isEmpty())
            assertTrue(ingest.calls.isEmpty())
        }
    }

    @Test
    fun shouldRetryTransientDetailFailure_untilDetailSucceedsAndImportsOnce() = runBlocking {
        val initial = rows(1117)
        val next = rows(1118)
        val access = ScriptedHandleAccess(
            listings = listOf(initial, next, next, next),
            detailSequences = mapOf(
                1118L to listOf(
                    GphotoSessionException(-2, "temporary storage query failed"),
                    GphotoSessionException(-1, "temporary ObjectInfo failure"),
                ),
            ),
        )
        val records = records()
        val ingest = RecordingIngest()
        val loop = loop(access, records, ingest)
        loop.seed(initial.toCameraEnumeration(), records.reconcile(initial.toCameraEnumeration()))

        loop.pollOnce()
        val firstFailure = loop.pollOnce()
        val secondFailure = loop.pollOnce()
        val recovered = loop.pollOnce()

        assertTrue(firstFailure.imported.isEmpty())
        assertTrue(secondFailure.imported.isEmpty())
        assertEquals(listOf(1118L), recovered.imported.map { it.descriptor.ptpHandle?.toLong() })
        assertEquals(listOf(1118L, 1118L, 1118L), access.detailCalls)
        assertEquals(listOf(1118L), access.downloads.map { it.handle })
        assertEquals(listOf("IMG_1118.JPG"), ingest.calls.map { it.stagedFile.name })
    }

    @Test
    fun shouldRetryZeroSizeJpegDetail_andDownloadOnlyAfterSizeBecomesPositive() = runBlocking {
        val initial = rows(1117)
        val next = rows(1118)
        val zero = row(1118, sizeBytes = 0)
        val ready = row(1118, sizeBytes = 100)
        val access = ScriptedHandleAccess(
            listings = listOf(initial, next, next, next),
            detailSequences = mapOf(1118L to listOf(zero, zero, ready)),
        )
        val records = records()
        val ingest = RecordingIngest()
        val loop = loop(access, records, ingest)
        loop.seed(initial.toCameraEnumeration(), records.reconcile(initial.toCameraEnumeration()))

        loop.pollOnce()
        val zeroOne = loop.pollOnce()
        val zeroTwo = loop.pollOnce()
        assertTrue(zeroOne.imported.isEmpty())
        assertTrue(zeroTwo.imported.isEmpty())
        assertTrue(access.downloads.isEmpty())
        val positive = loop.pollOnce()
        assertEquals(listOf(1118L), positive.imported.map { it.descriptor.ptpHandle?.toLong() })
        assertEquals(listOf(1118L, 1118L, 1118L), access.detailCalls)
        assertEquals(listOf(1118L), access.downloads.map { it.handle })
        assertEquals(listOf("IMG_1118.JPG"), ingest.calls.map { it.stagedFile.name })
    }

    @Test
    fun shouldRetryZeroSizeRawDetail_andDownloadOnlyAfterSizeBecomesPositive() = runBlocking {
        val initial = rows(1117)
        val next = rows(1118)
        val zero = row(1118, name = "IMG_1118.CR3", sizeBytes = 0)
        val ready = row(1118, name = "IMG_1118.CR3", sizeBytes = 100)
        val access = ScriptedHandleAccess(
            listings = listOf(initial, next, next, next),
            detailSequences = mapOf(1118L to listOf(zero, zero, ready)),
        )
        val records = records()
        val ingest = RecordingIngest()
        val loop = loop(access, records, ingest)
        loop.seed(initial.toCameraEnumeration(), records.reconcile(initial.toCameraEnumeration()))

        loop.pollOnce()
        val zeroOne = loop.pollOnce()
        val zeroTwo = loop.pollOnce()
        assertTrue(zeroOne.imported.isEmpty())
        assertTrue(zeroTwo.imported.isEmpty())
        assertTrue(access.downloads.isEmpty())
        val positive = loop.pollOnce()
        assertEquals(listOf(1118L), positive.imported.map { it.descriptor.ptpHandle?.toLong() })
        assertEquals(listOf(1118L, 1118L, 1118L), access.detailCalls)
        assertEquals(listOf(1118L), access.downloads.map { it.handle })
        assertEquals(listOf("IMG_1118.CR3"), ingest.calls.map { it.stagedFile.name })
        assertEquals(listOf(CameraMediaKind.RAW), ingest.calls.map { it.mediaKind })
    }

    @Test
    fun shouldImportRawAndJpegWithSameStem_withoutConflict() = runBlocking {
        val initial = rows(1117)
        val next = initial.copy(
            objects = initial.objects + listOf(
                GphotoObjectHandleRef(handle = 1118, storageId = STORAGE_ID),
                GphotoObjectHandleRef(handle = 1119, storageId = STORAGE_ID),
            ),
        )
        val access = ScriptedHandleAccess(
            listings = listOf(initial, next),
            detailRows = mapOf(
                1118L to row(1118, name = "IMG_1118.CR3"),
                1119L to row(1119, name = "IMG_1118.JPG"),
            ),
        )
        val records = records()
        val ingest = RecordingIngest()
        val loop = loop(access, records, ingest)
        loop.seed(initial.toCameraEnumeration(), records.reconcile(initial.toCameraEnumeration()))

        loop.pollOnce()
        val result = loop.pollOnce()

        assertEquals(setOf(1118L, 1119L), result.imported.map { it.descriptor.ptpHandle?.toLong() }.toSet())
        assertEquals(setOf(1118L, 1119L), access.downloads.map { it.handle }.toSet())
        assertEquals(listOf("IMG_1118.CR3", "IMG_1118.JPG"), ingest.calls.map { it.stagedFile.name })
        assertEquals(
            listOf(CameraMediaKind.RAW, CameraMediaKind.JPEG),
            ingest.calls.map { it.mediaKind },
        )
        assertTrue(File(directory, "IMG_1118.CR3").exists())
        assertTrue(File(directory, "IMG_1118.JPG").exists())
        val ledger = store.ledger(deviceKey)!!
        assertTrue(
            ledger.entries.any {
                it.key.descriptor.ptpHandle?.toLong() == 1118L &&
                    it.kind == SyncRecordEntryKind.IMPORTED
            },
        )
        assertTrue(
            ledger.entries.any {
                it.key.descriptor.ptpHandle?.toLong() == 1119L &&
                    it.kind == SyncRecordEntryKind.IMPORTED
            },
        )
    }

    @Test
    fun shouldImportRawThenJpegWithSameStem_onLaterPollsWithoutConflict() = runBlocking {
        val initial = rows(1117)
        val rawRow = GphotoObjectHandleRef(handle = 1118, storageId = STORAGE_ID)
        val jpegRow = GphotoObjectHandleRef(handle = 1119, storageId = STORAGE_ID)
        val withRaw = initial.copy(objects = initial.objects + rawRow)
        val withBoth = initial.copy(objects = initial.objects + listOf(rawRow, jpegRow))
        val access = ScriptedHandleAccess(
            listings = listOf(initial, withRaw, withBoth),
            detailRows = mapOf(
                1118L to row(1118, name = "IMG_1118.CR3"),
                1119L to row(1119, name = "IMG_1118.JPG"),
            ),
        )
        val records = records()
        val ingest = RecordingIngest()
        val loop = loop(access, records, ingest)
        loop.seed(initial.toCameraEnumeration(), records.reconcile(initial.toCameraEnumeration()))

        loop.pollOnce()
        val rawPoll = loop.pollOnce()
        val jpegPoll = loop.pollOnce()

        assertEquals(listOf(1118L), rawPoll.imported.map { it.descriptor.ptpHandle?.toLong() })
        assertEquals(listOf(1119L), jpegPoll.imported.map { it.descriptor.ptpHandle?.toLong() })
        assertEquals(listOf(1118L, 1119L), access.downloads.map { it.handle })
        assertEquals(listOf("IMG_1118.CR3", "IMG_1118.JPG"), ingest.calls.map { it.stagedFile.name })
        assertEquals(
            listOf(CameraMediaKind.RAW, CameraMediaKind.JPEG),
            ingest.calls.map { it.mediaKind },
        )
        assertTrue(File(directory, "IMG_1118.CR3").exists())
        assertTrue(File(directory, "IMG_1118.JPG").exists())
    }

    @Test
    fun shouldSkipFolderDetailWithoutDownloading() = runBlocking {
        val initial = rows(1)
        val next = GphotoObjectHandleRefListing(
            apiVersion = 1,
            objects = rows(1).objects + GphotoObjectHandleRef(2, STORAGE_ID),
            complete = true,
            failures = 0,
            firstError = 0,
        )
        val access = ScriptedHandleAccess(
            listings = listOf(initial, next),
            detailRows = mapOf(
                2L to row(2, name = "100CANON", flags = 3, objectFormat = 0x3001, sizeBytes = 0),
            ),
        )
        val records = records()
        val loop = loop(access, records, RecordingIngest())
        loop.seed(initial.toCameraEnumeration(), records.reconcile(initial.toCameraEnumeration()))

        loop.pollOnce()
        val second = loop.pollOnce()

        assertTrue(second.imported.isEmpty())
        assertEquals(listOf(2L), access.detailCalls)
        assertTrue(access.downloads.isEmpty())
    }

    @Test
    fun shouldRetryAFailedNewHandleOnTheNextPoll_withoutAskingForDetailAgain() = runBlocking {
        val initial = rows(1117)
        val next = rows(1118)
        val access = ScriptedHandleAccess(
            listings = listOf(initial, next, next),
            results = listOf(
                GphotoDownloadResult.Failure(
                    code = -7,
                    message = "I/O problem",
                    bytesWritten = 0,
                    stagingFileRemoved = true,
                ),
                GphotoDownloadResult.Success(100, 100),
            ),
        )
        val records = records()
        val ingest = RecordingIngest()
        val loop = loop(access, records, ingest)
        loop.seed(initial.toCameraEnumeration(), records.reconcile(initial.toCameraEnumeration()))

        loop.pollOnce()
        val failed = loop.pollOnce()
        val retried = loop.pollOnce()

        assertEquals(1, failed.failed.size)
        assertEquals(1, retried.imported.size)
        assertEquals(listOf(1118L), access.detailCalls)
        assertEquals(2, access.downloads.size)
        assertEquals(1, ingest.calls.size)
    }

    @Test
    fun shouldNotDownloadBeforeAnAcceptanceBaselineIsComplete() = runBlocking {
        val partial = rows(1056, complete = false)
        val complete = rows(1056)
        val next = rows(1057)
        val access = ScriptedHandleAccess(listOf(partial, complete, next))
        val records = records()
        val ingest = RecordingIngest()
        val acceptance = GphotoHandleAcceptance(
            records = records,
            journal = InMemoryCameraImportJournal(),
            initialPlan = cleanPlan(),
            diagnosticSink = PtpDiagnosticSink.NoOp,
        )
        val loop = loop(access, records, ingest, acceptance)

        val first = loop.pollOnce()
        val second = loop.pollOnce()

        assertTrue(first.imported.isEmpty())
        assertTrue(second.imported.isEmpty())
        assertTrue(access.downloads.isEmpty())
        assertTrue(access.detailCalls.isEmpty())

        val third = loop.pollOnce()

        assertEquals(listOf(1057L), access.detailCalls)
        assertEquals(listOf(1057L), access.downloads.map { it.handle })
        assertEquals(listOf(1057L), third.imported.map { it.descriptor.ptpHandle?.toLong() })
    }

    @Test
    fun shouldRejectAcceptanceWhenAJournalTaskAlreadyExists() = runBlocking {
        val records = records()
        val journal = InMemoryCameraImportJournal()
        val key = SyncRecordKey(rows(1).objects.single().toAutomaticDescriptor()!!)
        journal.begin(records.deviceKey, key, CameraMediaKind.JPEG)
        val access = ScriptedHandleAccess(listOf(rows(1056)))
        val ingest = RecordingIngest()
        val acceptance = GphotoHandleAcceptance(
            records = records,
            journal = journal,
            initialPlan = cleanPlan(),
            diagnosticSink = PtpDiagnosticSink.NoOp,
        )
        val loop = loop(access, records, ingest, acceptance)

        loop.pollOnce()

        assertTrue(access.downloads.isEmpty())
        assertTrue(access.detailCalls.isEmpty())
        assertTrue(ingest.calls.isEmpty())
    }

    @Test
    fun shouldRejectAcceptanceWhenTheInitialPlanAlreadyHasHistory() = runBlocking {
        val records = records()
        val history = SyncRecordKey(rows(1).objects.single().toAutomaticDescriptor()!!)
        val access = ScriptedHandleAccess(listOf(rows(1056)))
        val ingest = RecordingIngest()
        val acceptance = GphotoHandleAcceptance(
            records = records,
            journal = InMemoryCameraImportJournal(),
            initialPlan = SyncReconcilePlan(
                alreadyKnown = listOf(history),
                legacy = LegacySyncRecord.NoRecord,
            ),
            diagnosticSink = PtpDiagnosticSink.NoOp,
        )
        val loop = loop(access, records, ingest, acceptance)

        loop.pollOnce()

        assertTrue(access.downloads.isEmpty())
        assertTrue(access.detailCalls.isEmpty())
        assertTrue(ingest.calls.isEmpty())
    }

    @Test
    fun shouldRejectAnEmptyAcceptanceBaseline() = runBlocking {
        val empty = rows(0)
        val access = ScriptedHandleAccess(listOf(empty))
        val records = records()
        val ingest = RecordingIngest()
        val acceptance = GphotoHandleAcceptance(
            records = records,
            journal = InMemoryCameraImportJournal(),
            initialPlan = cleanPlan(),
            diagnosticSink = PtpDiagnosticSink.NoOp,
        )
        val loop = loop(access, records, ingest, acceptance)

        val result = loop.pollOnce()

        assertTrue(result.imported.isEmpty())
        assertTrue(access.downloads.isEmpty())
        assertTrue(access.detailCalls.isEmpty())
        assertTrue(ingest.calls.isEmpty())
    }

    @Test
    fun shouldRejectAcceptanceWhenABaselineHandleDisappears() = runBlocking {
        val initial = rows(1056)
        val missing = rows(1055)
        val access = ScriptedHandleAccess(listOf(initial, missing, initial))
        val records = records()
        val ingest = RecordingIngest()
        val acceptance = GphotoHandleAcceptance(
            records = records,
            journal = InMemoryCameraImportJournal(),
            initialPlan = cleanPlan(),
            diagnosticSink = PtpDiagnosticSink.NoOp,
        )
        val loop = loop(access, records, ingest, acceptance)

        loop.pollOnce()
        loop.pollOnce()
        loop.pollOnce()

        assertTrue(access.downloads.isEmpty())
        assertTrue(access.detailCalls.isEmpty())
        assertTrue(ingest.calls.isEmpty())
    }

    @Test
    fun shouldRejectAcceptanceWhenMoreThanOneNewHandleAppears() = runBlocking {
        val initial = rows(1056)
        val multiple = rows(1058)
        val access = ScriptedHandleAccess(listOf(initial, multiple))
        val records = records()
        val ingest = RecordingIngest()
        val acceptance = GphotoHandleAcceptance(
            records = records,
            journal = InMemoryCameraImportJournal(),
            initialPlan = cleanPlan(),
            diagnosticSink = PtpDiagnosticSink.NoOp,
        )
        val loop = loop(access, records, ingest, acceptance)

        loop.pollOnce()
        loop.pollOnce()

        assertTrue(access.downloads.isEmpty())
        assertTrue(access.detailCalls.isEmpty())
        assertTrue(ingest.calls.isEmpty())
    }

    @Test
    fun shouldNotRetryAfterTheSingleAcceptanceBudgetIsConsumed() = runBlocking {
        val initial = rows(1056)
        val next = rows(1057)
        val access = ScriptedHandleAccess(
            listings = listOf(initial, next, next),
            results = listOf(
                GphotoDownloadResult.Failure(
                    code = -7,
                    message = "I/O problem",
                    bytesWritten = 0,
                    stagingFileRemoved = true,
                ),
            ),
        )
        val records = records()
        val ingest = RecordingIngest()
        val acceptance = GphotoHandleAcceptance(
            records = records,
            journal = InMemoryCameraImportJournal(),
            initialPlan = cleanPlan(),
            diagnosticSink = PtpDiagnosticSink.NoOp,
        )
        val loop = loop(access, records, ingest, acceptance)

        loop.pollOnce()
        val failed = loop.pollOnce()
        val retried = loop.pollOnce()

        assertEquals(1, failed.failed.size)
        assertTrue(retried.imported.isEmpty())
        assertEquals(listOf(1057L), access.detailCalls)
        assertEquals(listOf(1057L), access.downloads.map { it.handle })
        assertTrue(ingest.calls.isEmpty())
    }

    @Test
    fun shouldDownloadExactlyOneNewJpegAfterAcceptanceBaseline() = runBlocking {
        val initial = rows(1056)
        val next = rows(1057)
        val access = ScriptedHandleAccess(listOf(initial, next))
        val records = records()
        val ingest = RecordingIngest()
        val diagnostics = RecordingDiagnosticSink()
        val acceptance = GphotoHandleAcceptance(
            records = records,
            journal = InMemoryCameraImportJournal(),
            initialPlan = cleanPlan(),
            diagnosticSink = diagnostics,
        )
        val loop = loop(access, records, ingest, acceptance)

        loop.pollOnce()
        val second = loop.pollOnce()

        assertEquals(listOf(1057L), access.detailCalls)
        assertEquals(listOf(1057L), access.downloads.map { it.handle })
        assertEquals(listOf("IMG_1057.JPG"), ingest.calls.map { it.stagedFile.name })
        assertEquals(1, ingest.calls.size)
        assertTrue(
            diagnostics.events.any { (event, fields) ->
                event == "handle_acceptance_baseline_ready" && fields["count"] == 1056
            },
        )
        assertTrue(
            diagnostics.events.any { (event, fields) ->
                event == "handle_acceptance_download_complete" &&
                    fields["baseline"] == 1056 &&
                    fields["new"] == 1
            },
        )
        assertTrue(
            diagnostics.events.none { (event, _) -> event == "handle_acceptance_rejected" },
        )
    }

    @Test
    fun shouldRejectAcceptanceWhenNewDetailIsNotJpeg() = runBlocking {
        val initial = rows(1056)
        val next = rows(1057)
        val access = ScriptedHandleAccess(
            listings = listOf(initial, next, next),
            detailRows = mapOf(1057L to row(1057, name = "IMG_1057.CR3")),
        )
        val records = records()
        val ingest = RecordingIngest()
        val diagnostics = RecordingDiagnosticSink()
        val acceptance = GphotoHandleAcceptance(
            records = records,
            journal = InMemoryCameraImportJournal(),
            initialPlan = cleanPlan(),
            diagnosticSink = diagnostics,
        )
        val loop = loop(access, records, ingest, acceptance, diagnosticSink = diagnostics)

        loop.pollOnce()
        loop.pollOnce()
        loop.pollOnce()

        assertTrue(access.downloads.isEmpty())
        assertTrue(ingest.calls.isEmpty())
        assertEquals(listOf(1057L), access.detailCalls)
        assertTrue(
            diagnostics.events.any { (event, fields) ->
                event == "handle_acceptance_rejected" && fields["reason"] == "new_object_is_not_jpeg"
            },
        )
        assertTrue(
            diagnostics.events.any { (event, fields) ->
                event == "handle_detail_skipped" &&
                    fields["reason"] == "permit_denied" &&
                    fields["objectFormat"] == "0x3801" &&
                    fields["ext"] == ".cr3" &&
                    fields["sizeZero"] == false
            },
        )
    }

    @Test
    fun shouldRecordSanitizedDetailDiagnostics_forOkOtherKindAndZeroSize() = runBlocking {
        val refs = GphotoObjectHandleRefListing(
            apiVersion = 1,
            objects = listOf(
                GphotoObjectHandleRef(handle = 41, storageId = STORAGE_ID),
                GphotoObjectHandleRef(handle = 42, storageId = STORAGE_ID),
                GphotoObjectHandleRef(handle = 43, storageId = STORAGE_ID),
            ),
            complete = true,
            failures = 0,
            firstError = 0,
        )
        val access = ScriptedHandleAccess(
            listings = listOf(refs),
            detailRows = mapOf(
                41L to row(41, name = "SECRET_0001.JPG"),
                42L to row(42, name = "SECRET_0002.TXT", objectFormat = 0x3000),
                43L to row(43, name = "SECRET_0003.CR3", sizeBytes = 0),
            ),
        )
        val diagnostics = RecordingDiagnosticSink()
        val source = GphotoHandleObjectSource(
            handles = access,
            ioDispatcher = Dispatchers.Unconfined,
            transferListener = FileTransferListener { _, _, _ -> },
            diagnosticSink = diagnostics,
        )
        val listing = source.listObjects()

        for (entry in listing.entries) {
            source.prepareEntry(SyncRecordKey(entry.descriptor), entry)
        }

        val detailEvents = diagnostics.events.filter {
            it.first == "detail_ok" || it.first == "handle_detail_skipped"
        }
        assertEquals(3, detailEvents.size)
        assertEquals("detail_ok", detailEvents[0].first)
        assertTrue(detailEvents[0].second["reason"] == null)
        assertEquals("0x3801", detailEvents[0].second["objectFormat"])
        assertEquals(".jpg", detailEvents[0].second["ext"])
        assertEquals(false, detailEvents[0].second["sizeZero"])
        assertEquals("handle_detail_skipped", detailEvents[1].first)
        assertEquals("other_kind", detailEvents[1].second["reason"])
        assertEquals("0x3000", detailEvents[1].second["objectFormat"])
        assertEquals(".txt", detailEvents[1].second["ext"])
        assertEquals(false, detailEvents[1].second["sizeZero"])
        assertEquals("handle_detail_skipped", detailEvents[2].first)
        assertEquals("zero_size", detailEvents[2].second["reason"])
        assertEquals("0x3801", detailEvents[2].second["objectFormat"])
        assertEquals(".cr3", detailEvents[2].second["ext"])
        assertEquals(true, detailEvents[2].second["sizeZero"])
        val allowedKeys = setOf("reason", "objectFormat", "ext", "sizeZero")
        assertTrue(detailEvents.all { it.second.keys.all { key -> key in allowedKeys } })
        assertTrue(
            detailEvents.none { (_, fields) ->
                fields.values.any { value -> value.toString().contains("SECRET") }
            },
        )
    }

    @Test
    fun shouldRecordDetailFailureSkipReasons_withoutDetailFields() = runBlocking {
        val unavailable = GphotoObjectHandlesUnavailableException("detail unavailable")
        val permanent = GphotoSessionException(0, "object name is not valid UTF-8")
        for ((handle, failure, reason) in listOf(
            Triple(41L, unavailable, "unavailable"),
            Triple(42L, permanent, "permanent_error"),
        )) {
            val refs = GphotoObjectHandleRefListing(
                apiVersion = 1,
                objects = listOf(GphotoObjectHandleRef(handle = handle, storageId = STORAGE_ID)),
                complete = true,
                failures = 0,
                firstError = 0,
            )
            val access = ScriptedHandleAccess(
                listings = listOf(refs),
                detailFailures = mapOf(handle to failure),
            )
            val diagnostics = RecordingDiagnosticSink()
            val source = GphotoHandleObjectSource(
                handles = access,
                ioDispatcher = Dispatchers.Unconfined,
                transferListener = FileTransferListener { _, _, _ -> },
                diagnosticSink = diagnostics,
            )
            val entry = source.listObjects().entries.single()

            source.prepareEntry(SyncRecordKey(entry.descriptor), entry)

            assertEquals(
                listOf("handle_detail_skipped" to mapOf("reason" to reason)),
                diagnostics.events,
            )
        }
    }

    @Test
    fun shouldForbidDirectBaselineHandleAndExactMetadataMismatch() = runBlocking {
        val initial = rows(1056)
        val next = rows(1057)
        val access = ScriptedHandleAccess(listOf(initial, next))
        val records = records()
        val acceptance = GphotoHandleAcceptance(
            records = records,
            journal = InMemoryCameraImportJournal(),
            initialPlan = cleanPlan(),
            diagnosticSink = PtpDiagnosticSink.NoOp,
        )
        val source = GphotoHandleObjectSource(
            handles = access,
            ioDispatcher = Dispatchers.Unconfined,
            transferListener = FileTransferListener { _, _, _ -> },
            acceptance = acceptance,
        )
        val first = source.listObjects()
        val second = source.listObjects()
        val baselineKey = SyncRecordKey(first.entries.first().descriptor)
        val newKey = SyncRecordKey(second.entries.last().descriptor)

        val baselineResult = source.downloadObject(
            baselineKey,
            File(directory, "baseline.jpg"),
        )
        assertTrue(baselineResult is CameraDownloadResult.Failed)
        assertTrue(access.downloads.isEmpty())

        val prepared = source.prepareEntry(newKey, second.entries.last())
        assertTrue(prepared != null)
        val newRow = row(1057)
        assertTrue(!acceptance.authorizeDownload(newRow.copy(sizeBytes = newRow.sizeBytes + 1)))

        val newResult = source.downloadObject(newKey, File(directory, "new.jpg"))
        assertTrue(newResult is CameraDownloadResult.Complete)
        assertEquals(listOf(1057L), access.downloads.map { it.handle })
    }

    @Test
    fun shouldExcludeReservedHandlesAndInvalidStoragesFromTheHandleCatalogue() = runBlocking {
        val listing = GphotoObjectHandleRefListing(
            apiVersion = 1,
            objects = listOf(
                GphotoObjectHandleRef(handle = 3, storageId = STORAGE_ID),
                GphotoObjectHandleRef(handle = 0, storageId = STORAGE_ID),
                GphotoObjectHandleRef(handle = 0xFFFF_FFFFL, storageId = STORAGE_ID),
                GphotoObjectHandleRef(handle = 4, storageId = 0),
                GphotoObjectHandleRef(handle = 5, storageId = 0xFFFF_FFFFL),
            ),
            complete = true,
            failures = 0,
            firstError = 0,
        )

        val enumeration = listing.toCameraEnumeration()

        assertEquals(listOf(3L), enumeration.objects.map { it.ptpHandle?.toLong() })
        assertEquals("/store_00010001", enumeration.objects.single().storageKey)
        assertEquals(PtpHandleIdentity.strongId(3), enumeration.objects.single().strongId)
    }

    private fun loop(
        access: ScriptedHandleAccess,
        records: SessionSyncRecords,
        ingest: RecordingIngest,
        acceptance: GphotoHandleAcceptance? = null,
        journal: CameraImportJournal = InMemoryCameraImportJournal(),
        transferListener: FileTransferListener = FileTransferListener { _, _, _ -> },
        transferFinishedListener: FileTransferFinishedListener = FileTransferFinishedListener { _ -> },
        diagnosticSink: PtpDiagnosticSink = PtpDiagnosticSink.NoOp,
    ): IncrementalJpegImportLoop = IncrementalJpegImportLoop(
        source = GphotoHandleObjectSource(
            handles = access,
            ioDispatcher = Dispatchers.Unconfined,
            transferListener = transferListener,
            acceptance = acceptance,
            transferFinishedListener = transferFinishedListener,
            diagnosticSink = diagnosticSink,
        ),
        records = records,
        ingest = ingest,
        journal = journal,
        downloadDirectory = { directory },
        pollIntervalMs = 1,
    )

    private fun cleanPlan(): SyncReconcilePlan = SyncReconcilePlan(legacy = LegacySyncRecord.NoRecord)

    private fun handleSource(access: GphotoHandleAccess): GphotoHandleObjectSource =
        GphotoHandleObjectSource(
            handles = access,
            ioDispatcher = Dispatchers.Unconfined,
            transferListener = FileTransferListener { _, _, _ -> },
        )

    private fun fixedRecords(): DeviceSyncRecords {
        val records = records()
        return object : DeviceSyncRecords {
            override suspend fun forDevice(
                deviceId: UsbPtpDeviceId,
                ptpSerial: String?,
            ): SessionSyncRecords = records
        }
    }

    private fun records(): SessionSyncRecords = SessionSyncRecords(
        identity = syncDeviceIdentity(deviceKey, "4839201137"),
        legacyRecord = LegacySyncRecord.NoRecord,
        book = SyncRecordBook(store, clock = { 1_000L }),
        mode = SyncImportMode.HANDLE_AUTOMATIC,
    )

    private fun rows(
        count: Int,
        complete: Boolean = true,
    ): GphotoObjectHandleRefListing = GphotoObjectHandleRefListing(
        apiVersion = 1,
        objects = (1..count).map { index ->
            GphotoObjectHandleRef(handle = index.toLong(), storageId = STORAGE_ID)
        },
        complete = complete,
        failures = if (complete) 0 else 1,
        firstError = if (complete) 0 else -1,
    )

    private fun row(
        handle: Long,
        name: String = "IMG_%04d.JPG".format(handle),
        folder: String = "/store_00010001/DCIM/100CANON",
        storageId: Long = STORAGE_ID,
        flags: Int = 2,
        objectFormat: Int = 0x3801,
        sizeBytes: Long = 100,
    ) = GphotoObjectHandle(
        handle = handle,
        storageId = storageId,
        objectFormat = objectFormat,
        flags = flags.toLong(),
        sizeBytes = sizeBytes,
        modifiedEpochSeconds = 1_000,
        folder = folder,
        name = name,
        folderHex = folder.toByteArray(Charsets.UTF_8).toHex(),
        nameHex = name.toByteArray(Charsets.UTF_8).toHex(),
    )

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private class RecordingDiagnosticSink : PtpDiagnosticSink {
        val events = mutableListOf<Pair<String, Map<String, Any?>>>()

        override val sanitizer: cn.devcxl.photosync.ptp.diagnostics.DiagnosticSanitizer
            get() = PtpDiagnosticSink.NoOp.sanitizer

        override fun nextSessionTag(): String = "acceptance-test"

        override fun record(
            tag: String,
            event: String,
            fields: Map<String, Any?>,
            error: Throwable?,
        ) {
            events += event to fields
        }
    }

    private class AcceptanceCameraGateway(
        private val camera: UsbPtpDeviceId,
        private val sessions: ArrayDeque<CameraSession>,
    ) : UsbCameraGateway {
        override fun attachedCameras(): List<UsbPtpDeviceId> = listOf(camera)

        override fun permissionFor(deviceId: UsbPtpDeviceId): UsbPermission =
            if (deviceId == camera) UsbPermission.Granted else UsbPermission.Missing

        override suspend fun requestPermission(deviceId: UsbPtpDeviceId) = Unit

        override suspend fun openSession(deviceId: UsbPtpDeviceId): CameraSession =
            sessions.removeFirst()

        override fun recordEnumeration(trigger: String) = Unit

        override fun recordPermissionResult(outcome: String, deviceId: UsbPtpDeviceId) = Unit
    }

    private class AcceptanceCameraSession(
        private val delegate: ScriptedCameraSession,
        private val access: GphotoHandleAccess,
    ) : CameraSession by delegate {
        override suspend fun openObjectSource(
            environment: CameraSyncEnvironment,
        ): CameraObjectSource {
            val acceptance = GphotoHandleAcceptance(
                records = environment.syncRecords,
                journal = environment.photoJournal,
                initialPlan = environment.initialPlan,
                diagnosticSink = environment.diagnosticSink,
            )
            return GphotoHandleObjectSource(
                handles = access,
                ioDispatcher = Dispatchers.Unconfined,
                transferListener = environment.transferListener,
                acceptance = acceptance,
                transferFinishedListener = environment.transferFinishedListener,
                diagnosticSink = environment.diagnosticSink,
            )
        }
    }

    private class ScriptedHandleAccess(
        listings: List<GphotoObjectHandleRefListing>,
        private val detailRows: Map<Long, GphotoObjectHandle> = emptyMap(),
        private val detailFailures: Map<Long, Exception> = emptyMap(),
        detailSequences: Map<Long, List<Any>> = emptyMap(),
        private val results: List<GphotoDownloadResult> = emptyList(),
    ) : GphotoHandleAccess {
        private val pendingListings = ArrayDeque(listings)
        private val pendingResults = ArrayDeque(results)
        private val pendingDetails = detailSequences.mapValues { (_, values) -> ArrayDeque(values) }
        val downloads = mutableListOf<GphotoObjectHandle>()
        val detailCalls = mutableListOf<Long>()
        var listCalls = 0
            private set

        override fun listObjectHandleRefs(): GphotoObjectHandleRefListing {
            listCalls++
            check(pendingListings.isNotEmpty()) { "no queued handle ref listing" }
            return pendingListings.removeFirst()
        }

        override fun getObjectHandleDetail(storageId: Long, handle: Long): GphotoObjectHandle {
            detailCalls += handle
            pendingDetails[handle]?.let { queue ->
                if (queue.isNotEmpty()) {
                    return when (val next = queue.removeFirst()) {
                        is Exception -> throw next
                        is GphotoObjectHandle -> next
                        else -> error("unsupported scripted detail outcome")
                    }
                }
            }
            detailFailures[handle]?.let { throw it }
            return detailRows[handle] ?: row(handle).copy(storageId = storageId)
        }

        override fun downloadByHandle(
            handle: GphotoObjectHandle,
            stagingFile: File,
            listener: GphotoTransferListener?,
        ): GphotoDownloadResult {
            downloads += handle
            val result = if (pendingResults.isEmpty()) {
                GphotoDownloadResult.Success(handle.sizeBytes, handle.sizeBytes)
            } else {
                pendingResults.removeFirst()
            }
            if (result is GphotoDownloadResult.Success) {
                stagingFile.writeBytes(ByteArray(handle.sizeBytes.toInt()) { 1 })
                listener?.onProgress(handle.sizeBytes, handle.sizeBytes)
            }
            return result
        }

        override fun cancelDownload() = Unit

        private fun row(handle: Long): GphotoObjectHandle {
            val folder = "/store_00010001/DCIM/100CANON"
            val name = "IMG_%04d.JPG".format(handle)
            return GphotoObjectHandle(
                handle = handle,
                storageId = STORAGE_ID,
                objectFormat = 0x3801,
                flags = 2,
                sizeBytes = 100,
                modifiedEpochSeconds = 1_000,
                folder = folder,
                name = name,
                folderHex = folder.toByteArray(Charsets.UTF_8).toHex(),
                nameHex = name.toByteArray(Charsets.UTF_8).toHex(),
            )
        }

        private fun ByteArray.toHex(): String =
            joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    private class RecordingIngest : CameraPhotoIngest {
        data class Call(
            val stagedFile: File,
            val descriptor: SyncObjectDescriptor,
            val mediaKind: CameraMediaKind,
        )

        val calls = mutableListOf<Call>()

        override suspend fun ingest(
            stagedFile: File,
            descriptor: SyncObjectDescriptor,
            mediaKind: CameraMediaKind,
        ): Boolean {
            calls += Call(stagedFile, descriptor, mediaKind)
            return true
        }
    }

    private companion object {
        const val STORAGE_ID = 0x00010001L
    }
}
