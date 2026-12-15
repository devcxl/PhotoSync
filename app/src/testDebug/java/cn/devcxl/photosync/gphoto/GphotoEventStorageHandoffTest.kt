package cn.devcxl.photosync.gphoto

import java.io.File
import java.security.MessageDigest

import android.app.Application

import androidx.room.Room

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

import cn.devcxl.photosync.data.AppDatabase
import cn.devcxl.photosync.data.sync.LegacySyncRecord
import cn.devcxl.photosync.data.sync.RoomSyncRecordStore
import cn.devcxl.photosync.data.sync.SyncIdentityEvidence
import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.data.sync.syncDeviceIdentity
import cn.devcxl.photosync.ptp.camera.CameraEnumeration
import cn.devcxl.photosync.ptp.camera.CameraFilePublisher
import cn.devcxl.photosync.ptp.camera.CameraImportJournal
import cn.devcxl.photosync.ptp.camera.CameraMediaKind
import cn.devcxl.photosync.ptp.camera.CameraPhotoIngest
import cn.devcxl.photosync.ptp.camera.RoomCameraImportJournal
import cn.devcxl.photosync.ptp.camera.SessionSyncRecords
import cn.devcxl.photosync.ptp.camera.SyncRecordBook
import cn.devcxl.photosync.ptp.camera.TRANSIENT_TASK_PREFIX
import cn.devcxl.photosync.ptp.camera.transientTaskKey
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink
import cn.devcxl.photosync.ptp.interfaces.FileTransferListener

