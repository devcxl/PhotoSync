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
import cn.devcxl.photosync.data.sync.SyncLedger
import cn.devcxl.photosync.data.sync.SyncLedgerEntry
import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncRecordEntryKind
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.data.sync.syncDeviceIdentity

/**
 * Pins the publish intent: a crash, cancellation or database error after the file has been
 * moved must not lose the final path, and no path may ever overwrite or delete a foreign file.
 * Recovery verifies size + digest before registering anything.
 */
class CameraPublishRecoveryTest {

    private val deviceKey = "canon-eos-r5"
    private lateinit var directory: File

    @Before
    fun setUp() {
        directory = File.createTempFile("publish-recovery", "").let { probe ->
            probe.delete()
            probe.mkdirs()
            probe
        }
    }

    @After
    fun tearDown() {
        directory.deleteRecursively()
    }

    private fun photo(name: String = "IMG_0001.JPG", strongId: String? = null) = SyncObjectDescriptor(
        storageKey = "store_00010001",
        strongId = strongId,
        folder = "/DCIM/100CANON",
        fileName = name,
        sizeBytes = 1_000,
        modifiedAtEpochSeconds = 500,
    )

    private fun key(name: String = "IMG_0001.JPG", strongId: String? = null) =
        SyncRecordKey(photo(name, strongId))

    private fun entry(name: String, strongId: String? = null) =
        CameraDirectoryEntry(photo(name, strongId), CameraMediaKind.JPEG)

    private fun listing(vararg entries: CameraDirectoryEntry) = CameraObjectListing(entries.toList(), true)

    private fun enumeration(vararg entries: CameraDirectoryEntry) =
        CameraEnumeration(entries.map { it.descriptor }, complete = true)

    private fun sessionRecords(store: InMemorySyncRecordStore) = SessionSyncRecords(
        identity = syncDeviceIdentity(deviceKey, "4839201137"),
        legacyRecord = LegacySyncRecord.Present(handles = List(3) { it + 1 }),
        book = SyncRecordBook(store, clock = { 1_000L }),
    )

    private fun loop(
        source: CameraObjectSource,
        records: SessionSyncRecords,
        ingest: CameraPhotoIngest,
        journal: CameraImportJournal,
        publisher: CameraFilePublisher = CameraFilePublisher(),
    ) = IncrementalJpegImportLoop(
        source = source,
        records = records,
        ingest = ingest,
        journal = journal,
        publisher = publisher,
        downloadDirectory = { directory },
        pollIntervalMs = 1,
        busyDelay = {},
    )

    @Test
    fun shouldReserveAFreshName_whenTheCameraNameIsAlreadyOnDisk() = runBlocking {
        val foreign = File(directory, "IMG_0001.JPG").apply { writeText("foreign") }
        val publisher = CameraFilePublisher()

        val reserved = publisher.reserve(directory, "IMG_0001.JPG")

        assertEquals("IMG_0001_1.JPG", reserved?.name)
        assertEquals("foreign", foreign.readText())
    }

    @Test
    fun shouldRemoveTheReservedTarget_whenTheCopyFails() {
        val publisher = CameraFilePublisher(
            rename = { _, _ -> false },
            copy = { from, to ->
                to.writeText("half-written")
                false
            },
        )
        val staged = File(directory, "staged.part").apply { writeText("complete") }
        val target = File(directory, "target.JPG").apply { createNewFile() }

        assertFalse(publisher.publish(staged, target))

        assertFalse(target.exists())
        assertTrue(staged.exists())
    }

    @Test
    fun shouldVerifySizeAndDigest_whenMatchingAPublishedFile() {
        val publisher = CameraFilePublisher()
        val file = File(directory, "A.JPG").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val digest = publisher.digest(file)

        assertTrue(publisher.matches(file, 3, digest))
        assertFalse(publisher.matches(file, 4, digest))
        file.writeBytes(byteArrayOf(9, 2, 3))
        assertFalse(publisher.matches(file, 3, digest))
        assertFalse(publisher.matches(file, null, null))
    }

