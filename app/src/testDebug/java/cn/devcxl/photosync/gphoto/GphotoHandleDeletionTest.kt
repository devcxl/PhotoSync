package cn.devcxl.photosync.gphoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

import cn.devcxl.photosync.ptp.manager.CameraObjectSnapshot
import cn.devcxl.photosync.ptp.protocol.PtpStatus

/** Pins the debug gateway's safe exact-handle snapshot/storage/delete mapping. */
class GphotoHandleDeletionTest {

    private val storageId = 0x00010001L
    private val folder = "/store_00010001/DCIM/100CANON"

    private fun row(
        handle: Long = 1118,
        name: String = "IMG_1118.CR3",
        size: Long = 100,
        mtime: Long = 1_000,
        format: Int = 0xB108,
        flags: Long = GphotoObjectHandle.FLAG_CARD,
        protection: Int = 0,
        storage: Long = storageId,
    ) = GphotoObjectHandle(
        handle = handle,
        storageId = storage,
        objectFormat = format,
        flags = flags,
        sizeBytes = size,
        modifiedEpochSeconds = mtime,
        folder = folder,
        name = name,
        folderHex = folder.toByteArray().toHex(),
        nameHex = name.toByteArray().toHex(),
        protectionStatus = protection,
    )

    @Test
    fun shouldMapSnapshotDetail_andDeleteOnlyTheCachedExpectedRow() {
        val access = FakeDeleteAccess(rows = listOf(row()))
        val deletion = GphotoHandleDeletion(access) { true }

        val snapshot = deletion.objectSnapshot(1118)
        assertNotNull(snapshot)
        assertEquals(storageId.toInt(), snapshot!!.storageId)
        assertFalse(snapshot.isFolder)
        assertFalse(snapshot.isProtected)
        assertEquals("IMG_1118.CR3", snapshot.name)
        assertEquals(folder, snapshot.folder)
        assertEquals(100L, snapshot.sizeBytes)
        assertEquals(1_000L, snapshot.modifiedEpochSeconds)
        assertEquals(0xB108, snapshot.objectFormat)

        val result = deletion.deleteObject(1118, snapshot)

        assertEquals(PtpStatus.OK, result)
        assertEquals(1, access.deleteCalls)
        assertEquals(row(), access.lastDeleted)
        assertNull(deletion.objectSnapshot(1119))
    }

    @Test
    fun shouldCarryProtectionAndFolderFlags_toTheSnapshot() {
        val protected = row(protection = 1, flags = GphotoObjectHandle.FLAG_CARD or GphotoObjectHandle.FLAG_PROTECTED)
        val access = FakeDeleteAccess(rows = listOf(protected))
        val deletion = GphotoHandleDeletion(access) { true }

        val snapshot = deletion.objectSnapshot(1118)!!

        assertTrue(snapshot.isProtected)
    }

    @Test
    fun shouldRefuseMissingDetail_orPartialListing_forSnapshot() {
        val missing = GphotoHandleDeletion(FakeDeleteAccess(rows = emptyList())) { true }
        assertNull(missing.objectSnapshot(1118))

        val partialAccess = FakeDeleteAccess(rows = listOf(row()), complete = false)
        val partial = GphotoHandleDeletion(partialAccess) { true }
        assertNull(partial.objectSnapshot(1118))
        val partialSnapshot = CameraObjectSnapshot(
            storageId = storageId.toInt(),
            isFolder = false,
            isProtected = false,
            name = "IMG_1118.CR3",
            folder = folder,
            sizeBytes = 100,
            modifiedEpochSeconds = 1_000,
            objectFormat = 0xB108,
        )
        assertTrue(partial.deleteObject(1118, partialSnapshot) != PtpStatus.OK)
        assertEquals(0, partialAccess.deleteCalls)
    }

    @Test
    fun shouldRefuseReservedHandles_andDisabledCapability() {
        val access = FakeDeleteAccess(rows = listOf(row(handle = 0xFFFFFFFEL)))
        val disabled = GphotoHandleDeletion(access) { false }
        val handle = 0xFFFFFFFEL.toInt()

        assertNull(disabled.objectSnapshot(handle))
        assertFalse(disabled.storageAcceptsWrites(storageId.toInt()))
        assertEquals(PtpStatus.OPERATION_NOT_SUPPORTED, disabled.deleteObject(handle))
        assertEquals(0, access.deleteCalls)

        val enabled = GphotoHandleDeletion(access) { true }
        assertEquals(PtpStatus.OPERATION_NOT_SUPPORTED, enabled.deleteObject(0))
        assertEquals(PtpStatus.OPERATION_NOT_SUPPORTED, enabled.deleteObject(-1))
        assertEquals(0, access.deleteCalls)
    }

