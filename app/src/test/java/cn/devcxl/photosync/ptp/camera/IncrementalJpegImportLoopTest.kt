package cn.devcxl.photosync.ptp.camera

import java.io.File

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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
import cn.devcxl.photosync.data.sync.SyncLedger
import cn.devcxl.photosync.data.sync.SyncLedgerEntry
import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncPendingEntry
import cn.devcxl.photosync.data.sync.SyncPendingReason
import cn.devcxl.photosync.data.sync.SyncRecordEntryKind
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.data.sync.SyncRecordKeys
import cn.devcxl.photosync.data.sync.SyncRecordsUnreadableReason
import cn.devcxl.photosync.data.sync.syncDeviceIdentity
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink

/**
 * Pins the poll-first JPEG import and its recovery behaviour.
 *
 * The loop consumes the first-connect plan and then only imports objects a generic camera can
 * prove are new *in this session*: a verified identifier, or an object that appeared after a
 * complete scan while the session was running. Weak objects already on the card stay queued.
 * Every import is a durable job: partial files are never registered, a complete file is
 * registered without downloading again after a crash, and a committed file is never deleted.
 */
class IncrementalJpegImportLoopTest {

    private val deviceKey = "canon-eos-r5"
    private lateinit var directory: File

    @Before
    fun setUp() {
        directory = File.createTempFile("incremental-import", "").let { probe ->
            probe.delete()
            probe.mkdirs()
            probe
        }
    }

    @After
    fun tearDown() {
        directory.deleteRecursively()
    }

    private fun photo(
        name: String,
        modifiedAt: Long = 500,
        strongId: String? = null,
    ) = SyncObjectDescriptor(
        storageKey = "store_00010001",
        strongId = strongId,
        folder = "/DCIM/100CANON",
        fileName = name,
        sizeBytes = 1_000,
        modifiedAtEpochSeconds = modifiedAt,
    )

    private fun key(name: String, strongId: String? = null) = SyncRecordKey(photo(name, strongId = strongId))

    private fun entry(name: String, kind: CameraMediaKind = CameraMediaKind.JPEG, strongId: String? = null) =
        CameraDirectoryEntry(photo(name, strongId = strongId), kind)

    private fun listing(vararg entries: CameraDirectoryEntry, complete: Boolean = true) =
        CameraObjectListing(entries.toList(), complete)

    private fun sessionRecords(
        store: InMemorySyncRecordStore,
        mode: SyncImportMode = SyncImportMode.CONFIRMATION,
        legacyRecord: LegacySyncRecord = LegacySyncRecord.Present(handles = List(3) { it + 1 }),
    ) = SessionSyncRecords(
        identity = syncDeviceIdentity(deviceKey, "4839201137"),
        legacyRecord = legacyRecord,
        book = SyncRecordBook(store, clock = { 1_000L }),
        mode = mode,
    )

    private fun loop(
        source: CameraObjectSource,
        records: SessionSyncRecords,
        ingest: CameraPhotoIngest = RecordingCameraPhotoIngest(),
        journal: CameraImportJournal = InMemoryCameraImportJournal(),
        busyDelay: suspend (Long) -> Unit = {},
    ) = IncrementalJpegImportLoop(
        source = source,
        records = records,
        ingest = ingest,
        journal = journal,
        downloadDirectory = { directory },
        pollIntervalMs = 1,
        busyDelay = busyDelay,
    )

    private fun enumeration(vararg entries: CameraDirectoryEntry, complete: Boolean = true) =
        CameraEnumeration(entries.map { it.descriptor }, complete)

    private fun entriesOf(store: InMemorySyncRecordStore): List<SyncLedgerEntry> =
        store.ledger(deviceKey)?.entries.orEmpty()

    @Test
    fun shouldNotImportObjectsAlreadyOnTheCard_whenTheSessionStarts() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        val source = ScriptedCameraObjectSource().apply { enqueue(listing(entry("IMG_0001.JPG"))) }
        val ingest = RecordingCameraPhotoIngest()
        val initial = enumeration(entry("IMG_0001.JPG"))
        val loop = loop(source, records, ingest)
        loop.seed(initial, records.reconcile(initial))

        val result = loop.pollOnce()

