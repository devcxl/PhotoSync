package cn.devcxl.photosync.ptp.camera

import java.io.File

import kotlinx.coroutines.runBlocking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

import cn.devcxl.photosync.data.sync.LegacySyncRecord
import cn.devcxl.photosync.data.sync.PtpHandleIdentity
import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.data.sync.ptpHandle
import cn.devcxl.photosync.data.sync.syncDeviceIdentity
import cn.devcxl.photosync.data.sync.withPtpHandle

/**
 * Pins the R100-style session-only handle path: a device with no stable serial must still
 * import photos taken after the session baseline, but it must never read/write the shared
 * persistent ledger, reuse another unit's journal rows, or turn a partial/corrupt snapshot
 * into a trusted baseline.
 */
class SessionHandleBaselineTest : SyncRecordBookFixtures() {

    private fun records(legacy: LegacySyncRecord = LegacySyncRecord.NoRecord) = SessionSyncRecords(
        identity = syncDeviceIdentity(deviceKey, serial = null),
        legacyRecord = legacy,
        book = book(),
        mode = SyncImportMode.HANDLE_AUTOMATIC,
    )

    private fun handle(name: String, handle: Int) = photo(name).withPtpHandle(handle)

    private fun reconcile(
        records: SessionSyncRecords,
        vararg objects: cn.devcxl.photosync.data.sync.SyncObjectDescriptor,
        complete: Boolean = true,
    ) = runBlocking { records.reconcile(enumerate(*objects, complete = complete)) }

    private fun listing(vararg objects: cn.devcxl.photosync.data.sync.SyncObjectDescriptor) =
        CameraObjectListing(
            entries = objects.map { CameraDirectoryEntry(it, CameraMediaKind.JPEG) },
            complete = true,
        )

    @Test
    fun shouldBaselineTheFirstCompleteSnapshot_withoutReadingOrWritingTheLedger() {
        val records = records()

        val prepared = runBlocking { records.prepare() }
        val plan = reconcile(records, handle("IMG_0001.JPG", 1), handle("IMG_0002.JPG", 2))

        assertTrue(prepared.checkable)
        assertEquals(2, plan.baseline.size)
        assertTrue(plan.alreadyKnown.isEmpty())
        assertTrue(plan.newObjects.isEmpty())
        assertTrue(plan.pending.isEmpty())
        assertEquals(0, store.loadCalls)
        assertEquals(0, store.saveCalls)
        assertEquals(null, store.ledger(deviceKey))
        assertTrue(records.sessionHandleAutomatic)
        assertTrue(records.importAllowed)
    }

    @Test
    fun shouldImportOnlyHandlesAddedAfterTheSessionBaseline() {
        val records = records()
        reconcile(records, handle("IMG_0001.JPG", 1))

        val next = reconcile(records, handle("IMG_0001.JPG", 1), handle("IMG_0002.JPG", 2))

        assertEquals(listOf("IMG_0001.JPG"), next.alreadyKnown.map { it.descriptor.fileName })
        assertEquals(listOf("IMG_0002.JPG"), next.newObjects.map { it.descriptor.fileName })
        assertTrue(next.pending.isEmpty())
    }

    @Test
    fun shouldDedupeInTheSessionOnlyAfterASuccessfulImport() = runBlocking {
        val records = records()
        reconcile(records, handle("IMG_0001.JPG", 1))
        val first = reconcile(records, handle("IMG_0001.JPG", 1), handle("IMG_0002.JPG", 2))
        assertEquals(listOf("IMG_0002.JPG"), first.newObjects.map { it.descriptor.fileName })

        assertTrue(records.recordImported(first.newObjects))

        val after = reconcile(records, handle("IMG_0001.JPG", 1), handle("IMG_0002.JPG", 2))
        assertTrue(after.newObjects.isEmpty())
        assertEquals(2, after.alreadyKnown.size)
        assertEquals(0, store.loadCalls)
        assertEquals(0, store.saveCalls)
    }

