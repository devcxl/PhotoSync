package cn.devcxl.photosync.gphoto

import java.io.File
import java.util.ArrayDeque

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The handle view is re-read on every call in the same open session; it is not the frontend
 * enumeration cache. A later listing must not carry an old handle at the same path.
 */
class GphotoSessionObjectHandlesTest {

    @Test
    fun shouldReenumerateTheActiveSessionWithoutCaching() {
        val native = FakeNative(
            listing(handle = 11, name = "A.JPG"),
            listing(handle = 12, name = "A.JPG"),
        )
        val session = GphotoSession(native)
        session.open(7, "/lib", "/files")

        val first = session.listObjectHandles()
        val second = session.listObjectHandles()

        assertEquals(listOf(11L), first.objects.map { it.handle })
        assertEquals(listOf(12L), second.objects.map { it.handle })
        assertEquals(2, native.listCalls)
        assertFalse(second.objects.any { it.handle == 11L })
    }

    @Test
    fun shouldPassStorageFolderAndRejectUnsupportedVirtualFolder() {
        val native = FakeNative(
            listing(handle = 21, name = "A.JPG"),
            "UNSUPPORTED\nreason=virtual folder is not a card storage\n",
        )
        val session = GphotoSession(native)
        session.open(7, "/lib", "/files")

        val card = session.listObjectHandles("/store_00010001")
        assertEquals(21L, card.objects.single().handle)
        assertEquals("/store_00010001", native.lastFolder)

        val error = runCatching { session.listObjectHandles("/special") }.exceptionOrNull()
        assertTrue(error is GphotoObjectHandlesUnavailableException)
    }

    @Test
    fun shouldRejectHandleListingAfterClose() {
        val native = FakeNative(listing(handle = 1, name = "A.JPG"))
        val session = GphotoSession(native)
        session.open(7, "/lib", "/files")
        session.close()

        val error = runCatching { session.listObjectHandles() }.exceptionOrNull()

        assertTrue(error is GphotoSessionException)
        assertTrue(error?.message.orEmpty().contains("no open camera session"))
    }

    @Test
    fun shouldExposeRuntimeHandleListing_andStreamByExactHandle() {
        val native = FakeNative(listing(handle = 31, name = "A.JPG"))
        val session = GphotoSession(native)
        val runtime = GphotoSessionRuntime(
            session = session,
            fdHandle = object : GphotoFdHandle {
                override val fd: Int = 7
                override fun close() = Unit
            },
            camlibDirectory = "/lib",
            homeDirectory = "/files",
        )
        runtime.open()

        val handle = runtime.listObjectHandles().objects.single()
        val staging = File.createTempFile("handle-download", ".jpg").apply { delete() }
        try {
            val result = runtime.downloadByHandle(handle, staging)

            assertTrue(result is GphotoDownloadResult.Success)
            assertEquals(31L, native.lastDownloadHandle)
            assertEquals(100L, native.lastDownloadSize)
            assertEquals("412e4a5047", native.lastDownloadName)
        } finally {
            staging.delete()
        }
    }

    @Test
    fun shouldRejectZeroByteSuccessAsAFailedHandleDownload() {
        val native = FakeNative(
            listing(handle = 31, name = "A.JPG"),
            downloadFrame = "OK\nbytes=0\ntotal=0\n",
        )
        val session = GphotoSession(native)
        session.open(7, "/lib", "/files")
        val handle = session.listObjectHandles().objects.single()
        val staging = File.createTempFile("handle-download", ".jpg").apply { delete() }
        try {
            // A fake/older bridge may have created an empty target before reporting success.
            staging.writeBytes(ByteArray(0))
            val result = session.downloadByHandle(handle, staging)
            assertTrue(result is GphotoDownloadResult.Failure)
            val failure = result as GphotoDownloadResult.Failure
            assertTrue(failure.message.contains("zero bytes"))
            assertTrue(failure.stagingFileRemoved)
            assertFalse(staging.exists())
        } finally {
            staging.delete()
        }
    }

