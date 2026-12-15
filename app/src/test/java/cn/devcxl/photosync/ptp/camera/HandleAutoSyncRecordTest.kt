package cn.devcxl.photosync.ptp.camera

import kotlinx.coroutines.runBlocking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

import cn.devcxl.photosync.data.sync.LegacySyncRecord
import cn.devcxl.photosync.data.sync.PtpHandleIdentity
import cn.devcxl.photosync.data.sync.SyncIdentityEvidence
import cn.devcxl.photosync.data.sync.SyncLedger
import cn.devcxl.photosync.data.sync.SyncLedgerEntry
import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncRecordEntryKind
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.data.sync.SyncRecordsUnreadableReason
import cn.devcxl.photosync.data.sync.ptpHandle
import cn.devcxl.photosync.data.sync.withPtpHandle

/**
 * Pins the real-handle automatic rules selected by the debug gateway.
 *
 * The old stack's read-only `syncIdList` is migrated into the new ledger; the first complete
 * scan is a baseline that downloads nothing; a partial scan is never persisted; and a
 * reconnect imports only handles the ledger does not know. There is no pending queue in this
 * mode, and a path/name is never accepted as a handle.
 */
class HandleAutoSyncRecordTest : SyncRecordBookFixtures() {

    private fun cameraObject(name: String, handle: Int) =
        photo(name).withPtpHandle(handle)

    private fun canonical(handle: Int, storageKey: String = "/store_00010001") =
        SyncObjectDescriptor(
            storageKey = storageKey,
            strongId = PtpHandleIdentity.strongId(handle),
        )

    private fun reconcile(
        legacy: LegacySyncRecord,
        enumeration: CameraEnumeration,
        identityStable: Boolean = true,
    ) = runBlocking {
        book().reconcile(
            deviceKey = deviceKey,
            legacy = legacy,
            enumeration = enumeration,
            identityStable = identityStable,
            mode = SyncImportMode.HANDLE_AUTOMATIC,
        )
    }

    @Test
    fun shouldUseTheCanonicalScopedHandleDescriptor_forBaselineAndLedgerKeys() {
        val card = listOf(canonical(1), canonical(2))

        val plan = reconcile(LegacySyncRecord.NoRecord, enumerate(*card.toTypedArray()))

        assertEquals(listOf(1, 2), plan.baseline.map { it.descriptor.ptpHandle })
        assertTrue(plan.baseline.all {
            it.descriptor.storageKey == "/store_00010001" &&
                it.descriptor.folder == null &&
                it.descriptor.fileName == null &&
                it.descriptor.sizeBytes == null &&
                it.descriptor.modifiedAtEpochSeconds == null &&
                it.descriptor == canonical(requireNotNull(it.descriptor.ptpHandle))
        })
        assertTrue(plan.newObjects.isEmpty())
        val stored = requireNotNull(ledger())
        assertEquals(card.toSet(), stored.entries.map { it.key.descriptor }.toSet())
        // The same canonical scoped row writes the same durable row key on every pass.
        assertEquals(
            SyncRecordKey(canonical(1)),
            stored.entries.single { it.key.descriptor.ptpHandle == 1 }.key,
        )
    }

