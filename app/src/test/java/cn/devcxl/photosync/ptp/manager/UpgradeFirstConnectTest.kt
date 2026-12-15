package cn.devcxl.photosync.ptp.manager

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

import cn.devcxl.photosync.data.entity.SyncDevice
import cn.devcxl.photosync.data.sync.InMemorySyncRecordStore
import cn.devcxl.photosync.data.sync.LegacySyncRecord
import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncPendingReason
import cn.devcxl.photosync.data.sync.SyncRecordEntryKind
import cn.devcxl.photosync.data.sync.classifyLegacySyncRecord
import cn.devcxl.photosync.data.sync.syncDeviceIdentity
import cn.devcxl.photosync.ptp.camera.CameraEnumeration
import cn.devcxl.photosync.ptp.camera.SessionSyncRecords
import cn.devcxl.photosync.ptp.camera.SyncRecordBook
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink

/**
 * Drives the upgrade path through the confirmed connection controller.
 *
 * The controller resolves the device's records, and the production [reconcileRecordsOnConnect]
 * path runs the real [SyncRecordBook] when the session provides an object catalogue. The
 * scripted session only supplies that catalogue and records what it was asked to do; the old
 * stack (no catalogue) must see no extra work at all.
 */
class UpgradeFirstConnectTest {

    private val camera = testCameraId()
    private val deviceKey = "canon-eos-r5"
    private val folder = "/store_00010001/DCIM/100CANON"
    private lateinit var store: InMemorySyncRecordStore

    @Before
    fun setUp() {
        store = InMemorySyncRecordStore()
    }

    private fun photo(name: String, strongId: String? = null) = SyncObjectDescriptor(
        storageKey = "store_00010001",
        strongId = strongId,
        folder = folder,
        fileName = name,
        sizeBytes = 1_000,
        modifiedAtEpochSeconds = 500,
    )

    private val card = listOf(photo("IMG_0001.JPG"), photo("IMG_0002.JPG"))

    private fun legacyRecord(syncAt: Long? = 100, idList: String? = "1,2,3") = SyncDevice(
        deviceUUID = deviceKey,
        deviceName = "EOS R5",
        syncIdList = idList,
        syncAt = syncAt,
        updatedAt = 50,
        createdAt = 40,
    )

    /**
     * One controller, one scripted camera, and the production record handling wired in.
     * The double only declares whether the session can enumerate and records the calls.
     */
    private inner class Harness(
        legacy: SyncDevice?,
        catalogue: CameraEnumeration? = CameraEnumeration(card, complete = true),
        withRecords: Boolean = true,
        serial: String? = "4839201137",
    ) {
        val records = ScriptedDeviceSyncRecords(
            book = SyncRecordBook(store, clock = { 1_000L }),
            deviceKey = deviceKey,
            serial = serial,
            legacy = classifyLegacySyncRecord(legacy),
        )
        val gateway = ScriptedUsbCameraGateway()
        val controller = UsbPtpConnectionController(
            gateway,
            Dispatchers.Unconfined,
            PtpDiagnosticSink.NoOp,
            deviceSyncRecords = if (withRecords) records else null,
        )
        val environments = mutableListOf<CameraSyncEnvironment>()
        var describeInfo: CameraSessionInfo? = null

        init {
            gateway.attach(camera)
            gateway.grant(camera)
            gateway.configureSession = { session ->
                session.catalogue = catalogue
                session.describeInfo = describeInfo
                session.syncBody = { environment -> environments += environment }
            }
        }

        fun connect() {
            controller.connectToAvailableCamera()
        }

        fun latestSession(): ScriptedCameraSession = gateway.lastSession

        fun detach() {
            gateway.detach(camera)
        }
    }

    private fun terminalReason(harness: Harness): String? =
        when (val state = harness.controller.connectionState.value) {
            is UsbPtpConnectionState.Disconnected -> state.reason
            is UsbPtpConnectionState.Error -> state.reason
            else -> null
        }

    @Test
    fun shouldReconcileRecordsInTheProductionPath_whenTheSessionCanEnumerate() = runBlocking {
        val harness = Harness(legacy = legacyRecord())

        harness.connect()

        assertEquals(UsbPtpConnectionState.Connected(camera), harness.controller.connectionState.value)
        assertEquals(1, harness.records.provided)
        assertEquals(1, harness.latestSession().catalogueCalls)
        assertNotNull(harness.environments.single().syncRecords)
        // prepare + reconcile; the confirmation list comes from the reconcile plan.
        assertEquals(2, store.loadCalls)
        assertEquals(2, requireNotNull(store.ledger(deviceKey)).pending.size)
    }

