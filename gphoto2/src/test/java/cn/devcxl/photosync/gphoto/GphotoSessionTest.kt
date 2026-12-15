package cn.devcxl.photosync.gphoto

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

import kotlin.concurrent.thread

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the native session protocol and the one-shot fd contract: the first open may use the
 * authorized descriptor, but libgphoto2 caches the external sys device for the life of the
 * process, so a second open must fail explicitly instead of reusing a stale descriptor.
 *
 * The native session is also process-global, so these tests pin two more invariants: calls
 * from different [GphotoSession] instances are serialized, and a retry is allowed only when
 * native explicitly proves the fd was not injected (`fd_consumed=0`). Missing or uncertain
 * frames stay blocked because upstream may already own the descriptor.
 */
class GphotoSessionTest {

    @Test
    fun shouldOpenAndParseModelAndStorages_whenNativeReturnsOk() {
        val native = FakeSessionNative()
        val session = GphotoSession(native)

        val info = session.open(42, "/lib", "/files")

        assertEquals(listOf("open:42:/lib:/files"), native.calls)
        assertEquals("Canon EOS R5", info.model)
        assertNull(info.serialNumber)
        assertEquals(1, info.storages.size)
        assertEquals("Card A", info.storages.single().label)
        assertEquals("Main card", info.storages.single().description)
        assertFalse(info.storages.single().readOnly)
        assertEquals(64_000_000L, info.storages.single().capacityKb)
        assertEquals(32_000_000L, info.storages.single().freeKb)
        assertEquals(info, session.describe())
    }

    @Test
    fun shouldParseLosslessSerialNumber_whenNativeWritesHexPayload() {
        val serial = "SN|42\nüber"
        val native = FakeSessionNative().apply {
            openResponse = serialFrame(serial)
        }
        val session = GphotoSession(native)

        val info = session.open(42, "/lib", "/files")

        assertEquals(serial, info.serialNumber)
        assertEquals(serial, session.describe()?.serialNumber)
    }

    @Test
    fun shouldKeepEqualLengthSeparatorVariantsDistinct_whenDecodedFromHex() {
        val pipe = GphotoSession(FakeSessionNative().apply {
            openResponse = serialFrame("A|B")
        }).open(42, "/lib", "/files").serialNumber
        val space = GphotoSession(FakeSessionNative().apply {
            openResponse = serialFrame("A B")
        }).open(42, "/lib", "/files").serialNumber

        assertEquals("A|B", pipe)
        assertEquals("A B", space)
        assertNotEquals(pipe, space)
    }

    @Test
    fun shouldPreserveLongSerialWithoutTruncation_whenWithinLimit() {
        val serial = "A".repeat(512)
        val native = FakeSessionNative().apply {
            openResponse = serialFrame(serial)
        }

        val info = GphotoSession(native).open(42, "/lib", "/files")

        assertEquals(512, info.serialNumber?.length)
        assertEquals(serial, info.serialNumber)
    }

    @Test
    fun shouldKeepAllZeroSerialForTheCaller_whenNativeReportsAPlaceholder() {
        val native = FakeSessionNative().apply {
            openResponse = serialFrame("000000000000")
        }

        assertEquals(
            "000000000000",
            GphotoSession(native).open(42, "/lib", "/files").serialNumber,
        )
    }

    @Test
    fun shouldTreatUnavailableSerialStatusesAsNull_whenNativeReportsNoUsableSerial() {
        for (status in listOf("unavailable", "too_long", "invalid")) {
            val native = FakeSessionNative().apply {
                openResponse = serialFrame(status = status)
            }
            val session = GphotoSession(native)

            val info = session.open(42, "/lib", "/files")

            assertNull("status=$status", info.serialNumber)
            assertNull(session.describe()?.serialNumber)
        }
    }

    @Test
    fun shouldTreatOversizedDeclaredLengthAsNull_insteadOfUsingATruncatedSerial() {
        val oversized = "A".repeat(513)
        val native = FakeSessionNative().apply {
            openResponse = serialFrame(oversized)
        }

        assertNull(GphotoSession(native).open(42, "/lib", "/files").serialNumber)
    }

    @Test
    fun shouldTreatInvalidSerialPayloadAsNull_whenDecodeOrLengthFails() {
        val invalidPayloads = listOf(
            "ZZ" to 1,
            "ABC" to 1,
            "4142" to 1,
            "4142" to 3,
            "" to 1,
            "FF" to 1,
            "00" to 1,
        )
        for ((hex, length) in invalidPayloads) {
            val native = FakeSessionNative().apply {
                openResponse = serialFrame(hex = hex, length = length)
            }
            val session = GphotoSession(native)

            val info = session.open(42, "/lib", "/files")

            assertNull("hex=$hex length=$length", info.serialNumber)
        }
    }

