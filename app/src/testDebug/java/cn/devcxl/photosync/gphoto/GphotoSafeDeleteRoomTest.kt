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
import cn.devcxl.photosync.data.sync.withPtpHandle
import cn.devcxl.photosync.ptp.camera.CameraDownloadResult
import cn.devcxl.photosync.ptp.camera.CameraEnumeration
import cn.devcxl.photosync.ptp.camera.CameraImportJournal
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
 * Real-Room end-to-end for new-stack safe deletion.
 *
 * Covers local photo binding (photoId/row/file name+size), storage+handle scoped ledger
 * removal, fixed-session verification, immutable snapshot proof handoff and every blocking
 * outcome; unknown results keep local + ledger and are never retried.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class GphotoSafeDeleteRoomTest {

    private lateinit var database: AppDatabase
    private lateinit var store: RoomSyncRecordStore
    private lateinit var book: SyncRecordBook
    private lateinit var directory: File
    private val deviceKey = "canon-eos-r5"
    private val storageId = 0x00010001L
    private val storageKey = "/store_00010001"
    private val folder = "/store_00010001/DCIM/100CANON"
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
        directory = File.createTempFile("gphoto-delete", "").let { probe ->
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
    fun shouldDeleteSameObject_removeLedgerOnly_keepLocalFile_andImportReusedHandleAsNew() = runBlocking {
        val initial = listing(listOf(7L))
        val next = listing(listOf(7L, handle.toLong()))
        val access = FakeHandleAccess(
            listings = listOf(initial, next),
            detail = row(handle.toLong()),
        )
        val records = records()
        val journal: CameraImportJournal = RoomCameraImportJournal(
            database.cameraImportJobDao(),
            clock = { 1_000L },
        )
        val loop = IncrementalJpegImportLoop(
            source = GphotoHandleObjectSource(
                handles = access,
                ioDispatcher = Dispatchers.Unconfined,
                transferListener = FileTransferListener { _, _, _ -> },
            ),
            records = records,
            ingest = RoomIngest(database, journal),
            journal = journal,
            downloadDirectory = { directory },
            pollIntervalMs = 1,
        )
        val catalogue = initial.toCameraEnumeration()
        loop.seed(catalogue, records.reconcile(catalogue))

        loop.pollOnce()
        val imported = loop.pollOnce()

        assertEquals(listOf(handle), imported.imported.map { it.descriptor.ptpHandle })
        val photo = database.photoDao().getByPath(File(directory, name).absolutePath)
        assertNotNull(photo)
        assertEquals(handle, photo!!.objectHandle)
        val file = File(photo.path)
        assertTrue(file.isFile)
        val seededLedger = (store.load(deviceKey) as SyncRecordsLoad.Loaded).ledger
        val entry = seededLedger.entries.single { it.key.descriptor.ptpHandle == handle }
        assertEquals(folder, entry.key.descriptor.folder)
        assertEquals(name, entry.key.descriptor.fileName)
        assertEquals(100L, entry.key.descriptor.sizeBytes)
        assertEquals(1_000L, entry.key.descriptor.modifiedAtEpochSeconds)
        assertEquals(objectFormat, entry.key.descriptor.objectFormat)
        assertEquals(photo.id, entry.photoId)

        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        val configuredSnapshot = matchingSnapshot()
        gateway.configureSession = { session ->
            session.supportsHandleLedgerDeletion = true
            session.objectSnapshotResult = configuredSnapshot
            session.storageAcceptsWritesResult = true
            session.deleteResponse = PtpStatus.OK
        }
        val controller = newController(gateway, records)
        controller.connectToAvailableCamera()
        assertEquals(UsbPtpConnectionState.Connected(camera), controller.connectionState.value)

        val result = controller.deleteOnCamera(requestFor(photo, file))

        assertEquals(CameraDeleteResult.Deleted, result)
        assertEquals(1, gateway.lastSession.deleteCalls)
        assertTrue(gateway.lastSession.lastDeleteSnapshot === configuredSnapshot)
        assertTrue("local file belongs to the existing UI flow", file.isFile)
        assertNotNull(database.photoDao().getById(photo.id))
        val ledgerAfterDelete = (store.load(deviceKey) as SyncRecordsLoad.Loaded).ledger
        assertTrue(
            ledgerAfterDelete.entries.none { it.key.descriptor.ptpHandle == handle },
        )

        val reconcile = records.reconcile(
            CameraEnumeration(
                listOf(
                    SyncObjectDescriptor(storageKey = storageKey, strongId = PtpHandleIdentity.strongId(7)),
                    SyncObjectDescriptor(
                        storageKey = storageKey,
                        strongId = PtpHandleIdentity.strongId(handle),
                    ),
                ),
                complete = true,
            ),
        )
        assertEquals(listOf(handle), reconcile.newObjects.map { it.descriptor.ptpHandle })
        assertTrue(reconcile.alreadyKnown.all { it.descriptor.ptpHandle == 7 })
    }

    @Test
    fun shouldKeepLocalAndLedger_whenDetailOrIdentityIsMissingOrMismatched() = runBlocking {
        val seed = seedImported()
        val fixture = connectWithLedger()
        val session = fixture.gateway.lastSession
        val request = requestFor(seed)

        fun assertBlocked(result: CameraDeleteResult, expectedDeletes: Int) {
            assertTrue(result != CameraDeleteResult.Deleted)
            assertEquals(expectedDeletes, session.deleteCalls)
            assertTrue("local file must stay", seed.file.isFile)
            assertNotNull(runBlocking { database.photoDao().getById(seed.photoId) })
            val ledger = runBlocking {
                (store.load(deviceKey) as SyncRecordsLoad.Loaded).ledger
            }
            assertTrue(ledger.entries.any { it.key.descriptor.ptpHandle == handle })
        }

        session.objectSnapshotResult = null
        assertBlocked(fixture.controller.deleteOnCamera(request), 0)

        session.objectSnapshotResult = matchingSnapshot()
        session.storageAcceptsWritesResult = true
        session.supportsObjectDeletion = true
        for (mismatch in listOf(
            matchingSnapshot().copy(name = "IMG_1119.CR3"),
            matchingSnapshot().copy(folder = "/store_00010001/DCIM/999CANON"),
            matchingSnapshot().copy(sizeBytes = 101),
            matchingSnapshot().copy(modifiedEpochSeconds = 1_001),
            matchingSnapshot().copy(modifiedEpochSeconds = 0),
            matchingSnapshot().copy(objectFormat = 0x3801),
            matchingSnapshot().copy(storageId = 0x00010002),
            matchingSnapshot().copy(sizeBytes = null, objectFormat = null),
        )) {
            session.objectSnapshotResult = mismatch
            assertBlocked(fixture.controller.deleteOnCamera(request), 0)
        }
    }

    @Test
    fun shouldBlockFolderProtectedReadOnlyUnsupported_andKeepLocal() = runBlocking {
        val seed = seedImported()
        val fixture = connectWithLedger()
        val session = fixture.gateway.lastSession
        val request = requestFor(seed)
        session.objectSnapshotResult = matchingSnapshot()

        session.objectSnapshotResult = matchingSnapshot().copy(isFolder = true)
        assertBlockedWithLocal(seed, fixture, request, CameraDeleteResult.Failed("association_object"))
        assertEquals(0, session.deleteCalls)

        session.objectSnapshotResult = matchingSnapshot().copy(isProtected = true)
        assertBlockedWithLocal(seed, fixture, request, CameraDeleteResult.Protected)
        assertEquals(0, session.deleteCalls)

        session.objectSnapshotResult = matchingSnapshot()
        session.storageAcceptsWritesResult = false
        assertBlockedWithLocal(seed, fixture, request, CameraDeleteResult.ReadOnly)
        assertEquals(0, session.deleteCalls)

        session.storageAcceptsWritesResult = true
        session.supportsObjectDeletion = false
        assertBlockedWithLocal(seed, fixture, request, CameraDeleteResult.NotSupported)
        assertEquals(0, session.deleteCalls)
    }

    @Test
    fun shouldKeepLocalAndLedger_whenDeleteOutcomeIsUnknown_andNeverAutoRetry() = runBlocking {
        val seed = seedImported()
        val fixture = connectWithLedger()
        val session = fixture.gateway.lastSession
        session.objectSnapshotResult = matchingSnapshot()
        session.storageAcceptsWritesResult = true
        session.deleteResponse = PtpStatus.GENERAL_ERROR

        val result = fixture.controller.deleteOnCamera(requestFor(seed))

        assertTrue(result is CameraDeleteResult.Failed)
        assertEquals(1, session.deleteCalls)
        assertTrue(seed.file.isFile)
        assertNotNull(database.photoDao().getById(seed.photoId))
        val ledger = (store.load(deviceKey) as SyncRecordsLoad.Loaded).ledger
        assertTrue(ledger.entries.any { it.key.descriptor.ptpHandle == handle })
    }

    @Test
    fun shouldBlockOldRecordWithoutPhotoAssociation_andZeroMtime() = runBlocking {
        val file = File(directory, name).apply { writeBytes(ByteArray(100)) }
        val photoId = database.photoDao().insert(
            PhotoEntity(path = file.absolutePath, name = name, objectHandle = handle),
        )
        val fullDescriptor = SyncObjectDescriptor(
            storageKey = storageKey,
            strongId = PtpHandleIdentity.strongId(handle),
            folder = folder,
            fileName = name,
            sizeBytes = 100,
            modifiedAtEpochSeconds = 1_000,
            objectFormat = objectFormat,
        )
        val zeroTimeDescriptor = fullDescriptor.copy(modifiedAtEpochSeconds = 0)
        val oldRecordWithoutPhotoId = SyncLedgerEntry(
            SyncRecordKey(fullDescriptor),
            SyncRecordEntryKind.IMPORTED,
            1_000L,
            "test",
            photoId = null,
        )
        store.save(
            SyncLedger(
                deviceKey = deviceKey,
                baselineEstablished = true,
                entries = listOf(oldRecordWithoutPhotoId),
            ),
        )
        val oldFixture = connectWithLedger()
        val oldSession = oldFixture.gateway.lastSession
        oldSession.objectSnapshotResult = matchingSnapshot()
        oldSession.storageAcceptsWritesResult = true
        val seed = ImportedFixture(file, photoId, name)

        val oldResult = oldFixture.controller.deleteOnCamera(requestFor(seed))
        assertTrue(oldResult is CameraDeleteResult.Failed)
        assertEquals(0, oldSession.deleteCalls)
        assertTrue(file.isFile)

        // A linked record with a non-positive mtime is also refused.
        store.save(
            SyncLedger(
                deviceKey = deviceKey,
                baselineEstablished = true,
                entries = listOf(
                    SyncLedgerEntry(
                        SyncRecordKey(zeroTimeDescriptor),
                        SyncRecordEntryKind.IMPORTED,
                        1_000L,
                        "test",
                        photoId = photoId,
                    ),
                ),
            ),
        )
        val zeroFixture = connectWithLedger()
        val zeroSession = zeroFixture.gateway.lastSession
        zeroSession.objectSnapshotResult = matchingSnapshot().copy(modifiedEpochSeconds = 0)
        zeroSession.storageAcceptsWritesResult = true
        val zeroResult = zeroFixture.controller.deleteOnCamera(requestFor(seed))
        assertTrue(zeroResult is CameraDeleteResult.Failed)
        assertEquals(0, zeroSession.deleteCalls)
        assertTrue(file.isFile)
        assertNotNull(database.photoDao().getById(photoId))
    }

    @Test
    fun shouldRejectWrongPhotoBinding_whenPhotoIdRowFileOrSizeDoesNotMatch() = runBlocking {
        val seed = seedImported()
        val fixture = connectWithLedger()
        val session = fixture.gateway.lastSession
        session.objectSnapshotResult = matchingSnapshot()
        session.storageAcceptsWritesResult = true
        val good = requestFor(seed)
        val otherFile = File(directory, "other.bin").apply { writeBytes(ByteArray(100)) }

        val badRequests = listOf(
            good.copy(photoId = seed.photoId + 999),
            good.copy(photoId = 0),
            good.copy(objectHandle = handle + 1),
            good.copy(localPath = otherFile.absolutePath),
            good.copy(localName = "IMG_9999.CR3"),
            good.copy(localSizeBytes = 99),
        )
        for (request in badRequests) {
            val result = fixture.controller.deleteOnCamera(request)
            assertTrue("expected block for $request, got $result", result is CameraDeleteResult.Failed)
            assertEquals(0, session.deleteCalls)
            assertTrue(seed.file.isFile)
            assertNotNull(database.photoDao().getById(seed.photoId))
            val ledger = (store.load(deviceKey) as SyncRecordsLoad.Loaded).ledger
            assertTrue(ledger.entries.any { it.key.descriptor.ptpHandle == handle })
        }

        // File changed after import: local size no longer matches imported metadata.
        seed.file.writeBytes(ByteArray(99))
        val changedFileResult = fixture.controller.deleteOnCamera(
            good.copy(localSizeBytes = null),
        )
        assertTrue(changedFileResult is CameraDeleteResult.Failed)
        assertEquals(0, session.deleteCalls)
        assertNotNull(database.photoDao().getById(seed.photoId))
    }

    @Test
    fun shouldBlock_whenSessionChangesBeforeFinalOwnershipCheck() = runBlocking {
        val seed = seedImported()
        val records = records()
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        gateway.configureSession = { session ->
            session.supportsHandleLedgerDeletion = true
            session.objectSnapshotResult = matchingSnapshot()
            session.storageAcceptsWritesResult = true
            session.deleteResponse = PtpStatus.OK
        }
        lateinit var controllerRef: UsbPtpConnectionController
        var firstLookup = true
        val controller = UsbPtpConnectionController(
            gateway = gateway,
            ioDispatcher = Dispatchers.Unconfined,
            diagnosticSink = PtpDiagnosticSink.NoOp,
            deviceSyncRecords = fixedRecords(records),
            photoLookup = { id ->
                if (firstLookup) {
                    firstLookup = false
                    controllerRef.disconnect()
                }
                database.photoDao().getById(id)
            },
        ).also { controllerRef = it }
        controller.connectToAvailableCamera()
        assertEquals(UsbPtpConnectionState.Connected(camera), controller.connectionState.value)
        val session = gateway.lastSession

        val result = controller.deleteOnCamera(requestFor(seed))

        assertTrue(result is CameraDeleteResult.Failed)
        assertEquals(0, session.deleteCalls)
        assertTrue(seed.file.isFile)
        val ledger = (store.load(deviceKey) as SyncRecordsLoad.Loaded).ledger
        assertTrue(ledger.entries.any { it.key.descriptor.ptpHandle == handle })
    }

    @Test
    fun shouldRemoveOnlyTargetStorageHandle_andPreserveSameHandleOnAnotherStorage() = runBlocking {
        val file = File(directory, name).apply { writeBytes(ByteArray(100)) }
        val photoId = database.photoDao().insert(
            PhotoEntity(path = file.absolutePath, name = name, objectHandle = handle),
        )
        val target = SyncObjectDescriptor(
            storageKey = storageKey,
            strongId = PtpHandleIdentity.strongId(handle),
            folder = folder,
            fileName = name,
            sizeBytes = 100,
            modifiedAtEpochSeconds = 1_000,
            objectFormat = objectFormat,
        )
        val otherStorageKey = "/store_00010002"
        val other = SyncObjectDescriptor(
            storageKey = otherStorageKey,
            strongId = PtpHandleIdentity.strongId(handle),
            folder = "/store_00010002/DCIM/100CANON",
            fileName = "IMG_2222.JPG",
            sizeBytes = 200,
            modifiedAtEpochSeconds = 2_000,
            objectFormat = 0x3801,
        )
        store.save(
            SyncLedger(
                deviceKey = deviceKey,
                baselineEstablished = true,
                entries = listOf(
                    SyncLedgerEntry(
                        SyncRecordKey(target),
                        SyncRecordEntryKind.IMPORTED,
                        1_000,
                        "test",
                        photoId = photoId,
                    ),
                    SyncLedgerEntry(
                        SyncRecordKey(other),
                        SyncRecordEntryKind.IMPORTED,
                        1_000,
                        "test",
                        photoId = 999L,
                    ),
                ),
            ),
        )
        val fixture = connectWithLedger()
        val session = fixture.gateway.lastSession
        session.objectSnapshotResult = matchingSnapshot()
        session.storageAcceptsWritesResult = true
        session.deleteResponse = PtpStatus.OK

        val result = fixture.controller.deleteOnCamera(
            CameraDeleteRequest(photoId, handle, file.absolutePath, name, 100),
        )

        assertEquals(CameraDeleteResult.Deleted, result)
        assertEquals(1, session.deleteCalls)
        val ledger = (store.load(deviceKey) as SyncRecordsLoad.Loaded).ledger
        val remaining = ledger.entries.filter { it.key.descriptor.ptpHandle == handle }
        assertEquals(1, remaining.size)
        assertEquals(otherStorageKey, remaining.single().key.descriptor.storageKey)
        assertEquals("IMG_2222.JPG", remaining.single().key.descriptor.fileName)
        assertTrue(file.isFile)
        assertNotNull(database.photoDao().getById(photoId))
    }

    private suspend fun assertBlockedWithLocal(
        seed: ImportedFixture,
        fixture: ConnectedFixture,
        request: CameraDeleteRequest,
        expected: CameraDeleteResult,
    ) {
        val result = fixture.controller.deleteOnCamera(request)
        assertEquals(expected, result)
        assertTrue(seed.file.isFile)
        assertNotNull(database.photoDao().getById(seed.photoId))
        val ledger = (store.load(deviceKey) as SyncRecordsLoad.Loaded).ledger
        assertTrue(ledger.entries.any { it.key.descriptor.ptpHandle == handle })
    }

    private suspend fun seedImported(
        modifiedAt: Long = 1_000L,
        storage: String = storageKey,
        storageIdValue: Long = storageId,
        fileName: String = name,
        size: Long = 100L,
        format: Int = objectFormat,
    ): ImportedFixture {
        val file = File(directory, fileName).apply { writeBytes(ByteArray(size.toInt())) }
        val photoId = database.photoDao().insert(
            PhotoEntity(path = file.absolutePath, name = fileName, objectHandle = handle),
        )
        assertTrue(photoId > 0L)
        val descriptor = SyncObjectDescriptor(
            storageKey = storage,
            strongId = PtpHandleIdentity.strongId(handle),
            folder = folder.replace(storageKey, storage),
            fileName = fileName,
            sizeBytes = size,
            modifiedAtEpochSeconds = modifiedAt,
            objectFormat = format,
        )
        store.save(
            SyncLedger(
                deviceKey = deviceKey,
                baselineEstablished = true,
                entries = listOf(
                    SyncLedgerEntry(
                        SyncRecordKey(descriptor),
                        SyncRecordEntryKind.IMPORTED,
                        1_000L,
                        "test",
                        photoId = photoId,
                    ),
                ),
            ),
        )
        return ImportedFixture(file, photoId, fileName, storageIdValue)
    }

    private suspend fun connectWithLedger(): ConnectedFixture {
        val records = records()
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        gateway.configureSession = { session ->
            session.supportsHandleLedgerDeletion = true
            session.objectSnapshotResult = matchingSnapshot()
            session.storageAcceptsWritesResult = true
            session.deleteResponse = PtpStatus.OK
        }
        val controller = newController(gateway, records)
        controller.connectToAvailableCamera()
        assertEquals(UsbPtpConnectionState.Connected(camera), controller.connectionState.value)
        return ConnectedFixture(controller, gateway)
    }

    private fun newController(
        gateway: ScriptedUsbCameraGateway,
        records: SessionSyncRecords,
        lookup: (suspend (Long) -> PhotoEntity?)? = null,
    ) = UsbPtpConnectionController(
        gateway = gateway,
        ioDispatcher = Dispatchers.Unconfined,
        diagnosticSink = PtpDiagnosticSink.NoOp,
        deviceSyncRecords = fixedRecords(records),
        photoLookup = lookup ?: { id -> database.photoDao().getById(id) },
    )

    private fun requestFor(seed: ImportedFixture) = CameraDeleteRequest(
        photoId = seed.photoId,
        objectHandle = handle,
        localPath = seed.file.absolutePath,
        localName = seed.name,
        localSizeBytes = seed.file.length(),
    )

    private fun requestFor(photo: PhotoEntity, file: File) = CameraDeleteRequest(
        photoId = photo.id,
        objectHandle = requireNotNull(photo.objectHandle),
        localPath = photo.path,
        localName = photo.name,
        localSizeBytes = file.length(),
    )

    private fun matchingSnapshot() = CameraObjectSnapshot(
        storageId = storageId.toInt(),
        isFolder = false,
        isProtected = false,
        name = name,
        folder = folder,
        sizeBytes = 100,
        modifiedEpochSeconds = 1_000,
        objectFormat = objectFormat,
    )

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

    private fun listing(handles: List<Long>) = GphotoObjectHandleRefListing(
        apiVersion = 1,
        objects = handles.map { GphotoObjectHandleRef(it, storageId) },
        complete = true,
        failures = 0,
        firstError = 0,
    )

    private fun row(handle: Long, mtime: Long = 1_000) = GphotoObjectHandle(
        handle = handle,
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

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private data class ImportedFixture(
        val file: File,
        val photoId: Long,
        val name: String,
        val storageId: Long = 0x00010001L,
    )

    private data class ConnectedFixture(
        val controller: UsbPtpConnectionController,
        val gateway: ScriptedUsbCameraGateway,
    )

    private class RoomIngest(
        private val database: AppDatabase,
        private val journal: CameraImportJournal,
    ) : CameraPhotoIngest {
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
