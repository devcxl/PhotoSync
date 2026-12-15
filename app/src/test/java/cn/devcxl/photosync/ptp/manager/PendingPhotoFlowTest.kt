package cn.devcxl.photosync.ptp.manager

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

import cn.devcxl.photosync.data.entity.SyncDevice
import cn.devcxl.photosync.data.sync.InMemorySyncRecordStore
import cn.devcxl.photosync.data.sync.LegacySyncRecord
import cn.devcxl.photosync.data.sync.SyncLedger
import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncPendingEntry
import cn.devcxl.photosync.data.sync.SyncPendingReason
import cn.devcxl.photosync.data.sync.SyncRecordEntryKind
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.data.sync.SyncRecordsUnreadableReason
import cn.devcxl.photosync.data.sync.classifyLegacySyncRecord
import cn.devcxl.photosync.data.sync.syncDeviceIdentity
import cn.devcxl.photosync.ptp.camera.CameraEnumeration
import cn.devcxl.photosync.ptp.camera.SessionSyncRecords
import cn.devcxl.photosync.ptp.camera.SyncRecordBook
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink

/**
 * Pins the non-UI channel of the batch-confirmation flow through the real controller and a
 * scripted session.
 *
 * The controller publishes the persisted queue as [PendingPhoto]s after the first-connect
 * reconciliation; the UI only ever sees opaque session-snapshot ids. Import and mark-handled
 * act on exactly the selected instances, succeed only when the session and the records say
 * so, keep failures queued, and never touch a camera original.
 */
class PendingPhotoFlowTest {

    private val camera = testCameraId()
    private val deviceKey = "canon-eos-r5"
    private val folder = "/store_00010001/DCIM/100CANON"
    private lateinit var store: InMemorySyncRecordStore

    @Before
    fun setUp() {
        store = InMemorySyncRecordStore()
    }

    private fun photo(name: String, size: Long = 1_000, modifiedAt: Long = 500) = SyncObjectDescriptor(
        storageKey = "store_00010001",
        folder = folder,
        fileName = name,
        sizeBytes = size,
        modifiedAtEpochSeconds = modifiedAt,
    )

    private fun key(name: String, size: Long = 1_000, modifiedAt: Long = 500) =
        SyncRecordKey(photo(name, size, modifiedAt))

    private fun legacyRecord(syncAt: Long? = 100, idList: String? = "1,2,3") = SyncDevice(
        deviceUUID = deviceKey,
        deviceName = "EOS R5",
        syncIdList = idList,
        syncAt = syncAt,
        updatedAt = 50,
        createdAt = 40,
    )

    private fun provider(
        legacy: SyncDevice? = legacyRecord(),
        serial: String? = "4839201137",
    ) = PendingRecordsProvider(
        book = SyncRecordBook(store, clock = { 1_000L }),
        deviceKey = deviceKey,
        serial = serial,
        legacy = classifyLegacySyncRecord(legacy),
    )

    private inner class Harness(
        legacy: SyncDevice? = legacyRecord(),
        private val catalogue: CameraEnumeration? = CameraEnumeration(
            objects = listOf(photo("IMG_0001.JPG"), photo("IMG_0002.JPG")),
            complete = true,
        ),
        importSupported: Boolean = true,
        serial: String? = "4839201137",
    ) {
        val records = provider(legacy, serial)
        val gateway = ScriptedUsbCameraGateway()
        val controller = UsbPtpConnectionController(
            gateway,
            Dispatchers.Unconfined,
            PtpDiagnosticSink.NoOp,
            deviceSyncRecords = records,
        )

        init {
            gateway.attach(camera)
            gateway.grant(camera)
            gateway.configureSession = { session ->
                session.catalogue = catalogue
                session.importSupported = importSupported
                session.syncBody = { }
            }
        }

        fun connect() {
            controller.connectToAvailableCamera()
        }

        fun session(): ScriptedCameraSession = gateway.lastSession
    }

    private fun pendingOf(harness: Harness) = harness.controller.pendingPhotos.value

    private fun ledger() = store.ledger(deviceKey)