    @Test
    fun shouldKeepAnExistingMetadataLedgerReadable_whenCanonicalScopedRowsArrive() {
        val oldEntry = SyncLedgerEntry(
            key = SyncRecordKey(
                SyncObjectDescriptor(
                    storageKey = "/store_00010001",
                    strongId = PtpHandleIdentity.strongId(1),
                    folder = "/store_00010001/DCIM/100CANON",
                    fileName = "IMG_0001.JPG",
                    sizeBytes = 1_000,
                    modifiedAtEpochSeconds = 500,
                ),
            ),
            kind = SyncRecordEntryKind.IMPORTED,
            recordedAt = 10,
            source = "incremental_import",
        )
        val legacyScopedEntry = SyncLedgerEntry(
            key = SyncRecordKey(PtpHandleIdentity.descriptor(3)),
            kind = SyncRecordEntryKind.BASELINE,
            recordedAt = 10,
            source = "legacy_handle_migration",
        )
        store.seed(
            SyncLedger(
                deviceKey = deviceKey,
                baselineEstablished = true,
                entries = listOf(oldEntry, legacyScopedEntry),
            ),
        )

        val plan = reconcile(
            LegacySyncRecord.NoRecord,
            enumerate(canonical(1), canonical(2), canonical(3)),
        )

        assertEquals(listOf(1, 3), plan.alreadyKnown.map { it.descriptor.ptpHandle })
        assertEquals(listOf(2), plan.newObjects.map { it.descriptor.ptpHandle })
        assertTrue(plan.baseline.isEmpty())
        assertFalse(plan.scopeChanged)
        val stored = requireNotNull(ledger())
        val old = stored.entries.single { it.key.descriptor.ptpHandle == 1 }
        assertFalse(old.stale)
        assertEquals("IMG_0001.JPG", old.key.descriptor.fileName)
    }

    @Test
    fun shouldBaselineASwappedCardInsteadOfDownloadingIt_withCanonicalScopedRows() {
        reconcile(
            LegacySyncRecord.NoRecord,
            enumerate(canonical(1), canonical(2)),
        )

        val swapped = reconcile(
            LegacySyncRecord.NoRecord,
            enumerate(canonical(101), canonical(102)),
        )

        assertEquals(listOf(101, 102), swapped.baseline.map { it.descriptor.ptpHandle })
        assertTrue(swapped.newObjects.isEmpty())
        assertTrue(swapped.scopeChanged)
        val stored = requireNotNull(ledger())
        assertTrue(stored.entries.filter { it.key.descriptor.ptpHandle in listOf(1, 2) }.all { it.stale })
        assertTrue(stored.entries.filter { it.key.descriptor.ptpHandle in listOf(101, 102) }.none { it.stale })
    }

    @Test
    fun shouldSeparateOverlappingHandlesByStorage_andBaselineOnlyTheSwappedCard() {
        val firstCard = "/store_00010001"
        val secondCard = "/store_00010002"
        val initial = listOf(
            canonical(1, firstCard),
            canonical(2, firstCard),
            canonical(1, secondCard),
            canonical(2, secondCard),
        )
        val baseline = reconcile(LegacySyncRecord.NoRecord, enumerate(*initial.toTypedArray()))
        assertEquals(4, baseline.baseline.size)
        assertTrue(baseline.newObjects.isEmpty())

        // Overlapping numeric handles on two cards are distinct objects, not conflicts.
        val unchanged = reconcile(LegacySyncRecord.NoRecord, enumerate(*initial.toTypedArray()))
        assertEquals(4, unchanged.alreadyKnown.size)
        assertTrue(unchanged.newObjects.isEmpty())
        assertTrue(unchanged.baseline.isEmpty())
        assertFalse(unchanged.scopeChanged)

        // Replace only the first card; the second card still exposes handles 1 and 2.
        val swapped = reconcile(
            LegacySyncRecord.NoRecord,
            enumerate(
                canonical(101, firstCard),
                canonical(102, firstCard),
                canonical(1, secondCard),
                canonical(2, secondCard),
            ),
        )
        assertEquals(
            listOf(101 to firstCard, 102 to firstCard),
            swapped.baseline.map { it.descriptor.ptpHandle to it.descriptor.storageKey },
        )
        assertEquals(
            listOf(1 to secondCard, 2 to secondCard),
            swapped.alreadyKnown.map { it.descriptor.ptpHandle to it.descriptor.storageKey },
        )
        assertTrue(swapped.newObjects.isEmpty())
        assertTrue(swapped.scopeChanged)
        val stored = requireNotNull(ledger())
        assertTrue(
            stored.entries.filter {
                it.key.descriptor.storageKey == firstCard &&
                    it.key.descriptor.ptpHandle in listOf(1, 2)
            }.all { it.stale },
        )
        assertTrue(
            stored.entries.filter {
                it.key.descriptor.storageKey == secondCard &&
                    it.key.descriptor.ptpHandle in listOf(1, 2)
            }.none { it.stale },
        )
    }