        assertTrue(result.imported.isEmpty())
        assertTrue(ingest.calls.isEmpty())
        assertTrue(source.downloaded.isEmpty())
        assertTrue(store.ledger(deviceKey)!!.pending.any { it.key.descriptor.fileName == "IMG_0001.JPG" })
    }

    @Test
    fun shouldImportANewJpeg_whenItAppearsAfterACompleteScan() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        val journal = InMemoryCameraImportJournal()
        val source = ScriptedCameraObjectSource().apply {
            enqueue(listing(entry("IMG_0001.JPG"), entry("IMG_0002.JPG")))
        }
        val ingest = RecordingCameraPhotoIngest()
        val initial = enumeration(entry("IMG_0001.JPG"))
        val loop = loop(source, records, ingest, journal)
        loop.seed(initial, records.reconcile(initial))

        val result = loop.pollOnce()

        assertEquals(listOf(key("IMG_0002.JPG")), result.imported)
        assertEquals(listOf("IMG_0002.JPG"), ingest.calls.map { it.descriptor.fileName })
        assertTrue(entriesOf(store).any { it.key == key("IMG_0002.JPG") && it.kind == SyncRecordEntryKind.IMPORTED })
        assertTrue(store.ledger(deviceKey)!!.pending.none { it.key == key("IMG_0002.JPG") })
        assertTrue(store.ledger(deviceKey)!!.pending.any { it.key == key("IMG_0001.JPG") })
        assertTrue(journal.snapshot.isEmpty())
    }

    @Test
    fun shouldImportInCameraOrder_whenSeveralObjectsAreNew() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        val source = ScriptedCameraObjectSource().apply {
            enqueue(listing(entry("IMG_0001.JPG"), entry("IMG_0003.JPG"), entry("IMG_0002.JPG")))
        }
        val ingest = RecordingCameraPhotoIngest()
        val initial = enumeration(entry("IMG_0001.JPG"))
        val loop = loop(source, records, ingest)
        loop.seed(initial, records.reconcile(initial))

        loop.pollOnce()

        assertEquals(listOf("IMG_0003.JPG", "IMG_0002.JPG"), ingest.calls.map { it.descriptor.fileName })
    }

    @Test
    fun shouldSkipRaw_whenTheLegacyConfirmationPathIsUsed() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        val source = ScriptedCameraObjectSource().apply {
            enqueue(listing(entry("IMG_0001.JPG"), entry("IMG_0002.CR3", CameraMediaKind.RAW)))
        }
        val ingest = RecordingCameraPhotoIngest()
        val initial = enumeration(entry("IMG_0001.JPG"))
        val loop = loop(source, records, ingest)
        loop.seed(initial, records.reconcile(initial))

        val result = loop.pollOnce()

        assertEquals(1, result.skipped)
        assertTrue(ingest.calls.isEmpty())
        assertTrue(source.downloaded.isEmpty())
    }

    @Test
    fun shouldImportRaw_whenTheHandleAutomaticPathIsUsed() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(
            store,
            mode = SyncImportMode.HANDLE_AUTOMATIC,
            legacyRecord = LegacySyncRecord.NoRecord,
        )
        val knownJpeg = entry(
            "IMG_0001.JPG",
            strongId = PtpHandleIdentity.strongId(1),
        )
        val newRaw = entry(
            "IMG_0002.CR3",
            CameraMediaKind.RAW,
            strongId = PtpHandleIdentity.strongId(2),
        )
        val source = ScriptedCameraObjectSource().apply {
            enqueue(listing(knownJpeg, newRaw))
        }
        val ingest = RecordingCameraPhotoIngest()
        val initial = enumeration(knownJpeg)
        val loop = loop(source, records, ingest)
        loop.seed(initial, records.reconcile(initial))

        val result = loop.pollOnce()

        assertEquals(listOf(key("IMG_0002.CR3", strongId = PtpHandleIdentity.strongId(2))), result.imported)
        assertEquals(listOf("IMG_0002.CR3"), ingest.calls.map { it.descriptor.fileName })
        assertEquals(listOf(CameraMediaKind.RAW), ingest.calls.map { it.kind })
        assertTrue(
            entriesOf(store).any {
                it.key == key("IMG_0002.CR3", strongId = PtpHandleIdentity.strongId(2)) &&
                    it.kind == SyncRecordEntryKind.IMPORTED
            },
        )
    }

    @Test
    fun shouldSuffixNames_whenTwoNewObjectsShareTheCameraName() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        val source = ScriptedCameraObjectSource().apply {
            enqueue(listing(entry("IMG_0001.JPG"), entry("IMG_0002.JPG"), entry("IMG_0002.JPG")))
        }
        val ingest = RecordingCameraPhotoIngest()
        val initial = enumeration(entry("IMG_0001.JPG"))
        val loop = loop(source, records, ingest)
        loop.seed(initial, records.reconcile(initial))

        loop.pollOnce()

        assertEquals(listOf("IMG_0002.JPG", "IMG_0002_1.JPG"), ingest.calls.map { it.file.name })
        assertTrue(directory.listFiles().orEmpty().any { it.name == "IMG_0002.JPG" })
        assertTrue(directory.listFiles().orEmpty().any { it.name == "IMG_0002_1.JPG" })
    }

    @Test
    fun shouldKeepTheFileReadyJob_whenTheIngestFails() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        val journal = InMemoryCameraImportJournal()
        val source = ScriptedCameraObjectSource().apply {
            enqueue(listing(entry("IMG_0001.JPG"), entry("IMG_0002.JPG")))
        }
        val ingest = RecordingCameraPhotoIngest().apply { failure = true }
        val initial = enumeration(entry("IMG_0001.JPG"))
        val loop = loop(source, records, ingest, journal)
        loop.seed(initial, records.reconcile(initial))

        val result = loop.pollOnce()

        assertEquals(listOf(key("IMG_0002.JPG")), result.failed)
        assertTrue(entriesOf(store).none { it.key == key("IMG_0002.JPG") })
        // The complete file waits for a later registration; it is not deleted or registered.
        assertTrue(File(directory, "IMG_0002.JPG").exists())
        assertEquals(CameraImportJobState.FILE_READY, journal.snapshot.single().state)
    }

    @Test
    fun shouldRetryOnlyTheIngest_whenItFailedOnce() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        val journal = InMemoryCameraImportJournal()
        val source = ScriptedCameraObjectSource().apply {
            enqueue(listing(entry("IMG_0001.JPG"), entry("IMG_0002.JPG")))
            enqueue(listing(entry("IMG_0001.JPG"), entry("IMG_0002.JPG")))
        }
        val ingest = RecordingCameraPhotoIngest().apply { failure = true }
        val initial = enumeration(entry("IMG_0001.JPG"))
        val loop = loop(source, records, ingest, journal)
        loop.seed(initial, records.reconcile(initial))

        loop.pollOnce()
        ingest.failure = false
        val second = loop.pollOnce()

        assertEquals(listOf(key("IMG_0002.JPG")), second.imported)
        assertEquals(1, source.downloaded.size)
        assertTrue(entriesOf(store).any { it.key == key("IMG_0002.JPG") })
        assertTrue(journal.snapshot.isEmpty())
    }

    @Test
    fun shouldRecordOnlyAfterIngest_whenTheIngestRuns() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        val source = ScriptedCameraObjectSource().apply {
            enqueue(listing(entry("IMG_0001.JPG"), entry("IMG_0002.JPG")))
        }
        var seenBeforeIngest = false
        val ingest = RecordingCameraPhotoIngest().apply {
            beforeIngest = { descriptor ->
                seenBeforeIngest = store.ledger(deviceKey)!!.entries.any {
                    it.key.descriptor.fileName == descriptor.fileName
                }
            }
        }
        val initial = enumeration(entry("IMG_0001.JPG"))
        val loop = loop(source, records, ingest)
        loop.seed(initial, records.reconcile(initial))

        loop.pollOnce()

        assertFalse(seenBeforeIngest)
        assertTrue(entriesOf(store).any { it.key == key("IMG_0002.JPG") })
    }

    @Test
    fun shouldRetryOnTheNextPoll_whenATransferFails() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        val journal = InMemoryCameraImportJournal()
        val source = ScriptedCameraObjectSource().apply {
            failedKeys += key("IMG_0002.JPG")
            enqueue(listing(entry("IMG_0001.JPG"), entry("IMG_0002.JPG")))
            enqueue(listing(entry("IMG_0001.JPG"), entry("IMG_0002.JPG")))
        }
        val ingest = RecordingCameraPhotoIngest()
        val initial = enumeration(entry("IMG_0001.JPG"))
        val loop = loop(source, records, ingest, journal)
        loop.seed(initial, records.reconcile(initial))

        val first = loop.pollOnce()
        assertTrue(first.imported.isEmpty())
        assertTrue(entriesOf(store).none { it.key == key("IMG_0002.JPG") })
        assertTrue(journal.snapshot.isEmpty())
        assertTrue(File(directory, ".incremental").listFiles().isNullOrEmpty())

        source.failedKeys.clear()
        val second = loop.pollOnce()
        assertEquals(listOf(key("IMG_0002.JPG")), second.imported)
        assertTrue(entriesOf(store).any { it.key == key("IMG_0002.JPG") })
    }

    @Test
    fun shouldBackOffWithinTheBound_whenTheCameraIsBusy() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        val source = ScriptedCameraObjectSource().apply {
            busyKey = key("IMG_0002.JPG")
            busyTimes = 2
            enqueue(listing(entry("IMG_0001.JPG"), entry("IMG_0002.JPG")))
        }
        val waits = mutableListOf<Long>()
        val initial = enumeration(entry("IMG_0001.JPG"))
        val loop = loop(source, records, RecordingCameraPhotoIngest(), busyDelay = { waits += it })
        loop.seed(initial, records.reconcile(initial))

        val result = loop.pollOnce()

        assertEquals(listOf(key("IMG_0002.JPG")), result.imported)
        assertEquals(2, waits.size)
        assertEquals(3, source.downloaded.size)
    }

    @Test
    fun shouldStopAfterTheBusyBudget_untilANewSession() = runBlocking {
        val store = InMemorySyncRecordStore()
        val known = key("IMG_0001.JPG", strongId = "id-1")
        store.seed(
            SyncLedger(
                deviceKey = deviceKey,
                entries = listOf(SyncLedgerEntry(known, SyncRecordEntryKind.IMPORTED, 1, "test")),
            ),
        )
        val records = sessionRecords(store)
        val journal = InMemoryCameraImportJournal()
        val busyObject = key("IMG_0002.JPG", strongId = "id-2")
        val source = ScriptedCameraObjectSource().apply {
            busyKey = busyObject
            busyTimes = 10
            enqueue(listing(entry("IMG_0001.JPG", strongId = "id-1"), entry("IMG_0002.JPG", strongId = "id-2")))
            enqueue(listing(entry("IMG_0001.JPG", strongId = "id-1"), entry("IMG_0002.JPG", strongId = "id-2")))
        }
        val initial = enumeration(entry("IMG_0001.JPG", strongId = "id-1"))
        val loop = loop(source, records, RecordingCameraPhotoIngest(), journal)
        loop.seed(initial, records.reconcile(initial))

        val first = loop.pollOnce()
        assertTrue(first.imported.isEmpty())
        assertTrue(journal.snapshot.isEmpty())
        val callsAfterBudget = source.downloaded.size
        assertTrue(callsAfterBudget > 0)

        // The same session does not reset the budget on the next scan.
        val second = loop.pollOnce()
        assertTrue(second.imported.isEmpty())
        assertEquals(callsAfterBudget, source.downloaded.size)

        // A new session starts a new budget and imports the object.
        source.busyTimes = 0
        source.enqueue(listing(entry("IMG_0001.JPG", strongId = "id-1"), entry("IMG_0002.JPG", strongId = "id-2")))
        val sessionTwo = loop(source, records, RecordingCameraPhotoIngest(), InMemoryCameraImportJournal())
        sessionTwo.seed(initial, records.reconcile(initial))
        val third = sessionTwo.pollOnce()
        assertEquals(listOf(busyObject), third.imported)
    }

    @Test
    fun shouldFailClosed_whenTheLinkIsLost() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        val journal = InMemoryCameraImportJournal()
        val source = ScriptedCameraObjectSource().apply {
            linkLostKeys += key("IMG_0002.JPG")
            enqueue(listing(entry("IMG_0001.JPG"), entry("IMG_0002.JPG")))
        }
        val initial = enumeration(entry("IMG_0001.JPG"))
        val loop = loop(source, records, RecordingCameraPhotoIngest(), journal)
        loop.seed(initial, records.reconcile(initial))

        val failure = runCatching { loop.pollOnce() }.exceptionOrNull()

        assertTrue(failure is CameraLinkLostException)
        assertTrue(journal.snapshot.isEmpty())
        assertTrue(entriesOf(store).none { it.key == key("IMG_0002.JPG") })
        assertTrue(File(directory, ".incremental").listFiles().isNullOrEmpty())
    }

    @Test
    fun shouldFailClosed_whenListingLosesTheLink() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        val source = ScriptedCameraObjectSource().apply {
            listFailure = CameraLinkLostException()
        }
        val initial = enumeration(entry("IMG_0001.JPG"))
        val loop = loop(source, records)
        loop.seed(initial, records.reconcile(initial))

        val failure = runCatching { loop.pollOnce() }.exceptionOrNull()

        assertTrue(failure is CameraLinkLostException)
    }

    @Test
    fun shouldNotImportFromAPartialScan_whenAbsenceIsNotEvidence() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        val source = ScriptedCameraObjectSource().apply {
            enqueue(listing(entry("IMG_0001.JPG"), entry("IMG_0002.JPG"), complete = false))
            enqueue(listing(entry("IMG_0001.JPG"), entry("IMG_0002.JPG")))
        }
        val ingest = RecordingCameraPhotoIngest()
        val initial = enumeration(entry("IMG_0001.JPG"))
        val loop = loop(source, records, ingest)
        loop.seed(initial, records.reconcile(initial))

        assertTrue(loop.pollOnce().imported.isEmpty())
        assertEquals(listOf(key("IMG_0002.JPG")), loop.pollOnce().imported)
    }

    @Test
    fun shouldNotImportWeakObjectsAcrossSessions_whenTheyWereOnTheCardAtStart() = runBlocking {
        val store = InMemorySyncRecordStore()
        val first = sessionRecords(store)
        val source = ScriptedCameraObjectSource().apply { enqueue(listing(entry("IMG_0001.JPG"))) }
        val ingest = RecordingCameraPhotoIngest()
        val initial = enumeration(entry("IMG_0001.JPG"))
        val loop = loop(source, first, ingest)
        loop.seed(initial, first.reconcile(initial))
        loop.pollOnce()

        val second = sessionRecords(store)
        val secondSource = ScriptedCameraObjectSource().apply { enqueue(listing(entry("IMG_0001.JPG"))) }
        val secondLoop = loop(secondSource, second, ingest)
        val secondInitial = enumeration(entry("IMG_0001.JPG"))
        secondLoop.seed(secondInitial, second.reconcile(secondInitial))
        val result = secondLoop.pollOnce()

        assertTrue(result.imported.isEmpty())
        assertTrue(ingest.calls.isEmpty())
        assertTrue(secondSource.downloaded.isEmpty())
    }

    @Test
    fun shouldImportAStrongNewObject_whenTheIdentifierProvesIt() = runBlocking {
        val store = InMemorySyncRecordStore()
        store.seed(
            SyncLedger(
                deviceKey = deviceKey,
                entries = listOf(
                    SyncLedgerEntry(key("IMG_0001.JPG", strongId = "id-1"), SyncRecordEntryKind.IMPORTED, 1, "test"),
                ),
            ),
        )
        val records = sessionRecords(store)
        val source = ScriptedCameraObjectSource().apply {
            enqueue(listing(entry("IMG_0001.JPG", strongId = "id-1"), entry("IMG_0002.JPG", strongId = "id-2")))
        }
        val ingest = RecordingCameraPhotoIngest()
        val initial = enumeration(entry("IMG_0001.JPG", strongId = "id-1"))
        val loop = loop(source, records, ingest)
        loop.seed(initial, records.reconcile(initial))

        val result = loop.pollOnce()

        assertEquals(listOf(key("IMG_0002.JPG", strongId = "id-2")), result.imported)
        assertTrue(entriesOf(store).any { it.key == key("IMG_0002.JPG", strongId = "id-2") })
    }

    @Test
    fun shouldNotImportAnObjectThatWasAlreadyQueued_whenItReappears() = runBlocking {
        val store = InMemorySyncRecordStore()
        store.seed(
            SyncLedger(
                deviceKey = deviceKey,
                pending = listOf(
                    SyncPendingEntry(key("IMG_0999.JPG"), SyncPendingReason.INSUFFICIENT_EVIDENCE, 1),
                ),
            ),
        )
        val records = sessionRecords(store)
        val source = ScriptedCameraObjectSource().apply {
            enqueue(listing(entry("IMG_0001.JPG"), entry("IMG_0999.JPG")))
        }
        val ingest = RecordingCameraPhotoIngest()
        val initial = enumeration(entry("IMG_0001.JPG"))
        val loop = loop(source, records, ingest)
        loop.seed(initial, records.reconcile(initial))

        val result = loop.pollOnce()

        assertTrue(result.imported.isEmpty())
        assertTrue(store.ledger(deviceKey)!!.pending.any { it.key == key("IMG_0999.JPG") })
    }

    @Test
    fun shouldSkipEverything_whenTheRecordsAreUnreadable() = runBlocking {
        val store = InMemorySyncRecordStore()
        store.unreadable = SyncRecordsUnreadableReason.UNSUPPORTED_FORMAT
        val records = sessionRecords(store)
        val source = ScriptedCameraObjectSource().apply { enqueue(listing(entry("IMG_0001.JPG"))) }
        val ingest = RecordingCameraPhotoIngest()
        val initial = enumeration(entry("IMG_0001.JPG"))
        val plan = records.reconcile(initial)
        val loop = loop(source, records, ingest)
        loop.seed(initial, plan)

        assertTrue(loop.pollOnce().imported.isEmpty())
        assertEquals(0, source.listCalls)
        assertTrue(source.downloaded.isEmpty())
    }

    @Test
    fun shouldSkipEverything_whenTheDeviceIdentityIsUnstable() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = SessionSyncRecords(
            identity = syncDeviceIdentity(deviceKey, null),
            legacyRecord = LegacySyncRecord.Present(handles = List(1) { it + 1 }),
            book = SyncRecordBook(store, clock = { 1_000L }),
        )
        val source = ScriptedCameraObjectSource().apply { enqueue(listing(entry("IMG_0001.JPG"))) }
        val ingest = RecordingCameraPhotoIngest()
        val initial = enumeration(entry("IMG_0001.JPG"))
        val plan = records.reconcile(initial)
        val loop = loop(source, records, ingest)
        loop.seed(initial, plan)

        assertTrue(loop.pollOnce().imported.isEmpty())
        assertEquals(0, source.listCalls)
        assertFalse(records.identityStable)
    }

    @Test
    fun shouldRemoveThePartialFile_whenTheImportIsCancelled() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        val journal = InMemoryCameraImportJournal()
        val gate = CompletableDeferred<Unit>()
        val source = ScriptedCameraObjectSource().apply {
            enqueue(listing(entry("IMG_0001.JPG"), entry("IMG_0002.JPG")))
            downloadGate = gate
        }
        val ingest = RecordingCameraPhotoIngest()
        val initial = enumeration(entry("IMG_0001.JPG"))
        val loop = loop(source, records, ingest, journal)
        loop.seed(initial, records.reconcile(initial))

        val job = async(Dispatchers.Unconfined) { loop.pollOnce() }
        job.cancel()
        gate.complete(Unit)
        runCatching { job.await() }

        assertTrue(entriesOf(store).none { it.key == key("IMG_0002.JPG") })
        assertTrue(journal.snapshot.isEmpty())
        assertTrue(File(directory, ".incremental").listFiles().isNullOrEmpty())
        assertTrue(directory.listFiles().orEmpty().none { it.name == "IMG_0002.JPG" })
    }

    @Test
    fun shouldRegisterAFileReadyJobWithoutDownloading_whenRecoveryRuns() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        records.reconcile(enumeration(entry("IMG_0000.JPG")))
        val journal = InMemoryCameraImportJournal()
        val job = journal.begin(deviceKey, key("IMG_0001.JPG"), CameraMediaKind.JPEG)
        val file = File(directory, "IMG_0001.JPG").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val publisher = CameraFilePublisher()
        journal.markPublishing(
            job.jobKey,
            file.absolutePath,
            file.absolutePath,
            file.length(),
            publisher.digest(file)!!,
        )
        journal.markFileReady(job.jobKey, file.absolutePath)
        val ingest = RecordingCameraPhotoIngest()

        CameraImportRecoveryRunner(journal, records, ingest, publisher).recover(writable = true)

        assertEquals(listOf("IMG_0001.JPG"), ingest.calls.map { it.descriptor.fileName })
        assertTrue(entriesOf(store).any { it.key == key("IMG_0001.JPG") })
        assertTrue(file.exists())
        assertTrue(journal.snapshot.isEmpty())
    }

    @Test
    fun shouldWriteOnlyTheLedger_whenACommittedJobIsRecovered() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        records.reconcile(enumeration(entry("IMG_0000.JPG")))
        val journal = InMemoryCameraImportJournal()
        val job = journal.begin(deviceKey, key("IMG_0001.JPG"), CameraMediaKind.JPEG)
        val file = File(directory, "IMG_0001.JPG").apply { writeBytes(byteArrayOf(1)) }
        journal.markFileReady(job.jobKey, file.absolutePath)
        journal.markCommitted(job.jobKey, photoId = 42L)
        val ingest = RecordingCameraPhotoIngest()

        CameraImportRecoveryRunner(journal, records, ingest).recover(writable = true)

        assertTrue(ingest.calls.isEmpty())
        assertTrue(entriesOf(store).any { it.key == key("IMG_0001.JPG") })
        assertTrue(file.exists())
        assertTrue(journal.snapshot.isEmpty())
    }

    @Test
    fun shouldDeleteOnlyThePartial_whenAPendingJobIsRecovered() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        records.reconcile(enumeration(entry("IMG_0000.JPG")))
        val journal = InMemoryCameraImportJournal()
        val job = journal.begin(deviceKey, key("IMG_0001.JPG"), CameraMediaKind.JPEG)
        val partial = File(directory, "IMG_0001.JPG.part").apply { writeBytes(byteArrayOf(9)) }
        journal.markPartial(job.jobKey, partial.absolutePath)
        val ingest = RecordingCameraPhotoIngest()

        CameraImportRecoveryRunner(journal, records, ingest).recover(writable = true)

        assertFalse(partial.exists())
        assertTrue(ingest.calls.isEmpty())
        assertTrue(entriesOf(store).none { it.key == key("IMG_0001.JPG") })
        assertTrue(journal.snapshot.isEmpty())
    }

    @Test
    fun shouldNotRecover_whenTheRecordsAreReadOnly() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        val journal = InMemoryCameraImportJournal()
        val job = journal.begin(deviceKey, key("IMG_0001.JPG"), CameraMediaKind.JPEG)
        val partial = File(directory, "IMG_0001.JPG.part").apply { writeBytes(byteArrayOf(9)) }
        journal.markPartial(job.jobKey, partial.absolutePath)

        CameraImportRecoveryRunner(journal, records, RecordingCameraPhotoIngest()).recover(writable = false)

        assertTrue(partial.exists())
        assertEquals(1, journal.snapshot.size)
    }

    @Test
    fun shouldKeepTheFileReadyJob_whenRecoveryIngestFails() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        records.reconcile(enumeration(entry("IMG_0000.JPG")))
        val journal = InMemoryCameraImportJournal()
        val job = journal.begin(deviceKey, key("IMG_0001.JPG"), CameraMediaKind.JPEG)
        val file = File(directory, "IMG_0001.JPG").apply { writeBytes(byteArrayOf(1)) }
        val publisher = CameraFilePublisher()
        journal.markPublishing(
            job.jobKey,
            file.absolutePath,
            file.absolutePath,
            file.length(),
            publisher.digest(file)!!,
        )
        journal.markFileReady(job.jobKey, file.absolutePath)
        val ingest = RecordingCameraPhotoIngest().apply { failure = true }

        CameraImportRecoveryRunner(journal, records, ingest, publisher).recover(writable = true)

        assertEquals(CameraImportJobState.FILE_READY, journal.snapshot.single().state)
        assertTrue(file.exists())
        assertTrue(entriesOf(store).none { it.key == key("IMG_0001.JPG") })
    }

    @Test
    fun shouldUseAFreshStagingFile_whenTheCameraIsBusy() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        val source = ScriptedCameraObjectSource().apply {
            busyKey = key("IMG_0002.JPG")
            busyTimes = 2
            writeOnBusy = true
            enqueue(listing(entry("IMG_0001.JPG"), entry("IMG_0002.JPG")))
        }
        val initial = enumeration(entry("IMG_0001.JPG"))
        val loop = loop(source, records, RecordingCameraPhotoIngest(), busyDelay = {})
        loop.seed(initial, records.reconcile(initial))

        loop.pollOnce()

        val staging = File(directory, ".incremental")
        assertTrue(staging.listFiles().isNullOrEmpty())
        assertTrue(File(directory, "IMG_0002.JPG").exists())
    }

    @Test
    fun shouldNotPublish_whenTheReportedSizeDoesNotMatch() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        val journal = InMemoryCameraImportJournal()
        val source = ScriptedCameraObjectSource().apply {
            shortWrite = true
            enqueue(listing(entry("IMG_0001.JPG"), entry("IMG_0002.JPG")))
        }
        val initial = enumeration(entry("IMG_0001.JPG"))
        val loop = loop(source, records, RecordingCameraPhotoIngest(), journal)
        loop.seed(initial, records.reconcile(initial))

        val result = loop.pollOnce()

        assertTrue(result.imported.isEmpty())
        assertFalse(File(directory, "IMG_0002.JPG").exists())
        assertTrue(journal.snapshot.isEmpty())
        assertTrue(File(directory, ".incremental").listFiles().isNullOrEmpty())
        assertTrue(store.ledger(deviceKey)!!.entries.none { it.key == key("IMG_0002.JPG") })
    }

    @Test
    fun shouldNotPutRawFailureMessagesIntoDiagnostics() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        val sink = RecordingDiagnosticSink()
        val source = ScriptedCameraObjectSource().apply {
            listFailure = IllegalStateException("/private/DCIM/secret.jpg")
        }
        val initial = enumeration(entry("IMG_0001.JPG"))
        val loop = IncrementalJpegImportLoop(
            source = source,
            records = records,
            ingest = RecordingCameraPhotoIngest(),
            journal = InMemoryCameraImportJournal(),
            downloadDirectory = { directory },
            diagnosticSink = sink,
        )
        loop.seed(initial, records.reconcile(initial))

        loop.pollOnce()

        assertTrue(
            sink.events.none { (_, fields) ->
                fields.values.any { it.toString().contains("secret") }
            }
        )
    }

    @Test
    fun shouldNotLeakNamesOrPathsIntoDiagnostics_whenImporting() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        val source = ScriptedCameraObjectSource().apply {
            enqueue(listing(entry("IMG_0001.JPG"), entry("IMG_0002.JPG")))
        }
        val sink = RecordingDiagnosticSink()
        val initial = enumeration(entry("IMG_0001.JPG"))
        val loop = IncrementalJpegImportLoop(
            source = source,
            records = records,
            ingest = RecordingCameraPhotoIngest(),
            journal = InMemoryCameraImportJournal(),
            downloadDirectory = { directory },
            diagnosticSink = sink,
        )
        loop.seed(initial, records.reconcile(initial))

        loop.pollOnce()

        val leaked = sink.events.any { (_, fields) ->
            fields.values.any { value ->
                val text = value.toString()
                text.contains("IMG_0002") || text.contains(directory.absolutePath)
            }
        }
        assertFalse(leaked)
    }
}

