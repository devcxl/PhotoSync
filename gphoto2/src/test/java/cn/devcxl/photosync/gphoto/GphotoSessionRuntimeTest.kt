package cn.devcxl.photosync.gphoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Verifies the Android fd is released only after native gp_camera_exit has returned. */
class GphotoSessionRuntimeTest {

    @Test
    fun shouldCloseNativeSessionBeforeReleasingFd() {
        val events = mutableListOf<String>()
        val native = object : GphotoSessionNative {
            override fun open(fd: Int, camlibDirectory: String, homeDirectory: String): String {
                events += "native.open:$fd"
                return "OK\nmodel=Test Camera\nstorage_supported=0\n"
            }

            override fun describe(): String = "OK\nmodel=Test Camera\nstorage_supported=0\n"

            override fun close(): String {
                events += "native.close"
                return "OK\n"
            }
        }
        val fd = object : GphotoFdHandle {
            override val fd: Int = 9
            override fun close() {
                events += "fd.close"
            }
        }
        val runtime = GphotoSessionRuntime(GphotoSession(native), fd, "/lib", "/files")

        runtime.open()
        runtime.close()

        assertEquals(listOf("native.open:9", "native.close", "fd.close"), events)
    }

    @Test
    fun shouldExposeCurrentGeneration_andRejectItAfterClose() {
        val native = object : GphotoSessionNative {
            override fun open(fd: Int, camlibDirectory: String, homeDirectory: String): String =
                "OK\nmodel=Test Camera\nstorage_supported=0\n"

            override fun describe(): String = "OK\nmodel=Test Camera\nstorage_supported=0\n"

            override fun close(): String = "OK\n"
        }
        val fd = object : GphotoFdHandle {
            override val fd: Int = 9
            override fun close() = Unit
        }
        val runtime = GphotoSessionRuntime(GphotoSession(native), fd, "/lib", "/files")
        runtime.open()

        val generation = runtime.currentSessionGeneration()
        assertTrue(generation > 0L)
        assertTrue(runtime.isActiveGeneration(generation))
        runtime.close()
        assertTrue(!runtime.isActiveGeneration(generation))
    }

    @Test
    fun shouldExposePtpSerialNumber_whenRuntimeOpensAndDescribesSession() {
        val frame = "OK\nmodel=Test Camera\nserial_status=present\n" +
            "serial_length=11\nserial_hex=523130302D5054502D3432\nstorage_supported=0\n"
        val native = object : GphotoSessionNative {
            override fun open(fd: Int, camlibDirectory: String, homeDirectory: String): String =
                frame

            override fun describe(): String = frame

            override fun close(): String = "OK\n"
        }
        val fd = object : GphotoFdHandle {
            override val fd: Int = 9
            override fun close() = Unit
        }
        val runtime = GphotoSessionRuntime(GphotoSession(native), fd, "/lib", "/files")

        val opened = runtime.open()

        assertEquals("R100-PTP-42", opened.serialNumber)
        assertEquals("R100-PTP-42", runtime.describe()?.serialNumber)
    }

    @Test
    fun shouldStillReleaseFd_whenNativeCloseReportsError() {
        val events = mutableListOf<String>()
        val native = object : GphotoSessionNative {
            override fun open(fd: Int, camlibDirectory: String, homeDirectory: String): String =
                "OK\nmodel=Test Camera\nstorage_supported=0\n"

            override fun describe(): String = "OK\nmodel=Test Camera\nstorage_supported=0\n"

            override fun close(): String {
                events += "native.close"
                return "ERROR\ncode=-7\nreason=I/O problem\n"
            }
        }
        val fd = object : GphotoFdHandle {
            override val fd: Int = 9
            override fun close() {
                events += "fd.close"
            }
        }
        val runtime = GphotoSessionRuntime(GphotoSession(native), fd, "/lib", "/files")

        runtime.open()
        val error = runtime.close()

        assertEquals(listOf("native.close", "fd.close"), events)
        assertEquals("I/O problem", error)
    }
    @Test
    fun shouldCloseNativeSessionAndFdExactlyOnce_whenCloseIsCalledTwice() {
        var nativeCloseCalls = 0
        var fdCloseCalls = 0
        val native = object : GphotoSessionNative {
            override fun open(fd: Int, camlibDirectory: String, homeDirectory: String): String =
                "OK\nmodel=Test Camera\nstorage_supported=0\n"

            override fun describe(): String = "OK\nmodel=Test Camera\nstorage_supported=0\n"

            override fun close(): String {
                nativeCloseCalls += 1
                return "OK\n"
            }
        }
        val fd = object : GphotoFdHandle {
            override val fd: Int = 9
            override fun close() {
                fdCloseCalls += 1
            }
        }
        val runtime = GphotoSessionRuntime(GphotoSession(native), fd, "/lib", "/files")
        runtime.open()

        assertNull(runtime.close())
        assertNull(runtime.close())

        assertEquals(1, nativeCloseCalls)
        assertEquals(1, fdCloseCalls)
    }

    @Test
    fun shouldKeepFdCloseErrorAndAttachSessionError_whenBothFail() {
        val native = object : GphotoSessionNative {
            override fun open(fd: Int, camlibDirectory: String, homeDirectory: String): String =
                "OK\nmodel=Test Camera\nstorage_supported=0\n"

            override fun describe(): String = "OK\nmodel=Test Camera\nstorage_supported=0\n"

            override fun close(): String = "ERROR\ncode=-7\nreason=session exit failed\n"
        }
        val fd = object : GphotoFdHandle {
            override val fd: Int = 9
            override fun close() {
                throw IllegalStateException("fd release failed")
            }
        }
        val runtime = GphotoSessionRuntime(GphotoSession(native), fd, "/lib", "/files")
        runtime.open()

        val error = runCatching { runtime.close() }.exceptionOrNull()

        assertTrue(error is IllegalStateException)
        assertEquals("fd release failed", error?.message)
        assertTrue(
            error?.suppressed?.any { it is GphotoSessionException && it.message == "session exit failed" } == true,
        )
        // A failed close is still terminal; a retry must not touch native or the fd again.
        assertNull(runtime.close())
    }

    @Test
    fun shouldReleaseFdAndPropagate_whenNativeCloseThrows() {
        var fdCloseCalls = 0
        val native = object : GphotoSessionNative {
            override fun open(fd: Int, camlibDirectory: String, homeDirectory: String): String =
                "OK\nmodel=Test Camera\nstorage_supported=0\n"

            override fun describe(): String = "OK\nmodel=Test Camera\nstorage_supported=0\n"

            override fun close(): String = throw IllegalStateException("native close threw")
        }
        val fd = object : GphotoFdHandle {
            override val fd: Int = 9
            override fun close() {
                fdCloseCalls += 1
            }
        }
        val runtime = GphotoSessionRuntime(GphotoSession(native), fd, "/lib", "/files")
        runtime.open()

        val error = runCatching { runtime.close() }.exceptionOrNull()

        assertTrue(error is IllegalStateException)
        assertEquals("native close threw", error?.message)
        assertEquals(1, fdCloseCalls)
        assertNull(runtime.close())
    }

}
