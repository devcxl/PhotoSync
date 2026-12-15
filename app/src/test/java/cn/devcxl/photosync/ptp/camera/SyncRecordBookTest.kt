package cn.devcxl.photosync.ptp.camera

import kotlinx.coroutines.runBlocking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

import cn.devcxl.photosync.data.entity.SyncDevice
import cn.devcxl.photosync.data.sync.LegacySyncRecord
import cn.devcxl.photosync.data.sync.SyncRecordsLoad
import cn.devcxl.photosync.data.sync.SyncPendingReason
import cn.devcxl.photosync.data.sync.SyncPendingResolution
import cn.devcxl.photosync.data.sync.SyncRecordEntryKind
import cn.devcxl.photosync.data.sync.SyncRecordsUnreadableReason

/**
 * Pins how the new stack reads a card on its first connection after an upgrade.
 *
 * The seam is [SyncRecordBook.reconcile]: a classified legacy record, the objects the camera
 * currently shows, and the stored records in; a plan plus the persisted rows out. Nothing
 * here downloads anything — the plan says which objects are baseline, already known, waiting
 * for the user, or new; the session acts on it.
 */
class SyncRecordBookTest : SyncRecordBookFixtures() {

    @Test
    fun shouldBaselineTheCardAndImportNothing_whenTheDeviceHasNoRecord() = runBlocking {
        val card = listOf(photo("IMG_0001.JPG"), photo("IMG_0002.JPG"), photo("IMG_0003.CR3"))

        val plan = book().reconcile(deviceKey, LegacySyncRecord.NoRecord, enumerate(*card.toTypedArray()))

        assertEquals(card.map { it.fileName }, plan.baseline.map { it.descriptor.fileName })
        assertTrue(plan.alreadyKnown.isEmpty())
        assertTrue(plan.pending.isEmpty())
        assertTrue(plan.newObjects.isEmpty())
        assertEquals(LegacySyncRecord.NoRecord, plan.legacy)

        val stored = requireNotNull(ledger())
        assertEquals(3, stored.entries.size)
        assertTrue(stored.entries.all { it.kind == SyncRecordEntryKind.BASELINE })
    }

    @Test
    fun shouldNotStoreTheBaseline_whenTheCardEnumerationIsIncomplete() = runBlocking {
        val plan = book().reconcile(
            deviceKey,
            LegacySyncRecord.NoRecord,
            enumerate(photo("IMG_0001.JPG"), photo("IMG_0002.JPG"), complete = false),
        )

        assertTrue(plan.baseline.isEmpty())
        assertTrue(plan.newObjects.isEmpty())
        assertTrue(store.load(deviceKey) is SyncRecordsLoad.Missing)
    }

    @Test
    fun shouldQueueEveryVisibleObject_whenTheLegacyRecordHoldsHandles() = runBlocking {
        val card = listOf(photo("IMG_0001.JPG"), photo("IMG_0002.JPG"))

        val plan = book().reconcile(
            deviceKey,
            LegacySyncRecord.Present(handles = List(3) { it + 1 }),
            enumerate(*card.toTypedArray()),
        )

        assertTrue(plan.baseline.isEmpty())
        assertTrue(plan.alreadyKnown.isEmpty())
        assertTrue(plan.newObjects.isEmpty())
        assertEquals(card.map { it.fileName }, plan.pending.map { it.key.descriptor.fileName })
        assertTrue(plan.pending.all { it.reason == SyncPendingReason.LEGACY_RECORD_PRESENT })

        val stored = requireNotNull(ledger())
        assertTrue(stored.entries.isEmpty())
        assertEquals(2, stored.pending.size)
    }

    @Test
    fun shouldQueueEveryVisibleObject_whenTheLegacyRecordIsEmpty() = runBlocking {
        val card = listOf(photo("IMG_0001.JPG"), photo("IMG_0002.JPG"))

        val plan = book().reconcile(deviceKey, LegacySyncRecord.Empty, enumerate(*card.toTypedArray()))

        assertEquals(2, plan.pending.size)
        assertTrue(plan.pending.all { it.reason == SyncPendingReason.LEGACY_RECORD_EMPTY })
        assertTrue(plan.newObjects.isEmpty())
    }

    @Test
    fun shouldQueueEveryVisibleObject_whenTheLegacyRecordIsCorrupt() = runBlocking {
        val plan = book().reconcile(
            deviceKey,
            LegacySyncRecord.Corrupt("invalid_token"),
            enumerate(photo("IMG_0001.JPG")),
        )

        assertEquals(LegacySyncRecord.Corrupt("invalid_token"), plan.legacy)
        assertEquals(1, plan.pending.size)
        assertTrue(plan.pending.all { it.reason == SyncPendingReason.LEGACY_RECORD_CORRUPT })
    }

