package cn.devcxl.photosync.ptp.manager

import java.io.File

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

import cn.devcxl.photosync.data.entity.SyncDevice
import cn.devcxl.photosync.data.sync.InMemorySyncRecordStore
import cn.devcxl.photosync.data.sync.LegacySyncRecord
import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.data.sync.classifyLegacySyncRecord
import cn.devcxl.photosync.data.sync.ptpHandle
import cn.devcxl.photosync.data.sync.syncDeviceIdentity
import cn.devcxl.photosync.data.sync.withPtpHandle
import cn.devcxl.photosync.ptp.camera.CameraDirectoryEntry
import cn.devcxl.photosync.ptp.camera.InMemoryCameraImportJournal
import cn.devcxl.photosync.ptp.camera.CameraEnumeration
import cn.devcxl.photosync.ptp.camera.CameraMediaKind
import cn.devcxl.photosync.ptp.camera.CameraObjectListing
import cn.devcxl.photosync.ptp.camera.CameraFilePublisher
import cn.devcxl.photosync.ptp.camera.CameraObjectSource
import cn.devcxl.photosync.ptp.camera.RecordingCameraPhotoIngest
import cn.devcxl.photosync.ptp.camera.ScriptedCameraObjectSource
import cn.devcxl.photosync.ptp.camera.SessionSyncRecords
import cn.devcxl.photosync.ptp.camera.SyncRecordBook
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink

/**
 * Drives the polling import through the confirmed controller and a scripted session.
 *
 * The controller reconciles the first enumeration, then runs the incremental loop inside the
 * registered sync job because the session exposes a directory source. The double only feeds
 * listings and records calls; the loop, naming, ledger and ingest ordering are production code.
 */
class IncrementalImportSessionTest {

    private val camera = testCameraId()
    private val deviceKey = "canon-eos-r5"
    private lateinit var directory: File

    @Before
    fun setUp() {
        directory = File.createTempFile("incremental-session", "").let { probe ->
            probe.delete()
            probe.mkdirs()
            probe
        }
    }

    @After
    fun tearDown() {
        directory.deleteRecursively()
    }

    private fun photo(name: String, strongId: String? = null) = SyncObjectDescriptor(
        storageKey = "store_00010001",
        strongId = strongId,
        folder = "/store_00010001/DCIM/100CANON",
        fileName = name,
        sizeBytes = 1_000,
        modifiedAtEpochSeconds = 500,
    )

    private fun handlePhoto(name: String, handle: Int) = photo(name).withPtpHandle(handle)

    private fun entry(name: String, kind: CameraMediaKind = CameraMediaKind.JPEG) =
        CameraDirectoryEntry(photo(name), kind)

    private fun listing(vararg entries: CameraDirectoryEntry, complete: Boolean = true) =
        CameraObjectListing(entries.toList(), complete)

    private fun legacyRecord() = SyncDevice(
        deviceUUID = deviceKey,
        deviceName = "EOS R5",
        syncIdList = "1,2,3",
        syncAt = 100,
        updatedAt = 50,
        createdAt = 40,
    )

    private inner class Harness(
        legacy: SyncDevice? = legacyRecord(),
        source: CameraObjectSource?,
        withJournal: Boolean = true,
        handleCatalogue: CameraEnumeration? = null,
        serial: String? = "4839201137",
    ) {
        val store = InMemorySyncRecordStore()
        val records = PendingIncrementalRecords(
            book = SyncRecordBook(store, clock = { 1_000L }),
            deviceKey = deviceKey,
            legacy = classifyLegacySyncRecord(legacy),
            serial = serial,
        )
        val gateway = ScriptedUsbCameraGateway()
        val controller = UsbPtpConnectionController(
            gateway,
            Dispatchers.Unconfined,
            PtpDiagnosticSink.NoOp,
            deviceSyncRecords = records,
        )
        var syncBodyCalls = 0
        var source = source
        var handleCatalogue = handleCatalogue

        val journal = InMemoryCameraImportJournal()

        init {
            controller.setFileDownloadPath(directory.absolutePath)
            if (withJournal) {
                controller.setCameraImportJournal(journal)
            }
            gateway.attach(camera)
            gateway.grant(camera)
            gateway.configureSession = { session ->
                session.catalogue = CameraEnumeration(listOf(photo("IMG_0001.JPG")), complete = true)
                session.handleCatalogue = this.handleCatalogue
                session.objectSource = this.source
                session.syncBody = { syncBodyCalls += 1 }
            }
        }

        fun connect() {
            controller.connectToAvailableCamera()
        }
    }