    @Test
    fun shouldBaselineEveryHandleAndImportNothing_whenTheDeviceHasNoRecord() {
        val card = listOf(cameraObject("IMG_0001.JPG", 1), cameraObject("IMG_0002.JPG", 2))

        val plan = reconcile(LegacySyncRecord.NoRecord, enumerate(*card.toTypedArray()))

        assertEquals(card.map { it.fileName }, plan.baseline.map { it.descriptor.fileName })
        assertTrue(plan.alreadyKnown.isEmpty())
        assertTrue(plan.newObjects.isEmpty())
        assertTrue(plan.pending.isEmpty())
        val stored = requireNotNull(ledger())
        assertEquals(2, stored.entries.size)
        assertTrue(stored.entries.all { it.kind == SyncRecordEntryKind.BASELINE })
        assertTrue(stored.pending.isEmpty())
    }

    @Test
    fun shouldNotPersistABaseline_whenTheFirstScanIsIncomplete() {
        val card = listOf(cameraObject("IMG_0001.JPG", 1), cameraObject("IMG_0002.JPG", 2))

        val plan = reconcile(
            LegacySyncRecord.NoRecord,
            enumerate(*card.toTypedArray(), complete = false),
        )

        assertTrue(plan.baseline.isEmpty())
        assertTrue(plan.newObjects.isEmpty())
        assertTrue(plan.alreadyKnown.isEmpty())
        assertNull(store.ledger(deviceKey))
    }

    @Test
    fun shouldNotTreatTheBackfilledObjectsAsNew_whenTheNextScanIsComplete() {
        reconcile(
            LegacySyncRecord.NoRecord,
            enumerate(cameraObject("IMG_0001.JPG", 1), complete = false),
        )

        val complete = reconcile(
            LegacySyncRecord.NoRecord,
            enumerate(cameraObject("IMG_0001.JPG", 1), cameraObject("IMG_0002.JPG", 2)),
        )

        assertEquals(
            listOf("IMG_0001.JPG", "IMG_0002.JPG"),
            complete.baseline.map { it.descriptor.fileName },
        )
        assertTrue(complete.newObjects.isEmpty())
        assertEquals(2, requireNotNull(ledger()).entries.size)
    }

    @Test
    fun shouldMigrateTheOldHandleList_andImportOnlyHandlesItDidNotKnow() {
        val legacy = LegacySyncRecord.Present(handles = listOf(1, 2))
        val card = listOf(
            cameraObject("IMG_0001.JPG", 1),
            cameraObject("IMG_0002.JPG", 2),
            cameraObject("IMG_0003.JPG", 3),
        )

        val plan = reconcile(legacy, enumerate(*card.toTypedArray()))

        assertEquals(listOf("IMG_0001.JPG", "IMG_0002.JPG"), plan.alreadyKnown.map { it.descriptor.fileName })
        assertEquals(listOf("IMG_0003.JPG"), plan.newObjects.map { it.descriptor.fileName })
        assertTrue(plan.baseline.isEmpty())
        assertTrue(plan.pending.isEmpty())
        val stored = requireNotNull(ledger())
        assertEquals(
            setOf(1, 2),
            stored.entries.mapNotNull { it.key.descriptor.ptpHandle }.toSet(),
        )
        assertTrue(stored.entries.all { it.source == "legacy_handle_migration" })
    }