    @Test
    fun shouldNotTrustLegacyHandles_whenTheirNumbersMatchCameraObjects() = runBlocking {
        val card = listOf(photo("IMG_0001.JPG", strongId = "1"), photo("IMG_0002.JPG", strongId = "2"))

        val plan = book().reconcile(
            deviceKey,
            LegacySyncRecord.Present(handles = List(2) { it + 1 }),
            enumerate(*card.toTypedArray()),
        )

        assertTrue(plan.alreadyKnown.isEmpty())
        assertTrue(plan.newObjects.isEmpty())
        assertEquals(2, plan.pending.size)
    }

    @Test
    fun shouldKeepThePendingQueue_whenTheSessionConnectsAgain() = runBlocking {
        val card = listOf(photo("IMG_0001.JPG"), photo("IMG_0002.JPG"), photo("IMG_0003.CR3"))
        book(now = 1_000L).reconcile(
            deviceKey,
            LegacySyncRecord.Present(handles = List(3) { it + 1 }),
            enumerate(*card.toTypedArray()),
        )

        // A fresh book stands in for the next session: the queue is in the store, not in memory.
        val second = book(now = 2_000L).reconcile(
            deviceKey,
            LegacySyncRecord.Present(handles = List(3) { it + 1 }),
            enumerate(*card.toTypedArray()),
        )

        assertTrue(second.baseline.isEmpty())
        assertTrue(second.newObjects.isEmpty())
        assertEquals(3, second.pending.size)
        assertEquals(3, requireNotNull(ledger()).pending.size)
        assertTrue(second.pending.all { it.reason == SyncPendingReason.LEGACY_RECORD_PRESENT })
    }

    @Test
    fun shouldDegradeToPending_whenTheRecordsAreUnreadable() = runBlocking {
        store.unreadable = SyncRecordsUnreadableReason.UNSUPPORTED_FORMAT
        val card = listOf(photo("IMG_0001.JPG"), photo("IMG_0002.JPG"))

        val plan = book().reconcile(deviceKey, LegacySyncRecord.NoRecord, enumerate(*card.toTypedArray()))

        assertTrue(plan.ledgerUnreadable)
        assertTrue(plan.baseline.isEmpty())
        assertTrue(plan.newObjects.isEmpty())
        assertEquals(2, plan.pending.size)
        assertTrue(plan.pending.all { it.reason == SyncPendingReason.LEDGER_UNREADABLE })
        // Rows from another version must never be overwritten by a build that cannot read them.
        assertEquals(0, store.saveCalls)
    }

    @Test
    fun shouldNotBaselineOverAnAnswer_whenAQueuedDecisionHasNoLegacyRecord() = runBlocking {
        seed(pending = listOf(queued(key("IMG_0001.JPG"), SyncPendingReason.LEGACY_RECORD_PRESENT)))

        val plan = book().reconcile(deviceKey, LegacySyncRecord.NoRecord, enumerate(photo("IMG_0002.JPG")))

        assertTrue(plan.baseline.isEmpty())
        assertEquals(listOf(SyncPendingReason.QUEUE_REMAINS), plan.pending.map { it.reason })
        assertEquals(2, requireNotNull(ledger()).pending.size)
    }

    @Test
    fun shouldLeaveTheLegacyRowUntouched_whenRecordingQueueDecisions() = runBlocking {
        val legacy = SyncDevice(
            deviceUUID = deviceKey,
            syncIdList = "1,2,3",
            syncAt = 100,
        )
        val before = legacy.copy()
        seed(pending = listOf(queued(key("IMG_0001.JPG"), SyncPendingReason.LEGACY_RECORD_PRESENT)))
        val resolution = SyncPendingResolution(
            entry = queued(key("IMG_0001.JPG"), SyncPendingReason.LEGACY_RECORD_PRESENT),
            outcome = SyncRecordEntryKind.MARKED_HANDLED,
        )

        book().resolvePending(deviceKey, listOf(resolution), enumerate(photo("IMG_0001.JPG")))

        assertEquals(before, legacy)
        assertEquals(0, requireNotNull(ledger()).pending.size)
        assertEquals(listOf(SyncRecordEntryKind.MARKED_HANDLED), requireNotNull(ledger()).entries.map { it.kind })
    }

    @Test
    fun shouldIgnoreTheVisibleSet_whenTheCameraReportsNoObjects() = runBlocking {
        book().reconcile(
            deviceKey,
            LegacySyncRecord.Present(handles = List(3) { it + 1 }),
            enumerate(photo("IMG_0001.JPG")),
        )

        val empty = book().reconcile(deviceKey, LegacySyncRecord.Present(handles = List(3) { it + 1 }), enumerate())

        assertTrue(empty.baseline.isEmpty())
        assertTrue(empty.pending.isEmpty())
        assertTrue(empty.newObjects.isEmpty())
        assertEquals(1, requireNotNull(ledger()).pending.size)
    }