/** Scripted [CameraObjectSource]; listings are consumed in order. */
internal class ScriptedCameraObjectSource(
    private val bytes: ByteArray = "jpeg-bytes".toByteArray(),
) : CameraObjectSource {
    private val listings = mutableListOf<CameraObjectListing>()
    val downloaded = mutableListOf<SyncRecordKey>()
    val failedKeys = mutableSetOf<SyncRecordKey>()
    val linkLostKeys = mutableSetOf<SyncRecordKey>()
    var busyKey: SyncRecordKey? = null
    var busyTimes = 0
    private var busyCount = 0
    var downloadGate: CompletableDeferred<Unit>? = null
    var listFailure: Exception? = null
    var listCalls = 0
    var writeOnBusy = false
    var shortWrite = false

    fun enqueue(listing: CameraObjectListing) {
        listings += listing
    }

    override suspend fun listObjects(): CameraObjectListing {
        listCalls += 1
        listFailure?.let { throw it }
        return if (listings.isEmpty()) CameraObjectListing(emptyList(), complete = true) else listings.removeAt(0)
    }

    override suspend fun downloadObject(key: SyncRecordKey, destination: File): CameraDownloadResult {
        downloaded += key
        downloadGate?.await()
        if (key in linkLostKeys) return CameraDownloadResult.LinkLost
        if (key in failedKeys) return CameraDownloadResult.Failed("refused")
        if (key == busyKey && busyCount < busyTimes) {
            busyCount += 1
            if (writeOnBusy) destination.writeBytes(bytes)
            return CameraDownloadResult.Busy(retryAfterMs = 0)
        }
        // Honour the camera-reported size so the importer's known-length check sees a
        // complete object; the actual byte pattern is irrelevant to these tests.
        val declared = if (shortWrite) null else key.descriptor.sizeBytes
        val payload = if (declared != null && declared > 0L) {
            ByteArray(declared.toInt()) { index -> bytes[index % bytes.size] }
        } else {
            bytes
        }
        destination.writeBytes(payload)
        return CameraDownloadResult.Complete
    }
}

