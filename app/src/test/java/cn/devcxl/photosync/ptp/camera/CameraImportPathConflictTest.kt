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
import cn.devcxl.photosync.data.ImportSuccessMarker
import cn.devcxl.photosync.data.RoomTetheredPhotoCommitter
import cn.devcxl.photosync.data.entity.PhotoEditEntity
import cn.devcxl.photosync.data.entity.PhotoEntity
import cn.devcxl.photosync.data.sync.InMemorySyncRecordStore
import cn.devcxl.photosync.data.sync.LegacySyncRecord
import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.data.sync.syncDeviceIdentity

/**
 * A photo row that appears at the reserved path *after* the name was reserved must not turn
 * into a successful import merely because `insert` was ignored on the unique path index.
 *
 * The real Room committer and journal are used: the marker is only called when the row was
 * inserted. A duplicate path leaves the task FILE_READY, keeps the old row and its edit, and
 * neither the importer nor a later recovery writes an identity ledger entry or clears the task.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CameraImportPathConflictTest {

    private val deviceKey = "canon-eos-r5"
    private lateinit var database: AppDatabase
    private lateinit var libraryDir: File
    private lateinit var cacheDir: File
    private lateinit var filesDir: File
    private lateinit var journal: RoomCameraImportJournal
    private lateinit var committer: RoomTetheredPhotoCommitter
    private lateinit var publisher: CameraFilePublisher
    private lateinit var store: InMemorySyncRecordStore
    private lateinit var records: SessionSyncRecords

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        libraryDir = tempDir("conflict-library")
        cacheDir = tempDir("conflict-cache")
        filesDir = tempDir("conflict-files")
        journal = RoomCameraImportJournal(database.cameraImportJobDao(), clock = { 1_000L })
        committer = RoomTetheredPhotoCommitter(database, cacheDir, filesDir)
        publisher = CameraFilePublisher(
            isPathRegistered = { file ->
                database.photoDao().getByPath(file.absolutePath) != null
            },
        )
        store = InMemorySyncRecordStore()
        records = SessionSyncRecords(
            identity = syncDeviceIdentity(deviceKey, "4839201137"),
            legacyRecord = LegacySyncRecord.Present(handles = List(3) { it + 1 }),
            book = SyncRecordBook(store, clock = { 1_000L }),
        )
    }

    @After
    fun tearDown() {
        database.close()
        libraryDir.deleteRecursively()
        cacheDir.deleteRecursively()
        filesDir.deleteRecursively()
    }

    private fun tempDir(prefix: String): File = File.createTempFile(prefix, "").let { probe ->
        probe.delete()
        probe.mkdirs()
        probe
    }

    private fun photo(name: String) = SyncObjectDescriptor(
        storageKey = "store_00010001",
        folder = "/DCIM/100CANON",
        fileName = name,
        sizeBytes = 1_000,
        modifiedAtEpochSeconds = 500,
    )

    private fun key(name: String) = SyncRecordKey(photo(name))

    private fun entry(name: String) = CameraDirectoryEntry(photo(name), CameraMediaKind.JPEG)

    /**
     * Mirrors the app adapter: `Ingested` only (a positive photo id). A duplicate path is a
     * failure for the new stack and must not mark the journal committed.
     */
    private inner class ConflictIngest : CameraPhotoIngest {
        var insertBeforeCommit: (suspend (File) -> Unit)? = null
        var injected = false
        var oldPhotoId: Long? = null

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
            if (!injected) {
                injected = true
                insertBeforeCommit?.invoke(stagedFile)
            }
            val marker = recorder?.let { success ->
                ImportSuccessMarker { photoId -> success.markCommitted(photoId) }
            }
            val id = committer.commitTagged(
                PhotoEntity(path = stagedFile.absolutePath, name = stagedFile.name),
                stagedPreview = null,
                graphJson = null,
                marker = marker,
            )
            return id > 0L
        }
    }

    @Test
    fun shouldKeepTheTaskFileReady_whenARowAppearsAtTheReservedPath() = runBlocking {
        val ingest = ConflictIngest().apply {
            insertBeforeCommit = { file ->
                val oldId = database.photoDao().insert(
                    PhotoEntity(path = file.absolutePath, name = "old-photo.jpg"),
                )
                database.photoEditDao().upsertByPhotoId(
                    PhotoEditEntity(
                        id = 0L,
                        photoId = oldId,
                        schemaVersion = 1,
                        graphJson = "{\"old\":true}",
                        previewCachePath = "/old/preview.jpg",
                        updatedAt = 1L,
                    )
                )
                oldPhotoId = oldId
            }
        }
        val source = ScriptedCameraObjectSource().apply {
            enqueue(
                CameraObjectListing(
                    entries = listOf(entry("IMG_0001.JPG"), entry("IMG_0002.JPG")),
                    complete = true,
                )
            )
        }
        val initial = CameraEnumeration(listOf(photo("IMG_0001.JPG")), complete = true)
        val loop = IncrementalJpegImportLoop(
            source = source,
            records = records,
            ingest = ingest,
            journal = journal,
            publisher = publisher,
            downloadDirectory = { libraryDir },
            pollIntervalMs = 1,
            busyDelay = {},
        )
        loop.seed(initial, records.reconcile(initial))

        val result = loop.pollOnce()

        val path = File(libraryDir, "IMG_0002.JPG").absolutePath
        val oldId = requireNotNull(ingest.oldPhotoId)
        assertTrue(result.imported.isEmpty())
        assertEquals(CameraImportJobState.FILE_READY, journal.jobs(deviceKey).single().state)
        assertEquals(oldId, database.photoDao().getByPath(path)?.id)
        assertEquals("{\"old\":true}", database.photoEditDao().getByPhotoId(oldId)?.graphJson)
        assertTrue(store.ledger(deviceKey)!!.entries.none { it.key == key("IMG_0002.JPG") })
        assertTrue(File(path).exists())

        // Recovery sees the same duplicate row: no ledger entry, no task removal, row and edit
        // untouched; a second recovery is still a no-op for the task.
        val recovered = CameraImportRecoveryRunner(journal, records, ingest, publisher)
            .recover(writable = true)
        assertTrue(recovered.isEmpty())
        assertEquals(CameraImportJobState.FILE_READY, journal.jobs(deviceKey).single().state)
        assertEquals(oldId, database.photoDao().getByPath(path)?.id)
        assertEquals("{\"old\":true}", database.photoEditDao().getByPhotoId(oldId)?.graphJson)
        assertTrue(store.ledger(deviceKey)!!.entries.none { it.key == key("IMG_0002.JPG") })
        assertTrue(File(path).exists())

        CameraImportRecoveryRunner(journal, records, ingest, publisher).recover(writable = true)
        assertEquals(CameraImportJobState.FILE_READY, journal.jobs(deviceKey).single().state)
        assertEquals(1, journal.jobs(deviceKey).size)
    }
}