    @Test
    fun shouldDoNoRecordWork_whenTheSessionCannotEnumerate() = runBlocking {
        val harness = Harness(legacy = legacyRecord(), catalogue = null)

        harness.connect()

        assertEquals(UsbPtpConnectionState.Connected(camera), harness.controller.connectionState.value)
        assertEquals(1, harness.latestSession().catalogueCalls)
        assertEquals(0, store.loadCalls)
        assertEquals(0, store.saveCalls)
        assertEquals(1, harness.environments.size)
    }

    @Test
    fun shouldNotDownloadCardPhotos_whenUpgradedDeviceConnectsFirstTime() = runBlocking {
        val legacy = legacyRecord()
        val unchanged = legacy.copy()
        val harness = Harness(legacy = legacy)

        harness.connect()

        assertEquals(2, requireNotNull(store.ledger(deviceKey)).pending.size)
        assertTrue(store.ledger(deviceKey)!!.pending.all { it.reason == SyncPendingReason.LEGACY_RECORD_PRESENT })
        assertTrue(store.ledger(deviceKey)!!.entries.isEmpty())
        assertEquals(unchanged, legacy)
    }

    @Test
    fun shouldBaselineTheCardAndImportNothing_whenNewDeviceConnectsFirstTime() = runBlocking {
        val harness = Harness(legacy = legacyRecord(syncAt = null, idList = ""))

        harness.connect()

        val rows = requireNotNull(store.ledger(deviceKey)).entries
        assertEquals(2, rows.size)
        assertTrue(rows.all { it.kind == SyncRecordEntryKind.BASELINE })
        assertTrue(store.ledger(deviceKey)!!.pending.isEmpty())
    }

    @Test
    fun shouldKeepThePendingQueue_whenTheSameDeviceReconnects() = runBlocking {
        val harness = Harness(legacy = legacyRecord())

        harness.connect()
        harness.controller.disconnect()
        harness.connect()

        assertEquals(2, requireNotNull(store.ledger(deviceKey)).pending.size)
        // The second connect prepared and reconciled again; the queue did not grow.
        assertEquals(4, store.loadCalls)
    }

    @Test
    fun shouldKeepThePendingQueue_whenTheProcessStartsAgain() = runBlocking {
        Harness(legacy = legacyRecord()).connect()

        // A second controller, gateway and provider stand in for the next app start.
        val next = Harness(legacy = legacyRecord())
        next.connect()

        assertEquals(2, requireNotNull(store.ledger(deviceKey)).pending.size)
    }

    @Test
    fun shouldKeepItsOwnRecords_whenTheOldStackWritesANewHandleList() = runBlocking {
        val harness = Harness(legacy = legacyRecord())
        harness.connect()

        // What the old stack would write after one more of its own sessions.
        val rewritten = legacyRecord(idList = "7,8,9")
        harness.records.legacy = classifyLegacySyncRecord(rewritten)
        harness.controller.disconnect()
        harness.connect()

        assertEquals(2, requireNotNull(store.ledger(deviceKey)).pending.size)
        assertEquals("7,8,9", rewritten.syncIdList)
    }

    @Test
    fun shouldFailTheSession_whenTheRecordsCannotBePersisted() = runBlocking {
        store.writeFailure = IllegalStateException("disk full")
        val harness = Harness(legacy = legacyRecord())

        harness.connect()

        val state = harness.controller.connectionState.value
        assertTrue(state is UsbPtpConnectionState.Disconnected || state is UsbPtpConnectionState.Error)
        assertEquals("sync_records_failed", (state as? UsbPtpConnectionState.Disconnected)?.reason
            ?: (state as? UsbPtpConnectionState.Error)?.reason)
        assertTrue(harness.latestSession().closed)
        assertEquals(0, harness.latestSession().syncCalls)
    }

    @Test
    fun shouldNotReadOrWriteSharedRecords_whenTheDeviceSerialIsUnavailable() = runBlocking {
        val strongCard = CameraEnumeration(
            objects = listOf(photo("IMG_0001.JPG", strongId = "id-1"), photo("IMG_0002.JPG", strongId = "id-2")),
            complete = true,
        )
        val harness = Harness(legacy = legacyRecord(), catalogue = strongCard, serial = null)

        harness.connect()

        assertEquals(UsbPtpConnectionState.Connected(camera), harness.controller.connectionState.value)
        assertEquals(0, store.loadCalls)
        assertEquals(0, store.saveCalls)
        assertNull(store.ledger(deviceKey))
        assertEquals(1, harness.environments.size)
    }

