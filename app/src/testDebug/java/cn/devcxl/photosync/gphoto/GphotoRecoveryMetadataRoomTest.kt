package cn.devcxl.photosync.gphoto

import java.io.File
import java.util.ArrayDeque

import android.app.Application

import androidx.room.Room

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

import cn.devcxl.photosync.data.AppDatabase
import cn.devcxl.photosync.data.entity.PhotoEntity
import cn.devcxl.photosync.data.sync.LegacySyncRecord
import cn.devcxl.photosync.data.sync.PtpHandleIdentity
import cn.devcxl.photosync.data.sync.RoomSyncRecordStore
import cn.devcxl.photosync.data.sync.SyncLedger
import cn.devcxl.photosync.data.sync.SyncLedgerEntry
import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncRecordEntryKind
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.data.sync.SyncRecordsLoad
import cn.devcxl.photosync.data.sync.ptpHandle
import cn.devcxl.photosync.data.sync.syncDeviceIdentity
import cn.devcxl.photosync.ptp.camera.CameraDownloadResult
import cn.devcxl.photosync.ptp.camera.CameraEnumeration
import cn.devcxl.photosync.ptp.camera.CameraFilePublisher
import cn.devcxl.photosync.ptp.camera.CameraImportJournal
import cn.devcxl.photosync.ptp.camera.CameraImportRecoveryRunner
import cn.devcxl.photosync.ptp.camera.CameraMediaKind
import cn.devcxl.photosync.ptp.camera.CameraPhotoIngest
import cn.devcxl.photosync.ptp.camera.CameraSuccessRecorder
import cn.devcxl.photosync.ptp.camera.IncrementalJpegImportLoop
import cn.devcxl.photosync.ptp.camera.RoomCameraImportJournal
import cn.devcxl.photosync.ptp.camera.SessionSyncRecords
import cn.devcxl.photosync.ptp.camera.SyncImportMode
import cn.devcxl.photosync.ptp.camera.SyncRecordBook
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink
import cn.devcxl.photosync.ptp.interfaces.FileTransferListener
import cn.devcxl.photosync.ptp.manager.CameraDeleteRequest
import cn.devcxl.photosync.ptp.manager.CameraDeleteResult
import cn.devcxl.photosync.ptp.manager.CameraObjectSnapshot
import cn.devcxl.photosync.ptp.manager.DeviceSyncRecords
import cn.devcxl.photosync.ptp.manager.ScriptedUsbCameraGateway
import cn.devcxl.photosync.ptp.manager.UsbPtpConnectionController
import cn.devcxl.photosync.ptp.manager.UsbPtpConnectionState
import cn.devcxl.photosync.ptp.manager.UsbPtpDeviceId
import cn.devcxl.photosync.ptp.manager.testCameraId
import cn.devcxl.photosync.ptp.protocol.PtpStatus