    @Test
    fun shouldIgnoreLegacyLossySerialField_andKeepIdentityUnavailable() {
        val native = FakeSessionNative().apply {
            openResponse = "OK\nmodel=Canon EOS R100\nserial=4839201137\nstorage_supported=0\n"
        }

        assertNull(GphotoSession(native).open(42, "/lib", "/files").serialNumber)
    }

    @Test
    fun shouldRejectDuplicateSerialStatus_whenNativeWritesSerialTwice() {
        val native = FakeSessionNative().apply {
            openResponse = """
                OK
                model=Canon EOS R100
                serial_status=present
                serial_status=too_long
                storage_supported=0
            """.trimIndent()
        }
        val session = GphotoSession(native)

        val error = runCatching { session.open(42, "/lib", "/files") }.exceptionOrNull()

        assertTrue(error is GphotoSessionException)
        assertTrue(error?.message.orEmpty().contains("duplicate serial"))
        assertTrue(native.calls.contains("close"))
    }

    @Test
    fun shouldRejectSerialPayloadWithoutStatus() {
        val native = FakeSessionNative().apply {
            openResponse = """
                OK
                model=Canon EOS R100
                serial_hex=4142
                serial_length=2
                storage_supported=0
            """.trimIndent()
        }

        val error = runCatching { GphotoSession(native).open(42, "/lib", "/files") }.exceptionOrNull()

        assertTrue(error is GphotoSessionException)
        assertTrue(error?.message.orEmpty().contains("without status"))
    }

    @Test
    fun shouldRejectMalformedSessionRow_whenNativeWritesALineWithoutSeparator() {
        val native = FakeSessionNative().apply {
            openResponse = "OK\nmodel=Canon EOS R100\nserial_status\nstorage_supported=0\n"
        }
        val session = GphotoSession(native)

        val error = runCatching { session.open(42, "/lib", "/files") }.exceptionOrNull()

        assertTrue(error is GphotoSessionException)
        assertTrue(error?.message.orEmpty().contains("malformed row"))
    }

    @Test
    fun shouldParseStorageBaseDirectory_whenNativeWritesSixFields() {
        // Native write_session_info emits label|description|base_directory|read_only|capacity|free.
        val native = FakeSessionNative().apply {
            openResponse = """
                OK
                model=Canon EOS R5
                storage_supported=1
                storage=Card A|Main card|/store_00010001|0|64000000|32000000
            """.trimIndent()
        }
        val session = GphotoSession(native)

        val info = session.open(42, "/lib", "/files")

        val storage = info.storages.single()
        assertEquals("Card A", storage.label)
        assertEquals("Main card", storage.description)
        assertEquals("/store_00010001", storage.baseDirectory)
        assertFalse(storage.readOnly)
        assertEquals(64_000_000L, storage.capacityKb)
        assertEquals(32_000_000L, storage.freeKb)
    }

    @Test
    fun shouldParseFiveFieldLegacyStorageFrame_withoutBaseDirectory() {
        // The pre-base-directory frame is label|description|read_only|capacity|free.
        val native = FakeSessionNative().apply {
            openResponse = """
                OK
                model=Legacy Camera
                storage_supported=1
                storage=Card A|Main card|1|64000000|32000000
            """.trimIndent()
        }
        val session = GphotoSession(native)

        val storage = session.open(42, "/lib", "/files").storages.single()

        assertEquals("Card A", storage.label)
        assertEquals("Main card", storage.description)
        assertEquals("", storage.baseDirectory)
        assertTrue(storage.readOnly)
        assertEquals(64_000_000L, storage.capacityKb)
        assertEquals(32_000_000L, storage.freeKb)
    }

    @Test
    fun shouldParseMultipleStoragesInOrderAndKeepEmptyBaseDirectory() {
        val native = FakeSessionNative().apply {
            openResponse = """
                OK
                model=Two Card Camera
                storage_supported=1
                storage=Card A|Main||0|100|40
                storage=Card B|Backup|/store_00010002|1|200|60
            """.trimIndent()
        }
        val session = GphotoSession(native)

        val storages = session.open(42, "/lib", "/files").storages

        assertEquals(listOf("Card A", "Card B"), storages.map { it.label })
        assertEquals("", storages[0].baseDirectory)
        assertFalse(storages[0].readOnly)
        assertEquals(100L, storages[0].capacityKb)
        assertEquals(40L, storages[0].freeKb)
        assertEquals("/store_00010002", storages[1].baseDirectory)
        assertTrue(storages[1].readOnly)
        assertEquals(200L, storages[1].capacityKb)
        assertEquals(60L, storages[1].freeKb)
    }

