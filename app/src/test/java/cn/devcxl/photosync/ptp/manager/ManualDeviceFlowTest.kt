package cn.devcxl.photosync.ptp.manager

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

import cn.devcxl.photosync.data.sync.InMemorySyncRecordStore
import cn.devcxl.photosync.data.sync.LegacySyncRecord
import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.ptp.camera.CameraEnumeration
import cn.devcxl.photosync.ptp.camera.SyncRecordBook
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink

/**
 * The standalone acceptance flow through the real controller: a first connect with no legacy
 * ledger still publishes its JPEGs as pending, and the user can import exactly one of them.
 */
class ManualDeviceFlowTest {

    private val camera = testCameraId()
    private val deviceKey = "manual-first-connect"
    private val store = InMemorySyncRecordStore()

    @Test
    fun shouldPublishFirstConnectJpegs_andImportExactlyOne() = runBlocking {
        val provider = PendingRecordsProvider(
            book = SyncRecordBook(store, clock = { 1_000L }),
            deviceKey = deviceKey,
            serial = "4839201137",
            legacy = LegacySyncRecord.NoRecord,
        )
        val gateway = ScriptedUsbCameraGateway()
        val controller = UsbPtpConnectionController(
            gateway,
            Dispatchers.Unconfined,
            PtpDiagnosticSink.NoOp,
            deviceSyncRecords = provider,
            manualMode = true,
        )
        gateway.attach(camera)
        gateway.grant(camera)
        gateway.configureSession = { session ->
            session.catalogue = CameraEnumeration(
                objects = listOf(jpeg("IMG_0001.JPG"), jpeg("IMG_0002.JPG"), raw("IMG_0003.CR2")),
                complete = true,
            )
            session.importSupported = true
            session.syncBody = { }
        }

        controller.connectToAvailableCamera()

        val photos = controller.pendingPhotos.value
        assertEquals(listOf("IMG_0001.JPG", "IMG_0002.JPG"), photos.map { it.name })

        assertTrue(controller.importPendingPhotos(photos.map { it.id }.toSet()).not())
        assertTrue(gateway.lastSession.importedKeys.isEmpty())

        val selected = photos.first { it.name == "IMG_0001.JPG" }
        assertTrue(controller.importPendingPhotos(setOf(selected.id)))
        assertEquals(
            listOf(SyncRecordKey(jpeg("IMG_0001.JPG"))),
            gateway.lastSession.importedKeys,
        )
        assertEquals(listOf("IMG_0002.JPG"), controller.pendingPhotos.value.map { it.name })
    }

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