    @Test
    fun shouldStartAFreshBaseline_whenTheSessionIsDiscardedAndReconnected() = runBlocking {
        val firstSession = records()
        reconcile(firstSession, handle("IMG_0001.JPG", 1))
        val newObject = reconcile(firstSession, handle("IMG_0001.JPG", 1), handle("IMG_0002.JPG", 2))
        assertTrue(firstSession.recordImported(newObject.newObjects))

        val secondSession = records()
        assertNotEquals(firstSession.deviceKey, secondSession.deviceKey)
        val afterReconnect = reconcile(
            secondSession,
            handle("IMG_0001.JPG", 1),
            handle("IMG_0002.JPG", 2),
        )

        assertEquals(2, afterReconnect.baseline.size)
        assertTrue(afterReconnect.newObjects.isEmpty())
        assertEquals(0, store.loadCalls)
        assertEquals(0, store.saveCalls)
    }

    @Test
    fun shouldKeepTheLegacyAttribution_andUseASessionScopedJournalKey() {
        val first = records()
        val second = records()

        assertEquals(deviceKey, first.attributionKey)
        assertNotEquals(deviceKey, first.deviceKey)
        assertTrue(first.deviceKey.startsWith("session-only:"))
        assertNotEquals(first.deviceKey, second.deviceKey)
    }

    @Test
    fun shouldNotDecideAnything_fromAPartialSnapshot() {
        val records = records()

        val partial = reconcile(records, handle("IMG_0001.JPG", 1), complete = false)
        assertTrue(partial.baseline.isEmpty())
        assertTrue(partial.newObjects.isEmpty())
        assertTrue(partial.alreadyKnown.isEmpty())

        val complete = reconcile(
            records,
            handle("IMG_0001.JPG", 1),
            handle("IMG_0002.JPG", 2),
        )
        // The object that was missing from the partial scan is part of the baseline, not new.
        assertEquals(2, complete.baseline.size)
        assertTrue(complete.newObjects.isEmpty())
    }

    @Test
    fun shouldNotImportFromAPartialSnapshot_afterTheBaseline() {
        val records = records()
        reconcile(records, handle("IMG_0001.JPG", 1))

        val partial = reconcile(
            records,
            handle("IMG_0001.JPG", 1),
            handle("IMG_0002.JPG", 2),
            complete = false,
        )
        assertTrue(partial.newObjects.isEmpty())

        val complete = reconcile(records, handle("IMG_0001.JPG", 1), handle("IMG_0002.JPG", 2))
        assertEquals(listOf("IMG_0002.JPG"), complete.newObjects.map { it.descriptor.fileName })
    }

    @Test
    fun shouldNotUseStrongIdsOrOldPendingRows_asTheBaseline() {
        seed(pending = listOf(queued(key("IMG_0001.JPG"))))
        val records = records()

        val strongOnly = photo("IMG_0001.JPG", strongId = "id-1")
        val first = reconcile(records, strongOnly, handle("IMG_0002.JPG", 2))

        assertEquals(listOf("IMG_0002.JPG"), first.baseline.map { it.descriptor.fileName })
        assertTrue(first.newObjects.isEmpty())
        assertEquals(0, store.loadCalls)
        assertEquals(0, store.saveCalls)

        val next = reconcile(
            records,
            photo("IMG_0001.JPG", strongId = "id-1"),
            handle("IMG_0002.JPG", 2),
            handle("IMG_0003.JPG", 3),
        )
        assertEquals(listOf("IMG_0003.JPG"), next.newObjects.map { it.descriptor.fileName })
        assertFalse(store.ledger(deviceKey)?.entries.orEmpty().any { it.key.descriptor.fileName == "IMG_0001.JPG" })
    }

    @Test
    fun shouldImportTheFirstPhoto_whenTheCardWasEmpty() {
        for (legacy in listOf(
            LegacySyncRecord.NoRecord,
            LegacySyncRecord.Empty,
            LegacySyncRecord.Present(handles = listOf(7, 8)),
            LegacySyncRecord.Corrupt("invalid_token"),
        )) {
            val records = records(legacy)
            val empty = reconcile(records)
            assertEquals(legacy, empty.legacy)
            assertTrue(empty.baseline.isEmpty())
            assertTrue(empty.newObjects.isEmpty())

            val firstPhoto = reconcile(records, handle("IMG_0001.JPG", 1))
            assertEquals("first photo must be new for $legacy", 1, firstPhoto.newObjects.size)
            assertEquals(1, firstPhoto.newObjects.single().descriptor.ptpHandle)
        }
    }

