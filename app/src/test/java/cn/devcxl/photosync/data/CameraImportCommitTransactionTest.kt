package cn.devcxl.photosync.data

import java.io.File

import android.app.Application

import androidx.room.Room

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

import cn.devcxl.photosync.data.entity.CameraImportJobEntity
import cn.devcxl.photosync.data.entity.PhotoEntity
import cn.devcxl.photosync.ptp.camera.CameraImportJobState
import cn.devcxl.photosync.ptp.camera.CameraMediaKind
import cn.devcxl.photosync.ptp.camera.RoomCameraImportJournal
import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncRecordKey

/**
 * Pins the "photo row and success marker commit together" guarantee.
 *
 * The marker is called inside the same Room transaction as the photo insert; a marker failure
 * must roll the photo row back, and a re-registration of an existing path must mark the
 * existing row instead of inserting a duplicate.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CameraImportCommitTransactionTest {

    private lateinit var database: AppDatabase
    private lateinit var committer: RoomTetheredPhotoCommitter
    private lateinit var journal: RoomCameraImportJournal
    private lateinit var cacheDir: File
    private lateinit var filesDir: File

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        cacheDir = File.createTempFile("commit-cache", "").let { probe ->
            probe.delete()
            probe.mkdirs()
            probe
        }
        filesDir = File.createTempFile("commit-files", "").let { probe ->
            probe.delete()
            probe.mkdirs()
            probe
        }
        committer = RoomTetheredPhotoCommitter(database, cacheDir, filesDir)
        journal = RoomCameraImportJournal(database.cameraImportJobDao(), clock = { 1_000L })
    }

    @After
    fun tearDown() {
        database.close()
        cacheDir.deleteRecursively()
        filesDir.deleteRecursively()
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
    fun shouldCommitThePhotoAndMarkerTogether_whenTheIngestSucceeds() = runBlocking {
        val job = journal.begin("canon", key(), CameraMediaKind.JPEG)
        val path = File(cacheDir, "IMG_0001.JPG").absolutePath

        val photoId = committer.commitTagged(
            PhotoEntity(path = path, name = "IMG_0001.JPG"),
            stagedPreview = null,
            graphJson = null,
            marker = ImportSuccessMarker { id -> journal.markCommitted(job.jobKey, id) },
        )

        assertTrue(photoId > 0L)
        assertNotNull(database.photoDao().getByPath(path))
        val stored = journal.job(job.jobKey)
        assertEquals(CameraImportJobState.COMMITTED, stored?.state)
        assertEquals(photoId, stored?.photoId)
    }

    @Test
    fun shouldRollBackThePhoto_whenTheMarkerFails() = runBlocking {
        val job = journal.begin("canon", key(), CameraMediaKind.JPEG)
        val path = File(cacheDir, "IMG_0001.JPG").absolutePath

        val failure = runCatching {
            committer.commitTagged(
                PhotoEntity(path = path, name = "IMG_0001.JPG"),
                stagedPreview = null,
                graphJson = null,
                marker = ImportSuccessMarker { throw IllegalStateException("journal unavailable") },
            )
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertNull(database.photoDao().getByPath(path))
        assertEquals(CameraImportJobState.PENDING, journal.job(job.jobKey)?.state)
    }

    @Test
    fun shouldNotMarkAnything_whenThePathWasAlreadyRegistered() = runBlocking {
        val path = File(cacheDir, "IMG_0001.JPG").absolutePath
        val existingId = database.photoDao().insert(
            PhotoEntity(path = path, name = "IMG_0001.JPG")
        )
        assertTrue(existingId > 0L)
        val job = journal.begin("canon", key(), CameraMediaKind.JPEG)
        var markedId: Long? = null

        val result = committer.commitTagged(
            PhotoEntity(path = path, name = "IMG_0001.JPG"),
            stagedPreview = null,
            graphJson = null,
            marker = ImportSuccessMarker { id ->
                markedId = id
                journal.markCommitted(job.jobKey, id)
            },
        )

        // A duplicate path is not this import: no marker, no COMMITTED task, old row untouched.
        assertTrue(result <= 0L)
        assertNull(markedId)
        assertEquals(CameraImportJobState.PENDING, journal.job(job.jobKey)?.state)
        assertEquals(existingId, database.photoDao().getByPath(path)?.id)
    }

    @Test
    fun shouldRollBackThePhotoAndMarker_whenTheTransactionFailsAfterWritingTheMarker() = runBlocking {
        val job = journal.begin("canon", key(), CameraMediaKind.JPEG)
        val path = File(cacheDir, "IMG_0001.JPG").absolutePath

        val failure = runCatching {
            committer.commitTagged(
                PhotoEntity(path = path, name = "IMG_0001.JPG"),
                stagedPreview = null,
                graphJson = null,
                marker = ImportSuccessMarker { id ->
                    journal.markCommitted(job.jobKey, id)
                    throw IllegalStateException("after the marker")
                },
            )
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertNull(database.photoDao().getByPath(path))
        assertEquals(CameraImportJobState.PENDING, journal.job(job.jobKey)?.state)
    }

    @Test
    fun shouldKeepTheJobCommittedStateString_whenReadDirectly() = runBlocking {
        val job = journal.begin("canon", key(), CameraMediaKind.JPEG)
        journal.markFileReady(job.jobKey, "/cache/IMG_0001.JPG")
        journal.markCommitted(job.jobKey, 7L)

        val entity = database.cameraImportJobDao().byKey(job.jobKey)
        assertEquals(CameraImportJobEntity.STATE_COMMITTED, entity?.state)
        assertEquals(7L, entity?.photoId)
    }
}
