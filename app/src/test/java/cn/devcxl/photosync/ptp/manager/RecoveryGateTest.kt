package cn.devcxl.photosync.ptp.manager

import java.io.File

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

import cn.devcxl.photosync.data.sync.InMemorySyncRecordStore
import cn.devcxl.photosync.data.sync.LegacySyncRecord
import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.data.sync.syncDeviceIdentity
import cn.devcxl.photosync.ptp.camera.CameraEnumeration
import cn.devcxl.photosync.ptp.camera.CameraFilePublisher
import cn.devcxl.photosync.ptp.camera.CameraImportJobState
import cn.devcxl.photosync.ptp.camera.CameraMediaKind
import cn.devcxl.photosync.ptp.camera.InMemoryCameraImportJournal
import cn.devcxl.photosync.ptp.camera.RecordingCameraPhotoIngest
import cn.devcxl.photosync.ptp.camera.SessionSyncRecords
import cn.devcxl.photosync.ptp.camera.SyncRecordBook
import cn.devcxl.photosync.ptp.camera.SyncReconcilePlan
import cn.devcxl.photosync.ptp.camera.TRANSIENT_TASK_PREFIX
import cn.devcxl.photosync.ptp.camera.transientTaskKey
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink
import cn.devcxl.photosync.ptp.interfaces.FileDownloadedListener
import cn.devcxl.photosync.ptp.interfaces.FileTransferListener

/**
 * The common recovery pass is a capability gate, not a side effect of having a record.
 *
 * The mixed test drives the real `runPreparedSync` entry: the normal runner must ignore the
 * transient namespace and the transient runner must ignore storage jobs.
 */
class RecoveryGateTest {

    private val deviceKey = "gate-camera"
    private lateinit var directory: File

    @Before
    fun setUp() {
        directory = File.createTempFile("recovery-gate", "").let { probe ->
            probe.delete()
            probe.mkdirs()
            probe
        }
    }

    @After
    fun tearDown() {
        directory.deleteRecursively()
    }

    @Test
    fun shouldSplitMixedStorageAndTransientJobs_withoutCrossingLedgerOrCleanup() = runBlocking {
        val records = records(stable = true)
        val initial = initialEnumeration()
        val plan = records.reconcile(initial)
        val journal = InMemoryCameraImportJournal()
        val storageFile = File(directory, "STORAGE.JPG").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val storageKey = SyncRecordKey(
            SyncObjectDescriptor(
                storageKey = "store_00010001",
                folder = "/DCIM",
                fileName = "STORAGE.JPG",
                sizeBytes = 3,
                modifiedAtEpochSeconds = 1,
            ),
        )
        val storageJob = journal.begin(deviceKey, storageKey, CameraMediaKind.JPEG)
        journal.markPublishing(
            storageJob.jobKey,
            storageFile.absolutePath,
            storageFile.absolutePath,
            3,
            CameraFilePublisher().digest(storageFile)!!,
        )
        journal.markFileReady(storageJob.jobKey, storageFile.absolutePath)

        val partial = File(directory, "TRANSIENT.part").apply { writeBytes(byteArrayOf(9)) }
        val transientJob = journal.begin(
            deviceKey,
            transientTaskKey("$TRANSIENT_TASK_PREFIX task", "TRANSIENT.JPG"),
            CameraMediaKind.JPEG,
        )
        journal.markPartial(transientJob.jobKey, partial.absolutePath)

        val ingest = RecordingCameraPhotoIngest()
        val session = ScriptedCameraSession(UsbPtpDeviceId(1, "gate", 1, 1))
        val environment = environment(
            records = records,
            initial = initial,
            plan = plan,
            journal = journal,
            ingest = ingest,
            importAllowed = true,
        )

        session.runPreparedSync(environment)

        assertEquals(1, ingest.calls.size)
        assertEquals("STORAGE.JPG", ingest.calls.single().descriptor.fileName)
        assertTrue(journal.jobs(deviceKey).any { it.jobKey == transientJob.jobKey })
        assertTrue(partial.exists())
        assertFalse(journal.jobs(deviceKey).any { it.jobKey == storageJob.jobKey })
        // The transient task never appears in the permanent camera ledger.
        assertTrue(
            records.identityStable &&
                (records.pendingEntries().none { it.key.descriptor.strongId == transientJob.key.descriptor.strongId }),
        )
    }

    @Test
    fun shouldSkipBothRecoveries_whenImportIsNotExplicitlyAllowed() = runBlocking {
        val records = records(stable = true)
        val initial = initialEnumeration()
        val plan = records.reconcile(initial)
        val journal = InMemoryCameraImportJournal()
        val ingest = RecordingCameraPhotoIngest()
        val file = File(directory, "STORAGE.JPG").apply { writeBytes(byteArrayOf(1)) }
        seedStorageJob(journal, file)
        val transientFile = seedTransientJob(journal, "TRANSIENT.JPG")

        val session = ScriptedCameraSession(UsbPtpDeviceId(1, "gate", 1, 1))
        session.runPreparedSync(
            environment(records, initial, plan, journal, ingest, importAllowed = false),
        )

        assertTrue(ingest.calls.isEmpty())
        assertEquals(2, journal.jobs(deviceKey).size)
        assertTrue(transientFile.exists())
    }

