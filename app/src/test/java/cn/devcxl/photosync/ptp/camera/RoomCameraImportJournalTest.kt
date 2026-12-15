package cn.devcxl.photosync.ptp.camera

import android.app.Application

import androidx.room.Room

import kotlinx.coroutines.runBlocking

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

import cn.devcxl.photosync.data.AppDatabase
import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncRecordKey

/** Pins the durable journal's state machine and per-device isolation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RoomCameraImportJournalTest {

    private lateinit var database: AppDatabase
    private lateinit var journal: RoomCameraImportJournal

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        journal = RoomCameraImportJournal(database.cameraImportJobDao(), clock = { 1_000L })
    }

    @After
    fun tearDown() {
        database.close()
    }

    private fun key(name: String = "IMG_0001.JPG") = SyncRecordKey(
        SyncObjectDescriptor(
            storageKey = "store_00010001",
            folder = "/DCIM/100CANON",
            fileName = name,
            sizeBytes = 1_000,
            modifiedAtEpochSeconds = 500,
        )
    )

    @Test
    fun shouldStartAPendingJob_whenTheDownloadBegins() = runBlocking {
        val job = journal.begin("canon", key(), CameraMediaKind.JPEG)

        assertEquals(CameraImportJobState.PENDING, job.state)
        assertEquals("canon", job.deviceKey)
        assertEquals(key(), job.key)
        assertEquals(CameraMediaKind.JPEG, job.mediaKind)
    }

    @Test
    fun shouldNotResetAJob_whenBeginIsCalledAgain() = runBlocking {
        val job = journal.begin("canon", key(), CameraMediaKind.JPEG)
        journal.markFileReady(job.jobKey, "/cache/IMG_0001.JPG")

        val again = journal.begin("canon", key(), CameraMediaKind.JPEG)

        assertEquals(CameraImportJobState.FILE_READY, again.state)
        assertEquals("/cache/IMG_0001.JPG", again.photoPath)
    }

    @Test
    fun shouldRecordEachTransition_whenTheJobProgresses() = runBlocking {
        val job = journal.begin("canon", key(), CameraMediaKind.JPEG)
        journal.markPartial(job.jobKey, "/cache/.incremental/a.part")
        assertEquals("/cache/.incremental/a.part", journal.job(job.jobKey)?.partialPath)

        journal.markFileReady(job.jobKey, "/cache/IMG_0001.JPG")
        val ready = journal.job(job.jobKey)
        assertEquals(CameraImportJobState.FILE_READY, ready?.state)
        assertEquals("/cache/IMG_0001.JPG", ready?.photoPath)
        assertNull(ready?.partialPath)

        journal.markCommitted(job.jobKey, photoId = 42L)
        val committed = journal.job(job.jobKey)
        assertEquals(CameraImportJobState.COMMITTED, committed?.state)
        assertEquals(42L, committed?.photoId)
    }

    @Test
    fun shouldIsolateDevices_whenJobsAreListed() = runBlocking {
        journal.begin("canon", key("A.JPG"), CameraMediaKind.JPEG)
        journal.begin("nikon", key("B.JPG"), CameraMediaKind.JPEG)

        assertEquals(1, journal.jobs("canon").size)
        assertEquals("A.JPG", journal.jobs("canon").single().key.descriptor.fileName)
        assertEquals(1, journal.jobs("nikon").size)
    }

    @Test
    fun shouldFail_whenAStateUpdateTargetsAMissingRow() = runBlocking {
        assertTrue(runCatching { journal.markFileReady("missing", "/x") }.exceptionOrNull() is IllegalStateException)
        assertTrue(
            runCatching {
                journal.markPublishing("missing", "/x", "/y", 1L, "digest")
            }.exceptionOrNull() is IllegalStateException
        )
        assertTrue(runCatching { journal.markCommitted("missing", 1L) }.exceptionOrNull() is IllegalStateException)
        assertTrue(runCatching { journal.markPartial("missing", "/x") }.exceptionOrNull() is IllegalStateException)
    }

    @Test
    fun shouldPersistFullDescriptorOnPending_andNeverOverwriteAfterDownload() = runBlocking {
        val job = journal.begin("canon", key(), CameraMediaKind.JPEG)
        val full = SyncObjectDescriptor(
            storageKey = "store_00010001",
            strongId = "ptp-handle:7",
            folder = "/DCIM/100CANON",
            fileName = "IMG_0007.CR3",
            sizeBytes = 100,
            modifiedAtEpochSeconds = 500,
            objectFormat = 0xB108,
        )
        journal.updateDescriptor(job.jobKey, full)
        val pending = journal.job(job.jobKey)!!
        assertEquals("IMG_0007.CR3", pending.key.descriptor.fileName)
        assertEquals(0xB108, pending.key.descriptor.objectFormat)

        journal.markFileReady(job.jobKey, "/cache/IMG_0007.CR3")
        val rejection = runCatching {
            journal.updateDescriptor(job.jobKey, full.copy(fileName = "OTHER.JPG"))
        }.exceptionOrNull()
        assertTrue(rejection is IllegalStateException)
        val ready = journal.job(job.jobKey)!!
        assertEquals("IMG_0007.CR3", ready.key.descriptor.fileName)
        assertEquals(0xB108, ready.key.descriptor.objectFormat)
    }

    @Test
    fun shouldRemoveAJobOnlyWhenAsked() = runBlocking {
        val job = journal.begin("canon", key(), CameraMediaKind.JPEG)

        journal.remove(job.jobKey)

        assertNull(journal.job(job.jobKey))
        assertTrue(journal.jobs("canon").isEmpty())
    }
}
