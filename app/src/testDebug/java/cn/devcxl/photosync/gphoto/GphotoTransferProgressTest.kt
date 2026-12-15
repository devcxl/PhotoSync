package cn.devcxl.photosync.gphoto

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.ptp.interfaces.FileTransferFinishedListener
import cn.devcxl.photosync.ptp.interfaces.FileTransferListener

/**
 * Mirrors the App/MainActivity transfer-state wiring: progress turns the UI transfer state on,
 * and the new-stack completion callback turns it off for every exit.
 */
private class TransferStateTracker {
    @Volatile
    var active: Boolean = false

    val transitions = mutableListOf<Boolean>()
    val finishedOutcomes = mutableListOf<Boolean>()
    val progressCalls = AtomicInteger()

    val progressListener = FileTransferListener { _, _, _ ->
        synchronized(this) {
            progressCalls.incrementAndGet()
            active = true
            transitions += true
        }
    }

    val finishedListener = FileTransferFinishedListener { success ->
        synchronized(this) {
            active = false
            transitions += false
            finishedOutcomes += success
        }
    }
}

class GphotoTransferProgressTest {

    private lateinit var directory: File

    @Before
    fun setUp() {
        directory = File.createTempFile("gphoto-transfer-progress", "").let { probe ->
            probe.delete()
            probe.mkdirs()
            probe
        }
    }

    @After
    fun tearDown() {
        directory.deleteRecursively()
    }

    @Test
    fun shouldEndTransferState_onSuccessfulHandleDownload_andAllowNextTransfer() = runBlocking {
        val access = ScriptedAccess { _, listener ->
            listener?.onProgress(100, 100)
            GphotoDownloadResult.Success(100, 100)
        }
        val state = TransferStateTracker()
        val source = handleSource(access, state)
        listOf("first.jpg", "second.jpg").forEachIndexed { index, name ->
            val key = keyFrom(source)
            val result = source.downloadObject(key, File(directory, name))

            assertTrue(result is cn.devcxl.photosync.ptp.camera.CameraDownloadResult.Complete)
            assertFalse(state.active)
            assertEquals(index + 1, state.progressCalls.get())
            assertEquals(listOf(true, false), state.transitions.takeLast(2))
        }
        assertEquals(listOf(true, false, true, false), state.transitions)
        assertEquals(listOf(true, true), state.finishedOutcomes)
    }

    @Test
    fun shouldEndTransferState_onFailedHandleDownload_andAllowNextTransfer() = runBlocking {
        val results = ArrayDeque(
            listOf(
                GphotoDownloadResult.Failure(
                    code = -7,
                    message = "I/O problem",
                    bytesWritten = 50,
                    stagingFileRemoved = true,
                ),
                GphotoDownloadResult.Success(100, 100),
            ),
        )
        val access = ScriptedAccess { _, listener ->
            listener?.onProgress(50, 100)
            results.removeFirst()
        }
        val state = TransferStateTracker()
        val source = handleSource(access, state)

        val failed = source.downloadObject(keyFrom(source), File(directory, "failed.jpg"))

        assertTrue(failed is cn.devcxl.photosync.ptp.camera.CameraDownloadResult.Failed)
        assertFalse(state.active)
        assertEquals(listOf(true, false), state.transitions)
        assertEquals(listOf(false), state.finishedOutcomes)

        val retried = source.downloadObject(keyFrom(source), File(directory, "retried.jpg"))

        assertTrue(retried is cn.devcxl.photosync.ptp.camera.CameraDownloadResult.Complete)
        assertFalse(state.active)
        assertEquals(listOf(true, false, true, false), state.transitions)
        assertEquals(listOf(false, true), state.finishedOutcomes)
    }