    @Test
    fun shouldBaselineInsteadOfDownloading_whenTheLegacyRecordIsCorrupt() {
        val records = records(LegacySyncRecord.Corrupt("read_failed"))

        val first = reconcile(records, handle("IMG_0001.JPG", 1), handle("IMG_0002.JPG", 2))
        assertTrue(first.newObjects.isEmpty())
        assertEquals(2, first.baseline.size)

        val next = reconcile(
            records,
            handle("IMG_0001.JPG", 1),
            handle("IMG_0002.JPG", 2),
            handle("IMG_0003.JPG", 3),
        )
        assertEquals(listOf("IMG_0003.JPG"), next.newObjects.map { it.descriptor.fileName })
    }

    @Test
    fun shouldNotTrustAnEmptySnapshotAsAnAlreadyImportedCard() {
        val records = records(LegacySyncRecord.Present(handles = listOf(1, 2)))

        val empty = reconcile(records)
        assertTrue(empty.baseline.isEmpty())
        assertTrue(empty.alreadyKnown.isEmpty())

        // Old handles 1/2 are not a memory baseline; a new photo with handle 1 must import.
        val firstPhoto = reconcile(records, handle("IMG_0001.JPG", 1))
        assertEquals(1, firstPhoto.newObjects.size)
    }

    @Test
    fun shouldRecordSuccessInMemory_forStrongKeysWithoutInventingAHandle() = runBlocking {
        val records = records()
        reconcile(records, handle("IMG_0001.JPG", 1))
        val strongOnly = SyncRecordKey(photo("IMG_0002.JPG", strongId = "id-2"))

        assertTrue(records.recordImported(listOf(strongOnly)))

        // A strongId is not a handle and never enters the baseline.
        val plan = reconcile(records, photo("IMG_0002.JPG", strongId = "id-2"))
        assertTrue(plan.newObjects.isEmpty())
        assertTrue(plan.alreadyKnown.isEmpty())
        assertEquals(0, store.saveCalls)
    }

    @Test
    fun shouldKeepTheOldConfirmationQueueOutOfTheSessionPath() {
        seed(pending = listOf(queued(key("IMG_0001.JPG"))))
        val records = records()

        val plan = reconcile(records, handle("IMG_0001.JPG", 1))

        assertEquals(1, plan.baseline.size)
        assertTrue(plan.pending.isEmpty())
        // The session path never reads the pending rows it must not use.
        assertEquals(0, store.loadCalls)
        assertEquals(0, store.saveCalls)
    }