    @Test
    fun shouldImportANewJpegThroughTheController_whenTheSessionProvidesASource() = runBlocking {
        val source = ScriptedCameraObjectSource().apply {
            enqueue(listing(entry("IMG_0001.JPG"), entry("IMG_0002.JPG")))
        }
        val ingest = RecordingCameraPhotoIngest()
        val harness = Harness(source = source)
        harness.controller.setPhotoIngest(ingest)

        harness.connect()

        assertEquals(UsbPtpConnectionState.Connected(camera), harness.controller.connectionState.value)
        assertEquals(listOf("IMG_0002.JPG"), ingest.calls.map { it.descriptor.fileName })
        assertTrue(harness.store.ledger(deviceKey)!!.entries.any { it.key.descriptor.fileName == "IMG_0002.JPG" })
        assertTrue(harness.store.ledger(deviceKey)!!.pending.any { it.key.descriptor.fileName == "IMG_0001.JPG" })
        assertEquals(0, harness.syncBodyCalls)
    }

    @Test
    fun shouldRunCommonRecovery_whenTheSessionHasNoObjectSource() = runBlocking {
        val harness = Harness(source = null)
        val ingest = RecordingCameraPhotoIngest()
        harness.controller.setPhotoIngest(ingest)
        val key = SyncRecordKey(photo("IMG_0001.JPG"))
        val job = harness.journal.begin(deviceKey, key, CameraMediaKind.JPEG)
        val file = File(directory, "IMG_0001.JPG").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        harness.journal.markPublishing(
            job.jobKey,
            file.absolutePath,
            file.absolutePath,
            file.length(),
            CameraFilePublisher().digest(file)!!,
        )
        harness.journal.markFileReady(job.jobKey, file.absolutePath)

        harness.connect()

        assertEquals(UsbPtpConnectionState.Connected(camera), harness.controller.connectionState.value)
        assertEquals(listOf("IMG_0001.JPG"), ingest.calls.map { it.descriptor.fileName })
        assertTrue(harness.journal.jobs(deviceKey).isEmpty())
        // The session's own runSync ran after the common recovery pass, not instead of it.
        assertEquals(1, harness.syncBodyCalls)
    }

    @Test
    fun shouldFailClosed_whenTheLinkIsLostDuringPolling() = runBlocking {
        val source = ScriptedCameraObjectSource().apply {
            linkLostKeys += SyncRecordKey(photo("IMG_0002.JPG"))
            enqueue(listing(entry("IMG_0001.JPG"), entry("IMG_0002.JPG")))
        }
        val harness = Harness(source = source)
        harness.controller.setPhotoIngest(RecordingCameraPhotoIngest())

        harness.connect()

        val state = harness.controller.connectionState.value
        val reason = when (state) {
            is UsbPtpConnectionState.Disconnected -> state.reason
            is UsbPtpConnectionState.Error -> state.reason
            else -> null
        }
        assertEquals("camera_link_lost", reason)
        assertTrue(harness.gateway.lastSession.closed)
        assertTrue(harness.journal.snapshot.isEmpty())
    }

