package cn.devcxl.photosync.gphoto

import kotlinx.coroutines.runBlocking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

import cn.devcxl.photosync.data.sync.SyncIdentityEvidence
import cn.devcxl.photosync.ptp.camera.CameraMediaKind
import cn.devcxl.photosync.ptp.camera.occurrenceKeys

class GphotoObjectSourceMappingTest {

    @Test
    fun shouldKeepWeakGphotoMetadataWeak_insteadOfPromotingItToStrongIdentity() {
        val entry = entry(name = "IMG_0001.JPG", size = 42, modified = 100)

        val descriptor = entry.toSyncDescriptor()

        assertNull(descriptor.strongId)
        assertEquals(SyncIdentityEvidence.WEAK, descriptor.evidence)
        assertEquals("/store_00010001", descriptor.storageKey)
        assertEquals("/store_00010001/DCIM/100CANON", descriptor.folder)
        assertEquals("IMG_0001.JPG", descriptor.fileName)
        assertEquals(42L, descriptor.sizeBytes)
        assertEquals(100L, descriptor.modifiedAtEpochSeconds)
    }

    @Test
    fun shouldKeepDuplicateWeakObjectsDistinct_byOccurrenceIndex() {
        val first = entry(name = "IMG_0001.JPG", size = 42, modified = 100)
        val second = entry(name = "IMG_0001.JPG", size = 42, modified = 100)

        val keys = occurrenceKeys(listOf(first.toSyncDescriptor(), second.toSyncDescriptor()))

        assertEquals(2, keys.size)
        assertEquals(0, keys[0].occurrenceIndex)
        assertEquals(1, keys[1].occurrenceIndex)
        assertTrue(keys[0] != keys[1])
    }

    @Test
    fun shouldMapJpegRawAndOtherMedia_withoutCallingThemStrong() {
        assertEquals(CameraMediaKind.JPEG, entry(name = "IMG_0001.JPG").toCameraMediaKind())
        assertEquals(CameraMediaKind.RAW, entry(name = "DSC_0001.NEF").toCameraMediaKind())
        assertEquals(CameraMediaKind.OTHER, entry(name = "README.TXT").toCameraMediaKind())
    }

    @Test
    fun shouldRecogniseCommonRawExtensions_includingCr3() {
        val rawExtensions = listOf(
            "CR3", "CR2", "ARW", "NEF", "DNG", "RAF", "RW2", "ORF", "SRW", "PEF",
        )
        for (extension in rawExtensions) {
            assertEquals(
                "IMG_0001.$extension must be RAW",
                CameraMediaKind.RAW,
                mediaKindForFileName("IMG_0001.$extension"),
            )
            assertEquals(
                "lower-case .${extension.lowercase()} must be RAW",
                CameraMediaKind.RAW,
                mediaKindForFileName("IMG_0001.${extension.lowercase()}"),
            )
        }
        assertEquals(CameraMediaKind.JPEG, mediaKindForFileName("IMG_0001.JPG"))
        assertEquals(CameraMediaKind.JPEG, mediaKindForFileName("IMG_0001.jpeg"))
        assertEquals(CameraMediaKind.OTHER, mediaKindForFileName("IMG_0001.TXT"))
    }

    @Test
    fun shouldUseTheInitialSnapshotForCatalogue_withoutAskingForARefresh() = runBlocking {
        val files = FakeFiles(
            GphotoEnumeration(
                entries = listOf(entry(name = "IMG_0001.JPG")),
                failures = emptyList(),
                complete = false,
                usedRootFallback = false,
            ),
        )

        val catalogue = files.catalogue()

        assertEquals(listOf("IMG_0001.JPG"), catalogue.objects.map { it.fileName })
        assertFalse(catalogue.complete)
        assertEquals(listOf(false), files.refreshCalls)
    }

    private fun entry(
        name: String,
        size: Long? = 42,
        modified: Long? = 100,
    ) = GphotoFileEntry(
        storageIndex = 0,
        storageLabel = "Card A",
        storageBaseDirectory = "/store_00010001",
        folder = "/store_00010001/DCIM/100CANON",
        name = name,
        sizeBytes = size,
        modifiedEpochSeconds = modified,
        mimeType = "image/jpeg",
        identity = GphotoObjectIdentity.Unknown(
            GphotoIdentityUnknownReason.NO_STABLE_OBJECT_IDENTIFIER,
        ),
    )

    private class FakeFiles(
        private val enumeration: GphotoEnumeration,
    ) : GphotoFileAccess {
        val refreshCalls = mutableListOf<Boolean>()

        override fun enumerate(refresh: Boolean): GphotoEnumeration {
            refreshCalls += refresh
            return enumeration
        }

        override fun download(
            request: GphotoDownloadRequest,
            listener: GphotoTransferListener?,
        ): GphotoDownloadResult = GphotoDownloadResult.Success(0, null)

        override fun cancelDownload() = Unit
    }
}