/**
 * Pins recovery/backfill descriptor handling with a real Room journal.
 *
 * A FILE_READY/COMMITTED task must reuse the original descriptor persisted with the task,
 * never a later session's detail for a reused handle. Legacy tasks without complete metadata
 * may still ingest but must never gain a deletion-authorizing photo-ledger link.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class GphotoRecoveryMetadataRoomTest {

    private lateinit var database: AppDatabase
    private lateinit var store: RoomSyncRecordStore
    private lateinit var book: SyncRecordBook
    private lateinit var directory: File
    private val deviceKey = "canon-eos-r5"
    private val storageId = 0x00010001L
    private val storageKey = "/store_00010001"
    private val oldFolder = "/store_00010001/DCIM/100CANON"
    private val newFolder = "/store_00010001/DCIM/999CANON"
    private val name = "IMG_1118.CR3"
    private val handle = 1118
    private val objectFormat = 0xB108

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        store = RoomSyncRecordStore(database.syncRecordDao(), clock = { 1_000L })
        book = SyncRecordBook(store, clock = { 1_000L })
        directory = File.createTempFile("gphoto-recovery-metadata", "").let { probe ->
            probe.delete()
            probe.mkdirs()
            probe
        }
    }

    @After
    fun tearDown() {
        database.close()
        directory.deleteRecursively()
    }

    @Test
    fun shouldKeepOriginalFileReadyMetadata_whenRetrySeesReusedHandleInAnotherFolder() = runBlocking {
        val oldRow = row(folder = oldFolder, mtime = 1_000)
        val newRow = row(folder = newFolder, mtime = 2_000)
        val initial = listing(listOf(7L))
        val next = listing(listOf(7L, handle.toLong()))
        val journal: CameraImportJournal = RoomCameraImportJournal(
            database.cameraImportJobDao(),
            clock = { 1_000L },
        )
        val records = records()
        val firstAccess = FakeHandleAccess(listOf(initial, next), oldRow)
        val failingIngest = CaptureRoomIngest(database, journal, fail = true)
        val firstLoop = IncrementalJpegImportLoop(
            source = GphotoHandleObjectSource(
                handles = firstAccess,
                ioDispatcher = Dispatchers.Unconfined,
                transferListener = FileTransferListener { _, _, _ -> },
            ),
            records = records,
            ingest = failingIngest,
            journal = journal,
            downloadDirectory = { directory },
            pollIntervalMs = 1,
        )
        val initialEnumeration = initial.toCameraEnumeration()
        firstLoop.seed(initialEnumeration, records.reconcile(initialEnumeration))
        firstLoop.pollOnce()
        firstLoop.pollOnce()

        val persistedJob = journal.jobs(deviceKey).single()
        assertEquals(cn.devcxl.photosync.ptp.camera.CameraImportJobState.FILE_READY, persistedJob.state)
        assertEquals(oldFolder, persistedJob.key.descriptor.folder)
        assertEquals(1_000L, persistedJob.key.descriptor.modifiedAtEpochSeconds)
        assertEquals(objectFormat, persistedJob.key.descriptor.objectFormat)
        val importedFile = File(persistedJob.photoPath!!)
        assertTrue(importedFile.isFile)

        // Next session: same handle is reused by an object with same name/size but different
        // folder/mtime. The FILE_READY retry must still ingest with the persisted old descriptor.
        val secondAccess = FakeHandleAccess(listOf(initial, next), newRow)
        val secondIngest = CaptureRoomIngest(database, journal)
        val secondLoop = IncrementalJpegImportLoop(
            source = GphotoHandleObjectSource(
                handles = secondAccess,
                ioDispatcher = Dispatchers.Unconfined,
                transferListener = FileTransferListener { _, _, _ -> },
            ),
            records = records,
            ingest = secondIngest,
            journal = journal,
            downloadDirectory = { directory },
            pollIntervalMs = 1,
        )
        secondLoop.seed(initialEnumeration, records.reconcile(initialEnumeration))
        secondLoop.pollOnce()
        secondLoop.pollOnce()

        assertTrue("no re-download for FILE_READY", secondAccess.downloads.isEmpty())
        assertEquals(1, secondIngest.descriptors.size)
        val ingestedDescriptor = secondIngest.descriptors.single()
        assertEquals(oldFolder, ingestedDescriptor.folder)
        assertEquals(1_000L, ingestedDescriptor.modifiedAtEpochSeconds)
        assertEquals(objectFormat, ingestedDescriptor.objectFormat)
        assertTrue(journal.jobs(deviceKey).isEmpty())

        val photo = database.photoDao().getByPath(importedFile.absolutePath)
        assertNotNull(photo)
        val ledger = (store.load(deviceKey) as SyncRecordsLoad.Loaded).ledger
        val entry = ledger.entries.single { it.photoId == photo!!.id }
        assertEquals(oldFolder, entry.key.descriptor.folder)
        assertEquals(1_000L, entry.key.descriptor.modifiedAtEpochSeconds)

        // Current camera object is the reused one (new folder/mtime), so deletion must block.
        val fixture = connectWithSnapshot(records, row(folder = newFolder, mtime = 2_000))
        val result = fixture.controller.deleteOnCamera(requestFor(photo!!))

        assertTrue(result is CameraDeleteResult.Failed)
        assertEquals(0, fixture.gateway.lastSession.deleteCalls)
        assertTrue(importedFile.isFile)
        val ledgerAfter = (store.load(deviceKey) as SyncRecordsLoad.Loaded).ledger
        assertTrue(ledgerAfter.entries.any { it.photoId == photo.id })
    }

    @Test
    fun shouldRecoverCompleteFileReadyDescriptor_andKeepPhotoDeletable() = runBlocking {
        val descriptor = fullDescriptor(oldFolder, 1_000L)
        val file = File(directory, name).apply { writeBytes(ByteArray(100) { 1 }) }
        val journal = RoomCameraImportJournal(database.cameraImportJobDao(), clock = { 1_000L })
        val canonicalKey = canonicalKey()
        val job = journal.begin(deviceKey, canonicalKey, CameraMediaKind.RAW)
        journal.updateDescriptor(job.jobKey, descriptor)
        val publisher = CameraFilePublisher()
        journal.markPublishing(
            job.jobKey,
            file.absolutePath,
            file.absolutePath,
            file.length(),
            publisher.digest(file)!!,
        )
        journal.markFileReady(job.jobKey, file.absolutePath)
        val records = records()
        records.reconcile(CameraEnumeration(emptyList(), complete = true))
        val ingest = CaptureRoomIngest(database, journal)

        val recovered = CameraImportRecoveryRunner(journal, records, ingest, publisher).recover(true)

        assertEquals(1, recovered.size)
        assertEquals(1, ingest.descriptors.size)
        assertEquals(oldFolder, ingest.descriptors.single().folder)
        assertEquals(1_000L, ingest.descriptors.single().modifiedAtEpochSeconds)
        assertEquals(objectFormat, ingest.descriptors.single().objectFormat)
        val photo = database.photoDao().getByPath(file.absolutePath)!!
        val ledger = (store.load(deviceKey) as SyncRecordsLoad.Loaded).ledger
        val entry = ledger.entries.single { it.photoId == photo.id }
        assertEquals(oldFolder, entry.key.descriptor.folder)
        assertTrue(journal.jobs(deviceKey).isEmpty())

        val fixture = connectWithSnapshot(records, row(folder = oldFolder, mtime = 1_000))
        val result = fixture.controller.deleteOnCamera(requestFor(photo))

        assertEquals(CameraDeleteResult.Deleted, result)
        assertEquals(1, fixture.gateway.lastSession.deleteCalls)
        val after = (store.load(deviceKey) as SyncRecordsLoad.Loaded).ledger
        assertTrue(after.entries.none { it.photoId == photo.id })
    }

    @Test
    fun shouldBackfillCommittedJobWithOriginalDescriptorAndPhotoId() = runBlocking {
        val descriptor = fullDescriptor(oldFolder, 1_000L)
        val file = File(directory, name).apply { writeBytes(ByteArray(100) { 2 }) }
        val photoId = database.photoDao().insert(
            PhotoEntity(path = file.absolutePath, name = name, objectHandle = handle),
        )
        val journal = RoomCameraImportJournal(database.cameraImportJobDao(), clock = { 1_000L })
        val job = journal.begin(deviceKey, canonicalKey(), CameraMediaKind.RAW)
        journal.updateDescriptor(job.jobKey, descriptor)
        journal.markFileReady(job.jobKey, file.absolutePath)
        journal.markCommitted(job.jobKey, photoId)
        val records = records()
        records.reconcile(CameraEnumeration(emptyList(), complete = true))
        val ingest = CaptureRoomIngest(database, journal)

        val recovered = CameraImportRecoveryRunner(journal, records, ingest).recover(true)

        assertEquals(1, recovered.size)
        assertTrue(ingest.descriptors.isEmpty())
        val ledger = (store.load(deviceKey) as SyncRecordsLoad.Loaded).ledger
        val entry = ledger.entries.single { it.photoId == photoId }
        assertEquals(oldFolder, entry.key.descriptor.folder)
        assertEquals(1_000L, entry.key.descriptor.modifiedAtEpochSeconds)
        assertEquals(objectFormat, entry.key.descriptor.objectFormat)
        assertTrue(file.isFile)
        assertTrue(journal.jobs(deviceKey).isEmpty())
    }

    @Test
    fun shouldIngestLegacyFileReadyWithoutFullMetadata_butBlockCameraDeletion() = runBlocking {
        val canonical = canonicalKey()
        val file = File(directory, name).apply { writeBytes(ByteArray(100) { 3 }) }
        val journal = RoomCameraImportJournal(database.cameraImportJobDao(), clock = { 1_000L })
        val job = journal.begin(deviceKey, canonical, CameraMediaKind.RAW)
        val publisher = CameraFilePublisher()
        journal.markPublishing(
            job.jobKey,
            file.absolutePath,
            file.absolutePath,
            file.length(),
            publisher.digest(file)!!,
        )
        journal.markFileReady(job.jobKey, file.absolutePath)
        val records = records()
        records.reconcile(CameraEnumeration(emptyList(), complete = true))
        val ingest = CaptureRoomIngest(database, journal)

        val recovered = CameraImportRecoveryRunner(journal, records, ingest, publisher).recover(true)

        assertEquals(1, recovered.size)
        val photo = database.photoDao().getByPath(file.absolutePath)!!
        val ledger = (store.load(deviceKey) as SyncRecordsLoad.Loaded).ledger
        val entry = ledger.entries.single { it.key.descriptor.ptpHandle == handle }
        assertNull("incomplete legacy descriptor must not bind photoId", entry.photoId)
        assertNull(entry.key.descriptor.folder)

        val fixture = connectWithSnapshot(records, row(folder = oldFolder, mtime = 1_000))
        val result = fixture.controller.deleteOnCamera(requestFor(photo))

        assertTrue(result is CameraDeleteResult.Failed)
        assertEquals(0, fixture.gateway.lastSession.deleteCalls)
        assertTrue(file.isFile)
        val after = (store.load(deviceKey) as SyncRecordsLoad.Loaded).ledger
        assertTrue(after.entries.any { it.key.descriptor.ptpHandle == handle })
    }

    private fun fullDescriptor(folder: String, mtime: Long) = SyncObjectDescriptor(
        storageKey = storageKey,
        strongId = PtpHandleIdentity.strongId(handle),
        folder = folder,
        fileName = name,
        sizeBytes = 100,
        modifiedAtEpochSeconds = mtime,
        objectFormat = objectFormat,
    )

    private fun canonicalKey() = SyncRecordKey(
        SyncObjectDescriptor(
            storageKey = storageKey,
            strongId = PtpHandleIdentity.strongId(handle),
        ),
    )

    private fun row(folder: String, mtime: Long) = GphotoObjectHandle(
        handle = handle.toLong(),
        storageId = storageId,
        objectFormat = objectFormat,
        flags = GphotoObjectHandle.FLAG_CARD,
        sizeBytes = 100,
        modifiedEpochSeconds = mtime,
        folder = folder,
        name = name,
        folderHex = folder.toByteArray().toHex(),
        nameHex = name.toByteArray().toHex(),
    )

    private fun listing(handles: List<Long>) = GphotoObjectHandleRefListing(
        apiVersion = 1,
        objects = handles.map { GphotoObjectHandleRef(it, storageId) },
        complete = true,
        failures = 0,
        firstError = 0,
    )

    private fun matchingSnapshot(row: GphotoObjectHandle) = CameraObjectSnapshot(
        storageId = row.storageId.toInt(),
        isFolder = false,
        isProtected = false,
        name = row.name,
        folder = row.folder,
        sizeBytes = row.sizeBytes,
        modifiedEpochSeconds = row.modifiedEpochSeconds,
        objectFormat = row.objectFormat,
    )

    private fun requestFor(photo: PhotoEntity) = CameraDeleteRequest(
        photoId = photo.id,
        objectHandle = requireNotNull(photo.objectHandle),
        localPath = photo.path,
        localName = photo.name,
        localSizeBytes = File(photo.path).length(),
    )

    private fun connectWithSnapshot(
        records: SessionSyncRecords,
        row: GphotoObjectHandle,
    ): Fixture {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        gateway.configureSession = { session ->
            session.supportsHandleLedgerDeletion = true
            session.objectSnapshotResult = matchingSnapshot(row)
            session.storageAcceptsWritesResult = true
            session.deleteResponse = PtpStatus.OK
        }
        val controller = UsbPtpConnectionController(
            gateway = gateway,
            ioDispatcher = Dispatchers.Unconfined,
            diagnosticSink = PtpDiagnosticSink.NoOp,
            deviceSyncRecords = fixedRecords(records),
            photoLookup = { id -> database.photoDao().getById(id) },
        )
        controller.connectToAvailableCamera()
        assertEquals(UsbPtpConnectionState.Connected(camera), controller.connectionState.value)
        return Fixture(controller, gateway)
    }

    private fun records() = SessionSyncRecords(
        identity = syncDeviceIdentity(deviceKey, "4839201137"),
        legacyRecord = LegacySyncRecord.NoRecord,
        book = book,
        mode = SyncImportMode.HANDLE_AUTOMATIC,
    )

    private fun fixedRecords(records: SessionSyncRecords) = object : DeviceSyncRecords {
        override suspend fun forDevice(
            deviceId: UsbPtpDeviceId,
            ptpSerial: String?,
        ): SessionSyncRecords = records
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private data class Fixture(
        val controller: UsbPtpConnectionController,
        val gateway: ScriptedUsbCameraGateway,
    )

    private class CaptureRoomIngest(
        private val database: AppDatabase,
        private val journal: CameraImportJournal,
        private val fail: Boolean = false,
    ) : CameraPhotoIngest {
        val descriptors = mutableListOf<SyncObjectDescriptor>()

        override suspend fun ingest(
            stagedFile: File,
            descriptor: SyncObjectDescriptor,
            mediaKind: CameraMediaKind,
        ): Boolean = ingestTagged(stagedFile, descriptor, mediaKind, null)

        override suspend fun ingestTagged(
            stagedFile: File,
            descriptor: SyncObjectDescriptor,
            mediaKind: CameraMediaKind,
            recorder: CameraSuccessRecorder?,
        ): Boolean {
            descriptors += descriptor
            if (fail) return false
            val id = database.photoDao().insert(
                PhotoEntity(
                    path = stagedFile.absolutePath,
                    name = stagedFile.name,
                    objectHandle = descriptor.ptpHandle,
                ),
            )
            if (id <= 0L) return false
            recorder?.markCommitted(id)
            return true
        }
    }

    private class FakeHandleAccess(
        listings: List<GphotoObjectHandleRefListing>,
        private val detail: GphotoObjectHandle,
    ) : GphotoHandleAccess {
        private val pending = ArrayDeque(listings)
        val downloads = mutableListOf<Long>()

        override fun listObjectHandleRefs(): GphotoObjectHandleRefListing =
            pending.removeFirst()

        override fun getObjectHandleDetail(storageId: Long, handle: Long): GphotoObjectHandle {
            if (detail.storageId != storageId || detail.handle != handle) {
                throw GphotoSessionException(-1, "missing detail")
            }
            return detail
        }

        override fun downloadByHandle(
            handle: GphotoObjectHandle,
            stagingFile: File,
            listener: GphotoTransferListener?,
        ): GphotoDownloadResult {
            downloads += handle.handle
            stagingFile.writeBytes(ByteArray(handle.sizeBytes.toInt()) { 1 })
            listener?.onProgress(handle.sizeBytes, handle.sizeBytes)
            return GphotoDownloadResult.Success(handle.sizeBytes, handle.sizeBytes)
        }

        override fun cancelDownload() = Unit
    }

    private companion object {
        val camera = testCameraId()
    }
}