    @Test
    fun shouldMapEveryNativeDeleteResult_toABlockingPtpStatus() {
        val expected = mapOf(
            GphotoObjectDeleteResult.DELETED to PtpStatus.OK,
            GphotoObjectDeleteResult.NOT_FOUND to PtpStatus.INVALID_OBJECT_HANDLE,
            GphotoObjectDeleteResult.PROTECTED to PtpStatus.OBJECT_WRITE_PROTECTED,
            GphotoObjectDeleteResult.READ_ONLY to PtpStatus.STORE_READ_ONLY,
            GphotoObjectDeleteResult.NOT_SUPPORTED to PtpStatus.OPERATION_NOT_SUPPORTED,
            GphotoObjectDeleteResult.UNKNOWN to PtpStatus.GENERAL_ERROR,
            GphotoObjectDeleteResult.IDENTITY_MISMATCH to PtpStatus.GENERAL_ERROR,
            GphotoObjectDeleteResult.FOLDER to PtpStatus.GENERAL_ERROR,
        )
        for ((native, ptp) in expected) {
            val access = FakeDeleteAccess(rows = listOf(row()), deleteResult = native)
            val deletion = GphotoHandleDeletion(access) { true }
            val snapshot = deletion.objectSnapshot(1118)!!

            assertEquals(native.name, ptp, deletion.deleteObject(1118, snapshot))
            assertEquals("no automatic retry on ${native.name}", 1, access.deleteCalls)
        }
    }

    @Test
    fun shouldNotTreatExceptionsFromNative_asSuccessOrRetry() {
        val access = FakeDeleteAccess(rows = listOf(row()), deleteFailure = IllegalStateException("timeout"))
        val deletion = GphotoHandleDeletion(access) { true }
        val snapshot = deletion.objectSnapshot(1118)!!

        assertEquals(PtpStatus.GENERAL_ERROR, deletion.deleteObject(1118, snapshot))
        assertEquals(1, access.deleteCalls)
    }

    @Test
    fun shouldMapStorageBaseDirectoryToReadOnly_andBeConservativeWhenUnknown() {
        val storage = GphotoStorageInfo(
            label = "Card",
            description = "SD",
            readOnly = false,
            capacityKb = 1,
            freeKb = 1,
            baseDirectory = "/store_00010001",
        )
        val writable = GphotoHandleDeletion(
            FakeDeleteAccess(rows = emptyList(), storages = listOf(storage)),
        ) { true }
        assertTrue(writable.storageAcceptsWrites(0x00010001))
        assertFalse(writable.storageAcceptsWrites(0x00010002))

        val readOnly = GphotoHandleDeletion(
            FakeDeleteAccess(rows = emptyList(), storages = listOf(storage.copy(readOnly = true))),
        ) { true }
        assertFalse(readOnly.storageAcceptsWrites(0x00010001))

        val unknownBase = GphotoHandleDeletion(
            FakeDeleteAccess(rows = emptyList(), storages = listOf(storage.copy(baseDirectory = ""))),
        ) { true }
        assertFalse(unknownBase.storageAcceptsWrites(0x00010001))
    }

    @Test
    fun shouldHandleHighBitHandlesAsUnsigned32BitsInEveryDirection() {
        val highBit = 0xFFFFFFFEL.toInt() // -2 signed, 4294967294 unsigned
        val access = FakeDeleteAccess(rows = listOf(row(handle = 0xFFFFFFFEL)))
        val deletion = GphotoHandleDeletion(access) { true }

        val snapshot = deletion.objectSnapshot(highBit)!!
        assertEquals(PtpStatus.OK, deletion.deleteObject(highBit, snapshot))
        assertEquals(0xFFFFFFFEL, access.detailHandle)
        assertEquals(0xFFFFFFFEL, access.lastDeleted?.handle)
    }

    @Test
    fun shouldFailClosed_whenNoImmutableProofIsProvided_andNeverReResolve() {
        val access = FakeDeleteAccess(rows = listOf(row()))
        val deletion = GphotoHandleDeletion(access) { true }
        val snapshotWithoutProof = CameraObjectSnapshot(
            storageId = storageId.toInt(),
            isFolder = false,
            isProtected = false,
            name = "IMG_1118.CR3",
            folder = folder,
            sizeBytes = 100,
            modifiedEpochSeconds = 1_000,
            objectFormat = 0xB108,
        )

        assertEquals(PtpStatus.GENERAL_ERROR, deletion.deleteObject(1118))
        assertEquals(PtpStatus.GENERAL_ERROR, deletion.deleteObject(1118, snapshotWithoutProof))
        assertEquals(0, access.deleteCalls)
        assertEquals(0, access.detailCalls)
    }

    @Test
    fun shouldKeepConcurrentSnapshotsIndependent_withoutMutableCacheOverwrite() {
        val firstRow = row(mtime = 1_000)
        val secondRow = row(mtime = 2_000)
        val access = FakeDeleteAccess(rows = listOf(firstRow))
        val deletion = GphotoHandleDeletion(access) { true }

        val first = deletion.objectSnapshot(1118)!!
        access.rows = listOf(secondRow)
        val second = deletion.objectSnapshot(1118)!!

        assertEquals(1_000L, first.modifiedEpochSeconds)
        assertEquals(2_000L, second.modifiedEpochSeconds)
        assertEquals(PtpStatus.OK, deletion.deleteObject(1118, first))
        assertEquals(1_000L, access.lastDeleted?.modifiedEpochSeconds)

        assertEquals(PtpStatus.OK, deletion.deleteObject(1118, second))
        assertEquals(2_000L, access.lastDeleted?.modifiedEpochSeconds)
    }

