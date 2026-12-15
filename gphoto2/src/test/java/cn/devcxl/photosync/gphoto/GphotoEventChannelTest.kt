package cn.devcxl.photosync.gphoto

import java.util.concurrent.atomic.AtomicBoolean

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the internal event frame contract used by the shared Canon/Nikon/Sony event source.
 *
 * The adapter must keep timeout and failure distinct, preserve the camera's raw name bytes,
 * label only file events on the "/" root as transient, and never expose a bare public wait.
 */
class GphotoEventChannelTest {

    @Test
    fun shouldReportTimeout_whenNativeReturnsTimeoutFrame() {
        val lease = FakeLease(frame = { "OK\ntype=timeout\n" })

        val event = GphotoEventChannel.create(lease).awaitEvent(750)

        assertEquals(listOf(750), lease.timeouts)
        assertEquals(GphotoEventType.TIMEOUT, event.type)
        assertEquals(GphotoObjectScope.NONE, event.objectScope)
        assertArrayEquals(ByteArray(0), event.folderBytes)
        assertArrayEquals(ByteArray(0), event.nameBytes)
        assertNull(event.detailBytes)
        assertFalse(event.isTransient)
    }

    @Test
    fun shouldSurfaceTypedFailure_whenNativeReturnsErrorFrame() {
        val lease = FakeLease(frame = { "ERROR\ncode=-7\nreason=I/O problem\n" })

        val error = assertThrows(GphotoEventException::class.java) {
            GphotoEventChannel.create(lease).awaitEvent(1000)
        }

        assertEquals(-7, error.code)
        assertTrue(error.message.orEmpty().contains("I/O problem"))
    }

    @Test
    fun shouldPreserveRawNameBytes_whenNameContainsSeparatorsAndInvalidUtf8() {
        val folder = "/store_00010001/DCIM/100CANON".toByteArray(Charsets.UTF_8)
        val name = byteArrayOf(
            'I'.code.toByte(),
            'M'.code.toByte(),
            'G'.code.toByte(),
            '_'.code.toByte(),
            '0'.code.toByte(),
            '|'.code.toByte(),
            '1'.code.toByte(),
            '\n'.code.toByte(),
            0xFF.toByte(),
            0x80.toByte(),
        )
        val lease = FakeLease(frame = { fileFrame("file_added", folder, name) })

        val event = GphotoEventChannel.create(lease).awaitEvent(1000)

        assertEquals(GphotoEventType.FILE_ADDED, event.type)
        assertEquals(GphotoObjectScope.STORAGE, event.objectScope)
        assertArrayEquals(folder, event.folderBytes)
        assertArrayEquals(name, event.nameBytes)
        assertFalse(event.isTransient)
    }

    @Test
    fun shouldMarkRootFolderFileAddedAsTransient_whenSonyPcRemoteEventArrives() {
        val folder = "/".toByteArray(Charsets.UTF_8)
        val name = "capt_IMG_0001.ARW".toByteArray(Charsets.UTF_8)
        val lease = FakeLease(frame = { fileFrame("file_added", folder, name) })

        val event = GphotoEventChannel.create(lease).awaitEvent(1000)

        assertEquals(GphotoEventType.FILE_ADDED, event.type)
        assertEquals(GphotoObjectScope.TRANSIENT, event.objectScope)
        assertTrue(event.isTransient)
        assertEquals("/", event.folder)
        assertEquals("capt_IMG_0001.ARW", event.name)
    }

    @Test
    fun shouldNotTreatRootFolderAddedAsTransientPhoto() {
        val lease = FakeLease(frame = { fileFrame("folder_added", "/".toByteArray(), "capture".toByteArray()) })

        val event = GphotoEventChannel.create(lease).awaitEvent(250)

        assertEquals(GphotoEventType.FOLDER_ADDED, event.type)
        assertEquals(GphotoObjectScope.NONE, event.objectScope)
        assertFalse(event.isTransient)
    }