    @Test
    fun shouldPublishThePendingQueue_whenFirstConnectFindsLegacyRecords() = runBlocking {
        val harness = Harness()

        harness.connect()

        val photos = pendingOf(harness)
        assertEquals(listOf("IMG_0001.JPG", "IMG_0002.JPG"), photos.map { it.name })
        assertTrue(photos.all { it.folder == folder })
        assertTrue(photos.all { it.sizeBytes == 1_000L })
        assertEquals(2, photos.map { it.id }.toSet().size)
        // Ids are opaque session-snapshot handles, never file names.
        assertTrue(photos.none { it.id.contains("IMG_0001") })
        assertEquals(UsbPtpConnectionState.Connected(camera), harness.controller.connectionState.value)
    }

    @Test
    fun shouldPublishNothing_whenTheQueueIsEmpty() = runBlocking {
        val harness = Harness(legacy = legacyRecord(syncAt = null, idList = ""))

        harness.connect()

        assertTrue(pendingOf(harness).isEmpty())
        assertEquals(2, ledger()!!.entries.size)
    }

    @Test
    fun shouldImportOnlyTheSelectedInstance_whenOneOfTwoIsChosen() = runBlocking {
        val harness = Harness()
        harness.connect()
        val selected = pendingOf(harness).first { it.name == "IMG_0001.JPG" }

        val result = harness.controller.importPendingPhotos(setOf(selected.id))

        assertTrue(result)
        assertEquals(listOf(key("IMG_0001.JPG")), harness.session().importedKeys)
        assertEquals(listOf("IMG_0002.JPG"), pendingOf(harness).map { it.name })
        assertEquals(listOf(key("IMG_0001.JPG")), ledger()!!.entries.map { it.key })
        assertEquals(SyncRecordEntryKind.IMPORTED, ledger()!!.entries.single().kind)
        assertEquals(1, ledger()!!.pending.size)
    }

    @Test
    fun shouldKeepTheQueue_whenTheSessionCannotImport() = runBlocking {
        val harness = Harness(importSupported = false)
        harness.connect()
        val selected = pendingOf(harness).first()

        val result = harness.controller.importPendingPhotos(setOf(selected.id))

        assertFalse(result)
        assertTrue(harness.session().importedKeys.isEmpty())
        assertEquals(2, pendingOf(harness).size)
        assertEquals(2, ledger()!!.pending.size)
    }

    @Test
    fun shouldKeepFailedItemsQueued_whenTheImportFails() = runBlocking {
        val harness = Harness()
        harness.connect()
        harness.session().importResult = false
        val selected = pendingOf(harness).first()

        val result = harness.controller.importPendingPhotos(setOf(selected.id))

        assertFalse(result)
        assertEquals(1, harness.session().importedKeys.size)
        assertEquals(2, pendingOf(harness).size)
        assertEquals(2, ledger()!!.pending.size)
        assertTrue(ledger()!!.entries.isEmpty())
    }

    @Test
    fun shouldRemoveOnlySucceededItems_whenABatchPartiallyFails() = runBlocking {
        val harness = Harness()
        harness.connect()
        harness.session().importResults = { key -> key.descriptor.fileName == "IMG_0001.JPG" }
        val ids = pendingOf(harness).map { it.id }.toSet()

        val result = harness.controller.importPendingPhotos(ids)

        assertFalse(result)
        assertEquals(2, harness.session().importedKeys.size)
        assertEquals(listOf("IMG_0002.JPG"), pendingOf(harness).map { it.name })
        assertEquals(listOf("IMG_0002.JPG"), ledger()!!.pending.map { it.key.descriptor.fileName })
    }

    @Test
    fun shouldMarkOnlySelectedHandled_whenOneOfTwoIsChosen() = runBlocking {
        val harness = Harness()
        harness.connect()
        val selected = pendingOf(harness).first { it.name == "IMG_0001.JPG" }

        val result = harness.controller.markPendingPhotosHandled(setOf(selected.id))

        assertTrue(result)
        assertTrue(harness.session().importedKeys.isEmpty())
        assertEquals(listOf("IMG_0002.JPG"), pendingOf(harness).map { it.name })
        assertEquals(SyncRecordEntryKind.MARKED_HANDLED, ledger()!!.entries.single().kind)
        assertEquals(listOf(key("IMG_0001.JPG")), ledger()!!.entries.map { it.key })
    }

    @Test
    fun shouldReturnFalse_whenTheRequestNamesNoQueuedInstance() = runBlocking {
        val harness = Harness()
        harness.connect()

        assertFalse(harness.controller.importPendingPhotos(setOf("not-a-queued-id")))
        assertFalse(harness.controller.markPendingPhotosHandled(setOf("not-a-queued-id")))
        assertTrue(harness.session().importedKeys.isEmpty())
        assertEquals(2, pendingOf(harness).size)
    }