    @Test
    fun shouldRecordTheBaselineOnce_whenTheDeviceSyncsAfterTheFirstConnect() = runBlocking {
        val card = listOf(photo("IMG_0001.JPG"), photo("IMG_0002.JPG"))
        book().reconcile(deviceKey, LegacySyncRecord.NoRecord, enumerate(*card.toTypedArray()))

        val second = book(now = 2_000L).reconcile(
            deviceKey,
            LegacySyncRecord.Present(handles = List(2) { it + 1 }),
            enumerate(*card.toTypedArray()),
        )

        assertTrue(second.baseline.isEmpty())
        assertEquals(2, requireNotNull(ledger()).entries.size)
        assertTrue(requireNotNull(ledger()).entries.all { it.kind == SyncRecordEntryKind.BASELINE })
        // Weak baseline rows cannot prove identity, so they ask instead of skipping.
        assertEquals(2, second.pending.size)
    }

    @Test
    fun shouldRefuseAWeakConfirmation_whenTheSnapshotNoLongerShowsIt() = runBlocking {
        val queuedEntry = queued(key("IMG_0001.JPG"))
        seed(pending = listOf(queuedEntry))
        val resolution = SyncPendingResolution(queuedEntry, SyncRecordEntryKind.MARKED_HANDLED)

        val resolved = book().resolvePending(
            deviceKey,
            listOf(resolution),
            enumerate(photo("IMG_0001.JPG", modifiedAt = 777)),
        )

        assertTrue(resolved.isEmpty())
        assertEquals(listOf(queuedEntry), requireNotNull(ledger()).pending)
        assertTrue(requireNotNull(ledger()).entries.isEmpty())
    }

    @Test
    fun shouldRefuseAWeakConfirmation_whenNoSnapshotIsGiven() = runBlocking {
        val queuedEntry = queued(key("IMG_0001.JPG"))
        seed(pending = listOf(queuedEntry))
        val resolution = SyncPendingResolution(queuedEntry, SyncRecordEntryKind.MARKED_HANDLED)

        val resolved = book().resolvePending(deviceKey, listOf(resolution), snapshot = null)

        assertTrue(resolved.isEmpty())
        assertEquals(1, requireNotNull(ledger()).pending.size)
    }

    @Test
    fun shouldAcceptAStrongConfirmation_whenTheIdentifierProvesIt() = runBlocking {
        val queuedEntry = queued(key("IMG_0001.JPG", strongId = "id-1"))
        seed(pending = listOf(queuedEntry))
        val resolution = SyncPendingResolution(queuedEntry, SyncRecordEntryKind.MARKED_HANDLED)

        val resolved = book().resolvePending(deviceKey, listOf(resolution), snapshot = null)

        assertEquals(1, resolved.size)
        assertTrue(requireNotNull(ledger()).pending.isEmpty())
        assertEquals(listOf(SyncRecordEntryKind.MARKED_HANDLED), requireNotNull(ledger()).entries.map { it.kind })
    }

    @Test
    fun shouldQueueEverything_whenTheDeviceIdentityIsUnstable() = runBlocking {
        val card = listOf(
            photo("IMG_0001.JPG", strongId = "id-1"),
            photo("IMG_0002.JPG", strongId = "id-2"),
        )

        val plan = book().reconcile(
            deviceKey,
            LegacySyncRecord.Present(handles = List(2) { it + 1 }),
            enumerate(*card.toTypedArray()),
            identityStable = false,
        )

        assertEquals(2, plan.pending.size)
        assertTrue(plan.pending.all { it.reason == SyncPendingReason.DEVICE_IDENTITY_UNSTABLE })
        assertTrue(plan.alreadyKnown.isEmpty())
        assertTrue(plan.newObjects.isEmpty())
        assertEquals(0, store.loadCalls)
        assertEquals(0, store.saveCalls)
    }

    @Test
    fun shouldDegradeToAskingAndNotWrite_whenTheRecordsCannotBeRead() = runBlocking {
        store.loadFailure = IllegalStateException("database unavailable")
        val card = listOf(photo("IMG_0001.JPG", strongId = "id-1"))

        val plan = book().reconcile(deviceKey, LegacySyncRecord.NoRecord, enumerate(*card.toTypedArray()))

        assertTrue(plan.ledgerUnreadable)
        assertTrue(plan.newObjects.isEmpty())
        assertEquals(listOf(SyncPendingReason.LEDGER_UNREADABLE), plan.pending.map { it.reason })
        assertEquals(0, store.saveCalls)
    }

    @Test
    fun shouldPropagateTheFailure_whenTheRecordsCannotBeWritten() {
        store.writeFailure = IllegalStateException("disk full")

        val failure = runCatching {
            runBlocking {
                book().reconcile(
                    deviceKey,
                    LegacySyncRecord.Present(handles = listOf(1)),
                    enumerate(photo("IMG_0001.JPG")),
                )
            }
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
    }

    @Test
    fun shouldPreserveCancellation_whenTheReadIsCancelled() {
        store.loadFailure = kotlinx.coroutines.CancellationException("cancelled")

        val failure = runCatching {
            runBlocking {
                book().reconcile(
                    deviceKey,
                    LegacySyncRecord.Present(handles = listOf(1)),
                    enumerate(photo("IMG_0001.JPG")),
                )
            }
        }.exceptionOrNull()

        assertTrue(failure is kotlinx.coroutines.CancellationException)
    }

}
