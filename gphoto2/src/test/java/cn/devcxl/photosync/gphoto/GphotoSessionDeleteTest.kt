package cn.devcxl.photosync.gphoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the strict exact-handle delete JNI frame without touching a real camera. */
class GphotoSessionDeleteTest {

    private fun handle(
        handle: Long = 42,
        storageId: Long = 1,
        format: Int = 0x3801,
        size: Long = 100,
        mtime: Long = 1_000,
        name: String = "IMG_0042.CR3",
        protection: Int = 0,
    ): GphotoObjectHandle {
        val folder = "/store_00010001/DCIM/100CANON"
        return GphotoObjectHandle(
            handle = handle,
            storageId = storageId,
            objectFormat = format,
            flags = GphotoObjectHandle.FLAG_CARD,
            sizeBytes = size,
            modifiedEpochSeconds = mtime,
            folder = folder,
            name = name,
            folderHex = folder.toByteArray().toHex(),
            nameHex = name.toByteArray().toHex(),
            protectionStatus = protection,
        )
    }

    @Test
    fun shouldParseEveryTypedDeleteResult_andForwardTheValidatedRow() {
        val cases = mapOf(
            "OK\nresult=deleted\n" to GphotoObjectDeleteResult.DELETED,
            "OK\nresult=not_found\n" to GphotoObjectDeleteResult.NOT_FOUND,
            "OK\nresult=protected\n" to GphotoObjectDeleteResult.PROTECTED,
            "OK\nresult=read_only\n" to GphotoObjectDeleteResult.READ_ONLY,
            "OK\nresult=not_supported\n" to GphotoObjectDeleteResult.NOT_SUPPORTED,
            "OK\nresult=unknown\n" to GphotoObjectDeleteResult.UNKNOWN,
            "OK\nresult=unknown\ncode=-110\n" to GphotoObjectDeleteResult.UNKNOWN,
            "OK\nresult=identity_mismatch\n" to GphotoObjectDeleteResult.IDENTITY_MISMATCH,
            "OK\nresult=folder\n" to GphotoObjectDeleteResult.FOLDER,
        )
        for ((frame, expected) in cases) {
            val native = FakeNative().apply { deleteResponse = frame }
            val session = GphotoSession(native)
            session.open(7, "/lib", "/files")
            val row = handle()

            val result = session.deleteObjectByHandle(row)

            assertEquals(frame, expected, result)
            assertEquals(1, native.deleteCalls)
            assertEquals(row.handle, native.deletedHandle)
            assertEquals(row.storageId, native.deletedStorage)
            assertEquals(row.objectFormat, native.deletedFormat)
            assertEquals(row.sizeBytes, native.deletedSize)
            assertEquals(row.modifiedEpochSeconds, native.deletedMtime)
            assertEquals(row.nameHex, native.deletedNameHex)
            assertEquals(row.folderHex, native.deletedFolderHex)
        }
    }

    @Test
    fun shouldRejectMalformedDeleteFrames_andUnsupportedExtension() {
        val malformed = listOf(
            "OK\n",
            "OK\nresult=deleted\nextra=1\n",
            "OK\nresult=unknown\ncode=not-a-number\n",
            "OK\nresult=not-a-real-result\n",
            "OK\nresult=protected\ncode=-1\n",
            "UNKNOWN\n",
            "ERROR\ncode=-7\nreason=io\n",
        )
        for (frame in malformed) {
            val session = GphotoSession(FakeNative().apply { deleteResponse = frame })
            session.open(1, "/lib", "/files")
            val error = runCatching { session.deleteObjectByHandle(handle()) }.exceptionOrNull()
            assertTrue("frame should be rejected: $frame", error is GphotoSessionException)
        }
        val unavailable = GphotoSession(
            FakeNative().apply { deleteResponse = "UNSUPPORTED\nreason=missing\n" },
        )
        unavailable.open(1, "/lib", "/files")
        val error = runCatching { unavailable.deleteObjectByHandle(handle()) }.exceptionOrNull()
        assertTrue(error is GphotoObjectHandlesUnavailableException)
    }

    @Test
    fun shouldNeverCallNative_whenTheHandleOrNameIsInvalid() {
        val native = FakeNative()
        val session = GphotoSession(native)
        session.open(1, "/lib", "/files")

        for (bad in listOf(
            handle(handle = 0),
            handle(handle = 0xFFFFFFFFL),
            handle(storageId = 0),
            handle(name = "../escape"),
            handle(format = 0x10000),
            handle(size = 0),
            handle(size = -1),
            handle(mtime = 0),
            handle(mtime = -1),
        )) {
            val error = runCatching { session.deleteObjectByHandle(bad) }.exceptionOrNull()
            assertTrue("invalid handle row should be rejected", error is GphotoSessionException)
        }
        assertEquals(0, native.deleteCalls)
    }

    @Test
    fun shouldExposeProtectionFromDetailFrame_andKeepLegacyFrameCompatible() {
        val withProtection = detailFrame(protection = 1).replace("mtime=1700000000\n", "mtime=1700000000\nprotection_status=1\n")
        val parsed = GphotoObjectHandleFrameParser.parseDetail(withProtection)
        assertTrue(parsed.isProtected)
        assertEquals(1, parsed.protectionStatus)

        val legacy = GphotoObjectHandleFrameParser.parseDetail(detailFrame(protection = null))
        assertFalse(legacy.isProtected)
        assertEquals(0, legacy.protectionStatus)

        val flagged = GphotoObjectHandleFrameParser.parseDetail(
            detailFrame(protection = null).replace("flags=2", "flags=6"),
        )
        assertTrue(flagged.isProtected)
    }

    private fun detailFrame(protection: Int? = null): String = listOf(
        "OK",
        "api_version=1",
        "handle=42",
        "storage_id=1",
        "object_format=14337",
        "flags=2",
        "size=1234",
        "mtime=1700000000",
        "folder_hex=" + "/store_00010001/DCIM".toByteArray().toHex(),
        "name_hex=" + "IMG_0042.CR3".toByteArray().toHex(),
    ).joinToString("\n")

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private class FakeNative : GphotoSessionNative {
        var deleteResponse = "OK\nresult=deleted\n"
        var deleteCalls = 0
        var deletedHandle: Long? = null
        var deletedStorage: Long? = null
        var deletedFormat: Int? = null
        var deletedSize: Long? = null
        var deletedMtime: Long? = null
        var deletedNameHex: String? = null
        var deletedFolderHex: String? = null

        override fun open(fd: Int, camlibDirectory: String, homeDirectory: String): String =
            "OK\nmodel=Test Camera\nstorage_supported=0\n"

        override fun describe(): String = ""

        override fun close(): String = "OK\n"

        override fun deleteObjectByHandle(
            handle: Long,
            storageId: Long,
            objectFormat: Int,
            sizeBytes: Long,
            modifiedEpochSeconds: Long,
            nameHex: String,
            folderHex: String,
        ): String {
            deleteCalls++
            deletedHandle = handle
            deletedStorage = storageId
            deletedFormat = objectFormat
            deletedSize = sizeBytes
            deletedMtime = modifiedEpochSeconds
            deletedNameHex = nameHex
            deletedFolderHex = folderHex
            return deleteResponse
        }
    }
}
