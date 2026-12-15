package cn.devcxl.photosync.gphoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the versioned object-handle frame. Handles are unsigned 32-bit PTP values; equal
 * folder/name pairs are allowed and must remain separate rows.
 */
class GphotoObjectHandleFrameParserTest {

    @Test
    fun shouldParseFullListing_andPreserve32BitHandlesAndDuplicatePaths() {
        val listing = GphotoObjectHandleFrameParser.parse(
            frame(
                """
                object=1|1|14337|2|100|1700000000|2f73746f72655f30303031303030312f4443494d|494d475f303030312e4a5047
                object=4294967295|1|14337|2|200|1700000001|2f73746f72655f30303031303030312f4443494d|494d475f303030312e4a5047
                object=2|1|12289|3|0|0|2f73746f72655f30303031303030312f4443494d|31303043414e4f4e
                """.trimIndent(),
            ),
        )

        assertTrue(listing.complete)
        assertEquals(0, listing.failures)
        assertEquals(3, listing.objects.size)
        assertEquals(listOf(1L, 4_294_967_295L, 2L), listing.objects.map { it.handle })
        assertEquals(100L, listing.objects[0].sizeBytes)
        assertEquals(1_700_000_000L, listing.objects[0].modifiedEpochSeconds)
        assertTrue(listing.objects[0].isCardObject)
        assertFalse(listing.objects[0].isFolder)
        assertTrue(listing.objects[2].isFolder)

        val samePath = listing.byPath("/store_00010001/DCIM", "IMG_0001.JPG")
        assertEquals(2, samePath.size)
        assertEquals(setOf(1L, 4_294_967_295L), samePath.map { it.handle }.toSet())
    }

    @Test
    fun shouldParsePercentEncodedPath_andKeepPartialListing() {
        val listing = GphotoObjectHandleFrameParser.parse(
            """
            OK
            api_version=1
            complete=0
            count=1
            failures=1
            first_error=-7
            object=17|2|14337|2|300|1700000002|2f73746f72655f30303031303030322f4443494d2f31303043414e4f4e|494d477c303030312530302e4a5047
            """.trimIndent(),
        )

        assertFalse(listing.complete)
        assertEquals(1, listing.failures)
        assertEquals(-7, listing.firstError)
        assertEquals("/store_00010002/DCIM/100CANON", listing.objects.single().folder)
        assertEquals("IMG|0001%00.JPG", listing.objects.single().name)
    }

    @Test
    fun shouldKeepEmptyPartialListing_whenStorageIdsAreEmpty() {
        val listing = GphotoObjectHandleFrameParser.parse(
            """
            OK
            api_version=1
            complete=0
            count=0
            failures=1
            first_error=-1
            """.trimIndent(),
        )

        assertFalse(listing.complete)
        assertEquals(1, listing.failures)
        assertEquals(-1, listing.firstError)
        assertTrue(listing.objects.isEmpty())
    }

    @Test
    fun shouldRejectUnsupportedExtension() {
        val error = runCatching {
            GphotoObjectHandleFrameParser.parse(
                "UNSUPPORTED\nreason=libgphoto2 lacks the object-handle extension\n",
            )
        }.exceptionOrNull()

        assertTrue(error is GphotoObjectHandlesUnavailableException)
        assertTrue(error?.message.orEmpty().contains("object-handle extension"))
    }

    @Test
    fun shouldRejectDuplicateHandles() {
        val error = runCatching {
            GphotoObjectHandleFrameParser.parse(
                frame(
                    """
                    object=7|1|14337|2|1|1|2f73746f72655f30303031303030312f4443494d|412e4a5047
                    object=7|1|14337|2|2|2|2f73746f72655f30303031303030312f4443494d|422e4a5047
                    """.trimIndent(),
                ),
            )
        }.exceptionOrNull()

        assertTrue(error is GphotoSessionException)
        assertTrue(error?.message.orEmpty().contains("duplicate object handle"))
    }

    @Test
    fun shouldRejectMalformedCountVersionAndRows() {
        val validRow = "object=1|1|14337|2|1|1|2f78|412e4a5047"
        val malformedFrames = listOf(
            frame(validRow).replace("count=1", "count=2"),
            frame(validRow).replace("api_version=1", "api_version=2"),
            frame("object=1|1|14337|2|1|1|2f78"),
            frame("object=not-a-number|1|14337|2|1|1|2f78|412e4a5047"),
            frame("object=1|1|99999|2|1|1|2f78|412e4a5047"),
            frame(validRow).replace("complete=1", "complete=1\nfailures=1"),
        )

        for (raw in malformedFrames) {
            val error = runCatching { GphotoObjectHandleFrameParser.parse(raw) }.exceptionOrNull()
            assertTrue("frame should be rejected:\n$raw", error is GphotoSessionException)
        }
    }