/** Scripted [CameraPhotoIngest] that records calls, can fail, and marks the success recorder. */
internal class RecordingCameraPhotoIngest : CameraPhotoIngest {
    data class Call(
        val file: File,
        val descriptor: SyncObjectDescriptor,
        val kind: CameraMediaKind,
    )

    val calls = mutableListOf<Call>()
    var failure = false
    var photoId: Long = 42L
    var beforeIngest: (suspend (SyncObjectDescriptor) -> Unit)? = null

    override suspend fun ingest(
        stagedFile: File,
        descriptor: SyncObjectDescriptor,
        mediaKind: CameraMediaKind,
    ): Boolean = ingestTagged(stagedFile, descriptor, mediaKind, recorder = null)

    override suspend fun ingestTagged(
        stagedFile: File,
        descriptor: SyncObjectDescriptor,
        mediaKind: CameraMediaKind,
        recorder: CameraSuccessRecorder?,
    ): Boolean {
        beforeIngest?.invoke(descriptor)
        if (failure) return false
        calls += Call(stagedFile, descriptor, mediaKind)
        recorder?.markCommitted(photoId)
        return true
    }
}

/** In-memory [CameraImportJournal] for loop/recovery tests. */
internal class InMemoryCameraImportJournal : CameraImportJournal {
    private val jobs = LinkedHashMap<String, CameraImportJob>()
    val snapshot: List<CameraImportJob> get() = jobs.values.toList()

