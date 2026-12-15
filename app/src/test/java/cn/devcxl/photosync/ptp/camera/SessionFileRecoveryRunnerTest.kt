package cn.devcxl.photosync.ptp.camera

import java.io.File

import kotlinx.coroutines.runBlocking

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.data.sync.withPtpHandle

/**
 * The session-only recovery finishes a complete local file from an earlier unstable-device
 * session. It proves the bytes with the journaled size + digest, never selects by device key
 * or handle, and never touches a camera ledger.
 */
class SessionFileRecoveryRunnerTest {

    private lateinit var directory: File
    private lateinit var journal: InMemoryCameraImportJournal
    private lateinit var ingest: RecordingCameraPhotoIngest
    private lateinit var publisher: CameraFilePublisher

    @Before
    fun setUp() {
        directory = File.createTempFile("session-recovery", "").let { probe ->
            probe.delete()
            probe.mkdirs()
            probe
        }
        journal = InMemoryCameraImportJournal()
        ingest = RecordingCameraPhotoIngest()
        publisher = CameraFilePublisher()
    }

    @After
    fun tearDown() {
        directory.deleteRecursively()
    }

    private fun key(handle: Int) = SyncRecordKey(
        SyncObjectDescriptor(
            storageKey = "store_00010001",
            fileName = "IMG_$handle.JPG",
            sizeBytes = 3,
            modifiedAtEpochSeconds = 1,
        ).withPtpHandle(handle),
    )

    private suspend fun readyJob(deviceKey: String, handle: Int): CameraImportJob {
        val job = journal.begin(deviceKey, key(handle), CameraMediaKind.JPEG)
        val file = File(directory, "IMG_$handle.JPG").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        journal.markPublishing(
            job.jobKey,
            file.absolutePath,
            file.absolutePath,
            file.length(),
            publisher.digest(file)!!,
        )
        journal.markFileReady(job.jobKey, file.absolutePath)
        return journal.job(job.jobKey)!!
    }

    @Test
    fun shouldFinishACompleteSessionFile_andRemoveOnlyThatJournalRow() = runBlocking {
        val job = readyJob("session-only:old", 1)

        val recovered = SessionFileRecoveryRunner(journal, ingest, publisher).recover()

        assertEquals(1, recovered)
        assertEquals(listOf("IMG_1.JPG"), ingest.calls.map { it.descriptor.fileName })
        assertTrue(journal.snapshot.isEmpty())
        assertTrue(File(job.photoPath!!).isFile)
    }

    @Test
    fun shouldKeepTheTaskAndFile_whenTheDigestNoLongerMatches() = runBlocking {
        val job = readyJob("session-only:old", 1)
        File(job.photoPath!!).writeBytes(byteArrayOf(9))

        val recovered = SessionFileRecoveryRunner(journal, ingest, publisher).recover()

        assertEquals(0, recovered)
        assertTrue(ingest.calls.isEmpty())
        assertEquals(CameraImportJobState.FILE_READY, journal.snapshot.single().state)
        assertTrue(File(job.photoPath!!).isFile)
    }

    @Test
    fun shouldRemoveACommittedRow_withoutIngestingAgain() = runBlocking {
        val job = readyJob("session-only:old", 1)
        journal.markCommitted(job.jobKey, photoId = 42L)

        val recovered = SessionFileRecoveryRunner(journal, ingest, publisher).recover()

        assertEquals(1, recovered)
        assertTrue(ingest.calls.isEmpty())
        assertTrue(journal.snapshot.isEmpty())
    }

    @Test
    fun shouldNotTouchJobsOutsideTheSessionOnlyNamespace() = runBlocking {
        val stable = readyJob("canon-eos-r5", 1)

        val recovered = SessionFileRecoveryRunner(journal, ingest, publisher).recover()

        assertEquals(0, recovered)
        assertTrue(ingest.calls.isEmpty())
        assertEquals(stable.jobKey, journal.snapshot.single().jobKey)
    }

    @Test
    fun shouldLeaveTransientTasksToTheirOwnRecovery() = runBlocking {
        val key = transientTaskKey("transient:task-1", "IMG_0001.JPG")
        val job = journal.begin("session-only:old", key, CameraMediaKind.JPEG)
        val file = File(directory, "IMG_0001.JPG").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        journal.markPublishing(
            job.jobKey,
            file.absolutePath,
            file.absolutePath,
            file.length(),
            publisher.digest(file)!!,
        )
        journal.markFileReady(job.jobKey, file.absolutePath)

        val recovered = SessionFileRecoveryRunner(journal, ingest, publisher).recover()

        assertEquals(0, recovered)
        assertTrue(ingest.calls.isEmpty())
        assertEquals(job.jobKey, journal.snapshot.single().jobKey)
    }

    @Test
    fun shouldKeepAPendingOrUnverifiedSessionRow() = runBlocking {
        val pending = journal.begin("session-only:pending", key(2), CameraMediaKind.JPEG)

        val recovered = SessionFileRecoveryRunner(journal, ingest, publisher).recover()

        assertEquals(0, recovered)
        assertTrue(ingest.calls.isEmpty())
        assertEquals(pending.jobKey, journal.snapshot.single().jobKey)
    }
}