    @Test
    fun shouldParseNativeWriterContractFixture() {
        val native = FakeSessionNative().apply {
            openResponse = loadFixture("session-frame-native-writer.txt")
        }
        val session = GphotoSession(native)

        val info = session.open(42, "/lib", "/files")

        assertEquals("Contract Camera", info.model)
        assertEquals("R100-PTP-0001", info.serialNumber)
        assertEquals(listOf("Card A", "Card B"), info.storages.map { it.label })
        assertEquals("", info.storages[0].baseDirectory)
        assertFalse(info.storages[0].readOnly)
        assertEquals(64_000_000L, info.storages[0].capacityKb)
        assertEquals(32_000_000L, info.storages[0].freeKb)
        assertEquals("/store_00010002", info.storages[1].baseDirectory)
        assertTrue(info.storages[1].readOnly)
        assertEquals(1_000L, info.storages[1].capacityKb)
        assertEquals(500L, info.storages[1].freeKb)
    }

    @Test
    fun shouldRejectStorageRow_whenFieldCountIsNeitherFiveNorSix() {
        for (row in listOf("Card A|Main|0|100", "Card A|Main|/x|0|100|50|extra")) {
            val native = FakeSessionNative().apply {
                openResponse = """
                    OK
                    model=Bad Frame Camera
                    storage_supported=1
                    storage=$row
                """.trimIndent()
            }
            val error = runCatching {
                GphotoSession(native).open(42, "/lib", "/files")
            }.exceptionOrNull()

            assertTrue("row '$row' should be rejected", error is GphotoSessionException)
            assertTrue(
                "row '$row' produced: ${error?.message}",
                error?.message.orEmpty().contains("malformed storage row"),
            )
        }
    }

    @Test
    fun shouldRejectSixFieldRowInTheOldWrongOrder_insteadOfGuessing() {
        // This is the shape the old parser assumed, but it is not what the native writer emits.
        // Six fields are accepted only as label|description|base|read_only|capacity|free.
        val native = FakeSessionNative().apply {
            openResponse = """
                OK
                model=Bad Frame Camera
                storage_supported=1
                storage=Card A|Main card|0|64000000|32000000|/store_00010001
            """.trimIndent()
        }

        val error = runCatching {
            GphotoSession(native).open(42, "/lib", "/files")
        }.exceptionOrNull()

        assertTrue(error is GphotoSessionException)
        assertTrue(error?.message.orEmpty().contains("invalid storage access flag"))
    }

    @Test
    fun shouldRejectStorageRow_whenReadOnlyFlagIsInvalid() {
        val native = FakeSessionNative().apply {
            openResponse = """
                OK
                model=Bad Frame Camera
                storage_supported=1
                storage=Card A|Main|/store_00010001|2|100|50
            """.trimIndent()
        }

        val error = runCatching {
            GphotoSession(native).open(42, "/lib", "/files")
        }.exceptionOrNull()

        assertTrue(error is GphotoSessionException)
        assertTrue(error?.message.orEmpty().contains("invalid storage access flag"))
    }