    @Test
    fun shouldFailClosed_whenTheSessionEnumeratesButNoIngestIsWired() = runBlocking {
        val source = ScriptedCameraObjectSource().apply {
            enqueue(listing(entry("IMG_0001.JPG"), entry("IMG_0002.JPG")))
        }
        val harness = Harness(source = source)

        harness.connect()

        val state = harness.controller.connectionState.value
        val reason = when (state) {
            is UsbPtpConnectionState.Disconnected -> state.reason
            is UsbPtpConnectionState.Error -> state.reason
            else -> null
        }
        assertEquals("sync_ingest_unavailable", reason)
        assertTrue(harness.gateway.lastSession.closed)
        assertEquals(0, source.listCalls)
        assertEquals(0, harness.syncBodyCalls)
    }

    @Test
    fun shouldFailClosed_whenNoJournalIsWired() = runBlocking {
        val source = ScriptedCameraObjectSource().apply {
            enqueue(listing(entry("IMG_0001.JPG")))
        }
        val harness = Harness(source = source, withJournal = false)
        harness.controller.setPhotoIngest(RecordingCameraPhotoIngest())

        harness.connect()

        val state = harness.controller.connectionState.value
        val reason = when (state) {
            is UsbPtpConnectionState.Disconnected -> state.reason
            is UsbPtpConnectionState.Error -> state.reason
            else -> null
        }
        assertEquals("sync_ingest_unavailable", reason)
        assertTrue(harness.gateway.lastSession.closed)
    }

    @Test
    fun shouldBaselineTheFirstHandleScanWithoutDownloadingOrQueueing() = runBlocking {
        val card = CameraEnumeration(
            listOf(handlePhoto("IMG_0001.JPG", 1), handlePhoto("IMG_0002.JPG", 2)),
            complete = true,
        )
        val source = ScriptedCameraObjectSource().apply {
            enqueue(
                CameraObjectListing(
                    entries = card.objects.map { CameraDirectoryEntry(it, CameraMediaKind.JPEG) },
                    complete = true,
                ),
            )
        }
        val ingest = RecordingCameraPhotoIngest()
        val harness = Harness(
            legacy = SyncDevice(deviceUUID = deviceKey, syncAt = null, syncIdList = ""),
            source = source,
            handleCatalogue = card,
        )
        harness.controller.setPhotoIngest(ingest)

        harness.connect()

        assertEquals(UsbPtpConnectionState.Connected(camera), harness.controller.connectionState.value)
        assertTrue(ingest.calls.isEmpty())
        val ledger = requireNotNull(harness.store.ledger(deviceKey))
        assertEquals(2, ledger.entries.size)
        assertTrue(ledger.pending.isEmpty())
        assertTrue(harness.controller.pendingPhotos.value.isEmpty())
    }

    @Test
    fun shouldImportOnlyTheNewHandle_whenAHandleSessionReconnects() = runBlocking {
        val firstCard = CameraEnumeration(
            listOf(handlePhoto("IMG_0001.JPG", 1), handlePhoto("IMG_0002.JPG", 2)),
            complete = true,
        )
        val firstSource = ScriptedCameraObjectSource().apply {
            enqueue(
                CameraObjectListing(
                    entries = firstCard.objects.map { CameraDirectoryEntry(it, CameraMediaKind.JPEG) },
                    complete = true,
                ),
            )
        }
        val ingest = RecordingCameraPhotoIngest()
        val harness = Harness(
            legacy = SyncDevice(deviceUUID = deviceKey, syncAt = null, syncIdList = ""),
            source = firstSource,
            handleCatalogue = firstCard,
        )
        harness.controller.setPhotoIngest(ingest)
        harness.connect()
        assertTrue(ingest.calls.isEmpty())

        val secondCard = CameraEnumeration(
            firstCard.objects + handlePhoto("IMG_0003.JPG", 3),
            complete = true,
        )
        harness.handleCatalogue = secondCard
        harness.source = ScriptedCameraObjectSource().apply {
            enqueue(
                CameraObjectListing(
                    entries = secondCard.objects.map { CameraDirectoryEntry(it, CameraMediaKind.JPEG) },
                    complete = true,
                ),
            )
        }
        harness.controller.disconnect()
        harness.connect()

        assertEquals(listOf("IMG_0003.JPG"), ingest.calls.map { it.descriptor.fileName })
        assertTrue(
            harness.store.ledger(deviceKey)!!.entries.any {
                it.key.descriptor.ptpHandle == 3
            },
        )
        assertTrue(harness.controller.pendingPhotos.value.isEmpty())
    }