    fun put(job: CameraImportJob) {
        jobs[job.jobKey] = job
    }

    override suspend fun begin(
        deviceKey: String,
        key: SyncRecordKey,
        mediaKind: CameraMediaKind,
    ): CameraImportJob {
        val jobKey = "job:" + SyncRecordKeys.rowKey(deviceKey, key)
        return jobs.getOrPut(jobKey) {
            CameraImportJob(jobKey, deviceKey, key, mediaKind, CameraImportJobState.PENDING)
        }
    }

    override suspend fun job(jobKey: String): CameraImportJob? = jobs[jobKey]

    override suspend fun jobs(deviceKey: String): List<CameraImportJob> =
        jobs.values.filter { it.deviceKey == deviceKey }

    override suspend fun jobsWithDevicePrefix(prefix: String): List<CameraImportJob> =
        jobs.values.filter { it.deviceKey.startsWith(prefix) }

    override suspend fun updateDescriptor(jobKey: String, descriptor: SyncObjectDescriptor) {
        val job = jobs.getValue(jobKey)
        if (job.state == CameraImportJobState.PENDING) {
            jobs[jobKey] = job.copy(key = job.key.copy(descriptor = descriptor))
        }
    }

    override suspend fun markPartial(jobKey: String, path: String) {
        jobs[jobKey] = jobs.getValue(jobKey).copy(partialPath = path)
    }