    @Test
    fun shouldRejectStorageRow_whenCapacityOrFreeSpaceIsInvalid() {
        for (row in listOf(
            "Card A|Main|/x|0|not-a-number|50",
            "Card A|Main|/x|0|-1|50",
            "Card A|Main|/x|0|100|not-a-number",
            "Card A|Main|/x|0|100|-1",
        )) {
            val native = FakeSessionNative().apply {
                openResponse = """
                    OK
                    model=Bad Frame Camera
                    storage_supported=1
                    storage=$row
                """.trimIndent()
            }
            val error = runCatching {
                GphotoSession(native).open(42, "/lib", "/files")
            }.exceptionOrNull()

            assertTrue("row '$row' should be rejected", error is GphotoSessionException)
            assertTrue(
                "row '$row' produced: ${error?.message}",
                error?.message.orEmpty().contains("capacity") ||
                    error?.message.orEmpty().contains("free-space"),
            )
        }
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
    fun shouldKeepCachedSnapshot_whenNativeRefreshIsUnavailable() {
        val native = object : GphotoSessionNative {
            override fun open(fd: Int, camlibDirectory: String, homeDirectory: String): String =
                "OK\nmodel=Generic PTP Camera\nstorage_supported=0\n"

            override fun describe(): String =
                "OK\nmodel=Generic PTP Camera\nstorage_supported=0\n"

            override fun close(): String = "OK\n"

            override fun enumerate(refresh: Boolean): String =
                if (refresh) {
                    "REFRESH_UNAVAILABLE\nreason=ptp2 folder cache cannot be invalidated safely\n"
                } else {
                    "OK\ncomplete=1\nroot_fallback=1\n" +
                        "file=-1|/DCIM|IMG_0001.JPG|10|20|image/jpeg\n"
                }
        }
        val session = GphotoSession(native)
        session.open(7, "/lib", "/files")

        val first = session.enumerate(refresh = false)
        val error = runCatching { session.enumerate(refresh = true) }.exceptionOrNull()
        val afterFailure = session.enumerate(refresh = false)

        assertTrue(error is GphotoRefreshUnavailableException)
        assertEquals(first, afterFailure)
        assertEquals(listOf("IMG_0001.JPG"), afterFailure.entries.map { it.name })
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
    fun shouldAllowRetry_whenNativeOpenFailedBeforeFdInjection() {
        val native = SequencedOpenNative(
            "ERROR\ncode=-4\nreason=Could not claim interface\nfd_consumed=0\n",
            "OK\nmodel=Retry Camera\nstorage_supported=0\n",
        )
        val session = GphotoSession(native)

        val first = runCatching { session.open(7, "/lib", "/files") }.exceptionOrNull()

        assertTrue(first is GphotoSessionException)
        // Before injection the descriptor is still owned by the caller, so a fresh attempt
        // (for example after a transient claim failure) must be allowed.
        val info = session.open(8, "/lib", "/files")

        assertEquals("Retry Camera", info.model)
        assertEquals(2, native.openCalls)
    }

    @Test
    fun shouldBlockRetry_whenNativeOpenFailedAfterFdInjection() {
        val native = SequencedOpenNative(
            "ERROR\ncode=-2\nreason=Could not initialize camera\nfd_consumed=1\n",
        )
        val session = GphotoSession(native)

        val first = runCatching { session.open(7, "/lib", "/files") }.exceptionOrNull()
        val second = runCatching { session.open(8, "/lib", "/files") }.exceptionOrNull()

        assertTrue(first is GphotoSessionException)
        assertTrue(second is GphotoSessionException)
        assertTrue(second?.message.orEmpty().contains("restart"))
        // The second attempt must never reach native: libgphoto2 would silently reuse the
        // descriptor cached from the first injection.
        assertEquals(1, native.openCalls)
    }

    @Test
    fun shouldTreatMissingFdConsumedFieldAsConsumed_whenNativeOpenFails() {
        val native = SequencedOpenNative("ERROR\ncode=-1\nreason=unknown failure\n")
        val session = GphotoSession(native)

        runCatching { session.open(7, "/lib", "/files") }
        val second = runCatching { session.open(8, "/lib", "/files") }.exceptionOrNull()

        assertTrue(second is GphotoSessionException)
        assertEquals(1, native.openCalls)
    }

    @Test
    fun shouldBlockRetry_whenOpenFailureFrameLooksLikeOutOfMemory() {
        // Native OOM frames have no fd_consumed field. The conservative reader must assume
        // the descriptor may already be cached instead of letting a retry reuse it.
        val native = SequencedOpenNative("ERROR\ncode=-1\nreason=out of memory\n")
        val session = GphotoSession(native)

        val first = runCatching { session.open(7, "/lib", "/files") }.exceptionOrNull()
        val second = runCatching { session.open(8, "/lib", "/files") }.exceptionOrNull()

        assertTrue(first is GphotoSessionException)
        assertTrue(second is GphotoSessionException)
        assertEquals(1, native.openCalls)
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
    fun shouldAttachCloseError_whenMalformedSuccessFrameIsReleased() {
        val native = FakeSessionNative().apply {
            openResponse = "OK\nstorage_supported=0\n"
            closeResponse = "ERROR\ncode=-7\nreason=close failed\n"
        }
        val session = GphotoSession(native)

        val error = runCatching { session.open(7, "/lib", "/files") }.exceptionOrNull()

        assertTrue(error is GphotoSessionException)
        assertTrue(native.calls.contains("close"))
        assertTrue(
            error?.suppressed?.any {
                it is GphotoSessionException && it.message.orEmpty().contains("close failed")
            } == true,
        )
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

    @Test
    fun shouldNotCloseAnotherSessionsSession_whenOpenIsRejectedAsAlreadyOpen() {
        val native = ExclusiveSessionNative()
        val first = GphotoSession(native)
        val second = GphotoSession(native)

        first.open(7, "/lib", "/files")
        val error = runCatching { second.open(8, "/lib", "/files") }.exceptionOrNull()

        assertTrue(error is GphotoSessionException)
        // A rejected open must never release the session another instance already owns.
        assertEquals(0, native.closeCalls)
        assertTrue(first.describe() != null)
        assertEquals(2, native.openCalls)
    }

    @Test
    fun shouldSerializeNativeOpenAcrossSessions_whenTwoInstancesOpenConcurrently() {
        val native = ConcurrencyProbeNative()
        val sessions = listOf(GphotoSession(native), GphotoSession(native))
        val start = CountDownLatch(1)
        val done = CountDownLatch(sessions.size)
        val failures = Collections.synchronizedList(mutableListOf<Throwable>())

        val workers = sessions.map { session ->
            thread {
                start.await()
                runCatching { session.open(7, "/lib", "/files") }
                    .onFailure { failures += it }
                done.countDown()
            }
        }
        start.countDown()

        assertTrue("concurrent opens did not finish", done.await(5, TimeUnit.SECONDS))
        workers.forEach { it.join() }

        assertTrue(failures.toString(), failures.isEmpty())
        // libgphoto2 keeps one Camera/GPContext for the whole process; entering native code
        // from two session objects at once would corrupt it, so the shared monitor must
        // prevent overlap even though the sessions are different instances.
        assertEquals(1, native.maxConcurrent)
    }

    private fun serialFrame(
        serial: String = "4839201137",
        status: String = "present",
        hex: String? = if (status == "present") utf8Hex(serial) else null,
        length: Int? = if (status == "present") serial.toByteArray(Charsets.UTF_8).size else null,
    ): String = buildString {
        append("OK\n")
        append("model=Canon EOS R100\n")
        append("serial_status=").append(status).append("\n")
        if (hex != null) append("serial_hex=").append(hex).append("\n")
        if (length != null) append("serial_length=").append(length).append("\n")
        append("storage_supported=0\n")
    }

    private fun utf8Hex(value: String): String =
        value.toByteArray(Charsets.UTF_8).joinToString("") { "%02X".format(it.toInt() and 0xFF) }

    private fun loadFixture(name: String): String =
        checkNotNull(javaClass.classLoader?.getResourceAsStream(name)) {
            "missing test fixture $name"
        }.bufferedReader().use { it.readText() }.trimEnd()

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

    /** Stands in for the process-global camera: a second open reports it as already taken. */
    private class ExclusiveSessionNative : GphotoSessionNative {
        var openCalls = 0
            private set
        var closeCalls = 0
            private set
        private var openSession = false

        override fun open(fd: Int, camlibDirectory: String, homeDirectory: String): String {
            openCalls += 1
            if (openSession) {
                return "ERROR\ncode=-1\nreason=a camera session is already open\nfd_consumed=1\n"
            }
            openSession = true
            return "OK\nmodel=Exclusive Camera\nstorage_supported=0\n"
        }

        override fun describe(): String = "OK\nmodel=Exclusive Camera\nstorage_supported=0\n"

        override fun close(): String {
            closeCalls += 1
            openSession = false
            return "OK\n"
        }
    }

    /** Replays a fixed sequence of open frames, repeating the last one after that. */
    private class SequencedOpenNative(
        private vararg val responses: String,
    ) : GphotoSessionNative {
        var openCalls = 0

        override fun open(fd: Int, camlibDirectory: String, homeDirectory: String): String {
            val response = responses[minOf(openCalls, responses.lastIndex)]
            openCalls += 1
            return response
        }

        override fun describe(): String = "OK\nmodel=Retry Camera\nstorage_supported=0\n"

        override fun close(): String = "OK\n"
    }

    /** Detects whether two sessions entered native code at the same time. */
    private class ConcurrencyProbeNative : GphotoSessionNative {
        private val inFlight = AtomicInteger()
        private val peak = AtomicInteger()

        val maxConcurrent: Int get() = peak.get()

        override fun open(fd: Int, camlibDirectory: String, homeDirectory: String): String {
            val current = inFlight.incrementAndGet()
            peak.accumulateAndGet(current) { previous, next -> maxOf(previous, next) }
            try {
                Thread.sleep(100)
                return "OK\nmodel=Concurrent Camera\nstorage_supported=0\n"
            } finally {
                inFlight.decrementAndGet()
            }
        }

        override fun describe(): String = "OK\nmodel=Concurrent Camera\nstorage_supported=0\n"

        override fun close(): String = "OK\n"
    }
}