    @Test
    fun shouldEndTransferState_whenHandleDownloadThrows() = runBlocking {
        val access = ScriptedAccess { _, listener ->
            listener?.onProgress(25, 100)
            throw IllegalStateException("native transfer failed")
        }
        val state = TransferStateTracker()
        val source = handleSource(access, state)

        val result = source.downloadObject(keyFrom(source), File(directory, "exception.jpg"))

        assertTrue(result is cn.devcxl.photosync.ptp.camera.CameraDownloadResult.Failed)
        assertFalse(state.active)
        assertEquals(listOf(true, false), state.transitions)
        assertEquals(listOf(false), state.finishedOutcomes)
    }

    @Test
    fun shouldEndTransferState_whenHandleDownloadIsCancelled() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelled = AtomicInteger()
        val access = object : GphotoHandleAccess {
            override fun listObjectHandleRefs(): GphotoObjectHandleRefListing = refListing()

            override fun getObjectHandleDetail(storageId: Long, handle: Long): GphotoObjectHandle =
                row(handle).copy(storageId = storageId)

            override fun downloadByHandle(
                handle: GphotoObjectHandle,
                stagingFile: File,
                listener: GphotoTransferListener?,
            ): GphotoDownloadResult {
                listener?.onProgress(40, 100)
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
                return GphotoDownloadResult.Cancelled(0, true)
            }

            override fun cancelDownload() {
                cancelled.incrementAndGet()
                release.countDown()
            }
        }
        val state = TransferStateTracker()
        val source = GphotoHandleObjectSource(
            handles = access,
            ioDispatcher = Dispatchers.Default,
            transferListener = state.progressListener,
            transferFinishedListener = state.finishedListener,
        )
        val key = keyFrom(source)
        var cancelledByCaller = false
        val job = launch(Dispatchers.Default) {
            try {
                source.downloadObject(key, File(directory, "cancel.jpg"))
            } catch (_: CancellationException) {
                cancelledByCaller = true
            }
        }

        assertTrue(started.await(5, TimeUnit.SECONDS))
        job.cancel()
        job.join()