/**
 * Scripted event adapter -> real Room end-to-end for storage candidates.
 *
 * Weak/path-only evidence is dropped and never downloads. A persistent token can be
 * imported only when both switches are on and the session is still current; the download
 * still uses the same journal/publish/ingest path as polling.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class GphotoEventStorageHandoffTest {

    private val deviceKey = "event-camera"
    private lateinit var database: AppDatabase
    private lateinit var directory: File
    private lateinit var journal: CameraImportJournal

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        journal = RoomCameraImportJournal(database.cameraImportJobDao(), clock = { 1_000L })
        directory = File.createTempFile("event-handoff", "").let { probe ->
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
    fun shouldDropWeakStorageEvent_withoutQueueingOrDownloading() = runBlocking {
        val records = records(LegacySyncRecord.Present(handles = List(1) { it + 1 }))
        seedLedger(records)
        val ingest = RecordingIngest()

        val sink = sink(
            records = records,
            ingest = ingest,
            importEnabled = true,
            eventEnabled = true,
        )
        sink.submit(
            candidate(
                name = "IMG_0001.JPG",
                identity = GphotoEventIdentity.Unknown,
            ),
        )

        assertTrue(ingest.calls.isEmpty())
        assertTrue(
            records.pendingEntries().none { it.key.descriptor.fileName == "IMG_0001.JPG" },
        )
    }

    @Test
    fun shouldNotImportStrongStorageEvent_whenImportSwitchIsOff() = runBlocking {
        val records = records(LegacySyncRecord.Present(handles = List(1) { it + 1 }))
        seedLedger(records)
        val ingest = RecordingIngest()

        val sink = sink(
            records = records,
            ingest = ingest,
            importEnabled = false,
            eventEnabled = true,
        )
        sink.submit(
            candidate(
                name = "IMG_0001.JPG",
                identity = GphotoEventIdentity.Persistent("storage:1:0x10"),
            ),
        )

        assertTrue(ingest.calls.isEmpty())
        assertTrue(
            records.pendingEntries().none { it.key.descriptor.fileName == "IMG_0001.JPG" },
        )
    }

    @Test
    fun shouldImportStrongStorageEvent_throughJournalAndRealRoom_whenBothSwitchesAreOn() = runBlocking {
        val records = records(LegacySyncRecord.Present(handles = List(1) { it + 1 }))
        seedLedger(records)
        val ingest = RecordingIngest()

        val token = "storage:1:0x10"
        val sink = sink(
            records = records,
            ingest = ingest,
            importEnabled = true,
            eventEnabled = true,
        )
        sink.submit(
            candidate(
                name = "IMG_0001.JPG",
                identity = GphotoEventIdentity.Persistent(token),
            ),
        )

        assertEquals(listOf("IMG_0001.JPG"), ingest.calls.map { it.file.name })
        assertEquals(SyncIdentityEvidence.STRONG, ingest.calls.single().descriptor.evidence)
        assertTrue(File(directory, "IMG_0001.JPG").isFile)
        assertTrue(journal.jobs(deviceKey).isEmpty())
        assertTrue(database.cameraImportJobDao().byDevice(deviceKey).isEmpty())
        assertTrue(
            records.pendingEntries().none { it.key.descriptor.fileName == "IMG_0001.JPG" },
        )

        // A fresh object graph over the same Room DB sees the strong record as already known.
        val restarted = records(LegacySyncRecord.Present(handles = List(1) { it + 1 }))
        val known = restarted.reconcile(
            CameraEnumeration(
                objects = listOf(
                    SyncObjectDescriptor(
                        strongId = token,
                        folder = "/store_00010001/DCIM",
                        fileName = "IMG_0001.JPG",
                    ),
                ),
                complete = true,
            ),
        )
        assertTrue(known.alreadyKnown.any { it.descriptor.strongId == token })
    }

    @Test
    fun shouldRejectACrossProcessSameNameTransientConflict_andKeepBothFiles() = runBlocking {
        val token = "sony:capture:1"
        val taskId = TRANSIENT_TASK_PREFIX + MessageDigest.getInstance("SHA-256")
            .digest(token.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        val targetName = "capture-" + MessageDigest.getInstance("SHA-256")
            .digest(taskId.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) } + ".jpg"
        val target = File(directory, targetName).apply { writeBytes(byteArrayOf(9, 9, 9)) }
        val staging = File(directory, "staging.part").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val job = journal.begin(
            deviceKey,
            transientTaskKey(taskId, "capture.JPG"),
            CameraMediaKind.JPEG,
        )
        journal.markPublishing(
            job.jobKey,
            staging.absolutePath,
            staging.absolutePath,
            staging.length(),
            MessageDigest.getInstance("SHA-256")
                .digest(staging.readBytes())
                .joinToString("") { "%02x".format(it.toInt() and 0xFF) },
        )
        journal.markFileReady(job.jobKey, staging.absolutePath)
        val ingest = RecordingIngest()
        val importer = IdempotentTransientIngest(
            ingest = ingest,
            journal = journal,
            deviceKey = deviceKey,
            libraryDirectory = { directory },
            diagnosticSink = PtpDiagnosticSink.NoOp,
        )

        val imported = importer.ingest(
            staging,
            GphotoTransientItem(
                generation = 1,
                sequence = 1,
                event = GphotoCameraEvent(
                    type = GphotoEventType.FILE_ADDED,
                    objectScope = GphotoObjectScope.TRANSIENT,
                    folderBytes = "/".toByteArray(),
                    nameBytes = "capture.JPG".toByteArray(),
                    detailBytes = null,
                ),
                identityToken = token,
            ),
        )

        assertFalse(imported)
        assertTrue(target.exists())
        assertTrue(staging.exists())
        assertTrue(ingest.calls.isEmpty())
    }

    @Test
    fun shouldNotImportStrongStorageEvent_whenSessionGenerationIsStale() = runBlocking {
        val records = records(LegacySyncRecord.Present(handles = List(1) { it + 1 }))
        seedLedger(records)
        val ingest = RecordingIngest()

        val sink = sink(
            records = records,
            ingest = ingest,
            importEnabled = true,
            eventEnabled = true,
            sessionActive = { false },
        )
        sink.submit(
            candidate(
                name = "IMG_0001.JPG",
                identity = GphotoEventIdentity.Persistent("storage:1:0x10"),
            ),
        )

        assertTrue(ingest.calls.isEmpty())
        assertTrue(
            records.pendingEntries().none { it.key.descriptor.fileName == "IMG_0001.JPG" },
        )
    }

    private fun records(legacy: LegacySyncRecord): SessionSyncRecords = SessionSyncRecords(
        identity = syncDeviceIdentity(deviceKey, "4839201137"),
        legacyRecord = legacy,
        book = SyncRecordBook(RoomSyncRecordStore(database.syncRecordDao()), clock = { 1_000L }),
    )

    private suspend fun seedLedger(records: SessionSyncRecords) {
        records.reconcile(
            CameraEnumeration(
                objects = listOf(
                    SyncObjectDescriptor(
                        storageKey = "store_00010001",
                        folder = "/store_00010001/DCIM",
                        fileName = "BASELINE.JPG",
                        sizeBytes = 1,
                        modifiedAtEpochSeconds = 1,
                    ),
                ),
                complete = true,
            ),
        )
    }

    private fun sink(
        records: SessionSyncRecords,
        ingest: CameraPhotoIngest,
        importEnabled: Boolean,
        eventEnabled: Boolean,
        sessionActive: (Long) -> Boolean = { true },
    ): EventStorageCandidateSink {
        val files = ScriptedFiles()
        return EventStorageCandidateSink(
            sessionActive = sessionActive,
            records = records,
            ingest = ingest,
            journal = journal,
            publisher = CameraFilePublisher(),
            runner = GphotoDownloadRunner(
                files = files,
                ioDispatcher = Dispatchers.Unconfined,
                transferListener = FileTransferListener { _, _, _ -> },
            ),
            downloadDirectory = { directory },
            importEnabled = importEnabled,
            eventEnabled = eventEnabled,
            recoveredKeys = emptySet(),
            diagnosticSink = PtpDiagnosticSink.NoOp,
        )
    }

    private fun candidate(
        name: String,
        identity: GphotoEventIdentity,
        generation: Long = 1,
    ) = GphotoStorageCandidate(
        generation = generation,
        sequence = 1,
        event = GphotoCameraEvent(
            type = GphotoEventType.FILE_ADDED,
            objectScope = GphotoObjectScope.STORAGE,
            folderBytes = "/store_00010001/DCIM".toByteArray(),
            nameBytes = name.toByteArray(),
            detailBytes = null,
        ),
        identity = identity,
    )

    private class ScriptedFiles : GphotoFileAccess {
        override fun enumerate(refresh: Boolean): GphotoEnumeration = error("must not enumerate")

        override fun download(
            request: GphotoDownloadRequest,
            listener: GphotoTransferListener?,
        ): GphotoDownloadResult {
            request.stagingFile.writeBytes(byteArrayOf(1, 2, 3))
            return GphotoDownloadResult.Success(3, 3)
        }

        override fun cancelDownload() = Unit
    }

    private class RecordingIngest : CameraPhotoIngest {
        data class Call(
            val file: File,
            val descriptor: SyncObjectDescriptor,
            val kind: CameraMediaKind,
        )

        val calls = mutableListOf<Call>()

        override suspend fun ingest(
            stagedFile: File,
            descriptor: SyncObjectDescriptor,
            mediaKind: CameraMediaKind,
        ): Boolean {
            calls += Call(stagedFile, descriptor, mediaKind)
            return true
        }

        override suspend fun ingestTagged(
            stagedFile: File,
            descriptor: SyncObjectDescriptor,
            mediaKind: CameraMediaKind,
            recorder: cn.devcxl.photosync.ptp.camera.CameraSuccessRecorder?,
        ): Boolean {
            calls += Call(stagedFile, descriptor, mediaKind)
            recorder?.markCommitted(calls.size.toLong())
            return true
        }
    }
}