    @Test
    fun shouldParseLightweightHandleRefs_withCompleteAndPartialSemantics() {
        val listing = GphotoObjectHandleFrameParser.parseRefs(
            """
            OK
            api_version=1
            complete=1
            count=2
            failures=0
            first_error=0
            ref=4294967294|1
            ref=7|2
            """.trimIndent(),
        )

        assertTrue(listing.complete)
        assertEquals(0, listing.failures)
        assertEquals(
            listOf(GphotoObjectHandleRef(4_294_967_294L, 1L), GphotoObjectHandleRef(7L, 2L)),
            listing.objects,
        )

        val partial = GphotoObjectHandleFrameParser.parseRefs(
            """
            OK
            api_version=1
            complete=0
            count=1
            failures=2
            first_error=-7
            ref=9|1
            """.trimIndent(),
        )
        assertFalse(partial.complete)
        assertEquals(2, partial.failures)
        assertEquals(-7, partial.firstError)
        assertEquals(listOf(GphotoObjectHandleRef(9L, 1L)), partial.objects)
    }

    @Test
    fun shouldRejectMalformedOrOversizedRefFrames() {
        val valid = "ref=1|1"
        val malformedFrames = listOf(
            "OK\napi_version=1\ncomplete=1\ncount=2\nfailures=0\nfirst_error=0\nref=1|1",
            "OK\napi_version=2\ncomplete=1\ncount=1\nfailures=0\nfirst_error=0\nref=1|1",
            "OK\napi_version=1\ncomplete=1\ncount=1\nfailures=1\nfirst_error=0\nref=1|1",
            "OK\napi_version=1\ncomplete=1\ncount=1\nfailures=0\nfirst_error=0\n$valid\nref=1|2",
            "OK\napi_version=1\ncomplete=1\ncount=1\nfailures=0\nfirst_error=0\nref=1",
            "OK\napi_version=1\ncomplete=1\ncount=1\nfailures=0\nfirst_error=0\nref=4294967296|1",
            "OK\napi_version=1\ncomplete=1\ncount=1\nfailures=0\nfirst_error=0\nref=1|1\nunknown=1",
            "OK\napi_version=1\ncomplete=1\ncount=1\nfailures=0\nfirst_error=0\nref=1|1\ncomplete=0",
            "UNKNOWN\n",
        )
        for (raw in malformedFrames) {
            val error = runCatching { GphotoObjectHandleFrameParser.parseRefs(raw) }.exceptionOrNull()
            assertTrue("refs frame should be rejected:\n$raw", error is GphotoSessionException)
        }
    }

    @Test
    fun shouldParseStrictDetailFrame_andBoundaries() {
        val detail = GphotoObjectHandleFrameParser.parseDetail(detailFrame())
        assertEquals(42L, detail.handle)
        assertEquals(1L, detail.storageId)
        assertEquals(0x3801, detail.objectFormat)
        assertEquals(2L, detail.flags)
        assertEquals(1234L, detail.sizeBytes)
        assertEquals(1_700_000_000L, detail.modifiedEpochSeconds)
        assertEquals("/store_00010001/DCIM", detail.folder)
        assertEquals("IMG_0042.JPG", detail.name)
    }

    @Test
    fun shouldRejectMalformedDetailFrames_andUnsupportedDetail() {
        val valid = detailFrame()
        val malformed = listOf(
            valid.replace("api_version=1", "api_version=2"),
            valid.replace("handle=42", "handle=0"),
            valid.replace("handle=42", "handle=4294967295"),
            valid.replace("storage_id=1", "storage_id=4294967295"),
            valid.replace("object_format=14337", "object_format=70000"),
            valid.replace("size=1234", "size=-1"),
            valid.replace("mtime=1700000000", "mtime=not-a-number"),
            valid.replace("folder_hex=2f73746f72655f30303031303030312f4443494d", "folder_hex=2f6"),
            valid.replace("name_hex=494d475f303034322e4a5047", "name_hex=494d4"),
            valid + "\nextra=1",
            valid.lines().filterNot { it.startsWith("flags=") }.joinToString("\n"),
            valid.replace("folder_hex=2f73746f72655f30303031303030312f4443494d", "folder_hex=ff"),
            valid.replace("name_hex=494d475f303034322e4a5047", "name_hex=2e2e"),
        )
        for (raw in malformed) {
            val error = runCatching { GphotoObjectHandleFrameParser.parseDetail(raw) }.exceptionOrNull()
            assertTrue("detail frame should be rejected:\n$raw", error is GphotoSessionException)
        }
        val unsupported = runCatching {
            GphotoObjectHandleFrameParser.parseDetail("UNSUPPORTED\nreason=detail unsupported\n")
        }.exceptionOrNull()
        assertTrue(unsupported is GphotoObjectHandlesUnavailableException)
    }

    private fun detailFrame(): String = listOf(
        "OK",
        "api_version=1",
        "handle=42",
        "storage_id=1",
        "object_format=14337",
        "flags=2",
        "size=1234",
        "mtime=1700000000",
        "folder_hex=" + "/store_00010001/DCIM".toByteArray().toHex(),
        "name_hex=" + "IMG_0042.JPG".toByteArray().toHex(),
    ).joinToString("\n")

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun frame(objects: String): String = buildString {
        appendLine("OK")
        appendLine("api_version=1")
        appendLine("complete=1")
        appendLine("count=${objects.lineSequence().count { it.isNotBlank() }}")
        appendLine("failures=0")
        appendLine("first_error=0")
        appendLine(objects)
    }
}