    @Test
    fun shouldRunTheWaitInsideTheLeaseLock() {
        val lease = FakeLease(frame = { "OK\ntype=timeout\n" })
        val channel = GphotoEventChannel.create(lease)

        channel.awaitEvent(10)

        assertEquals(1, lease.observedWaitLockDepth)
        assertEquals(0, lease.lockDepth)
    }

    @Test
    fun shouldNotCallNative_whenTheLeaseIsInactive() {
        val lease = FakeLease(active = false, frame = { "OK\ntype=timeout\n" })

        val error = assertThrows(GphotoEventException::class.java) {
            GphotoEventChannel.create(lease).awaitEvent(10)
        }

        assertEquals(GphotoEventChannel.SESSION_INACTIVE, error.code)
        assertTrue(lease.timeouts.isEmpty())
    }

    @Test
    fun shouldRejectAnEmptyFolderPath_insteadOfGuessingTransient() {
        val lease = FakeLease(frame = { "OK\ntype=file_added\nkind=storage\nfolder_hex=\nname_hex=61\n" })

        val error = assertThrows(GphotoEventException::class.java) {
            GphotoEventChannel.create(lease).awaitEvent(10)
        }

        assertTrue(error.message.orEmpty().contains("empty 'folder_hex'"))
    }

    @Test
    fun shouldRejectAnEmptyNamePath_insteadOfGuessingTransient() {
        val lease = FakeLease(frame = { "OK\ntype=file_added\nkind=storage\nfolder_hex=2f\nname_hex=\n" })

        val error = assertThrows(GphotoEventException::class.java) {
            GphotoEventChannel.create(lease).awaitEvent(10)
        }

        assertTrue(error.message.orEmpty().contains("empty 'name_hex'"))
    }

    @Test
    fun shouldParseStorageFileChanged_whenCardObjectIsUpdated() {
        val folder = "/store_00010001/DCIM/100NIKON".toByteArray()
        val name = "DSC_0001.JPG".toByteArray()
        val lease = FakeLease(frame = { fileFrame("file_changed", folder, name) })

        val event = GphotoEventChannel.create(lease).awaitEvent(250)

        assertEquals(GphotoEventType.FILE_CHANGED, event.type)
        assertEquals(GphotoObjectScope.STORAGE, event.objectScope)
        assertEquals("DSC_0001.JPG", event.name)
    }

    @Test
    fun shouldReportCaptureComplete_withoutAnyPath() {
        val lease = FakeLease(frame = { "OK\ntype=capture_complete\n" })

        val event = GphotoEventChannel.create(lease).awaitEvent(250)

        assertEquals(GphotoEventType.CAPTURE_COMPLETE, event.type)
        assertEquals(GphotoObjectScope.NONE, event.objectScope)
        assertArrayEquals(ByteArray(0), event.folderBytes)
    }

    @Test
    fun shouldReportUnknownEventWithPreservedDetailBytes() {
        val lease = FakeLease(frame = { "OK\ntype=unknown\ndetail_hex=41ff\n" })

        val event = GphotoEventChannel.create(lease).awaitEvent(250)

        assertEquals(GphotoEventType.UNKNOWN, event.type)
        assertEquals(GphotoObjectScope.NONE, event.objectScope)
        assertArrayEquals(byteArrayOf(0x41, 0xFF.toByte()), event.detailBytes)
    }

    @Test
    fun shouldReportUnknownEventWithoutDetail_whenNativeOmitsIt() {
        val lease = FakeLease(frame = { "OK\ntype=unknown\n" })

        val event = GphotoEventChannel.create(lease).awaitEvent(250)

        assertEquals(GphotoEventType.UNKNOWN, event.type)
        assertNull(event.detailBytes)
    }

    @Test
    fun shouldRejectOddLengthHex() {
        assertMalformed(
            "OK\ntype=file_added\nkind=storage\nfolder_hex=2f73746f7265\nname_hex=61626\n",
            "name_hex",
        )
    }

