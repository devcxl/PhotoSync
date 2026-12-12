package cn.devcxl.photosync.data.sync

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
import cn.devcxl.photosync.data.entity.SyncPendingEntryEntity
import cn.devcxl.photosync.data.entity.SyncRecordEntryEntity
import cn.devcxl.photosync.data.entity.SyncRecordStateEntity

/**
 * Pins the persistence contract of the new stack's records.
 *
 * The rows live in Room, so a write is transactional and an unreadable or newer-format row
 * can be detected and left alone instead of being overwritten. Queue removal is by instance,
 * never by name and size.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RoomSyncRecordStoreTest {

    private lateinit var database: AppDatabase
    private lateinit var store: RoomSyncRecordStore

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        store = RoomSyncRecordStore(database.syncRecordDao(), clock = { 5_000L })
    }

    @After
    fun tearDown() {
        database.close()
    }

    private val device = "canon-eos-r5"

    private fun key(name: String, occurrence: Int = 0, strongId: String? = null) =
        SyncRecordKey(
            descriptor = SyncObjectDescriptor(
                storageKey = "store_00010001",
                strongId = strongId,
                folder = "/DCIM/100CANON",
                fileName = name,
                sizeBytes = 1_000,
                modifiedAtEpochSeconds = 500,
            ),
            occurrenceIndex = occurrence,
        )

    private fun ledger(
        entries: List<SyncLedgerEntry> = emptyList(),
        pending: List<SyncPendingEntry> = emptyList(),
        deviceKey: String = device,
    ) = SyncLedger(deviceKey = deviceKey, entries = entries, pending = pending)

    @Test
    fun shouldRoundTripEntriesAndQueue_whenSaved() = runBlocking {
        val saved = ledger(
            entries = listOf(
                SyncLedgerEntry(key("IMG_0001.JPG", strongId = "id-1"), SyncRecordEntryKind.IMPORTED, 10, "test"),
                SyncLedgerEntry(key("IMG_0002.JPG"), SyncRecordEntryKind.BASELINE, 11, "card_baseline", stale = true),
            ),
            pending = listOf(
                SyncPendingEntry(key("IMG_0003.JPG", occurrence = 1), SyncPendingReason.SCOPE_CHANGED, 12),
            ),
        )

        store.save(saved)

        assertEquals(saved, (store.load(device) as SyncRecordsLoad.Loaded).ledger)
    }

    @Test
    fun shouldReportMissing_whenNothingWasWritten() = runBlocking {
        assertTrue(store.load(device) is SyncRecordsLoad.Missing)
    }

    @Test
    fun shouldKeepDevicesApart_whenAnotherDeviceIsWritten() = runBlocking {
        store.save(
            ledger(
                entries = listOf(
                    SyncLedgerEntry(key("IMG_0001.JPG"), SyncRecordEntryKind.BASELINE, 10, "test"),
                ),
            ),
        )
        val other = "nikon-z8"

        assertTrue(store.load(other) is SyncRecordsLoad.Missing)

        store.save(ledger(deviceKey = other))

        assertEquals(1, (store.load(device) as SyncRecordsLoad.Loaded).ledger.entries.size)
        assertTrue((store.load(other) as SyncRecordsLoad.Loaded).ledger.entries.isEmpty())
    }

    @Test
    fun shouldRefuseToReadRows_whenTheFormatVersionIsNewer() = runBlocking {
        database.syncRecordDao().putState(SyncRecordStateEntity(device, 99, 1_000))

        val load = store.load(device)

        assertEquals(SyncRecordsLoad.Unreadable(SyncRecordsUnreadableReason.UNSUPPORTED_FORMAT), load)
        // The rows are still there; a build that cannot read them must not clear them.
        assertEquals(99L, database.syncRecordDao().state(device)?.formatVersion?.toLong())
    }

    @Test
    fun shouldReportCorruption_whenARowHasAnUnknownKind() = runBlocking {
        database.syncRecordDao().putState(SyncRecordStateEntity(device, SYNC_RECORD_FORMAT_VERSION, 1_000))
        database.syncRecordDao().putEntries(
            listOf(
                SyncRecordEntryEntity(
                    rowKey = "row-1",
                    deviceUuid = device,
                    formatVersion = SYNC_RECORD_FORMAT_VERSION,
                    storageKey = "store_00010001",
                    strongId = null,
                    folder = "/DCIM",
                    fileName = "IMG_0001.JPG",
                    sizeBytes = 1_000,
                    modifiedAt = 500,
                    occurrenceIndex = 0,
                    kind = "SOMETHING_ELSE",
                    recordedAt = 10,
                    source = "test",
                    stale = false,
                ),
            ),
        )

        assertEquals(
            SyncRecordsLoad.Unreadable(SyncRecordsUnreadableReason.CORRUPT_ROW),
            store.load(device),
        )
    }

    @Test
    fun shouldReportCorruption_whenRowsHaveNoHeader() = runBlocking {
        database.syncRecordDao().putPending(
            listOf(
                SyncPendingEntryEntity(
                    rowKey = "row-1",
                    deviceUuid = device,
                    formatVersion = SYNC_RECORD_FORMAT_VERSION,
                    storageKey = null,
                    strongId = null,
                    folder = null,
                    fileName = "IMG_0001.JPG",
                    sizeBytes = 1_000,
                    modifiedAt = 500,
                    occurrenceIndex = 0,
                    reason = SyncPendingReason.INSUFFICIENT_EVIDENCE.name,
                    queuedAt = 10,
                ),
            ),
        )

        assertEquals(
            SyncRecordsLoad.Unreadable(SyncRecordsUnreadableReason.CORRUPT_ROW),
            store.load(device),
        )
    }

    @Test
    fun shouldRemoveOnlyTheResolvedInstance_whenTwoObjectsShareATuple() = runBlocking {
        val first = SyncPendingEntry(key("IMG_0001.JPG", occurrence = 0), SyncPendingReason.INSUFFICIENT_EVIDENCE, 10)
        val second = SyncPendingEntry(key("IMG_0001.JPG", occurrence = 1), SyncPendingReason.INSUFFICIENT_EVIDENCE, 10)
        store.save(ledger(pending = listOf(first, second)))

        store.resolvePending(device, listOf(SyncPendingResolution(first, SyncRecordEntryKind.MARKED_HANDLED)))

        val load = store.load(device) as SyncRecordsLoad.Loaded
        assertEquals(listOf(second), load.ledger.pending)
        assertEquals(
            listOf(SyncRecordEntryKind.MARKED_HANDLED),
            load.ledger.entries.map { it.kind },
        )
        assertEquals(0, load.ledger.entries.single().key.occurrenceIndex)
    }

    @Test
    fun shouldResolveMoreThanTheBoundParameterLimit_whenABulkConfirmationArrives() = runBlocking {
        val queued = (0 until 1_200).map { index ->
            SyncPendingEntry(
                key("IMG_$index.JPG"),
                SyncPendingReason.INSUFFICIENT_EVIDENCE,
                10,
            )
        }
        store.save(ledger(pending = queued))

        store.resolvePending(
            device,
            queued.map { SyncPendingResolution(it, SyncRecordEntryKind.MARKED_HANDLED) },
        )

        val load = store.load(device) as SyncRecordsLoad.Loaded
        assertTrue(load.ledger.pending.isEmpty())
        assertEquals(1_200, load.ledger.entries.size)
    }

    @Test
    fun shouldNotPruneQueueRows_whenTheWrittenViewOmitsThem() = runBlocking {
        val first = SyncPendingEntry(key("IMG_0001.JPG"), SyncPendingReason.INSUFFICIENT_EVIDENCE, 10)
        val second = SyncPendingEntry(key("IMG_0002.JPG"), SyncPendingReason.INSUFFICIENT_EVIDENCE, 10)
        store.save(ledger(pending = listOf(first, second)))

        // A caller passing a shorter list must not erase a queued item.
        store.save(ledger(pending = listOf(first)))

        val load = store.load(device) as SyncRecordsLoad.Loaded
        assertEquals(setOf(first, second), load.ledger.pending.toSet())
    }

}