    @Test
    fun shouldSkipRecovery_forALegacySessionWithoutNewStackImport() = runBlocking {
        val journal = InMemoryCameraImportJournal()
        val ingest = RecordingCameraPhotoIngest()
        val file = File(directory, "STORAGE.JPG").apply { writeBytes(byteArrayOf(1)) }
        seedStorageJob(journal, file)
        val transientFile = seedTransientJob(journal, "TRANSIENT.JPG")

        val session = ScriptedCameraSession(UsbPtpDeviceId(1, "gate", 1, 1))
        session.runPreparedSync(
            CameraSyncEnvironment(
                downloadDirectory = { directory },
                transferListener = FileTransferListener { _, _, _ -> },
                downloadedListener = FileDownloadedListener { _, _, _ -> },
                syncRecords = null,
                initialPlan = null,
                initialEnumeration = null,
                photoIngest = ingest,
                photoJournal = journal,
                photoPublisher = CameraFilePublisher(),
                diagnosticSink = PtpDiagnosticSink.NoOp,
                newStackImportAllowed = false,
            ),
        )

        assertTrue(ingest.calls.isEmpty())
        assertEquals(2, journal.jobs(deviceKey).size)
        assertTrue(transientFile.exists())
    }

    @Test
    fun shouldSkipBothRecoveries_whenTheDeviceIdentityIsNotStable() = runBlocking {
        val records = records(stable = false)
        val initial = initialEnumeration()
        val plan = records.reconcile(initial)
        val journal = InMemoryCameraImportJournal()
        val ingest = RecordingCameraPhotoIngest()
        val file = File(directory, "STORAGE.JPG").apply { writeBytes(byteArrayOf(1)) }
        seedStorageJob(journal, file)
        val transientFile = seedTransientJob(journal, "TRANSIENT.JPG")

        val session = ScriptedCameraSession(UsbPtpDeviceId(1, "gate", 1, 1))
        session.runPreparedSync(
            environment(records, initial, plan, journal, ingest, importAllowed = true),
        )

        assertTrue(ingest.calls.isEmpty())
        assertEquals(2, journal.jobs(deviceKey).size)
        assertTrue(transientFile.exists())
    }

    @Test
    fun shouldSkipBothRecoveries_whenTheLedgerIsUnreadable() = runBlocking {
        val records = records(stable = true)
        val initial = initialEnumeration()
        val journal = InMemoryCameraImportJournal()
        val ingest = RecordingCameraPhotoIngest()
        val file = File(directory, "STORAGE.JPG").apply { writeBytes(byteArrayOf(1)) }
        seedStorageJob(journal, file)
        val transientFile = seedTransientJob(journal, "TRANSIENT.JPG")

        val session = ScriptedCameraSession(UsbPtpDeviceId(1, "gate", 1, 1))
        session.runPreparedSync(
            environment(
                records,
                initial,
                SyncReconcilePlan(ledgerUnreadable = true),
                journal,
                ingest,
                importAllowed = true,
            ),
        )

        assertTrue(ingest.calls.isEmpty())
        assertEquals(2, journal.jobs(deviceKey).size)
        assertTrue(transientFile.exists())
    }

    private suspend fun seedTransientJob(journal: InMemoryCameraImportJournal, name: String): File {
        val file = File(directory, name).apply { writeBytes(byteArrayOf(7, 8, 9)) }
        val task = transientTaskKey("$TRANSIENT_TASK_PREFIX task", name)
        val job = journal.begin(deviceKey, task, CameraMediaKind.JPEG)
        journal.markPublishing(
            job.jobKey,
            file.absolutePath,
            file.absolutePath,
            file.length(),
            CameraFilePublisher().digest(file)!!,
        )
        journal.markFileReady(job.jobKey, file.absolutePath)
        return file
    }

    private suspend fun seedStorageJob(journal: InMemoryCameraImportJournal, file: File) {
        val key = SyncRecordKey(
            SyncObjectDescriptor(
                storageKey = "store_00010001",
                folder = "/DCIM",
                fileName = "STORAGE.JPG",
                sizeBytes = 1,
                modifiedAtEpochSeconds = 1,
            ),
        )
        val job = journal.begin(deviceKey, key, CameraMediaKind.JPEG)
        journal.markPublishing(
            job.jobKey,
            file.absolutePath,
            file.absolutePath,
            file.length(),
            CameraFilePublisher().digest(file)!!,
        )
        journal.markFileReady(job.jobKey, file.absolutePath)
    }

    private fun environment(
        records: SessionSyncRecords,
        initial: CameraEnumeration,
        plan: SyncReconcilePlan,
        journal: InMemoryCameraImportJournal,
        ingest: RecordingCameraPhotoIngest,
        importAllowed: Boolean,
    ) = CameraSyncEnvironment(
        downloadDirectory = { directory },
        transferListener = FileTransferListener { _, _, _ -> },
        downloadedListener = FileDownloadedListener { _, _, _ -> },
        syncRecords = records,
        initialPlan = plan,
        initialEnumeration = initial,
        photoIngest = ingest,
        photoJournal = journal,
        photoPublisher = CameraFilePublisher(),
        diagnosticSink = PtpDiagnosticSink.NoOp,
        newStackImportAllowed = importAllowed,
    )

    private fun records(stable: Boolean) = SessionSyncRecords(
        identity = syncDeviceIdentity(deviceKey, if (stable) "4839201137" else null),
        legacyRecord = LegacySyncRecord.Present(handles = List(1) { it + 1 }),
        book = SyncRecordBook(InMemorySyncRecordStore(), clock = { 1_000L }),
    )

    private fun initialEnumeration() = CameraEnumeration(
        objects = listOf(
            SyncObjectDescriptor(
                storageKey = "store_00010001",
                folder = "/DCIM",
                fileName = "BASELINE.JPG",
                sizeBytes = 1,
                modifiedAtEpochSeconds = 1,
            ),
        ),
        complete = true,
    )
}
