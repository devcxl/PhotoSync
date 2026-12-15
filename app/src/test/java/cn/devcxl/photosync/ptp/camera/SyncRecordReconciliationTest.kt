package cn.devcxl.photosync.ptp.camera

import kotlinx.coroutines.runBlocking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

import cn.devcxl.photosync.data.sync.LegacySyncRecord
import cn.devcxl.photosync.data.sync.SyncPendingReason
import cn.devcxl.photosync.data.sync.SyncPendingResolution
import cn.devcxl.photosync.data.sync.SyncRecordEntryKind

/**
 * Pins what a later connect does once the records already know the device.
 *
 * The line this class defends is the evidence one: only a verified identifier may decide an
 * object automatically. A weak tuple — even one this stack recorded itself — never skips a
 * download and never downloads either; it asks. Two objects with the same tuple stay two
 * instances, one card being replaced must not invalidate another storage, and a partial
 * enumeration only adds.
 */
class SyncRecordReconciliationTest : SyncRecordBookFixtures() {

    @Test
    fun shouldNeverTreatARecordedWeakTupleAsKnown_whenTheCameraHasNoIdentifier() = runBlocking {
        val recorded = key("IMG_0001.JPG")
        seed(entries = listOf(entry(recorded, SyncRecordEntryKind.IMPORTED)))

        val plan = book().reconcile(deviceKey, LegacySyncRecord.NoRecord, enumerate(photo("IMG_0001.JPG")))

        assertTrue(plan.alreadyKnown.isEmpty())
        assertTrue(plan.newObjects.isEmpty())
        assertEquals(listOf(SyncPendingReason.INSUFFICIENT_EVIDENCE), plan.pending.map { it.reason })
    }

    @Test
    fun shouldNeverDownloadWeakObjects_whenTheCardHasNoIdentifier() = runBlocking {
        seed(entries = listOf(entry(key("IMG_0001.JPG"), SyncRecordEntryKind.BASELINE)))

        val plan = book().reconcile(
            deviceKey,
            LegacySyncRecord.NoRecord,
            enumerate(photo("IMG_0001.JPG"), photo("IMG_0002.JPG")),
        )

        assertTrue(plan.newObjects.isEmpty())
        assertTrue(plan.alreadyKnown.isEmpty())
        assertEquals(2, plan.pending.size)
        assertTrue(plan.pending.all { it.reason == SyncPendingReason.INSUFFICIENT_EVIDENCE })
    }

    @Test
    fun shouldDecideOnlyTheStrongObjects_whenIdentifiersAndWeakObjectsAreMixed() = runBlocking {
        val knownStrong = key("IMG_0001.JPG", strongId = "id-1")
        val newStrong = key("IMG_0002.JPG", strongId = "id-2")
        val weak = key("IMG_0003.JPG")
        seed(entries = listOf(entry(knownStrong, SyncRecordEntryKind.IMPORTED)))

        val plan = book().reconcile(
            deviceKey,
            LegacySyncRecord.Present(handles = List(3) { it + 1 }),
            enumerate(
                photo("IMG_0001.JPG", strongId = "id-1"),
                photo("IMG_0002.JPG", strongId = "id-2"),
                photo("IMG_0003.JPG"),
            ),
        )

        assertEquals(listOf(knownStrong), plan.alreadyKnown)
        assertEquals(listOf(newStrong), plan.newObjects)
        assertEquals(listOf(SyncPendingReason.INSUFFICIENT_EVIDENCE), plan.pending.map { it.reason })
    }

    @Test
    fun shouldAskInsteadOfDownloading_whenOnlyAWeakRecordPredatesTheIdentifier() = runBlocking {
        // The camera hid its identifier before and exposes one now; the tuple is all we have.
        seed(entries = listOf(entry(key("IMG_0001.JPG"), SyncRecordEntryKind.BASELINE)))

        val plan = book().reconcile(
            deviceKey,
            LegacySyncRecord.Present(handles = List(1) { it + 1 }),
            enumerate(photo("IMG_0001.JPG", strongId = "id-1")),
        )

        assertTrue(plan.newObjects.isEmpty())
        assertTrue(plan.alreadyKnown.isEmpty())
        assertEquals(listOf(SyncPendingReason.INSUFFICIENT_EVIDENCE), plan.pending.map { it.reason })
    }