    @Test
    fun shouldKeepTheQueue_whenTheUserLeavesWithoutDeciding() = runBlocking {
        val harness = Harness()
        harness.connect()
        val before = pendingOf(harness).map { it.id }

        harness.controller.disconnect()
        assertTrue(pendingOf(harness).isEmpty())

        harness.connect()

        val after = pendingOf(harness)
        assertEquals(listOf("IMG_0001.JPG", "IMG_0002.JPG"), after.map { it.name })
        assertNotEquals(before.toSet(), after.map { it.id }.toSet())
    }

    @Test
    fun shouldRejectIdsFromAnEarlierSnapshot_whenTheSessionWasReplaced() = runBlocking {
        val harness = Harness()
        harness.connect()
        val stale = pendingOf(harness).map { it.id }.toSet()

        harness.controller.disconnect()
        harness.connect()

        assertFalse(harness.controller.importPendingPhotos(stale))
        assertFalse(harness.controller.markPendingPhotosHandled(stale))
        assertTrue(harness.session().importedKeys.isEmpty())
        assertEquals(2, pendingOf(harness).size)
        assertEquals(2, ledger()!!.pending.size)
    }

    @Test
    fun shouldRejectActions_whenDisconnected() = runBlocking {
        val harness = Harness()
        harness.connect()
        val ids = pendingOf(harness).map { it.id }.toSet()

        harness.controller.disconnect()

        assertTrue(pendingOf(harness).isEmpty())
        assertFalse(harness.controller.importPendingPhotos(ids))
        assertFalse(harness.controller.markPendingPhotosHandled(ids))
        assertTrue(harness.session().importedKeys.isEmpty())
        assertEquals(2, ledger()!!.pending.size)
    }

    @Test
    fun shouldNotRecordAnImport_whenTheSessionIsReleasedMidDownload() = runBlocking {
        val harness = Harness()
        harness.connect()
        val gate = CompletableDeferred<Unit>()
        harness.session().importGate = gate
        val selected = pendingOf(harness).first()

        val result = async(Dispatchers.Unconfined) {
            harness.controller.importPendingPhotos(setOf(selected.id))
        }
        harness.controller.disconnect()
        gate.complete(Unit)

        assertFalse(result.await())
        assertEquals(1, harness.session().importedKeys.size)
        // The row stays queued: the session that downloaded it is gone, so nothing may be
        // recorded as imported against it.
        assertEquals(2, ledger()!!.pending.size)
        assertTrue(ledger()!!.entries.isEmpty())
        assertTrue(pendingOf(harness).isEmpty())
    }

    @Test
    fun shouldDoNothing_whenTheSessionHasNoCatalogue() = runBlocking {
        val harness = Harness(catalogue = null)

        harness.connect()

        assertTrue(pendingOf(harness).isEmpty())
        assertFalse(harness.controller.importPendingPhotos(setOf("anything")))
        assertFalse(harness.controller.markPendingPhotosHandled(setOf("anything")))
        assertEquals(1, harness.session().catalogueCalls)
        assertEquals(0, harness.records.provided)
    }

    @Test
    fun shouldNeverDeleteCameraObjects_whenDeciding() = runBlocking {
        val harness = Harness()
        harness.connect()
        val ids = pendingOf(harness).map { it.id }.toSet()

        harness.controller.importPendingPhotos(ids)
        harness.controller.markPendingPhotosHandled(ids)

        assertEquals(0, harness.session().deleteCalls)
    }

    @Test
    fun shouldShowOnlyVisiblePendingItems_whenTheQueueHoldsInvisibleRows() = runBlocking {
        store.seed(
            SyncLedger(
                deviceKey = deviceKey,
                pending = listOf(
                    SyncPendingEntry(
                        key("IMG_0999.JPG"),
                        SyncPendingReason.INSUFFICIENT_EVIDENCE,
                        queuedAt = 10,
                    ),
                ),
            ),
        )
        val harness = Harness()
        harness.connect()

        // The persisted row that is not on the card now is neither displayed nor counted.
        assertEquals(listOf("IMG_0001.JPG", "IMG_0002.JPG"), pendingOf(harness).map { it.name })
        assertEquals(3, ledger()!!.pending.size)

        val visible = pendingOf(harness).first { it.name == "IMG_0001.JPG" }
        assertTrue(harness.controller.markPendingPhotosHandled(setOf(visible.id)))
        assertEquals(1, pendingOf(harness).size)
        assertEquals(2, ledger()!!.pending.size)
    }