    @Test
    fun shouldRejectShortSuccessAsAnIntegrityFailure() {
        val native = FakeNative(
            listing(handle = 31, name = "A.JPG"),
            downloadFrame = "OK\nbytes=99\ntotal=100\n",
        )
        val session = GphotoSession(native)
        session.open(7, "/lib", "/files")
        val handle = session.listObjectHandles().objects.single()
        val staging = File.createTempFile("handle-download", ".jpg").apply { delete() }
        try {
            staging.writeBytes(ByteArray(99))
            val result = session.downloadByHandle(handle, staging)
            assertTrue(result is GphotoDownloadResult.Failure)
            val failure = result as GphotoDownloadResult.Failure
            assertTrue(failure.message.contains("does not match"))
            assertEquals(99L, failure.bytesWritten)
            assertTrue(failure.stagingFileRemoved)
            assertFalse(staging.exists())
        } finally {
            staging.delete()
        }
    }

    @Test
    fun shouldRejectInvalidHandleBeforeCallingNativeDownload() {
        val native = FakeNative(listing(handle = 31, name = "A.JPG"))
        val session = GphotoSession(native)
        session.open(7, "/lib", "/files")
        val handle = session.listObjectHandles().objects.single()
        val staging = File.createTempFile("handle-download", ".jpg").apply { delete() }
        try {
            val error = runCatching {
                session.downloadByHandle(handle.copy(handle = 0), staging)
            }.exceptionOrNull()

            assertTrue(error is GphotoSessionException)
            assertEquals(0, native.downloadCalls)
        } finally {
            staging.delete()
        }
    }

    @Test
    fun shouldReturnDownloadFailureWhenHandleNoLongerMatches() {
        val native = FakeNative(
            listing(handle = 31, name = "A.JPG"),
            downloadFrame = "ERROR\ncode=-1\nreason=object handle no longer matches\nbytes=0\ncleanup=ok\n",
        )
        val session = GphotoSession(native)
        session.open(7, "/lib", "/files")
        val handle = session.listObjectHandles().objects.single()
        val staging = File.createTempFile("handle-download", ".jpg").apply { delete() }
        try {
            val result = session.downloadByHandle(handle, staging)
            assertTrue(result is GphotoDownloadResult.Failure)
            assertTrue((result as GphotoDownloadResult.Failure).message.contains("no longer matches"))
        } finally {
            staging.delete()
        }
    }

    private fun listing(handle: Long, name: String): String = """
        OK
        api_version=1
        complete=1
        count=1
        failures=0
        first_error=0
        object=$handle|1|14337|2|100|1700000000|${"/store_00010001/DCIM".toByteArray().toHex()}|${name.toByteArray().toHex()}
    """.trimIndent()

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private class FakeNative(
        vararg frames: String,
        private val downloadFrame: String = "OK\nbytes=100\ntotal=100\n",
    ) : GphotoSessionNative {
        private val pending = ArrayDeque(frames.toList())
        var listCalls = 0
            private set
        var downloadCalls = 0
            private set
        var lastFolder: String? = null
            private set
        var lastDownloadHandle: Long? = null
            private set
        var lastDownloadSize: Long? = null
            private set
        var lastDownloadName: String? = null
            private set

        override fun open(fd: Int, camlibDirectory: String, homeDirectory: String): String =
            "OK\nmodel=Handle Camera\nstorage_supported=0\n"

        override fun describe(): String = "OK\nmodel=Handle Camera\nstorage_supported=0\n"

        override fun close(): String = "OK\n"

        override fun listObjectHandles(storageFolder: String?): String {
            listCalls++
            lastFolder = storageFolder
            check(pending.isNotEmpty()) { "no queued handle frame" }
            return pending.removeFirst()
        }

        override fun downloadByHandle(
            handle: Long,
            storageId: Long,
            objectFormat: Int,
            sizeBytes: Long,
            modifiedEpochSeconds: Long,
            nameHex: String,
            stagingPath: String,
            listener: GphotoTransferListener?,
        ): String {
            downloadCalls++
            lastDownloadHandle = handle
            lastDownloadSize = sizeBytes
            lastDownloadName = nameHex
            return downloadFrame
        }
    }
}
