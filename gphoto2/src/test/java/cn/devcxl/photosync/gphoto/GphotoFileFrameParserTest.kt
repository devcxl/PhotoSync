package cn.devcxl.photosync.gphoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the native file frame protocol. Enumeration must preserve the camera-library order,
 * surface every partial failure, and never turn weak metadata into an object identity.
 */
class GphotoFileFrameParserTest {

    @Test
    fun shouldPreserveStorageAndEntryOrder_whenEnumerationSucceedsPartially() {
        val frame = """
            OK
            complete=0
            root_fallback=0
            storage=0|Card A|/store_00010001
            storage=1|Card B|/store_00010002
            file=0|/store_00010001/DCIM/100CANON|IMG_0001.JPG|12345|1700000000|image/jpeg
            file=0|/store_00010001/DCIM/100CANON|IMG_0002.JPG|||
            file=1|/store_00010002/DCIM/100NIKON|DSC_0001.NEF|54321|1700000001|image/x-nikon-nef
            failure=file_info|0|/store_00010001/DCIM/100CANON|IMG_0003.JPG|-7|I/O problem
        """.trimIndent()

        val enumeration = GphotoFileFrameParser.parseEnumeration(frame)

        assertFalse(enumeration.complete)
        assertFalse(enumeration.usedRootFallback)
        assertEquals(1, enumeration.failures.size)
        assertEquals(
            listOf("IMG_0001.JPG", "IMG_0002.JPG", "DSC_0001.NEF"),
            enumeration.entries.map { it.name },
        )
        val first = enumeration.entries.first()
        assertEquals(0, first.storageIndex)
        assertEquals("Card A", first.storageLabel)
        assertEquals("/store_00010001", first.storageBaseDirectory)
        assertEquals("/store_00010001/DCIM/100CANON", first.folder)
        assertEquals(12_345L, first.sizeBytes)
        assertEquals(1_700_000_000L, first.modifiedEpochSeconds)
        assertEquals("image/jpeg", first.mimeType)
        assertEquals(
            GphotoObjectIdentity.Unknown(GphotoIdentityUnknownReason.NO_STABLE_OBJECT_IDENTIFIER),
            first.identity,
        )

        val missingMetadata = enumeration.entries[1]
        assertNull(missingMetadata.sizeBytes)
        assertNull(missingMetadata.modifiedEpochSeconds)
        assertNull(missingMetadata.mimeType)

        val failure = enumeration.failures.single()
        assertEquals(GphotoEnumerationStage.FILE_INFO, failure.stage)
        assertEquals(0, failure.storageIndex)
        assertEquals("/store_00010001/DCIM/100CANON", failure.folder)
        assertEquals("IMG_0003.JPG", failure.fileName)
        assertEquals(-7, failure.code)
        assertEquals("I/O problem", failure.message)
    }

    @Test
    fun shouldDecodeEscapedFields_whenFileNamesContainProtocolSeparators() {
        val frame = """
            OK
            complete=1
            root_fallback=1
            file=-1|/DCIM|IMG%7C0001%2500.JPG|10|20|image/jpeg
        """.trimIndent()

        val enumeration = GphotoFileFrameParser.parseEnumeration(frame)

        assertTrue(enumeration.complete)
        assertTrue(enumeration.usedRootFallback)
        assertNull(enumeration.entries.single().storageIndex)
        assertEquals("IMG|0001%00.JPG", enumeration.entries.single().name)
    }

    @Test
    fun shouldPreserveWhitespaceInCameraFileNames() {
        val frame = """
            OK
            complete=1
            root_fallback=1
            file=-1|/DCIM| IMG 0001.JPG |10|20|image/jpeg
        """.trimIndent()

        val entry = GphotoFileFrameParser.parseEnumeration(frame).entries.single()

        assertEquals(" IMG 0001.JPG ", entry.name)
    }

    @Test
    fun shouldMarkEnumerationIncomplete_whenFrameClaimsCompleteButCarriesFailures() {
        val frame = """
            OK
            complete=1
            root_fallback=0
            failure=folder_folders|0|/store_00010001||-4|Could not list folders
        """.trimIndent()

        val enumeration = GphotoFileFrameParser.parseEnumeration(frame)

        assertFalse(enumeration.complete)
        assertEquals(1, enumeration.failures.size)
    }

    @Test
    fun shouldRejectMalformedEnumerationRow_insteadOfSilentlyDroppingIt() {
        val frame = """
            OK
            complete=1
            root_fallback=0
            file=0|/DCIM/only-a-folder
        """.trimIndent()

        val error = runCatching { GphotoFileFrameParser.parseEnumeration(frame) }.exceptionOrNull()

        assertTrue(error is GphotoSessionException)
        assertTrue((error as GphotoSessionException).message.orEmpty().contains("file row"))
    }

    @Test
    fun shouldRaiseTypedRefreshUnavailable_whenNativeCannotRefresh() {
        val error = runCatching {
            GphotoFileFrameParser.parseEnumeration(
                "REFRESH_UNAVAILABLE\nreason=ptp2 folder cache cannot be invalidated safely\n",
            )
        }.exceptionOrNull()

        assertTrue(error is GphotoRefreshUnavailableException)
        assertTrue((error as GphotoRefreshUnavailableException).message.orEmpty().contains("cannot be invalidated"))
    }

    @Test
    fun shouldPropagateNativeEnumerationError() {
        val frame = "ERROR\ncode=-7\nreason=I/O problem\n"

        val error = runCatching { GphotoFileFrameParser.parseEnumeration(frame) }.exceptionOrNull()

        assertTrue(error is GphotoSessionException)
        assertEquals(-7, (error as GphotoSessionException).code)
        assertEquals("I/O problem", error.message)
    }

    @Test
    fun shouldParseSuccessfulDownload_whenTotalIsKnown() {
        val result = GphotoFileFrameParser.parseDownload("OK\nbytes=123\ntotal=456\n")

        assertEquals(GphotoDownloadResult.Success(123, 456), result)
    }

    @Test
    fun shouldParseSuccessfulDownload_whenTotalIsUnknown() {
        val result = GphotoFileFrameParser.parseDownload("OK\nbytes=123\ntotal=0\n")

        assertEquals(GphotoDownloadResult.Success(123, null), result)
    }

    @Test
    fun shouldParseCancellation_andReportPartialBytes() {
        val result = GphotoFileFrameParser.parseDownload(
            "CANCELLED\nbytes=12\ncleanup=ok\n",
        )

        assertEquals(GphotoDownloadResult.Cancelled(bytesWritten = 12, stagingFileRemoved = true), result)
    }

    @Test
    fun shouldParseDownloadFailure_andKeepCleanupResultExplicit() {
        val result = GphotoFileFrameParser.parseDownload(
            "ERROR\ncode=-7\nreason=I/O problem\nbytes=12\ncleanup=failed\n",
        )

        assertEquals(
            GphotoDownloadResult.Failure(
                code = -7,
                message = "I/O problem",
                bytesWritten = 12,
                stagingFileRemoved = false,
            ),
            result,
        )
    }
}