    @Test
    fun shouldRunTheR100SessionBaseline_withoutTouchingTheSharedLedger() = runBlocking {
        val card = CameraEnumeration(
            listOf(handlePhoto("IMG_0001.JPG", 1)),
            complete = true,
        )
        val source = ScriptedCameraObjectSource().apply {
            enqueue(
                CameraObjectListing(
                    entries = card.objects.map { CameraDirectoryEntry(it, CameraMediaKind.JPEG) },
                    complete = true,
                ),
            )
        }
        val ingest = RecordingCameraPhotoIngest()
        val harness = Harness(
            legacy = SyncDevice(deviceUUID = deviceKey, syncAt = 100, syncIdList = "7,8"),
            source = source,
            handleCatalogue = card,
            serial = null,
        )
        harness.controller.setPhotoIngest(ingest)

        harness.connect()

        assertEquals(UsbPtpConnectionState.Connected(camera), harness.controller.connectionState.value)
        assertTrue(ingest.calls.isEmpty())
        assertNull(harness.store.ledger(deviceKey))
        assertEquals(0, harness.store.loadCalls)
        assertEquals(0, harness.store.saveCalls)
        val records = requireNotNull(harness.gateway.lastSession.syncEnvironment.syncRecords)
        assertTrue(records.sessionHandleAutomatic)
        assertEquals(deviceKey, records.attributionKey)
        assertTrue(records.deviceKey.startsWith("session-only:"))
        assertTrue(harness.controller.pendingPhotos.value.isEmpty())
    }

    @Test
    fun shouldFailClosed_whenAHandleSessionHasNoHandleBearingSource() = runBlocking {
        val card = CameraEnumeration(
            listOf(handlePhoto("IMG_0001.JPG", 1)),
            complete = true,
        )
        val harness = Harness(
            legacy = SyncDevice(deviceUUID = deviceKey, syncAt = null, syncIdList = ""),
            source = null,
            handleCatalogue = card,
        )
        harness.controller.setPhotoIngest(RecordingCameraPhotoIngest())

        harness.connect()

        val reason = when (val state = harness.controller.connectionState.value) {
            is UsbPtpConnectionState.Disconnected -> state.reason
            is UsbPtpConnectionState.Error -> state.reason
            else -> null
        }
        assertEquals("sync_handle_unavailable", reason)
        assertTrue(harness.gateway.lastSession.closed)
        assertEquals(0, harness.syncBodyCalls)
    }

    @Test
    fun shouldUseItsOwnLoop_whenTheSessionHasNoObjectSource() = runBlocking {
        val harness = Harness(source = null)

        harness.connect()

        assertEquals(UsbPtpConnectionState.Connected(camera), harness.controller.connectionState.value)
        assertEquals(1, harness.syncBodyCalls)
        // The first-connect reconciliation still runs; only the polling loop is skipped.
        assertEquals(2, harness.store.loadCalls)
    }
}

/** [DeviceSyncRecords] over the in-memory store used by these tests. */
internal class PendingIncrementalRecords(
    private val book: SyncRecordBook,
    private val deviceKey: String,
    private val legacy: LegacySyncRecord,
    private val serial: String? = "4839201137",
) : DeviceSyncRecords {
    override suspend fun forDevice(deviceId: UsbPtpDeviceId, ptpSerial: String?): SessionSyncRecords =
        SessionSyncRecords(syncDeviceIdentity(deviceKey, serial), legacy, book)
}
