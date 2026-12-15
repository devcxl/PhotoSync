package cn.devcxl.photosync.gphoto

import java.util.ArrayDeque

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GphotoObjectHandleRefsSessionTest {

    @Test
    fun shouldListLightweightRefs_withoutCachingOrDetailLookups() {
        val native = FakeRefsNative(refsFrame(1, 2), refsFrame(3, 4))
        val session = GphotoSession(native)
        session.open(7, "/lib", "/files")

        val first = session.listObjectHandleRefs()
        val second = session.listObjectHandleRefs("/store_00010001")

        assertEquals(listOf(1L to 1L, 2L to 1L), first.objects.map { it.handle to it.storageId })
        assertEquals(listOf(3L to 1L, 4L to 1L), second.objects.map { it.handle to it.storageId })
        assertEquals(2, native.refListCalls)
        assertEquals(0, native.detailCalls)
        assertEquals("/store_00010001", native.lastFolder)
    }

    @Test
    fun shouldFetchAndValidateOneDetailByExactIdentity() {
        val native = FakeRefsNative(
            detailFrame(handle = 42, storageId = 1, name = "IMG_0042.JPG"),
        )
        val session = GphotoSession(native)
        session.open(7, "/lib", "/files")

        val detail = session.getObjectHandleDetail(1, 42)

        assertEquals(42L, detail.handle)
        assertEquals(1L, detail.storageId)
        assertEquals("IMG_0042.JPG", detail.name)
        assertEquals("/store_00010001/DCIM", detail.folder)
        assertEquals(1, native.detailCalls)
    }

    @Test
    fun shouldRejectInvalidIdentityOrMismatchedDetailBeforeReturning() {
        val native = FakeRefsNative(
            detailFrame(handle = 43, storageId = 1),
            detailFrame(handle = 42, storageId = 2),
        )
        val session = GphotoSession(native)
        session.open(7, "/lib", "/files")

        for ((storage, handle) in listOf<Pair<Long, Long>>(0L to 42L, 1L to 0L, 0xFFFF_FFFFL to 42L, 1L to 0xFFFF_FFFFL)) {
            val error = runCatching { session.getObjectHandleDetail(storage, handle) }.exceptionOrNull()
            assertTrue(error is GphotoSessionException)
        }
        assertEquals(0, native.detailCalls)

        val wrongHandle = runCatching { session.getObjectHandleDetail(1, 42) }.exceptionOrNull()
        assertTrue(wrongHandle is GphotoSessionException)
        val wrongStorage = runCatching { session.getObjectHandleDetail(1, 42) }.exceptionOrNull()
        assertTrue(wrongStorage is GphotoSessionException)
        assertEquals(2, native.detailCalls)
    }

    @Test
    fun shouldRejectRefsAndDetailAfterClose() {
        val native = FakeRefsNative(refsFrame(1), detailFrame(handle = 1, storageId = 1))
        val session = GphotoSession(native)
        session.open(7, "/lib", "/files")
        session.close()

        assertTrue(runCatching { session.listObjectHandleRefs() }.exceptionOrNull() is GphotoSessionException)
        assertTrue(runCatching { session.getObjectHandleDetail(1, 1) }.exceptionOrNull() is GphotoSessionException)
    }

    private fun refsFrame(vararg handles: Long): String = buildString {
        appendLine("OK")
        appendLine("api_version=1")
        appendLine("complete=1")
        appendLine("count=${handles.size}")
        appendLine("failures=0")
        appendLine("first_error=0")
        handles.forEach { appendLine("ref=$it|1") }
    }

    private fun detailFrame(handle: Long, storageId: Long, name: String = "IMG.JPG"): String = listOf(
        "OK",
        "api_version=1",
        "handle=$handle",
        "storage_id=$storageId",
        "object_format=14337",
        "flags=2",
        "size=100",
        "mtime=1700000000",
        "folder_hex=" + "/store_00010001/DCIM".toByteArray().toHex(),
        "name_hex=" + name.toByteArray().toHex(),
    ).joinToString("\n")

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private class FakeRefsNative(vararg frames: String) : GphotoSessionNative {
        private val pending = ArrayDeque(frames.toList())
        var refListCalls = 0
            private set
        var detailCalls = 0
            private set
        var lastFolder: String? = null
            private set

        override fun open(fd: Int, camlibDirectory: String, homeDirectory: String): String =
            "OK\nmodel=Refs Camera\nstorage_supported=0\n"

        override fun describe(): String = "OK\nmodel=Refs Camera\nstorage_supported=0\n"

        override fun close(): String = "OK\n"

        override fun listObjectHandleRefs(storageFolder: String?): String {
            refListCalls++
            lastFolder = storageFolder
            return pending.removeFirst()
        }

        override fun getObjectHandleDetail(storageId: Long, handle: Long): String {
            detailCalls++
            return pending.removeFirst()
        }
    }
}
