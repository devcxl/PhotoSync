package cn.devcxl.photosync.gphoto

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the Kotlin side of the file API: refreshable enumeration, explicit staging-target
 * validation, progress forwarding and cancellation that never waits for the serial session lock.
 */
class GphotoFileAccessTest {

    @Test
    fun shouldAskNativeAgain_whenRefreshIsRequested() {
        val native = FakeFileNative().apply {
            enumerateResponses += enumeration("IMG_0001.JPG")
            enumerateResponses += enumeration("IMG_0002.JPG")
        }
        val runtime = runtime(native)
        runtime.open()

        val first = runtime.enumerate(refresh = true)
        val second = runtime.enumerate(refresh = true)

        assertEquals(listOf("IMG_0001.JPG"), first.entries.map { it.name })
        assertEquals(listOf("IMG_0002.JPG"), second.entries.map { it.name })
        assertEquals(listOf("enumerate:true", "enumerate:true"), native.fileCalls)
    }

    @Test
    fun shouldReuseSnapshot_whenRefreshIsNotRequested() {
        val native = FakeFileNative().apply {
            enumerateResponses += enumeration("IMG_0001.JPG")
        }
        val runtime = runtime(native)
        runtime.open()

        val first = runtime.enumerate(refresh = true)
        val second = runtime.enumerate(refresh = false)

        assertEquals(first, second)
        assertEquals(listOf("enumerate:true"), native.fileCalls)
    }

    @Test
    fun shouldRejectRelativeStagingTarget_beforeCallingNative() {
        val native = FakeFileNative()
        val runtime = runtime(native)
        runtime.open()

        val error = runCatching {
            runtime.download(
                GphotoDownloadRequest(entry(), File("relative-staging.jpg")),
            )
        }.exceptionOrNull()

        assertTrue(error is GphotoSessionException)
        assertTrue(error?.message.orEmpty().contains("absolute"))
        assertTrue(native.fileCalls.isEmpty())
    }

    @Test
    fun shouldRejectTraversalInEntry_beforeCallingNative() {
        val native = FakeFileNative()
        val runtime = runtime(native)
        runtime.open()

        val error = runCatching {
            runtime.download(
                GphotoDownloadRequest(
                    entry(folder = "/DCIM/../private", name = "IMG_0001.JPG"),
                    File("/tmp/opencode/photosync-staging.jpg"),
                ),
            )
        }.exceptionOrNull()

        assertTrue(error is GphotoSessionException)
        assertTrue(native.fileCalls.isEmpty())
    }

    @Test
    fun shouldForwardStagingTargetAndProgressToNative() {
        val native = FakeFileNative().apply {
            downloadResponse = "OK\nbytes=10\ntotal=10\n"
            onDownload = { listener -> listener?.onProgress(5, 10) }
        }
        val runtime = runtime(native)
        runtime.open()
        val progress = mutableListOf<Pair<Long, Long>>()

        val result = runtime.download(
            GphotoDownloadRequest(entry(), File("/tmp/opencode/photosync-staging.jpg")),
        ) { bytes, total -> progress += bytes to total }

        assertEquals(GphotoDownloadResult.Success(10, 10), result)
        assertEquals(listOf(5L to 10L), progress)
        assertEquals(
            listOf("download:/DCIM/100CANON:IMG_0001.JPG:/tmp/opencode/photosync-staging.jpg"),
            native.fileCalls,
        )
    }

    @Test
    fun shouldRejectNestedSessionCall_fromProgressListener() {
        val native = FakeFileNative().apply {
            downloadResponse = "OK\nbytes=10\ntotal=10\n"
            onDownload = { listener -> listener?.onProgress(5, 10) }
        }
        val runtime = runtime(native)
        runtime.open()
        var nestedError: Throwable? = null

        val result = runtime.download(
            GphotoDownloadRequest(entry(), File("/tmp/opencode/photosync-staging.jpg")),
            listener = { _, _ ->
                nestedError = runCatching { runtime.enumerate(refresh = true) }.exceptionOrNull()
            },
        )

        assertTrue(nestedError is GphotoSessionException)
        assertTrue(
            (nestedError as GphotoSessionException).message.orEmpty()
                .contains("transfer is already running"),
        )
        assertEquals(GphotoDownloadResult.Success(10, 10), result)
        assertEquals(
            listOf("download:/DCIM/100CANON:IMG_0001.JPG:/tmp/opencode/photosync-staging.jpg"),
            native.fileCalls,
        )
    }

