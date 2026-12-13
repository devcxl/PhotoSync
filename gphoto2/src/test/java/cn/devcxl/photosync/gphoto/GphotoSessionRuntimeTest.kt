package cn.devcxl.photosync.gphoto

import org.junit.Assert.assertEquals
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
}
