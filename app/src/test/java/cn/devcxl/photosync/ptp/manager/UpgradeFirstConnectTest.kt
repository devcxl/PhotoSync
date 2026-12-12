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
import cn.devcxl.photosync.ptp.camera.CameraEnumeration
import cn.devcxl.photosync.ptp.camera.SessionSyncRecords
import cn.devcxl.photosync.ptp.camera.SyncRecordBook
import cn.devcxl.photosync.ptp.camera.SyncReconcilePlan
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink

/**
 * Drives the upgrade path through the confirmed connection controller.
 *
 * The controller resolves the device's records in production code, prepares them at connect
 * and hands them to the session; a scripted session then runs the real [SyncRecordBook]
 * against that handle and "downloads" only what the plan calls new. Assertions are on what a
 * user or the camera could observe — connection state, downloads, and what the records still
 * know after reconnecting or restarting.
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
     * Each successful connect runs the real reconciliation inside the session.
     */
    private inner class Harness(
        legacy: SyncDevice?,
        private val card: List<SyncObjectDescriptor> = listOf(photo("IMG_0001.JPG"), photo("IMG_0002.JPG")),
        private val complete: Boolean = true,
        withRecords: Boolean = true,
    ) {
        val records = ScriptedDeviceSyncRecords(
            book = SyncRecordBook(store, clock = { 1_000L }),
            deviceKey = deviceKey,
            legacy = classifyLegacySyncRecord(legacy),
        )
        val gateway = ScriptedUsbCameraGateway()
        val controller = UsbPtpConnectionController(
            gateway,
            Dispatchers.Unconfined,
            PtpDiagnosticSink.NoOp,
            deviceSyncRecords = if (withRecords) records else null,
        )
        val downloaded = mutableListOf<String>()
        val plans = mutableListOf<SyncReconcilePlan>()
        val environments = mutableListOf<CameraSyncEnvironment>()
        private val synced = mutableListOf<CompletableDeferred<Unit>>()

        init {
            gateway.attach(camera)
            gateway.grant(camera)
            gateway.configureSession = { session ->
                val done = CompletableDeferred<Unit>()
                synced += done
                session.syncBody = { environment ->
                    environments += environment
                    val handle = environment.syncRecords
                    if (handle != null) {
                        val plan = handle.reconcile(
                            CameraEnumeration(objects = card, complete = complete)
                        )
                        plans += plan
                        plan.newObjects.forEach { downloaded += it.descriptor.fileName.orEmpty() }
                    }
                    // Without a handle the old stack (or a device without records) keeps its own loop.
                    done.complete(Unit)
                }
            }
        }

        suspend fun connect() {
            val before = synced.size
            controller.connectToAvailableCamera()
            check(synced.size == before + 1) { "the controller opened no session" }
            synced.last().await()
        }

        fun disconnect() {
            controller.disconnect()
        }

        fun latestPlan(): SyncReconcilePlan = plans.last()
    }

    @Test
    fun shouldHandPreparedRecordsToTheSession_whenConnected() = runBlocking {
        val harness = Harness(legacy = legacyRecord())

        harness.connect()

        assertEquals(UsbPtpConnectionState.Connected(camera), harness.controller.connectionState.value)
        assertEquals(1, harness.records.provided)
        assertNotNull(harness.environments.single().syncRecords)
        // prepare at connect, then the session's reconcile: both went through the store.
        assertEquals(2, store.loadCalls)
    }

    @Test
    fun shouldNotDownloadCardPhotos_whenUpgradedDeviceConnectsFirstTime() = runBlocking {
        val legacy = legacyRecord()
        val unchanged = legacy.copy()
        val harness = Harness(legacy = legacy)

        harness.connect()

        assertEquals(UsbPtpConnectionState.Connected(camera), harness.controller.connectionState.value)
        assertTrue(harness.downloaded.isEmpty())
        assertEquals(2, harness.latestPlan().pending.size)
        assertTrue(harness.latestPlan().pending.all { it.reason == SyncPendingReason.LEGACY_RECORD_PRESENT })
        assertEquals(unchanged, legacy)
        assertEquals(2, requireNotNull(store.ledger(deviceKey)).pending.size)
    }

    @Test
    fun shouldBaselineTheCardAndImportNothing_whenNewDeviceConnectsFirstTime() = runBlocking {
        val harness = Harness(legacy = legacyRecord(syncAt = null, idList = ""))

        harness.connect()

        assertTrue(harness.downloaded.isEmpty())
        assertEquals(2, harness.latestPlan().baseline.size)
        assertTrue(harness.latestPlan().pending.isEmpty())
        assertTrue(harness.latestPlan().newObjects.isEmpty())
        val rows = requireNotNull(store.ledger(deviceKey)).entries
        assertEquals(2, rows.size)
        assertTrue(rows.all { it.kind == SyncRecordEntryKind.BASELINE })
    }

    @Test
    fun shouldKeepThePendingQueue_whenTheSameDeviceReconnects() = runBlocking {
        val harness = Harness(legacy = legacyRecord())

        harness.connect()
        harness.disconnect()
        harness.connect()

        assertTrue(harness.downloaded.isEmpty())
        assertTrue(harness.latestPlan().baseline.isEmpty())
        assertTrue(harness.latestPlan().newObjects.isEmpty())
        assertEquals(2, harness.latestPlan().pending.size)
        assertEquals(2, requireNotNull(store.ledger(deviceKey)).pending.size)
    }

    @Test
    fun shouldKeepThePendingQueue_whenTheProcessStartsAgain() = runBlocking {
        Harness(legacy = legacyRecord()).connect()

        // A second controller and gateway stand in for the next app start.
        val next = Harness(legacy = legacyRecord())
        next.connect()

        assertTrue(next.downloaded.isEmpty())
        assertTrue(next.latestPlan().baseline.isEmpty())
        assertEquals(2, next.latestPlan().pending.size)
    }

    @Test
    fun shouldKeepItsOwnRecords_whenTheOldStackWritesANewHandleList() = runBlocking {
        val harness = Harness(legacy = legacyRecord())
        harness.connect()

        // What the old stack would write after one more of its own sessions.
        val rewritten = legacyRecord(idList = "7,8,9")
        harness.records.legacy = classifyLegacySyncRecord(rewritten)
        harness.disconnect()
        harness.connect()

        assertTrue(harness.downloaded.isEmpty())
        assertTrue(harness.latestPlan().baseline.isEmpty())
        assertEquals(2, harness.latestPlan().pending.size)
        assertEquals(2, requireNotNull(store.ledger(deviceKey)).pending.size)
        assertEquals("7,8,9", rewritten.syncIdList)
    }

    @Test
    fun shouldConnectNormally_whenNoRecordsProviderIsWired() = runBlocking {
        val harness = Harness(legacy = legacyRecord(), withRecords = false)

        harness.connect()

        assertEquals(UsbPtpConnectionState.Connected(camera), harness.controller.connectionState.value)
        assertNull(harness.environments.single().syncRecords)
        assertTrue(harness.plans.isEmpty())
        assertEquals(0, store.loadCalls)
    }
}

/** [DeviceSyncRecords] over an in-memory store, recording how it was used. */
internal class ScriptedDeviceSyncRecords(
    private val book: SyncRecordBook,
    private val deviceKey: String,
    var legacy: LegacySyncRecord,
) : DeviceSyncRecords {
    var provided = 0

    override suspend fun forDevice(deviceId: UsbPtpDeviceId): SessionSyncRecords {
        provided += 1
        return SessionSyncRecords(deviceKey, legacy, book)
    }
}