    @Test
    fun shouldImportOnlyOnce_whenTheSameSelectionIsClickedConcurrently() = runBlocking {
        val harness = Harness()
        harness.connect()
        val gate = CompletableDeferred<Unit>()
        harness.session().importGate = gate
        val selected = pendingOf(harness).first()

        val first = async(Dispatchers.Unconfined) {
            harness.controller.importPendingPhotos(setOf(selected.id))
        }
        val second = async(Dispatchers.Unconfined) {
            harness.controller.importPendingPhotos(setOf(selected.id))
        }
        gate.complete(Unit)

        assertTrue(first.await())
        assertFalse(second.await())
        assertEquals(1, harness.session().importedKeys.size)
        assertEquals(1, pendingOf(harness).size)
        assertEquals(1, ledger()!!.entries.size)
    }

    @Test
    fun shouldNotShowOrTouchInvisibleRows_whenTheEnumerationOmitsThem() = runBlocking {
        store.seed(
            SyncLedger(
                deviceKey = deviceKey,
                pending = listOf(
                    SyncPendingEntry(
                        key("IMG_0999.JPG"),
                        SyncPendingReason.INSUFFICIENT_EVIDENCE,
                        queuedAt = 10,
                    ),
                ),
            ),
        )
        val harness = Harness()
        harness.connect()

        assertEquals(2, pendingOf(harness).size)
        assertTrue(pendingOf(harness).none { it.name == "IMG_0999.JPG" })
        // The persisted row survives untouched, so a later enumeration can ask again.
        assertTrue(ledger()!!.pending.any { it.key.descriptor.fileName == "IMG_0999.JPG" })
        assertTrue(harness.session().importedKeys.isEmpty())
    }

    @Test
    fun shouldReflectSucceededItems_whenABatchIsCancelled() = runBlocking {
        val harness = Harness()
        harness.connect()
        val ids = pendingOf(harness).map { it.id }.toSet()
        val secondStarted = CompletableDeferred<Unit>()
        val secondGate = CompletableDeferred<Unit>()
        harness.session().onImport = { key ->
            if (key.descriptor.fileName == "IMG_0002.JPG") {
                secondStarted.complete(Unit)
                secondGate.await()
            }
        }

        val job = async(Dispatchers.Unconfined) { harness.controller.importPendingPhotos(ids) }
        secondStarted.await()
        job.cancel()
        secondGate.complete(Unit)
        runCatching { job.await() }

        assertEquals(listOf("IMG_0001.JPG"), harness.session().importedKeys.map { it.descriptor.fileName })
        assertEquals(listOf("IMG_0002.JPG"), pendingOf(harness).map { it.name })
        assertEquals(listOf("IMG_0002.JPG"), ledger()!!.pending.map { it.key.descriptor.fileName })
        assertEquals(listOf("IMG_0001.JPG"), ledger()!!.entries.map { it.key.descriptor.fileName })
    }

    @Test
    fun shouldKeepTheItemListedAndRetryOnlyTheRecord_whenTheRecordWriteFails() = runBlocking {
        val harness = Harness()
        harness.connect()
        val selected = pendingOf(harness).first { it.name == "IMG_0001.JPG" }
        store.writeFailure = IllegalStateException("database unavailable")

        assertFalse(harness.controller.importPendingPhotos(setOf(selected.id)))
        assertEquals(1, harness.session().importedKeys.size)
        // The item stays visible: the queue is not "all done", and the row is still persisted.
        val waiting = pendingOf(harness).single { it.name == "IMG_0001.JPG" }
        assertTrue(waiting.downloadedWaitingForRecord)
        assertEquals(2, pendingOf(harness).size)
        assertEquals(2, ledger()!!.pending.size)

        // Retrying the same id while the write still fails neither downloads nor hides it.
        assertFalse(harness.controller.importPendingPhotos(setOf(waiting.id)))
        assertEquals(1, harness.session().importedKeys.size)
        assertTrue(pendingOf(harness).single { it.name == "IMG_0001.JPG" }.downloadedWaitingForRecord)

        // Once the write works, the retry only records the already-downloaded file.
        store.writeFailure = null
        assertTrue(harness.controller.importPendingPhotos(setOf(waiting.id)))
        assertEquals(1, harness.session().importedKeys.size)
        assertTrue(pendingOf(harness).none { it.name == "IMG_0001.JPG" })
        assertEquals(listOf("IMG_0001.JPG"), ledger()!!.entries.map { it.key.descriptor.fileName })
    }