    @Test
    fun shouldMapNativeFailureWithoutLosingCleanupState() {
        val native = FakeFileNative().apply {
            downloadResponse = "ERROR\ncode=-7\nreason=I/O problem\nbytes=3\ncleanup=failed\n"
        }
        val runtime = runtime(native)
        runtime.open()

        val result = runtime.download(
            GphotoDownloadRequest(entry(), File("/tmp/opencode/photosync-staging.jpg")),
        )

        assertEquals(
            GphotoDownloadResult.Failure(
                code = -7,
                message = "I/O problem",
                bytesWritten = 3,
                stagingFileRemoved = false,
            ),
            result,
        )
    }

    @Test
    fun shouldCancelWithoutWaitingForTheDownloadLock() {
        val native = FakeFileNative().apply {
            downloadEntered = CountDownLatch(1)
            releaseDownload = CountDownLatch(1)
            downloadResponse = "CANCELLED\nbytes=0\ncleanup=ok\n"
        }
        val runtime = runtime(native)
        runtime.open()
        var result: GphotoDownloadResult? = null
        val worker = Thread {
            result = runtime.download(
                GphotoDownloadRequest(entry(), File("/tmp/opencode/photosync-staging.jpg")),
            )
        }

        worker.start()
        assertTrue(native.downloadEntered!!.await(5, TimeUnit.SECONDS))

        runtime.cancelDownload()

        assertEquals(1, native.cancelCalls)
        assertTrue("cancel must not wait for the serial download", worker.isAlive)
        native.releaseDownload!!.countDown()
        worker.join(5_000)

        assertFalse(worker.isAlive)
        assertEquals(GphotoDownloadResult.Cancelled(bytesWritten = 0, stagingFileRemoved = true), result)
    }

    @Test
    fun shouldRejectFileOperations_whenSessionIsNotOpen() {
        val runtime = runtime(FakeFileNative())

        val enumerateError = runCatching { runtime.enumerate(refresh = true) }.exceptionOrNull()
        val downloadError = runCatching {
            runtime.download(
                GphotoDownloadRequest(entry(), File("/tmp/opencode/photosync-staging.jpg")),
            )
        }.exceptionOrNull()

        assertTrue(enumerateError is GphotoSessionException)
        assertTrue(downloadError is GphotoSessionException)
    }

    private fun runtime(native: FakeFileNative): GphotoSessionRuntime {
        val fd = object : GphotoFdHandle {
            override val fd: Int = 9
            override fun close() = Unit
        }
        return GphotoSessionRuntime(GphotoSession(native), fd, "/lib", "/files")
    }

    private fun entry(
        folder: String = "/DCIM/100CANON",
        name: String = "IMG_0001.JPG",
    ) = GphotoFileEntry(
        storageIndex = 0,
        storageLabel = "Card A",
        storageBaseDirectory = "/store_00010001",
        folder = folder,
        name = name,
        sizeBytes = 123,
        modifiedEpochSeconds = 456,
        mimeType = "image/jpeg",
        identity = GphotoObjectIdentity.Unknown(
            GphotoIdentityUnknownReason.NO_STABLE_OBJECT_IDENTIFIER,
        ),
    )

    private fun enumeration(name: String) = """
        OK
        complete=1
        root_fallback=0
        storage=0|Card A|/store_00010001
        file=0|/store_00010001/DCIM/100CANON|$name|123|456|image/jpeg
    """.trimIndent()

    private class FakeFileNative : GphotoSessionNative {
        val fileCalls = mutableListOf<String>()
        val enumerateResponses = ArrayDeque<String>()
        var downloadResponse = "OK\nbytes=0\ntotal=0\n"
        var onDownload: ((GphotoTransferListener?) -> Unit)? = null
        var downloadEntered: CountDownLatch? = null
        var releaseDownload: CountDownLatch? = null
        var cancelCalls = 0

        override fun open(fd: Int, camlibDirectory: String, homeDirectory: String): String =
            "OK\nmodel=Test Camera\nstorage_supported=0\n"

        override fun describe(): String = "OK\nmodel=Test Camera\nstorage_supported=0\n"

        override fun close(): String = "OK\n"

        override fun enumerate(refresh: Boolean): String {
            fileCalls += "enumerate:$refresh"
            return enumerateResponses.removeFirst()
        }

        override fun download(
            folder: String,
            name: String,
            stagingPath: String,
            listener: GphotoTransferListener?,
        ): String {
            fileCalls += "download:$folder:$name:$stagingPath"
            downloadEntered?.countDown()
            releaseDownload?.await(5, TimeUnit.SECONDS)
            onDownload?.invoke(listener)
            return downloadResponse
        }

        override fun cancelDownload(): String {
            cancelCalls += 1
            return "OK\n"
        }
    }
}