    @Test
    fun shouldKeepTwoObjectsWithTheSameTupleApart_whenTheCardShowsBoth() = runBlocking {
        val descriptor = photo("IMG_0001.JPG")

        val first = book().reconcile(
            deviceKey,
            LegacySyncRecord.Present(handles = List(2) { it + 1 }),
            enumerate(descriptor, descriptor),
        )

        assertEquals(listOf(0, 1), first.pending.map { it.key.occurrenceIndex })
        assertEquals(2, requireNotNull(ledger()).pending.size)

        val resolution = SyncPendingResolution(first.pending.first(), SyncRecordEntryKind.MARKED_HANDLED)
        book().resolvePending(deviceKey, listOf(resolution), enumerate(descriptor, descriptor))

        assertEquals(listOf(1), requireNotNull(ledger()).pending.map { it.key.occurrenceIndex })
        // Resolving one leaves the other queued, and the queue does not grow on the next scan.
        val second = book(now = 2_000L).reconcile(
            deviceKey,
            LegacySyncRecord.Present(handles = List(2) { it + 1 }),
            enumerate(descriptor, descriptor),
        )
        assertEquals(listOf(0, 1), second.pending.map { it.key.occurrenceIndex })
        assertEquals(2, requireNotNull(ledger()).pending.size)
    }

    @Test
    fun shouldNotInvalidateAnotherStorage_whenOneCardsContentWasReplaced() = runBlocking {
        val otherStorage = key("IMG_0100.JPG", storage = "store_00020002", strongId = "id-b")
        seed(
            entries = listOf(
                entry(key("IMG_0001.JPG", storage = "store_00010001", strongId = "id-a")),
                entry(otherStorage),
            ),
        )

        val plan = book().reconcile(
            deviceKey,
            LegacySyncRecord.Present(handles = List(2) { it + 1 }),
            enumerate(
                photo("IMG_0009.JPG", storage = "store_00010001", strongId = "id-new"),
                photo("IMG_0100.JPG", storage = "store_00020002", strongId = "id-b"),
            ),
        )

        assertTrue(plan.scopeChanged)
        assertEquals(listOf(otherStorage), plan.alreadyKnown)
        assertTrue(plan.newObjects.isEmpty())
        assertEquals(listOf(SyncPendingReason.SCOPE_CHANGED), plan.pending.map { it.reason })

        val entries = requireNotNull(ledger()).entries.associateBy { it.key.descriptor.strongId }
        assertEquals(true, entries["id-a"]?.stale)
        assertEquals(false, entries["id-b"]?.stale)
    }

    @Test
    fun shouldOnlyAdd_whenTheEnumerationIsPartial() = runBlocking {
        val visible = key("IMG_0001.JPG", strongId = "id-1")
        val unseen = key("IMG_0002.JPG", strongId = "id-2")
        seed(entries = listOf(entry(visible), entry(unseen)))

        val plan = book().reconcile(
            deviceKey,
            LegacySyncRecord.Present(handles = List(2) { it + 1 }),
            enumerate(photo("IMG_0001.JPG", strongId = "id-1"), complete = false),
        )

        assertFalse(plan.scopeChanged)
        assertEquals(listOf(visible), plan.alreadyKnown)
        assertTrue(requireNotNull(ledger()).entries.none { it.stale })
        assertEquals(2, requireNotNull(ledger()).entries.size)
    }

    @Test
    fun shouldNotLoseQueuedItems_whenTheEnumerationIsPartial() = runBlocking {
        val queuedElsewhere = queued(key("IMG_0002.JPG"), SyncPendingReason.SCOPE_CHANGED)
        seed(
            entries = listOf(entry(key("IMG_0001.JPG", strongId = "id-1"))),
            pending = listOf(queuedElsewhere),
        )

        book().reconcile(
            deviceKey,
            LegacySyncRecord.Present(handles = List(2) { it + 1 }),
            enumerate(photo("IMG_0001.JPG", strongId = "id-1"), complete = false),
        )

        assertEquals(
            listOf(queuedElsewhere.key),
            requireNotNull(ledger()).pending.map { it.key },
        )
    }
}