    @Test
    fun shouldNotReadSharedRecords_whenTheSerialIsAPlaceholder() = runBlocking {
        val harness = Harness(legacy = legacyRecord(), serial = "000000000000")

        harness.connect()

        assertEquals(0, store.loadCalls)
        assertEquals(0, store.saveCalls)
        assertNull(store.ledger(deviceKey))
    }

    @Test
    fun shouldRunTheOldStackLoop_whenTheSessionHasNoCatalogue() = runBlocking {
        val harness = Harness(legacy = legacyRecord(), withRecords = false, catalogue = null)

        harness.connect()

        assertEquals(UsbPtpConnectionState.Connected(camera), harness.controller.connectionState.value)
        assertNull(harness.environments.single().syncRecords)
        assertEquals(0, harness.records.provided)
        assertEquals(0, store.loadCalls)
    }

    @Test
    fun shouldFailClosed_whenASessionThatCanEnumerateHasNoProvider() = runBlocking {
        val harness = Harness(legacy = legacyRecord(), withRecords = false)

        harness.connect()

        assertEquals("sync_records_failed", terminalReason(harness))
        assertEquals(0, store.loadCalls)
        assertEquals(0, store.saveCalls)
        assertEquals(0, harness.latestSession().syncCalls)
        assertTrue(harness.latestSession().closed)
    }

    @Test
    fun shouldFailClosed_whenTheProviderThrows() = runBlocking {
        val harness = Harness(legacy = legacyRecord())
        harness.records.failure = IllegalStateException("records db unavailable")

        harness.connect()

        assertEquals("sync_records_failed", terminalReason(harness))
        assertEquals(0, store.loadCalls)
        assertEquals(0, harness.latestSession().syncCalls)
        assertTrue(harness.latestSession().closed)
    }

    @Test
    fun shouldNotWriteOrStartSync_whenTheCableIsPulledWhileResolvingRecords() = runBlocking {
        val harness = Harness(legacy = legacyRecord())
        val gate = CompletableDeferred<Unit>()
        harness.records.gate = gate

        harness.connect()
        // The job is suspended inside the provider: the cable is pulled now.
        harness.detach()
        harness.controller.onCameraDetached(camera)
        gate.complete(Unit)

        assertEquals("usb_detached", terminalReason(harness))
        assertTrue(harness.latestSession().closed)
        assertEquals(0, store.loadCalls)
        assertEquals(0, store.saveCalls)
        assertEquals(0, harness.latestSession().syncCalls)
        assertEquals(1, harness.latestSession().catalogueCalls)
    }

    @Test
    fun shouldPassSessionPtpSerialToDeviceSyncRecords_whenTheSessionDescribesIt() = runBlocking {
        val harness = Harness(legacy = legacyRecord())
        harness.describeInfo = CameraSessionInfo(
            model = "Canon EOS R100",
            storages = emptyList(),
            serialNumber = "R100-PTP-0001",
        )

        harness.connect()

        assertEquals(UsbPtpConnectionState.Connected(camera), harness.controller.connectionState.value)
        assertEquals("R100-PTP-0001", harness.records.lastPtpSerial)
    }
}

/** [DeviceSyncRecords] over an in-memory store, recording how it was used. */
internal class ScriptedDeviceSyncRecords(
    private val book: SyncRecordBook,
    private val deviceKey: String,
    private val serial: String?,
    var legacy: LegacySyncRecord,
) : DeviceSyncRecords {
    var provided = 0
    var lastPtpSerial: String? = null

    /** When set, `forDevice` suspends here so a test can unplug mid-preparation. */
    var gate: CompletableDeferred<Unit>? = null

    /** When set, `forDevice` fails after the gate. */
    var failure: Exception? = null

    override suspend fun forDevice(deviceId: UsbPtpDeviceId, ptpSerial: String?): SessionSyncRecords {
        provided += 1
        lastPtpSerial = ptpSerial
        gate?.await()
        failure?.let { throw it }
        return SessionSyncRecords(syncDeviceIdentity(deviceKey, serial), legacy, book)
    }
}