    @Test
    fun shouldImportOnlyNewHandles_whenTheSameDeviceReconnects() {
        val legacy = LegacySyncRecord.Present(handles = listOf(1))
        val first = reconcile(
            legacy,
            enumerate(cameraObject("IMG_0001.JPG", 1), cameraObject("IMG_0002.JPG", 2)),
        )
        assertEquals(listOf("IMG_0002.JPG"), first.newObjects.map { it.descriptor.fileName })
        // Only a successful import writes the ledger entry; a reconcile alone records nothing.
        runBlocking { book().recordImported(deviceKey, first.newObjects) }

        val second = reconcile(
            legacy,
            enumerate(
                cameraObject("IMG_0001.JPG", 1),
                cameraObject("IMG_0002.JPG", 2),
                cameraObject("IMG_0003.JPG", 3),
            ),
        )

        assertEquals(
            listOf("IMG_0001.JPG", "IMG_0002.JPG"),
            second.alreadyKnown.map { it.descriptor.fileName },
        )
        assertEquals(listOf("IMG_0003.JPG"), second.newObjects.map { it.descriptor.fileName })
        assertTrue(second.pending.isEmpty())
    }

    @Test
    fun shouldBaselineTheCardWithoutDownloading_whenTheOldRecordIsEmptyOrCorrupt() {
        val card = listOf(cameraObject("IMG_0001.JPG", 1), cameraObject("IMG_0002.JPG", 2))

        val empty = reconcile(LegacySyncRecord.Empty, enumerate(*card.toTypedArray()))
        assertEquals(2, empty.baseline.size)
        assertTrue(empty.newObjects.isEmpty())
        assertTrue(empty.pending.isEmpty())

        store.ledgers.clear()
        val corrupt = reconcile(
            LegacySyncRecord.Corrupt("invalid_token"),
            enumerate(*card.toTypedArray()),
        )
        assertEquals(2, corrupt.baseline.size)
        assertTrue(corrupt.newObjects.isEmpty())
        assertTrue(corrupt.pending.isEmpty())
    }

    @Test
    fun shouldNeverQueueOrExposePending_whenTheHandleModeIsSelected() = runBlocking {
        val records = SessionSyncRecords(
            identity = cn.devcxl.photosync.data.sync.syncDeviceIdentity(deviceKey, "4839201137"),
            legacyRecord = LegacySyncRecord.Present(handles = listOf(1)),
            book = book(),
            mode = SyncImportMode.HANDLE_AUTOMATIC,
        )

        // The vendor event path calls queuePending directly; it must not create a row.
        assertNull(records.queuePending(cameraObject("IMG_0001.JPG", 1)))
        assertTrue(records.pendingEntries().isEmpty())
        assertEquals(
            0,
            records.resolvePending(emptyList(), enumerate(cameraObject("IMG_0001.JPG", 1))).size,
        )
        assertTrue(records.queueVisibleForManualDecision(enumerate(cameraObject("IMG_0001.JPG", 1))).isEmpty())
    }

    @Test
    fun shouldDropTheOldConfirmationQueue_whenTheHandlePathIsSelected() {
        seed(pending = listOf(queued(key("IMG_0001.JPG"))))

        reconcile(
            LegacySyncRecord.NoRecord,
            enumerate(cameraObject("IMG_0001.JPG", 1), cameraObject("IMG_0002.JPG", 2)),
        )

        val stored = requireNotNull(ledger())
        assertTrue(stored.pending.isEmpty())
        assertTrue(stored.entries.all { it.kind == SyncRecordEntryKind.BASELINE })
    }

    @Test
    fun shouldPersistAnEmptyBaseline_whenTheFirstCompleteCardIsEmpty() {
        val plan = reconcile(LegacySyncRecord.NoRecord, enumerate())

        assertTrue(plan.baseline.isEmpty())
        assertTrue(plan.newObjects.isEmpty())
        assertTrue(plan.pending.isEmpty())
        assertNotNull(store.ledger(deviceKey))

        val firstPhoto = reconcile(
            LegacySyncRecord.NoRecord,
            enumerate(cameraObject("IMG_0001.JPG", 1)),
        )
        assertEquals(listOf("IMG_0001.JPG"), firstPhoto.newObjects.map { it.descriptor.fileName })
    }