    @Test
    fun shouldImportANewHandleInTheSession_andStartFreshAfterReconnect() = runBlocking {
        val directory = File.createTempFile("r100-session", "").let { probe ->
            probe.delete()
            probe.mkdirs()
            probe
        }
        try {
            val records = records()
            val initial = enumerate(handle("IMG_0001.JPG", 1))
            val source = ScriptedCameraObjectSource().apply {
                enqueue(listing(handle("IMG_0001.JPG", 1)))
                enqueue(listing(handle("IMG_0001.JPG", 1), handle("IMG_0002.JPG", 2)))
            }
            val ingest = RecordingCameraPhotoIngest()
            val journal = InMemoryCameraImportJournal()
            val loop = IncrementalJpegImportLoop(
                source = source,
                records = records,
                ingest = ingest,
                journal = journal,
                downloadDirectory = { directory },
            )
            loop.seed(initial, records.reconcile(initial))

            val baseline = loop.pollOnce()
            val afterNewPhoto = loop.pollOnce()

            assertTrue(baseline.imported.isEmpty())
            assertEquals(listOf("IMG_0002.JPG"), afterNewPhoto.imported.map { it.descriptor.fileName })
            assertEquals(listOf("IMG_0002.JPG"), ingest.calls.map { it.descriptor.fileName })
            assertTrue(journal.snapshot.isEmpty())
            assertEquals(0, store.loadCalls)
            assertEquals(0, store.saveCalls)

            // Disconnect/reconnect is a new SessionSyncRecords: the same card is baselined
            // again and nothing is downloaded, so the previous session cannot leak a baseline.
            val reconnected = records()
            val reconnectSource = ScriptedCameraObjectSource().apply {
                enqueue(listing(handle("IMG_0001.JPG", 1), handle("IMG_0002.JPG", 2)))
            }
            val reconnectIngest = RecordingCameraPhotoIngest()
            val reconnectLoop = IncrementalJpegImportLoop(
                source = reconnectSource,
                records = reconnected,
                ingest = reconnectIngest,
                journal = InMemoryCameraImportJournal(),
                downloadDirectory = { directory },
            )
            reconnectLoop.seed(
                enumerate(handle("IMG_0001.JPG", 1), handle("IMG_0002.JPG", 2)),
                reconnected.reconcile(
                    enumerate(handle("IMG_0001.JPG", 1), handle("IMG_0002.JPG", 2)),
                ),
            )
            val reconnectResult = reconnectLoop.pollOnce()

            assertTrue(reconnectResult.imported.isEmpty())
            assertTrue(reconnectIngest.calls.isEmpty())
            assertTrue(reconnectSource.downloaded.isEmpty())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun shouldKeepAnUnfinishedJournalTaskInsideItsOwnSession() = runBlocking {
        val directory = File.createTempFile("r100-journal", "").let { probe ->
            probe.delete()
            probe.mkdirs()
            probe
        }
        try {
            val first = records()
            val initial = enumerate(handle("IMG_0001.JPG", 1))
            val source = ScriptedCameraObjectSource().apply {
                enqueue(listing(handle("IMG_0001.JPG", 1)))
                enqueue(listing(handle("IMG_0001.JPG", 1), handle("IMG_0002.JPG", 2)))
            }
            val journal = InMemoryCameraImportJournal()
            val loop = IncrementalJpegImportLoop(
                source = source,
                records = first,
                ingest = RecordingCameraPhotoIngest().apply { failure = true },
                journal = journal,
                downloadDirectory = { directory },
            )
            loop.seed(initial, first.reconcile(initial))
            loop.pollOnce()
            val failed = loop.pollOnce()

            assertEquals(listOf("IMG_0002.JPG"), failed.failed.map { it.descriptor.fileName })
            val job = journal.snapshot.single()
            assertEquals(first.deviceKey, job.deviceKey)
            assertEquals(CameraImportJobState.FILE_READY, job.state)

            val second = records()
            assertNotEquals(first.deviceKey, second.deviceKey)
            assertTrue(journal.jobs(second.deviceKey).isEmpty())
            assertEquals(1, journal.jobs(first.deviceKey).size)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun shouldNotDownloadEitherObject_whenTheSessionSnapshotHasADuplicateHandle() {
        val records = records()
        val conflict = listOf(handle("IMG_0001.JPG", 7), handle("IMG_0002.JPG", 7))

        val first = reconcile(records, *conflict.toTypedArray())
        assertEquals(2, first.baseline.size)
        assertTrue(first.newObjects.isEmpty())

        val unique = reconcile(records, handle("IMG_0001.JPG", 7))
        assertTrue(unique.newObjects.isEmpty())
        assertEquals(1, unique.alreadyKnown.size)
    }

    @Test
    fun shouldNeverImportWeakObjects_inTheAutomaticHandleSession() = runBlocking {
        val directory = File.createTempFile("handle-weak", "").let { probe ->
            probe.delete()
            probe.mkdirs()
            probe
        }
        try {
            val records = records()
            val initial = enumerate(handle("IMG_0001.JPG", 1))
            val source = ScriptedCameraObjectSource().apply {
                enqueue(listing(handle("IMG_0001.JPG", 1), photo("IMG_0002.JPG")))
                enqueue(
                    listing(
                        handle("IMG_0001.JPG", 1),
                        photo("IMG_0002.JPG"),
                        handle("IMG_0003.JPG", 3),
                    ),
                )
            }
            val ingest = RecordingCameraPhotoIngest()
            val loop = IncrementalJpegImportLoop(
                source = source,
                records = records,
                ingest = ingest,
                journal = InMemoryCameraImportJournal(),
                downloadDirectory = { directory },
            )
            loop.seed(initial, records.reconcile(initial))

            val weakOnly = loop.pollOnce()
            val withHandle = loop.pollOnce()

            assertTrue(weakOnly.imported.isEmpty())
            assertEquals(listOf("IMG_0003.JPG"), withHandle.imported.map { it.descriptor.fileName })
            assertEquals(listOf("IMG_0003.JPG"), ingest.calls.map { it.descriptor.fileName })
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun shouldKeepOverlappingHandlesInDifferentStoragesDistinct_inTheSessionBaseline() = runBlocking {
        val firstCard = "/store_00010001"
        val secondCard = "/store_00010002"
        fun scoped(handle: Int, storageKey: String) = SyncObjectDescriptor(
            storageKey = storageKey,
            strongId = PtpHandleIdentity.strongId(handle),
        )
        val records = records()

        val baseline = reconcile(records, scoped(1, firstCard), scoped(1, secondCard))
        assertEquals(2, baseline.baseline.size)
        assertTrue(baseline.newObjects.isEmpty())

        val afterFirstCardNew = reconcile(
            records,
            scoped(1, firstCard),
            scoped(2, firstCard),
            scoped(1, secondCard),
        )
        assertEquals(
            listOf(firstCard to 2),
            afterFirstCardNew.newObjects.map { it.descriptor.storageKey to it.descriptor.ptpHandle },
        )
        assertTrue(records.recordImported(afterFirstCardNew.newObjects))

        val afterSecondCardNew = reconcile(
            records,
            scoped(1, firstCard),
            scoped(2, firstCard),
            scoped(1, secondCard),
            scoped(2, secondCard),
        )
        assertEquals(
            listOf(secondCard to 2),
            afterSecondCardNew.newObjects.map { it.descriptor.storageKey to it.descriptor.ptpHandle },
        )
    }

    @Test
    fun shouldForgetADeletedHandleInTheSessionBaseline() = runBlocking {
        val records = records()
        reconcile(records, handle("IMG_0001.JPG", 1))
        val newObject = reconcile(records, handle("IMG_0001.JPG", 1), handle("IMG_0002.JPG", 2))
        assertTrue(records.recordImported(newObject.newObjects))
        assertTrue(records.recordDeletedHandle(2, "store_00010001"))

        // A reused handle after deletion must be treated as a new object again.
        val reused = reconcile(records, handle("IMG_0001.JPG", 1), handle("IMG_0002.JPG", 2))
        assertEquals(listOf("IMG_0002.JPG"), reused.newObjects.map { it.descriptor.fileName })
        assertNull(records.expectedObjectForHandle(2, "store_00010001"))
    }

    @Test
    fun shouldKeepAnotherStorageHandle_whenForgettingDeletedHandle() = runBlocking {
        fun scoped(handle: Int, storage: String, name: String) = SyncObjectDescriptor(
            storageKey = storage,
            strongId = PtpHandleIdentity.strongId(handle),
            fileName = name,
            sizeBytes = 10,
            modifiedAtEpochSeconds = 10,
        )
        val records = records()
        val baseline = reconcile(records, scoped(2, "/store_00010001", "A.JPG"), scoped(2, "/store_00010002", "B.JPG"))
        assertEquals(2, baseline.baseline.size)
        assertTrue(records.recordImported(baseline.baseline))
        assertTrue(records.recordDeletedHandle(2, "/store_00010001"))

        val reused = reconcile(
            records,
            scoped(2, "/store_00010001", "A.JPG"),
            scoped(2, "/store_00010002", "B.JPG"),
        )
        assertEquals(listOf("/store_00010001"), reused.newObjects.map { it.descriptor.storageKey })
        assertTrue(reused.alreadyKnown.any { it.descriptor.storageKey == "/store_00010002" })
    }

    @Test
    fun shouldLetAStableDeviceKeepThePersistentLedgerPath() {
        val stable = SessionSyncRecords(
            identity = syncDeviceIdentity(deviceKey, serial = "4839201137"),
            legacyRecord = LegacySyncRecord.NoRecord,
            book = book(),
            mode = SyncImportMode.HANDLE_AUTOMATIC,
        )

        assertFalse(stable.sessionHandleAutomatic)
        assertEquals(deviceKey, stable.deviceKey)
        assertTrue(stable.importAllowed)
    }
}
