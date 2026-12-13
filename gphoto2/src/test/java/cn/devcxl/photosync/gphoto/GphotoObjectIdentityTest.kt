package cn.devcxl.photosync.gphoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The public libgphoto2 surface exposes no PTP object handle. Path, file name, size and mtime
 * are weak candidates and must never become a [GphotoObjectIdentity.Stable].
 */
class GphotoObjectIdentityTest {

    @Test
    fun shouldReportUnknown_forEntriesThatOnlyShareWeakMetadata() {
        val first = entry(name = "IMG_0001.JPG", size = 42, modified = 100)
        val second = entry(name = "IMG_0001.JPG", size = 42, modified = 100)

        assertTrue(first.identity is GphotoObjectIdentity.Unknown)
        assertTrue(second.identity is GphotoObjectIdentity.Unknown)
        assertEquals(first.identity, second.identity)
        assertEquals(
            GphotoIdentityUnknownReason.NO_STABLE_OBJECT_IDENTIFIER,
            (first.identity as GphotoObjectIdentity.Unknown).reason,
        )
    }

    @Test
    fun shouldNotTurnWalkerMetadataIntoStableIdentity() {
        val entry = entry(name = "DSC_0001.NEF", size = 999, modified = 123)

        assertNotEquals(
            GphotoObjectIdentity.Stable("DSC_0001.NEF"),
            entry.identity,
        )
        assertNotEquals(
            GphotoObjectIdentity.Stable("999"),
            entry.identity,
        )
    }

    @Test
    fun shouldAcceptOnlyNonBlankExternalStrongIdentifier() {
        assertTrue(GphotoObjectIdentity.fromStrongIdentifier(null) is GphotoObjectIdentity.Unknown)
        assertTrue(GphotoObjectIdentity.fromStrongIdentifier("  ") is GphotoObjectIdentity.Unknown)
        assertEquals(
            GphotoObjectIdentity.Stable("ptp:0x0000002a"),
            GphotoObjectIdentity.fromStrongIdentifier("ptp:0x0000002a"),
        )
    }

    private fun entry(name: String, size: Long, modified: Long) = GphotoFileEntry(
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
}