    @Test
    fun shouldPersistAnEmptyBaseline_whenTheSyncedOldRecordIsEmpty() {
        val plan = reconcile(LegacySyncRecord.Empty, enumerate())

        assertTrue(plan.baseline.isEmpty())
        assertTrue(plan.newObjects.isEmpty())
        val stored = requireNotNull(store.ledger(deviceKey))
        assertTrue(stored.entries.isEmpty())

        val firstPhoto = reconcile(
            LegacySyncRecord.Empty,
            enumerate(cameraObject("IMG_0001.JPG", 1)),
        )
        assertEquals(1, firstPhoto.newObjects.size)
    }

    @Test
    fun shouldBaselineTheNewCardInsteadOfDownloadingIt_whenEveryRecordedHandleIsGone() {
        val legacy = LegacySyncRecord.Present(handles = listOf(1, 2))
        reconcile(
            legacy,
            enumerate(cameraObject("IMG_0001.JPG", 1), cameraObject("IMG_0002.JPG", 2)),
        )

        val replaced = reconcile(
            legacy,
            enumerate(cameraObject("IMG_0101.JPG", 101), cameraObject("IMG_0102.JPG", 102)),
        )

        assertEquals(listOf("IMG_0101.JPG", "IMG_0102.JPG"), replaced.baseline.map { it.descriptor.fileName })
        assertTrue(replaced.newObjects.isEmpty())
        assertTrue(replaced.scopeChanged)
        assertTrue(replaced.pending.isEmpty())
        val stored = requireNotNull(ledger())
        val oldEntries = stored.entries.filter {
            it.key.descriptor.ptpHandle == 1 || it.key.descriptor.ptpHandle == 2
        }
        assertTrue(oldEntries.all { it.stale })
        assertTrue(stored.entries.any { it.key.descriptor.ptpHandle == 101 && !it.stale })
    }

    @Test
    fun shouldNotDownloadEitherObject_whenTwoVisibleObjectsShareAHandle() {
        val conflict = listOf(
            cameraObject("IMG_0001.JPG", 7),
            cameraObject("IMG_0002.JPG", 7),
        )

        val first = reconcile(LegacySyncRecord.NoRecord, enumerate(*conflict.toTypedArray()))
        assertEquals(2, first.baseline.size)
        assertTrue(first.newObjects.isEmpty())

        val afterUnique = reconcile(
            LegacySyncRecord.NoRecord,
            enumerate(cameraObject("IMG_0001.JPG", 7)),
        )
        assertTrue(afterUnique.newObjects.isEmpty())
        assertEquals(listOf("IMG_0001.JPG"), afterUnique.alreadyKnown.map { it.descriptor.fileName })
    }

    @Test
    fun shouldNotDownloadAConflictingRecordedHandle_again() {
        reconcile(
            LegacySyncRecord.Present(handles = listOf(7)),
            enumerate(cameraObject("IMG_0001.JPG", 7)),
        )

        val conflict = reconcile(
            LegacySyncRecord.Present(handles = listOf(7)),
            enumerate(cameraObject("IMG_0001.JPG", 7), cameraObject("IMG_0002.JPG", 7)),
        )

        assertTrue(conflict.newObjects.isEmpty())
        assertTrue(conflict.baseline.isEmpty())
        assertEquals(2, conflict.alreadyKnown.size)
    }

    @Test
    fun shouldRejectReservedHandles_andNotUseThemAsBaseline() {
        for (handle in listOf(0, -1, 0xffff0001.toInt(), 0xffffc001.toInt())) {
            store.ledgers.clear()
            val plan = reconcile(
                LegacySyncRecord.NoRecord,
                enumerate(cameraObject("IMG_0001.JPG", handle)),
            )
            assertTrue("reserved $handle", plan.baseline.isEmpty())
            assertTrue("reserved $handle", plan.newObjects.isEmpty())
            assertTrue("reserved $handle", plan.pending.isEmpty())
        }
    }