    @Test
    fun shouldKeepRemainingIdsStable_whenOneItemIsImported() = runBlocking {
        val harness = Harness()
        harness.connect()
        val before = pendingOf(harness).associate { it.name to it.id }
        val selected = pendingOf(harness).first { it.name == "IMG_0001.JPG" }

        assertTrue(harness.controller.importPendingPhotos(setOf(selected.id)))

        val remaining = pendingOf(harness).single()
        assertEquals("IMG_0002.JPG", remaining.name)
        assertEquals(before["IMG_0002.JPG"], remaining.id)

        // The removed id is gone for good.
        assertFalse(harness.controller.importPendingPhotos(setOf(selected.id)))
    }

    @Test
    fun shouldShowVisibleItemsReadOnly_whenTheLedgerIsUnreadable() = runBlocking {
        store.unreadable = SyncRecordsUnreadableReason.UNSUPPORTED_FORMAT
        val harness = Harness()
        harness.connect()

        val photos = pendingOf(harness)
        assertEquals(listOf("IMG_0001.JPG", "IMG_0002.JPG"), photos.map { it.name })
        assertTrue(photos.all { !it.actionable })
        assertFalse(harness.controller.importPendingPhotos(photos.map { it.id }.toSet()))
        assertFalse(harness.controller.markPendingPhotosHandled(photos.map { it.id }.toSet()))
        assertTrue(harness.session().importedKeys.isEmpty())
        assertEquals(0, store.saveCalls)
    }

    @Test
    fun shouldShowVisibleItemsReadOnly_whenTheDeviceIdentityIsUnstable() = runBlocking {
        val harness = Harness(serial = null)
        harness.connect()

        val photos = pendingOf(harness)
        assertEquals(2, photos.size)
        assertTrue(photos.all { !it.actionable })
        assertFalse(harness.controller.importPendingPhotos(photos.map { it.id }.toSet()))
        assertTrue(harness.session().importedKeys.isEmpty())
        assertEquals(0, store.loadCalls)
        assertEquals(0, store.saveCalls)
    }

    @Test
    fun shouldForgetTheUnrecordedState_whenANewSessionStarts() = runBlocking {
        val harness = Harness()
        harness.connect()
        val selected = pendingOf(harness).first { it.name == "IMG_0001.JPG" }
        store.writeFailure = IllegalStateException("database unavailable")
        assertFalse(harness.controller.importPendingPhotos(setOf(selected.id)))
        assertTrue(pendingOf(harness).single { it.name == "IMG_0001.JPG" }.downloadedWaitingForRecord)
        store.writeFailure = null

        harness.controller.disconnect()
        harness.connect()

        // The row was persisted, so the next session asks again with fresh, actionable ids.
        val again = pendingOf(harness).single { it.name == "IMG_0001.JPG" }
        assertTrue(again.actionable)
        assertFalse(again.downloadedWaitingForRecord)
    }

    @Test
    fun shouldClearTheList_whenEverythingIsHandled() = runBlocking {
        val harness = Harness()
        harness.connect()

        assertTrue(harness.controller.markPendingPhotosHandled(pendingOf(harness).map { it.id }.toSet()))

        assertTrue(pendingOf(harness).isEmpty())
        assertTrue(ledger()!!.pending.isEmpty())
    }
}

/** [DeviceSyncRecords] over the in-memory store used by these tests. */
internal class PendingRecordsProvider(
    private val book: SyncRecordBook,
    private val deviceKey: String,
    private val serial: String?,
    private val legacy: LegacySyncRecord,
) : DeviceSyncRecords {
    var provided = 0

    override suspend fun forDevice(deviceId: UsbPtpDeviceId, ptpSerial: String?): SessionSyncRecords {
        provided += 1
        return SessionSyncRecords(syncDeviceIdentity(deviceKey, serial), legacy, book)
    }
}