    @Test
    fun shouldRejectNonHexCharacter() {
        assertMalformed(
            "OK\ntype=file_added\nkind=storage\nfolder_hex=2f73746f7265\nname_hex=zz\n",
            "name_hex",
        )
    }

    @Test
    fun shouldRejectMissingNameField() {
        assertMalformed(
            "OK\ntype=file_added\nkind=storage\nfolder_hex=2f73746f7265\n",
            "name_hex",
        )
    }

    @Test
    fun shouldRejectMissingKindField() {
        assertMalformed(
            "OK\ntype=file_added\nfolder_hex=2f\nname_hex=61\n",
            "kind",
        )
    }

    @Test
    fun shouldRejectUnknownKindField() {
        assertMalformed(
            "OK\ntype=file_added\nkind=card\nfolder_hex=2f\nname_hex=61\n",
            "kind",
        )
    }

    @Test
    fun shouldRejectStorageKindForRootFolder() {
        assertMalformed(
            "OK\ntype=file_added\nkind=storage\nfolder_hex=2f\nname_hex=61\n",
            "transient",
        )
    }

    @Test
    fun shouldRejectTransientKindForStorageFolder() {
        assertMalformed(
            "OK\ntype=file_added\nkind=transient\nfolder_hex=2f73746f7265\nname_hex=61\n",
            "root",
        )
    }

    @Test
    fun shouldRejectUnknownEventType() {
        assertMalformed("OK\ntype=burst\n", "type")
    }

    @Test
    fun shouldRejectEmptyNativeFrame() {
        assertMalformed("", "status")
    }

    @Test
    fun shouldRejectPathFieldsOnTimeoutFrame() {
        assertMalformed(
            "OK\ntype=timeout\nfolder_hex=2f\n",
            "timeout",
        )
    }

    private fun assertMalformed(frame: String, messagePart: String) {
        val error = assertThrows(GphotoEventException::class.java) {
            GphotoEventChannel.create(FakeLease(frame = { frame })).awaitEvent(250)
        }
        assertTrue(
            "expected '${error.message}' to mention $messagePart",
            error.message.orEmpty().contains(messagePart, ignoreCase = true),
        )
    }

    private fun fileFrame(type: String, folder: ByteArray, name: ByteArray): String = buildString {
        append("OK\n")
        append("type=").append(type).append('\n')
        append("kind=").append(
            when {
                type == "folder_added" -> "folder"
                folder.contentEquals("/".toByteArray()) -> "transient"
                else -> "storage"
            },
        ).append('\n')
        append("folder_hex=").append(hex(folder)).append('\n')
        append("name_hex=").append(hex(name)).append('\n')
    }

    private fun hex(bytes: ByteArray): String = buildString {
        bytes.forEach { value ->
            val unsigned = value.toInt() and 0xFF
            append(HEX_DIGITS[unsigned ushr 4])
            append(HEX_DIGITS[unsigned and 0x0F])
        }
    }

    private class FakeLease(
        override val generation: Long = 7,
        var active: Boolean = true,
        private val frame: () -> String,
    ) : GphotoEventLease {
        private val claimed = AtomicBoolean(false)
        val timeouts = mutableListOf<Int>()
        var lockDepth = 0
        var observedWaitLockDepth = -1

        override fun isActive(): Boolean = active

        override fun <T> withNativeLock(block: () -> T): T {
            lockDepth++
            try {
                return block()
            } finally {
                lockDepth--
            }
        }

        override fun waitForEvent(timeoutMs: Int): String {
            timeouts += timeoutMs
            observedWaitLockDepth = lockDepth
            return frame()
        }

        override fun tryClaim(): Boolean = claimed.compareAndSet(false, true)
    }

    private companion object {
        const val HEX_DIGITS = "0123456789abcdef"
    }
}