    @Test
    fun shouldNotDuplicateStaleRows_whenTheOriginalCardIsReinserted() {
        val legacy = LegacySyncRecord.Present(handles = listOf(1, 2))
        reconcile(legacy, enumerate(cameraObject("IMG_0001.JPG", 1), cameraObject("IMG_0002.JPG", 2)))
        reconcile(
            legacy,
            enumerate(cameraObject("IMG_0101.JPG", 101), cameraObject("IMG_0102.JPG", 102)),
        )

        reconcile(legacy, enumerate(cameraObject("IMG_0001.JPG", 1), cameraObject("IMG_0002.JPG", 2)))

        val stored = requireNotNull(ledger())
        assertEquals(1, stored.entries.count { it.key.descriptor.ptpHandle == 1 })
        assertEquals(1, stored.entries.count { it.key.descriptor.ptpHandle == 2 })
        assertEquals(1, stored.entries.count { it.key.descriptor.ptpHandle == 101 })
        assertEquals(1, stored.entries.count { it.key.descriptor.ptpHandle == 102 })
        val restored = stored.entries.filter {
            it.key.descriptor.ptpHandle == 1 || it.key.descriptor.ptpHandle == 2
        }
        assertTrue(restored.none { it.stale })
    }

    @Test
    fun shouldIgnoreObjectsWithoutARealHandle_andNeverQueueThem() {
        val pathLookingDescriptor = photo("IMG_0001.JPG", strongId = "IMG_0001.JPG")
        val card = listOf(pathLookingDescriptor, cameraObject("IMG_0002.JPG", 2))

        val plan = reconcile(LegacySyncRecord.NoRecord, enumerate(*card.toTypedArray()))

        assertEquals(listOf("IMG_0002.JPG"), plan.baseline.map { it.descriptor.fileName })
        assertTrue(plan.pending.isEmpty())
        assertEquals(SyncIdentityEvidence.STRONG, pathLookingDescriptor.evidence)
        assertNull(pathLookingDescriptor.ptpHandle)
        assertEquals(1, requireNotNull(ledger()).entries.size)
    }

    @Test
    fun shouldNotReadOrWrite_whenTheDeviceIdentityIsUnstable() {
        val legacy = LegacySyncRecord.Present(handles = listOf(1, 2))

        val plan = reconcile(
            legacy,
            enumerate(cameraObject("IMG_0001.JPG", 1), cameraObject("IMG_0002.JPG", 2)),
            identityStable = false,
        )

        assertTrue(plan.baseline.isEmpty())
        assertTrue(plan.alreadyKnown.isEmpty())
        assertTrue(plan.newObjects.isEmpty())
        assertTrue(plan.pending.isEmpty())
        assertEquals(0, store.loadCalls)
        assertEquals(0, store.saveCalls)
        assertNull(store.ledger(deviceKey))
    }

    @Test
    fun shouldNotOverwriteOrImport_whenTheLedgerIsUnreadable() {
        store.unreadable = SyncRecordsUnreadableReason.UNSUPPORTED_FORMAT

        val plan = reconcile(
            LegacySyncRecord.Present(handles = listOf(1)),
            enumerate(cameraObject("IMG_0001.JPG", 1)),
        )

        assertTrue(plan.ledgerUnreadable)
        assertTrue(plan.baseline.isEmpty())
        assertTrue(plan.newObjects.isEmpty())
        assertTrue(plan.pending.isEmpty())
        assertEquals(0, store.saveCalls)
    }

    @Test
    fun shouldMigrateSignedHighBitHandles_withoutTurningThemIntoPaths() {
        val legacy = LegacySyncRecord.Present(handles = listOf(Int.MIN_VALUE, -2_147_483_646))
        val card = listOf(
            cameraObject("IMG_0001.JPG", Int.MIN_VALUE),
            cameraObject("IMG_0002.JPG", -2_147_483_646),
        )

        val plan = reconcile(legacy, enumerate(*card.toTypedArray()))

        assertEquals(2, plan.alreadyKnown.size)
        assertTrue(plan.newObjects.isEmpty())
        assertEquals(
            setOf(Int.MIN_VALUE, -2_147_483_646),
            requireNotNull(ledger()).entries.mapNotNull { it.key.descriptor.ptpHandle }.toSet(),
        )
    }
}
