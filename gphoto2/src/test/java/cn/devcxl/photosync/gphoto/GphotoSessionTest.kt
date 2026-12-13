package cn.devcxl.photosync.gphoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the native session protocol and the one-shot fd contract: the first open may use the
 * authorized descriptor, but libgphoto2 caches the external sys device for the life of the
 * process, so a second open must fail explicitly instead of reusing a stale descriptor.
 */
class GphotoSessionTest {

    @Test
    fun shouldOpenAndParseModelAndStorages_whenNativeReturnsOk() {
        val native = FakeSessionNative()
        val session = GphotoSession(native)

        val info = session.open(42, "/lib", "/files")

        assertEquals(listOf("open:42:/lib:/files"), native.calls)
        assertEquals("Canon EOS R5", info.model)
        assertEquals(1, info.storages.size)
        assertEquals("Card A", info.storages.single().label)
        assertEquals("Main card", info.storages.single().description)
        assertFalse(info.storages.single().readOnly)
        assertEquals(64_000_000L, info.storages.single().capacityKb)
        assertEquals(32_000_000L, info.storages.single().freeKb)
        assertEquals(info, session.describe())
    }

    @Test
    fun shouldParseStorageBaseDirectory_whenNativeReportsIt() {
        val native = FakeSessionNative().apply {
            openResponse = """
                OK
                model=Canon EOS R5
                storage_supported=1
                storage=Card A|Main card|0|64000000|32000000|/store_00010001
            """.trimIndent()
        }
        val session = GphotoSession(native)

        val info = session.open(42, "/lib", "/files")

        assertEquals("/store_00010001", info.storages.single().baseDirectory)
    }

    @Test
    fun shouldAcceptEmptyStorageList_whenCameraReportsStorageNotSupported() {
        val native = FakeSessionNative().apply {
            openResponse = """
                OK
                model=Generic PTP Camera
                storage_supported=0
            """.trimIndent()
        }
        val session = GphotoSession(native)

        val info = session.open(7, "/lib", "/files")

        assertEquals("Generic PTP Camera", info.model)
        assertTrue(info.storages.isEmpty())
    }

    @Test
    fun shouldThrowTypedError_whenNativeOpenFails() {
        val native = FakeSessionNative().apply {
            openResponse = "ERROR\ncode=-4\nreason=Could not claim interface\n"
        }
        val session = GphotoSession(native)

        val error = runCatching { session.open(7, "/lib", "/files") }.exceptionOrNull()

        assertTrue(error is GphotoSessionException)
        assertEquals(-4, (error as GphotoSessionException).code)
        assertTrue(error.message.orEmpty().contains("Could not claim interface"))
        assertNull(session.describe())
    }

    @Test
    fun shouldRejectSecondOpenAfterClose_withoutCallingNativeAgain() {
        val native = FakeSessionNative()
        val session = GphotoSession(native)

        session.open(7, "/lib", "/files")
        assertNull(session.close())
        val error = runCatching { session.open(8, "/lib", "/files") }.exceptionOrNull()

        assertTrue(error is GphotoSessionException)
        assertTrue(error?.message.orEmpty().contains("restart"))
        assertEquals(1, native.calls.count { it.startsWith("open:") })
    }

    @Test
    fun shouldReturnCloseErrorButStillMarkSessionClosed() {
        val native = FakeSessionNative().apply {
            closeResponse = "ERROR\ncode=-7\nreason=I/O problem\n"
        }
        val session = GphotoSession(native)

        session.open(7, "/lib", "/files")
        val closeError = session.close()

        assertTrue(closeError.orEmpty().contains("I/O problem"))
        assertNull(session.describe())
    }

    @Test
    fun shouldRejectMalformedSuccessFrame_whenModelIsMissing() {
        val native = FakeSessionNative().apply {
            openResponse = "OK\nstorage_supported=0\n"
        }
        val session = GphotoSession(native)

        val error = runCatching { session.open(7, "/lib", "/files") }.exceptionOrNull()

        assertTrue(error is GphotoSessionException)
        assertTrue(error?.message.orEmpty().contains("model"))
        assertTrue(native.calls.contains("close"))
    }

    @Test
    fun shouldCloseNativeExactlyOnce_whenCloseIsIdempotent() {
        val native = FakeSessionNative()
        val session = GphotoSession(native)

        session.open(7, "/lib", "/files")
        assertNull(session.close())
        assertNull(session.close())

        assertEquals(1, native.calls.count { it == "close" })
    }

    private class FakeSessionNative : GphotoSessionNative {
        val calls = mutableListOf<String>()
        var openResponse = """
            OK
            model=Canon EOS R5
            storage_supported=1
            storage=Card A|Main card|0|64000000|32000000
        """.trimIndent()
        var closeResponse = "OK\n"

        override fun open(fd: Int, camlibDirectory: String, homeDirectory: String): String {
            calls += "open:$fd:$camlibDirectory:$homeDirectory"
            return openResponse
        }

        override fun describe(): String {
            calls += "describe"
            return openResponse
        }

        override fun close(): String {
            calls += "close"
            return closeResponse
        }
    }
}