    @Test
    fun shouldRecoverThePublishedFile_whenMarkFileReadyFails() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        val journal = InMemoryCameraImportJournal()
        val hooked = HookedImportJournal(journal).apply { failReady = IllegalStateException("db down") }
        val source = ScriptedCameraObjectSource().apply {
            enqueue(listing(entry("IMG_0001.JPG"), entry("IMG_0002.JPG")))
        }
        val initial = enumeration(entry("IMG_0001.JPG"))
        val loop = loop(source, records, RecordingCameraPhotoIngest(), hooked)
        loop.seed(initial, records.reconcile(initial))

        val failure = runCatching { loop.pollOnce() }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        val job = journal.snapshot.single()
        assertEquals(CameraImportJobState.PUBLISHING, job.state)
        val target = File(job.photoPath!!)
        assertTrue(target.exists())

        val ingest = RecordingCameraPhotoIngest()
        CameraImportRecoveryRunner(journal, records, ingest).recover(writable = true)

        assertEquals(listOf("IMG_0002.JPG"), ingest.calls.map { it.descriptor.fileName })
        assertTrue(store.ledger(deviceKey)!!.entries.any { it.key == key("IMG_0002.JPG") })
        assertTrue(target.exists())
        assertTrue(journal.snapshot.isEmpty())
    }

    @Test
    fun shouldRecoverThePublishedFile_whenCancelledAtMarkFileReady() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        val journal = InMemoryCameraImportJournal()
        val gate = CompletableDeferred<Unit>()
        val hooked = HookedImportJournal(journal).apply { readyGate = gate }
        val source = ScriptedCameraObjectSource().apply {
            enqueue(listing(entry("IMG_0001.JPG"), entry("IMG_0002.JPG")))
        }
        val initial = enumeration(entry("IMG_0001.JPG"))
        val loop = loop(source, records, RecordingCameraPhotoIngest(), hooked)
        loop.seed(initial, records.reconcile(initial))

        val job = async(Dispatchers.Unconfined) { loop.pollOnce() }
        // Suspended inside markFileReady, after the file was moved.
        val published = journal.snapshot.single()
        assertEquals(CameraImportJobState.PUBLISHING, published.state)
        assertTrue(File(published.photoPath!!).exists())
        job.cancel()
        gate.complete(Unit)
        runCatching { job.await() }

        assertEquals(CameraImportJobState.PUBLISHING, journal.snapshot.single().state)
        assertTrue(File(journal.snapshot.single().photoPath!!).exists())

        val ingest = RecordingCameraPhotoIngest()
        CameraImportRecoveryRunner(journal, records, ingest).recover(writable = true)
        assertEquals(listOf("IMG_0002.JPG"), ingest.calls.map { it.descriptor.fileName })
        assertTrue(journal.snapshot.isEmpty())
    }

    @Test
    fun shouldNotLeaveAHalfFile_whenTheCopyFailsDuringAPoll() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        val journal = InMemoryCameraImportJournal()
        val source = ScriptedCameraObjectSource().apply {
            enqueue(listing(entry("IMG_0001.JPG"), entry("IMG_0002.JPG")))
        }
        val flaky = CameraFilePublisher(rename = { _, _ -> false }, copy = { _, _ -> false })
        val initial = enumeration(entry("IMG_0001.JPG"))
        val loop = loop(source, records, RecordingCameraPhotoIngest(), journal, flaky)
        loop.seed(initial, records.reconcile(initial))

        loop.pollOnce()

        assertFalse(File(directory, "IMG_0002.JPG").exists())
        assertTrue(File(directory, ".incremental").listFiles().isNullOrEmpty())
        assertTrue(journal.snapshot.isEmpty())
        assertTrue(store.ledger(deviceKey)!!.entries.none { it.key == key("IMG_0002.JPG") })
    }

    @Test
    fun shouldRepublishWithoutOverwriting_whenTheTargetMismatches() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        records.reconcile(enumeration(entry("IMG_0000.JPG")))
        val journal = InMemoryCameraImportJournal()
        val publisher = CameraFilePublisher()
        val job = journal.begin(deviceKey, key("IMG_0001.JPG"), CameraMediaKind.JPEG)
        val staging = File(directory, ".incremental").apply { mkdirs() }
        val staged = File(staging, "download.part").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val bytes = staged.length()
        val digest = publisher.digest(staged)!!
        val foreign = File(directory, "IMG_0001.JPG").apply { writeText("foreign") }
        journal.markPublishing(job.jobKey, foreign.absolutePath, staged.absolutePath, bytes, digest)

        val ingest = RecordingCameraPhotoIngest()
        CameraImportRecoveryRunner(journal, records, ingest, publisher).recover(writable = true)

        assertEquals("foreign", foreign.readText())
        assertEquals("IMG_0001_1.JPG", ingest.calls.single().file.name)
        assertTrue(File(directory, "IMG_0001_1.JPG").exists())
        assertTrue(store.ledger(deviceKey)!!.entries.any { it.key == key("IMG_0001.JPG") })
        assertTrue(journal.snapshot.isEmpty())
    }

    @Test
    fun shouldRepublishFromTheStagedFile_whenTheTargetWasNeverWritten() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        records.reconcile(enumeration(entry("IMG_0000.JPG")))
        val journal = InMemoryCameraImportJournal()
        val publisher = CameraFilePublisher()
        val job = journal.begin(deviceKey, key("IMG_0001.JPG"), CameraMediaKind.JPEG)
        val staging = File(directory, ".incremental").apply { mkdirs() }
        val staged = File(staging, "download.part").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        val intended = File(directory, "IMG_0001.JPG")
        journal.markPublishing(
            job.jobKey,
            intended.absolutePath,
            staged.absolutePath,
            staged.length(),
            publisher.digest(staged)!!,
        )

        val ingest = RecordingCameraPhotoIngest()
        CameraImportRecoveryRunner(journal, records, ingest, publisher).recover(writable = true)

        assertFalse(staged.exists())
        assertTrue(intended.exists())
        assertEquals("IMG_0001.JPG", ingest.calls.single().file.name)
        assertTrue(journal.snapshot.isEmpty())
    }

    @Test
    fun shouldNotRedownload_whenTheCommittedBackfillFails() = runBlocking {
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
        val committedKey = key("IMG_0002.JPG", strongId = "id-2")
        val job = journal.begin(deviceKey, committedKey, CameraMediaKind.JPEG)
        val file = File(directory, "IMG_0002.JPG").apply { writeBytes(byteArrayOf(1)) }
        journal.markFileReady(job.jobKey, file.absolutePath)
        journal.markCommitted(job.jobKey, photoId = 42L)
        store.writeFailure = IllegalStateException("database unavailable")

        CameraImportRecoveryRunner(journal, records, RecordingCameraPhotoIngest()).recover(writable = true)
        assertEquals(CameraImportJobState.COMMITTED, journal.snapshot.single().state)
        assertTrue(file.exists())

        val source = ScriptedCameraObjectSource().apply {
            enqueue(listing(entry("IMG_0001.JPG", "id-1"), entry("IMG_0002.JPG", "id-2")))
        }
        val initial = enumeration(entry("IMG_0001.JPG", "id-1"))
        val loop = loop(source, records, RecordingCameraPhotoIngest(), journal)
        loop.seed(initial, records.reconcile(initial))
        loop.pollOnce()

        assertTrue(source.downloaded.isEmpty())
        assertTrue(file.exists())
        assertEquals(CameraImportJobState.COMMITTED, journal.snapshot.single().state)
    }

    @Test
    fun shouldSkipAPathOwnedByAPhotoRow_whenReserving() = runBlocking {
        val registered = File(directory, "IMG_0001.JPG").absolutePath
        val publisher = CameraFilePublisher(isPathRegistered = { it.absolutePath == registered })

        val reserved = publisher.reserve(directory, "IMG_0001.JPG")

        assertEquals("IMG_0001_1.JPG", reserved?.name)
        assertFalse(File(directory, "IMG_0001.JPG").exists())
    }

    @Test
    fun shouldFailToReserve_whenThePathCheckThrows() = runBlocking {
        val publisher = CameraFilePublisher(isPathRegistered = { throw IllegalStateException("/secret") })

        assertNull(publisher.reserve(directory, "IMG_0001.JPG"))
        assertTrue(directory.listFiles().isNullOrEmpty())
    }

    @Test
    fun shouldKeepATruncatedFileReadyTask_whenTheDigestDoesNotMatch() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        records.reconcile(enumeration(entry("IMG_0000.JPG")))
        val journal = InMemoryCameraImportJournal()
        val publisher = CameraFilePublisher()
        val job = journal.begin(deviceKey, key("IMG_0001.JPG"), CameraMediaKind.JPEG)
        val file = File(directory, "IMG_0001.JPG").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        journal.markPublishing(
            job.jobKey,
            file.absolutePath,
            file.absolutePath,
            file.length(),
            publisher.digest(file)!!,
        )
        journal.markFileReady(job.jobKey, file.absolutePath)
        file.writeBytes(byteArrayOf(9))
        val ingest = RecordingCameraPhotoIngest()

        CameraImportRecoveryRunner(journal, records, ingest, publisher).recover(writable = true)

        assertTrue(ingest.calls.isEmpty())
        assertEquals(CameraImportJobState.FILE_READY, journal.snapshot.single().state)
        assertTrue(file.exists())
        assertTrue(store.ledger(deviceKey)!!.entries.none { it.key == key("IMG_0001.JPG") })
    }

    @Test
    fun shouldKeepAFileReadyTask_whenTheDigestIsMissing() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        records.reconcile(enumeration(entry("IMG_0000.JPG")))
        val journal = InMemoryCameraImportJournal()
        val job = journal.begin(deviceKey, key("IMG_0001.JPG"), CameraMediaKind.JPEG)
        val file = File(directory, "IMG_0001.JPG").apply { writeBytes(byteArrayOf(1)) }
        journal.markFileReady(job.jobKey, file.absolutePath)
        val ingest = RecordingCameraPhotoIngest()

        CameraImportRecoveryRunner(journal, records, ingest).recover(writable = true)

        assertTrue(ingest.calls.isEmpty())
        assertEquals(CameraImportJobState.FILE_READY, journal.snapshot.single().state)
        assertTrue(file.exists())
    }

    @Test
    fun shouldKeepAPublishingTask_whenTheDigestIsMissing() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        val journal = InMemoryCameraImportJournal()
        val job = journal.begin(deviceKey, key("IMG_0001.JPG"), CameraMediaKind.JPEG)
        val file = File(directory, "IMG_0001.JPG").apply { writeBytes(byteArrayOf(1)) }
        // Simulate an older/foreign row that reached PUBLISHING without a digest.
        journal.put(
            CameraImportJob(
                jobKey = job.jobKey,
                deviceKey = deviceKey,
                key = key("IMG_0001.JPG"),
                mediaKind = CameraMediaKind.JPEG,
                state = CameraImportJobState.PUBLISHING,
                photoPath = file.absolutePath,
            )
        )

        CameraImportRecoveryRunner(journal, records, RecordingCameraPhotoIngest()).recover(writable = true)

        assertEquals(CameraImportJobState.PUBLISHING, journal.snapshot.single().state)
        assertTrue(file.exists())
    }

    @Test
    fun shouldKeepAnUnknownStateJob_andItsFile() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        val journal = InMemoryCameraImportJournal()
        val file = File(directory, "IMG_0001.JPG").apply { writeBytes(byteArrayOf(1)) }
        journal.put(
            CameraImportJob(
                jobKey = "job:unknown",
                deviceKey = deviceKey,
                key = key("IMG_0001.JPG"),
                mediaKind = CameraMediaKind.JPEG,
                state = CameraImportJobState.UNKNOWN,
                photoPath = file.absolutePath,
            )
        )
        val ingest = RecordingCameraPhotoIngest()

        CameraImportRecoveryRunner(journal, records, ingest).recover(writable = true)

        assertEquals(CameraImportJobState.UNKNOWN, journal.snapshot.single().state)
        assertTrue(file.exists())
        assertTrue(ingest.calls.isEmpty())
        assertTrue(store.ledger(deviceKey)?.entries.orEmpty().none { it.key == key("IMG_0001.JPG") })
    }

    @Test
    fun shouldStartAFreshJob_whenAReadyTaskLostItsFile() = runBlocking {
        val store = InMemorySyncRecordStore()
        val records = sessionRecords(store)
        val journal = InMemoryCameraImportJournal()
        val job = journal.begin(deviceKey, key("IMG_0002.JPG"), CameraMediaKind.JPEG)
        journal.markFileReady(job.jobKey, "/missing/IMG_0002.JPG")
        val source = ScriptedCameraObjectSource().apply {
            enqueue(listing(entry("IMG_0001.JPG"), entry("IMG_0002.JPG")))
        }
        val initial = enumeration(entry("IMG_0001.JPG"))
        val loop = loop(source, records, RecordingCameraPhotoIngest(), journal)
        loop.seed(initial, records.reconcile(initial))

        val result = loop.pollOnce()

        assertEquals(listOf(key("IMG_0002.JPG")), result.imported)
        assertTrue(File(directory, "IMG_0002.JPG").exists())
        assertTrue(store.ledger(deviceKey)!!.entries.any { it.key == key("IMG_0002.JPG") })
    }

    @Test
    fun shouldNotDownloadAfterRecovery_whenTheLoopPolls() = runBlocking {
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
        val recoveredKey = key("IMG_0002.JPG", strongId = "id-2")
        val job = journal.begin(deviceKey, recoveredKey, CameraMediaKind.JPEG)
        val file = File(directory, "IMG_0002.JPG").apply { writeBytes(byteArrayOf(1)) }
        journal.markFileReady(job.jobKey, file.absolutePath)
        journal.markCommitted(job.jobKey, photoId = 42L)

        val recovered = CameraImportRecoveryRunner(journal, records, RecordingCameraPhotoIngest())
            .recover(writable = true)
        assertEquals(setOf(recoveredKey), recovered)

        val source = ScriptedCameraObjectSource().apply {
            enqueue(listing(entry("IMG_0001.JPG", "id-1"), entry("IMG_0002.JPG", "id-2")))
        }
        val initial = enumeration(entry("IMG_0001.JPG", "id-1"))
        val loop = loop(source, records, RecordingCameraPhotoIngest(), journal)
        loop.seed(initial, records.reconcile(initial))
        loop.markRecovered(recovered)
        loop.pollOnce()

        assertTrue(source.downloaded.isEmpty())
    }
}

/** Journal wrapper that can fail or suspend at the ready transition, to simulate crashes. */
internal class HookedImportJournal(
    private val delegate: CameraImportJournal,
) : CameraImportJournal by delegate {
    var failReady: Exception? = null
    var readyGate: CompletableDeferred<Unit>? = null

    override suspend fun markFileReady(jobKey: String, photoPath: String) {
        readyGate?.await()
        failReady?.let { throw it }
        delegate.markFileReady(jobKey, photoPath)
    }
}