        assertTrue(cancelledByCaller)
        assertEquals(1, cancelled.get())
        assertFalse(state.active)
        assertEquals(listOf(true, false), state.transitions)
        assertEquals(listOf(false), state.finishedOutcomes)
    }

    @Test
    fun shouldEndTransferState_onEventRunnerSuccessFailureAndCancellation() = runBlocking {
        val state = TransferStateTracker()
        val entry = fileEntry()
        val key = SyncRecordKey(entry.toSyncDescriptor())
        val results = ArrayDeque(
            listOf(
                GphotoDownloadResult.Success(100, 100),
                GphotoDownloadResult.Failure(
                    code = -7,
                    message = "I/O problem",
                    bytesWritten = 50,
                    stagingFileRemoved = true,
                ),
            ),
        )
        val files = ScriptedFiles { _, listener ->
            listener?.onProgress(50, 100)
            results.removeFirst()
        }
        val runner = GphotoDownloadRunner(
            files = files,
            ioDispatcher = Dispatchers.Unconfined,
            transferListener = state.progressListener,
            transferFinishedListener = state.finishedListener,
        )

        val success = runner.download(entry, key, File(directory, "success.jpg"))
        val failure = runner.download(entry, key, File(directory, "failure.jpg"))

        assertTrue(success is GphotoDownloadResult.Success)
        assertTrue(failure is GphotoDownloadResult.Failure)
        assertFalse(state.active)
        assertEquals(listOf(true, false, true, false), state.transitions)
        assertEquals(listOf(true, false), state.finishedOutcomes)

        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelled = AtomicInteger()
        val blockingFiles = object : GphotoFileAccess {
            override fun enumerate(refresh: Boolean): GphotoEnumeration =
                error("must not enumerate")

            override fun download(
                request: GphotoDownloadRequest,
                listener: GphotoTransferListener?,
            ): GphotoDownloadResult {
                listener?.onProgress(40, 100)
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
                return GphotoDownloadResult.Cancelled(0, true)
            }

            override fun cancelDownload() {
                cancelled.incrementAndGet()
                release.countDown()
            }
        }
        val blockingRunner = GphotoDownloadRunner(
            files = blockingFiles,
            ioDispatcher = Dispatchers.Default,
            transferListener = state.progressListener,
            transferFinishedListener = state.finishedListener,
        )
        var cancelledByCaller = false
        val job = launch(Dispatchers.Default) {
            try {
                blockingRunner.download(entry, key, File(directory, "cancel.jpg"))
            } catch (_: CancellationException) {
                cancelledByCaller = true
            }
        }

        assertTrue(started.await(5, TimeUnit.SECONDS))
        job.cancel()
        job.join()

        assertTrue(cancelledByCaller)
        assertEquals(1, cancelled.get())
        assertFalse(state.active)
        assertEquals(listOf(true, false, true, false, true, false), state.transitions)
        assertEquals(listOf(true, false, false), state.finishedOutcomes)
    }

    private fun handleSource(
        access: GphotoHandleAccess,
        state: TransferStateTracker,
    ): GphotoHandleObjectSource = GphotoHandleObjectSource(
        handles = access,
        ioDispatcher = Dispatchers.Unconfined,
        transferListener = state.progressListener,
        transferFinishedListener = state.finishedListener,
    )

    private suspend fun keyFrom(source: GphotoHandleObjectSource): SyncRecordKey =
        SyncRecordKey(source.listObjects().entries.single().descriptor)

    private fun refListing(): GphotoObjectHandleRefListing = GphotoObjectHandleRefListing(
        apiVersion = 1,
        objects = listOf(GphotoObjectHandleRef(handle = 42, storageId = 0x00010001L)),
        complete = true,
        failures = 0,
        firstError = 0,
    )

    private fun row(handle: Long): GphotoObjectHandle {
        val folder = "/store_00010001/DCIM/100CANON"
        val name = "IMG_%04d.JPG".format(handle)
        return GphotoObjectHandle(
            handle = handle,
            storageId = 0x00010001,
            objectFormat = 0x3801,
            flags = 2,
            sizeBytes = 100,
            modifiedEpochSeconds = 1_000,
            folder = folder,
            name = name,
            folderHex = folder.toByteArray(Charsets.UTF_8).toHex(),
            nameHex = name.toByteArray(Charsets.UTF_8).toHex(),
        )
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun fileEntry(): GphotoFileEntry = GphotoFileEntry(
        storageIndex = 0,
        storageLabel = "Card A",
        storageBaseDirectory = "/store_00010001",
        folder = "/store_00010001/DCIM/100CANON",
        name = "IMG_0042.JPG",
        sizeBytes = 100,
        modifiedEpochSeconds = 1_000,
        mimeType = "image/jpeg",
        identity = GphotoObjectIdentity.Unknown(
            GphotoIdentityUnknownReason.NO_STABLE_OBJECT_IDENTIFIER,
        ),
    )

    private inner class ScriptedAccess(
        private val onDownload: (GphotoObjectHandle, GphotoTransferListener?) -> GphotoDownloadResult,
    ) : GphotoHandleAccess {
        override fun listObjectHandleRefs(): GphotoObjectHandleRefListing = refListing()

        override fun getObjectHandleDetail(storageId: Long, handle: Long): GphotoObjectHandle =
            row(handle).copy(storageId = storageId)

        override fun downloadByHandle(
            handle: GphotoObjectHandle,
            stagingFile: File,
            listener: GphotoTransferListener?,
        ): GphotoDownloadResult = onDownload(handle, listener)

        override fun cancelDownload() = Unit
    }

    private class ScriptedFiles(
        private val onDownload: (GphotoDownloadRequest, GphotoTransferListener?) -> GphotoDownloadResult,
    ) : GphotoFileAccess {
        override fun enumerate(refresh: Boolean): GphotoEnumeration = error("must not enumerate")

        override fun download(
            request: GphotoDownloadRequest,
            listener: GphotoTransferListener?,
        ): GphotoDownloadResult = onDownload(request, listener)

        override fun cancelDownload() = Unit
    }
}
