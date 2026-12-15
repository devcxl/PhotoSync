package cn.devcxl.photosync.ptp.camera

import java.io.File
import java.security.MessageDigest

import android.app.Application

import androidx.room.Room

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
import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink

/** Real Room journal + staged files rebuilt after a simulated process restart. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TransientImportRecoveryTest {

    private val deviceKey = "transient-camera"
    private lateinit var database: AppDatabase
    private lateinit var directory: File
    private lateinit var journal: RoomCameraImportJournal

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        journal = RoomCameraImportJournal(database.cameraImportJobDao(), clock = { 1_000L })
        directory = File.createTempFile("transient-recovery", "").let { probe ->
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
    fun shouldRegisterACompleteStagingFileAfterRestart_withoutDownloadingAgain() = runBlocking {
        val staging = File(directory, "staging.JPG").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val job = journal.begin(deviceKey, key("task-complete"), CameraMediaKind.JPEG)
        journal.markPartial(job.jobKey, staging.absolutePath)
        journal.markPublishing(
            job.jobKey,
            staging.absolutePath,
            staging.absolutePath,
            staging.length(),
            digest(staging),
        )
        journal.markFileReady(job.jobKey, staging.absolutePath)
        val ingest = RecordingIngest()

        // New journal object over the same Room DB represents a process restart.
        restartRunner(ingest).recover(deviceKey)

        assertEquals(
            listOf("capture-" + sha256("transient:task-complete") + ".jpg"),
            ingest.calls.map { it.file.name },
        )
        assertTrue(journal.jobs(deviceKey).isEmpty())
        assertTrue(File(directory, "capture-" + sha256("transient:task-complete") + ".jpg").isFile)
        assertFalse(staging.exists())
    }

    @Test
    fun shouldOnlyCleanUpAnAlreadyCommittedTransientJob() = runBlocking {
        val target = File(directory, "capture-existing.JPG").apply { writeBytes(byteArrayOf(1)) }
        val job = journal.begin(deviceKey, key("task-committed"), CameraMediaKind.JPEG)
        journal.markFileReady(job.jobKey, target.absolutePath)
        journal.markCommitted(job.jobKey, photoId = 42L)
        val ingest = RecordingIngest()

        restartRunner(ingest).recover(deviceKey)

        assertTrue(ingest.calls.isEmpty())
        assertTrue(journal.jobs(deviceKey).isEmpty())
        assertTrue(target.exists())
    }

    @Test
    fun shouldLeaveAPendingHalfWrite_andNeverRegisterIt() = runBlocking {
        val partial = File(directory, "half.JPG").apply { writeBytes(byteArrayOf(9)) }
        val job = journal.begin(deviceKey, key("task-cancelled"), CameraMediaKind.JPEG)
        journal.markPartial(job.jobKey, partial.absolutePath)
        val ingest = RecordingIngest()

        restartRunner(ingest).recover(deviceKey)

        assertTrue(ingest.calls.isEmpty())
        assertTrue(journal.jobs(deviceKey).isNotEmpty())
        assertTrue(partial.exists())
    }

    @Test
    fun shouldNotClaimASameNameForeignTarget_andKeepItUntouched() = runBlocking {
        val staging = File(directory, "staging.JPG").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val job = journal.begin(deviceKey, key("task-conflict"), CameraMediaKind.JPEG)
        journal.markPublishing(
            job.jobKey,
            staging.absolutePath,
            staging.absolutePath,
            staging.length(),
            digest(staging),
        )
        journal.markFileReady(job.jobKey, staging.absolutePath)
        val foreign = File(
            directory,
            "capture-" + sha256("transient:task-conflict") + ".jpg",
        ).apply { writeBytes(byteArrayOf(7, 7, 7)) }
        val ingest = RecordingIngest()

        restartRunner(ingest).recover(deviceKey)

        assertTrue(ingest.calls.isEmpty())
        assertEquals(listOf<Byte>(7, 7, 7), foreign.readBytes().toList())
        assertTrue(journal.jobs(deviceKey).isNotEmpty())
    }

    @Test
    fun shouldNotRecoverAnOldGenerationWithoutProof_asACompletedPhoto() = runBlocking {
        val partial = File(directory, "old-generation.JPG").apply { writeBytes(byteArrayOf(5)) }
        val job = journal.begin(deviceKey, key("old-generation"), CameraMediaKind.JPEG)
        journal.markPartial(job.jobKey, partial.absolutePath)
        val ingest = RecordingIngest()

        restartRunner(ingest).recover(deviceKey)

        assertTrue(ingest.calls.isEmpty())
        assertTrue(partial.exists())
        assertTrue(journal.jobs(deviceKey).isNotEmpty())
    }

    private fun restartRunner(ingest: CameraPhotoIngest): TransientImportRecoveryRunner =
        TransientImportRecoveryRunner(
            journal = RoomCameraImportJournal(database.cameraImportJobDao(), clock = { 2_000L }),
            ingest = ingest,
            publisher = CameraFilePublisher(),
            libraryDirectory = { directory },
            diagnosticSink = PtpDiagnosticSink.NoOp,
        )

    private fun key(name: String) = transientTaskKey("transient:$name", "$name.JPG")

    private fun digest(file: File): String =
        MessageDigest.getInstance("SHA-256")
            .digest(file.readBytes())
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private class RecordingIngest : CameraPhotoIngest {
        data class Call(val file: File, val descriptor: SyncObjectDescriptor, val kind: CameraMediaKind)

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
            recorder: CameraSuccessRecorder?,
        ): Boolean {
            calls += Call(stagedFile, descriptor, mediaKind)
            recorder?.markCommitted(calls.size.toLong())
            return true
        }
    }
}