    @Test
    fun shouldRejectReplayAndConcurrentSecondUse_becauseTheProofIsOneTime() {
        val access = FakeDeleteAccess(rows = listOf(row()))
        val deletion = GphotoHandleDeletion(access) { true }
        val snapshot = deletion.objectSnapshot(1118)!!

        assertEquals(PtpStatus.OK, deletion.deleteObject(1118, snapshot))
        assertEquals(1, access.deleteCalls)
        assertEquals(PtpStatus.GENERAL_ERROR, deletion.deleteObject(1118, snapshot))
        assertEquals(1, access.deleteCalls)
    }

    @Test
    fun shouldRejectCrossSessionProof_andGenerationExpiry() {
        val access = FakeDeleteAccess(rows = listOf(row()))
        val first = GphotoHandleDeletion(access) { true }
        val second = GphotoHandleDeletion(access) { true }
        val firstSnapshot = first.objectSnapshot(1118)!!
        val secondSnapshot = second.objectSnapshot(1118)!!

        assertEquals(PtpStatus.GENERAL_ERROR, first.deleteObject(1118, secondSnapshot))
        assertEquals(0, access.deleteCalls)

        val expiringAccess = FakeDeleteAccess(rows = listOf(row()))
        val deletion = GphotoHandleDeletion(expiringAccess) { true }
        val snapshot = deletion.objectSnapshot(1118)!!
        expiringAccess.generation += 1
        assertEquals(PtpStatus.GENERAL_ERROR, deletion.deleteObject(1118, snapshot))
        assertEquals(0, expiringAccess.deleteCalls)
    }

    @Test
    fun shouldAllowOnlyOneConcurrentConsumer_ofTheSameProof() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val gate = java.util.concurrent.CountDownLatch(1)
        val access = FakeDeleteAccess(
            rows = listOf(row()),
            deleteEntered = entered,
            deleteGate = gate,
        )
        val deletion = GphotoHandleDeletion(access) { true }
        val snapshot = deletion.objectSnapshot(1118)!!
        val executor = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val first = executor.submit<Int> { deletion.deleteObject(1118, snapshot) }
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            val second = executor.submit<Int> { deletion.deleteObject(1118, snapshot) }
            assertEquals(
                PtpStatus.GENERAL_ERROR,
                second.get(2, java.util.concurrent.TimeUnit.SECONDS),
            )
            gate.countDown()
            assertEquals(PtpStatus.OK, first.get(2, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(1, access.deleteCalls)
        } finally {
            gate.countDown()
            executor.shutdownNow()
        }
    }

    private class FakeDeleteAccess(
        var rows: List<GphotoObjectHandle>,
        private val complete: Boolean = true,
        private val storages: List<GphotoStorageInfo> = emptyList(),
        private val deleteResult: GphotoObjectDeleteResult = GphotoObjectDeleteResult.DELETED,
        private val deleteFailure: Exception? = null,
        private val deleteEntered: java.util.concurrent.CountDownLatch? = null,
        private val deleteGate: java.util.concurrent.CountDownLatch? = null,
    ) : GphotoDeleteAccess {
        var deleteCalls = 0
        var detailCalls = 0
        var lastDeleted: GphotoObjectHandle? = null
        var detailHandle: Long? = null
        var generation: Long = 7L

        override fun describe(): GphotoSessionInfo = GphotoSessionInfo(
            model = "Test Camera",
            storages = storages,
        )

        override fun listObjectHandleRefs(): GphotoObjectHandleRefListing =
            GphotoObjectHandleRefListing(
                apiVersion = 1,
                objects = rows.map { GphotoObjectHandleRef(it.handle, it.storageId) },
                complete = complete,
                failures = if (complete) 0 else 1,
                firstError = if (complete) 0 else -1,
            )

        override fun getObjectHandleDetail(storageId: Long, handle: Long): GphotoObjectHandle {
            detailCalls++
            detailHandle = handle
            return rows.singleOrNull { it.handle == handle && it.storageId == storageId }
                ?: throw GphotoSessionException(-1, "missing detail")
        }

        override fun deleteObjectByHandle(handle: GphotoObjectHandle): GphotoObjectDeleteResult {
            deleteCalls++
            lastDeleted = handle
            deleteEntered?.countDown()
            deleteGate?.await(2, java.util.concurrent.TimeUnit.SECONDS)
            deleteFailure?.let { throw it }
            return deleteResult
        }

        override fun currentSessionGeneration(): Long = generation

        override fun isActiveGeneration(generation: Long): Boolean =
            generation > 0L && generation == this.generation
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
