package cn.devcxl.photosync.ptp.camera

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

import cn.devcxl.photosync.data.sync.InMemorySyncRecordStore
import cn.devcxl.photosync.data.sync.LegacySyncRecord
import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.data.sync.syncDeviceIdentity
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink
import cn.devcxl.photosync.ptp.manager.PendingPhotoChannel
import cn.devcxl.photosync.ptp.manager.ScriptedCameraSession
import cn.devcxl.photosync.ptp.manager.UsbPtpDeviceId

/**
 * The acceptance build's boundaries: first-connect JPEGs become visible user decisions even
 * without a history ledger, and the channel accepts exactly one JPEG per decision. It never
 * offers RAW/other objects and never applies a batch.
 */
class ManualModeTest {

    private val deviceKey = "manual-camera"

    @Test
    fun shouldAcceptOnlyJpegNames() {
        assertTrue(CameraManualMode.isJpeg("IMG_0001.JPG"))
        assertTrue(CameraManualMode.isJpeg("IMG_0002.jpeg"))
        assertFalse(CameraManualMode.isJpeg("IMG_0003.CR2"))
        assertFalse(CameraManualMode.isJpeg("IMG_0004.png"))
        assertFalse(CameraManualMode.isJpeg(null))
    }

    @Test
    fun shouldQueueFirstConnectJpegsAsManualDecisions_evenWithoutALedger() = runBlocking {
        val records = records(LegacySyncRecord.NoRecord)
        val enumeration = CameraEnumeration(
            objects = listOf(jpeg("IMG_0001.JPG"), jpeg("IMG_0002.JPG"), raw("IMG_0003.CR2")),
            complete = true,
        )

        records.prepare()
        val first = records.reconcile(enumeration)
        assertTrue("first connect normally baselines", first.pending.isEmpty())

        val pending = records.queueVisibleForManualDecision(enumeration)
        assertEquals(
            listOf("IMG_0001.JPG", "IMG_0002.JPG"),
            pending.map { it.key.descriptor.fileName },
        )

        val again = records.queueVisibleForManualDecision(enumeration)
        assertEquals(pending, again)
    }

    @Test
    fun shouldRefuseABatch_andImportOneSelectedJpeg() = runBlocking {
        val records = records()
        val catalogue = CameraEnumeration(
            objects = listOf(jpeg("IMG_0001.JPG"), jpeg("IMG_0002.JPG"), raw("IMG_0003.CR2")),
            complete = true,
        )
        val plan = records.reconcile(catalogue)
        val session = ScriptedCameraSession(UsbPtpDeviceId(1, "manual", 1, 1)).apply {
            importSupported = true
        }
        val channel = PendingPhotoChannel(
            ioDispatcher = Dispatchers.Unconfined,
            isCurrentOwner = { _, _ -> true },
            downloadDirectory = { null },
            diagnosticSink = PtpDiagnosticSink.NoOp,
            manualSingleJpeg = true,
        )

        channel.publish(session, 1, records, catalogue, plan)
        val photos = channel.pendingPhotos.value
        assertEquals(listOf("IMG_0001.JPG", "IMG_0002.JPG"), photos.map { it.name })

        assertFalse(channel.importSelected(photos.map { it.id }.toSet()))
        assertTrue(session.importedKeys.isEmpty())

        val selected = photos.first { it.name == "IMG_0001.JPG" }
        assertTrue(channel.importSelected(setOf(selected.id)))
        assertEquals(listOf(SyncRecordKey(jpeg("IMG_0001.JPG"))), session.importedKeys)
    }

    private fun records(
        legacy: LegacySyncRecord = LegacySyncRecord.Present(handles = List(1) { it + 1 }),
    ): SessionSyncRecords = SessionSyncRecords(
        identity = syncDeviceIdentity(deviceKey, "4839201137"),
        legacyRecord = legacy,
        book = SyncRecordBook(InMemorySyncRecordStore(), clock = { 1_000L }),
    )

    private fun jpeg(name: String) = SyncObjectDescriptor(
        storageKey = "store_00010001",
        folder = "/DCIM",
        fileName = name,
        sizeBytes = 100,
        modifiedAtEpochSeconds = 10,
    )

    private fun raw(name: String) = SyncObjectDescriptor(
        storageKey = "store_00010001",
        folder = "/DCIM",
        fileName = name,
        sizeBytes = 200,
        modifiedAtEpochSeconds = 11,
    )
}
