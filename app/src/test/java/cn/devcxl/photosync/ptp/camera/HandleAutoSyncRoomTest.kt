package cn.devcxl.photosync.ptp.camera

import java.io.File

import android.app.Application

import androidx.room.Room

import kotlinx.coroutines.runBlocking

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

import cn.devcxl.photosync.data.AppDatabase
import cn.devcxl.photosync.data.sync.LegacySyncRecord
import cn.devcxl.photosync.data.sync.PtpHandleIdentity
import cn.devcxl.photosync.data.sync.RoomSyncRecordStore
import cn.devcxl.photosync.data.sync.SyncLedger
import cn.devcxl.photosync.data.sync.SyncLedgerEntry
import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncPendingEntry
import cn.devcxl.photosync.data.sync.SyncPendingReason
import cn.devcxl.photosync.data.sync.SyncRecordEntryKind
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.data.sync.SyncRecordsLoad
import cn.devcxl.photosync.data.sync.ptpHandle
import cn.devcxl.photosync.data.sync.withPtpHandle
import cn.devcxl.photosync.ptp.camera.CameraFilePublisher
import cn.devcxl.photosync.ptp.manager.resolveSyncDeviceIdentity

/**
 * Real Room regression for the stable-identity automatic path.
 *
 * The first complete empty card must leave a durable baseline row/header, not "no record";
 * otherwise the first photo after a reconnect would be baselined instead of imported. A
 * partial scan must leave the existing ledger and pending queue byte-for-byte untouched.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HandleAutoSyncRoomTest {

    private lateinit var database: AppDatabase
    private lateinit var store: RoomSyncRecordStore
    private lateinit var book: SyncRecordBook

    private val deviceKey = "canon-eos-r5"

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        ).allowMainThreadQueries().build()
        store = RoomSyncRecordStore(database.syncRecordDao(), clock = { 1_000L })
        book = SyncRecordBook(store, clock = { 1_000L })
    }

    @After
    fun tearDown() {
        database.close()
    }

    private fun canonical(handle: Int, storageKey: String) = SyncObjectDescriptor(
        storageKey = storageKey,
        strongId = PtpHandleIdentity.strongId(handle),
    )

    private fun handle(name: String, handle: Int) = SyncObjectDescriptor(
        storageKey = "store_00010001",
        fileName = name,
        sizeBytes = 1_000,
        modifiedAtEpochSeconds = 500,
    ).withPtpHandle(handle)

    private fun reconcile(
        legacy: LegacySyncRecord,
        enumeration: CameraEnumeration,
        device: String = deviceKey,
    ) = runBlocking {
        book.reconcile(
            deviceKey = device,
            legacy = legacy,
            enumeration = enumeration,
            identityStable = true,
            mode = SyncImportMode.HANDLE_AUTOMATIC,
        )
    }

    private fun load(device: String = deviceKey): SyncRecordsLoad = runBlocking { store.load(device) }

    private fun reconcileAfterPrepare(
        legacy: LegacySyncRecord,
        enumeration: CameraEnumeration,
    ) = runBlocking {
        book.prepare(deviceKey, legacy, identityStable = true)
        book.reconcile(
            deviceKey = deviceKey,
            legacy = legacy,
            enumeration = enumeration,
            identityStable = true,
            mode = SyncImportMode.HANDLE_AUTOMATIC,
        )
    }

    @Test
    fun shouldKeepOldMetadataLedgerRowsAndImportOnlyNewCanonicalHandles_afterReconnect() {
        val old = SyncLedgerEntry(
            key = SyncRecordKey(
                SyncObjectDescriptor(
                    storageKey = "/store_00010001",
                    strongId = PtpHandleIdentity.strongId(1),
                    folder = "/store_00010001/DCIM",
                    fileName = "IMG_0001.JPG",
                    sizeBytes = 1_000,
                    modifiedAtEpochSeconds = 500,
                ),
            ),
            kind = SyncRecordEntryKind.IMPORTED,
            recordedAt = 10,
            source = "incremental_import",
        )
        runBlocking {
            store.save(
                SyncLedger(
                    deviceKey = deviceKey,
                    baselineEstablished = true,
                    entries = listOf(old),
                ),
            )
        }

        val first = reconcile(
            LegacySyncRecord.NoRecord,
            CameraEnumeration(
                listOf(
                    canonical(1, "/store_00010001"),
                    canonical(2, "/store_00010001"),
                ),
                complete = true,
            ),
        )
        assertEquals(listOf(1), first.alreadyKnown.map { it.descriptor.ptpHandle })
        assertEquals(listOf(2), first.newObjects.map { it.descriptor.ptpHandle })
        assertTrue(
            first.newObjects.all {
                it.descriptor.storageKey == "/store_00010001" && it.descriptor.fileName == null
            },
        )
        assertTrue(runBlocking { book.recordImported(deviceKey, first.newObjects) })

        val second = reconcile(
            LegacySyncRecord.NoRecord,
            CameraEnumeration(
                listOf(
                    canonical(1, "/store_00010001"),
                    canonical(2, "/store_00010001"),
                    canonical(3, "/store_00010001"),
                ),
                complete = true,
            ),
        )
        assertEquals(listOf(1, 2), second.alreadyKnown.map { it.descriptor.ptpHandle })
        assertEquals(listOf(3), second.newObjects.map { it.descriptor.ptpHandle })
        val stored = (load() as SyncRecordsLoad.Loaded).ledger
        assertEquals(
            setOf(1, 2),
            stored.entries.filterNot { it.stale }.mapNotNull { it.key.descriptor.ptpHandle }.toSet(),
        )
        assertEquals(
            1,
            stored.entries.count { it.key.descriptor.ptpHandle == 2 && it.source == "incremental_import" },
        )
    }

    @Test
    fun shouldPersistAnEmptyBaseline_andImportTheFirstPhotoAfterReconnect() {
        val first = reconcile(LegacySyncRecord.NoRecord, CameraEnumeration(emptyList(), complete = true))
        assertTrue(first.baseline.isEmpty())
        assertTrue(first.newObjects.isEmpty())

        val loaded = load()
        assertTrue(loaded is SyncRecordsLoad.Loaded)
        assertTrue((loaded as SyncRecordsLoad.Loaded).ledger.baselineEstablished)
        assertTrue(loaded.ledger.entries.isEmpty())

        val firstPhoto = reconcile(
            LegacySyncRecord.NoRecord,
            CameraEnumeration(listOf(handle("IMG_0001.JPG", 1)), complete = true),
        )
        assertEquals(listOf("IMG_0001.JPG"), firstPhoto.newObjects.map { it.descriptor.fileName })
    }

    @Test
    fun shouldDistinguishAnEmptySyncedRecordFromNoRecord() {
        val emptyRecord = "canon-eos-r5-empty"
        val first = reconcile(
            LegacySyncRecord.Empty,
            CameraEnumeration(emptyList(), complete = true),
            device = emptyRecord,
        )
        assertTrue(first.baseline.isEmpty())
        val emptyLoaded = load(emptyRecord)
        assertTrue(emptyLoaded is SyncRecordsLoad.Loaded)
        assertTrue((emptyLoaded as SyncRecordsLoad.Loaded).ledger.baselineEstablished)

        val firstPhoto = reconcile(
            LegacySyncRecord.Empty,
            CameraEnumeration(listOf(handle("IMG_0001.JPG", 1)), complete = true),
            device = emptyRecord,
        )
        assertEquals(1, firstPhoto.newObjects.size)
    }

    @Test
    fun shouldLeavePendingAndBaselineUntouched_whenTheScanIsPartial() {
        val pending = SyncPendingEntry(
            key = SyncRecordKey(
                SyncObjectDescriptor(
                    storageKey = "store_00010001",
                    fileName = "IMG_0009.JPG",
                    sizeBytes = 1_000,
                    modifiedAtEpochSeconds = 500,
                ),
            ),
            reason = SyncPendingReason.SCOPE_CHANGED,
            queuedAt = 1_000L,
        )
        runBlocking { store.save(SyncLedger(deviceKey = deviceKey, pending = listOf(pending))) }
        val before = load() as SyncRecordsLoad.Loaded

        val plan = reconcile(
            LegacySyncRecord.Present(handles = listOf(1, 2)),
            CameraEnumeration(listOf(handle("IMG_0001.JPG", 1)), complete = false),
        )

        assertTrue(plan.baseline.isEmpty())
        assertTrue(plan.newObjects.isEmpty())
        assertTrue(plan.pending.isEmpty())
        assertEquals(before.ledger, (load() as SyncRecordsLoad.Loaded).ledger)
    }

    @Test
    fun shouldNotDuplicateAHandleRow_whenTheCardIsSwappedBack() {
        val legacy = LegacySyncRecord.Present(handles = listOf(1, 2))
        reconcile(
            legacy,
            CameraEnumeration(listOf(handle("IMG_0001.JPG", 1), handle("IMG_0002.JPG", 2)), true),
        )
        reconcile(
            legacy,
            CameraEnumeration(listOf(handle("IMG_0101.JPG", 101), handle("IMG_0102.JPG", 102)), true),
        )
        reconcile(
            legacy,
            CameraEnumeration(listOf(handle("IMG_0001.JPG", 1), handle("IMG_0002.JPG", 2)), true),
        )

        val ledger = (load() as SyncRecordsLoad.Loaded).ledger
        assertEquals(1, ledger.entries.count { it.key.descriptor.ptpHandle == 1 })
        assertEquals(1, ledger.entries.count { it.key.descriptor.ptpHandle == 2 })
        assertEquals(1, ledger.entries.count { it.key.descriptor.ptpHandle == 101 })
        assertEquals(1, ledger.entries.count { it.key.descriptor.ptpHandle == 102 })
    }

    @Test
    fun shouldRecoverASessionOnlyCompleteFileFromRealRoom_byItsDigest() = runBlocking {
        val journal = RoomCameraImportJournal(database.cameraImportJobDao(), clock = { 1_000L })
        val directory = File.createTempFile("room-session", "").let { probe ->
            probe.delete()
            probe.mkdirs()
            probe
        }
        try {
            val key = SyncRecordKey(handle("IMG_0001.JPG", 1))
            val file = File(directory, "IMG_0001.JPG").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val job = journal.begin("session-only:room", key, CameraMediaKind.JPEG)
            journal.markPublishing(
                job.jobKey,
                file.absolutePath,
                file.absolutePath,
                file.length(),
                CameraFilePublisher().digest(file)!!,
            )
            journal.markFileReady(job.jobKey, file.absolutePath)

            val ingest = RecordingCameraPhotoIngest()
            val recovered = SessionFileRecoveryRunner(
                journal = journal,
                ingest = ingest,
                publisher = CameraFilePublisher(),
            ).recover()

            assertEquals(1, recovered)
            assertEquals(listOf("IMG_0001.JPG"), ingest.calls.map { it.descriptor.fileName })
            assertTrue(journal.jobsWithDevicePrefix("session-only:").isEmpty())
            assertTrue(file.isFile)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun shouldNotRedownload1048Objects_whenTheCardIsEmptyAndThenReturned() = runBlocking {
        val card = (1..1048).map { index ->
            handle("IMG_${index.toString().padStart(4, '0')}.JPG", index)
        }
        val first = reconcileAfterPrepare(
            LegacySyncRecord.NoRecord,
            CameraEnumeration(card, complete = true),
        )
        assertEquals(1048, first.baseline.size)

        val empty = reconcileAfterPrepare(
            LegacySyncRecord.NoRecord,
            CameraEnumeration(emptyList(), complete = true),
        )
        assertTrue(empty.newObjects.isEmpty())
        assertEquals(1048, (load() as SyncRecordsLoad.Loaded).ledger.entries.size)

        val returned = reconcileAfterPrepare(
            LegacySyncRecord.NoRecord,
            CameraEnumeration(card, complete = true),
        )
        assertTrue(returned.newObjects.isEmpty())

        val plusOne = reconcileAfterPrepare(
            LegacySyncRecord.NoRecord,
            CameraEnumeration(card + handle("IMG_9999.JPG", 5000), complete = true),
        )
        assertEquals(1, plusOne.newObjects.size)
        assertEquals("IMG_9999.JPG", plusOne.newObjects.single().descriptor.fileName)
    }

    @Test
    fun shouldPersistUnderThePtpSerialKey_andImportANewHandleAfterReconnect() = runBlocking {
        val identity = resolveSyncDeviceIdentity(
            manufacturer = "Canon",
            product = "EOS R100",
            usbSerial = null,
            usbSerialFailed = true,
            vendorId = 0x04a9,
            productId = 0x1234,
            ptpSerial = "R100-PTP-0001",
        )
        assertTrue(identity.stable)
        assertEquals("Canon_EOS R100_ptp:523130302d5054502d30303031", identity.deviceKey)

        val first = SessionSyncRecords(
            identity = identity,
            legacyRecord = LegacySyncRecord.NoRecord,
            book = book,
            mode = SyncImportMode.HANDLE_AUTOMATIC,
        )
        first.prepare()
        val firstPlan = first.reconcile(
            CameraEnumeration(listOf(handle("IMG_0001.JPG", 1)), complete = true),
        )
        assertEquals(listOf("IMG_0001.JPG"), firstPlan.baseline.map { it.descriptor.fileName })

        val stored = load(identity.deviceKey)
        assertTrue(stored is SyncRecordsLoad.Loaded)
        assertTrue((stored as SyncRecordsLoad.Loaded).ledger.baselineEstablished)
        assertTrue(stored.ledger.entries.any { it.key.descriptor.ptpHandle == 1 })

        val second = SessionSyncRecords(
            identity = identity,
            legacyRecord = LegacySyncRecord.NoRecord,
            book = book,
            mode = SyncImportMode.HANDLE_AUTOMATIC,
        )
        second.prepare()
        val secondPlan = second.reconcile(
            CameraEnumeration(
                listOf(handle("IMG_0001.JPG", 1), handle("IMG_0002.JPG", 2)),
                complete = true,
            ),
        )
        assertEquals(listOf("IMG_0002.JPG"), secondPlan.newObjects.map { it.descriptor.fileName })
        assertTrue(secondPlan.alreadyKnown.any { it.descriptor.ptpHandle == 1 })
        assertTrue(second.recordImported(secondPlan.newObjects))
        val updated = load(identity.deviceKey) as SyncRecordsLoad.Loaded
        assertTrue(
            updated.ledger.entries.any {
                it.key.descriptor.ptpHandle == 2 && it.source == "incremental_import"
            },
        )
    }

    @Test
    fun shouldStaySessionOnly_whenUsbAndPtpSerialsAreMissingOrPlaceholders() = runBlocking {
        for (ptpSerial in listOf(null, "", "   ", "00000000")) {
            val identity = resolveSyncDeviceIdentity(
                manufacturer = "Canon",
                product = "EOS R100",
                usbSerial = "0000",
                usbSerialFailed = false,
                vendorId = 0x04a9,
                productId = 0x1234,
                ptpSerial = ptpSerial,
            )
            assertTrue("ptp=$ptpSerial", !identity.stable)
            val records = SessionSyncRecords(
                identity = identity,
                legacyRecord = LegacySyncRecord.NoRecord,
                book = book,
                mode = SyncImportMode.HANDLE_AUTOMATIC,
            )
            assertTrue(records.sessionHandleAutomatic)
            assertTrue(records.deviceKey.startsWith("session-only:"))
            assertTrue(records.prepare().legacy is LegacySyncRecord.NoRecord)
            val plan = records.reconcile(
                CameraEnumeration(listOf(handle("IMG_0001.JPG", 1)), complete = true),
            )
            assertTrue(plan.baseline.isNotEmpty())
            assertTrue(records.recordImported(plan.baseline))
            assertTrue(load(identity.deviceKey) is SyncRecordsLoad.Missing)
            assertTrue(load(records.deviceKey) is SyncRecordsLoad.Missing)
        }
    }

    @Test
    fun shouldNotRedownloadAConflictingHandle_whenItBecomesUniqueAndConflictsAgain() = runBlocking {
        val conflict = listOf(handle("IMG_0001.JPG", 7), handle("IMG_0002.JPG", 7))
        val first = reconcileAfterPrepare(
            LegacySyncRecord.NoRecord,
            CameraEnumeration(conflict, complete = true),
        )
        assertTrue(first.newObjects.isEmpty())
        assertEquals(2, first.baseline.size)

        val unique = reconcileAfterPrepare(
            LegacySyncRecord.NoRecord,
            CameraEnumeration(listOf(handle("IMG_0001.JPG", 7)), complete = true),
        )
        assertTrue(unique.newObjects.isEmpty())

        val again = reconcileAfterPrepare(
            LegacySyncRecord.NoRecord,
            CameraEnumeration(conflict, complete = true),
        )
        assertTrue(again.newObjects.isEmpty())
    }
}