    override suspend fun markPublishing(
        jobKey: String,
        photoPath: String,
        partialPath: String,
        bytes: Long,
        digest: String,
    ) {
        jobs[jobKey] = jobs.getValue(jobKey).copy(
            state = CameraImportJobState.PUBLISHING,
            photoPath = photoPath,
            partialPath = partialPath,
            publishBytes = bytes,
            publishDigest = digest,
        )
    }

    override suspend fun markFileReady(jobKey: String, photoPath: String) {
        jobs[jobKey] = jobs.getValue(jobKey).copy(
            state = CameraImportJobState.FILE_READY,
            partialPath = null,
            photoPath = photoPath,
        )
    }

    override suspend fun markCommitted(jobKey: String, photoId: Long) {
        jobs[jobKey] = jobs.getValue(jobKey).copy(
            state = CameraImportJobState.COMMITTED,
            photoId = photoId,
        )
    }

    override suspend fun remove(jobKey: String) {
        jobs.remove(jobKey)
    }
}

/** Records sanitized diagnostic fields so tests can prove no names/paths leak. */
internal class RecordingDiagnosticSink : PtpDiagnosticSink {
    val events = mutableListOf<Pair<String, Map<String, Any?>>>()

    override val sanitizer: cn.devcxl.photosync.ptp.diagnostics.DiagnosticSanitizer =
        PtpDiagnosticSink.NoOp.sanitizer

    override fun nextSessionTag(): String = "test"

    override fun record(
        tag: String,
        event: String,
        fields: Map<String, Any?>,
        error: Throwable?,
    ) {
        events += event to fields
    }
}
