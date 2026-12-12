package cn.devcxl.photosync.activity

import java.util.Locale

import cn.devcxl.photosync.ptp.manager.PendingPhoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingPhotosFormattingTest {

    private val labels = PendingPhotoMetaLabels(
        separator = "%1\$s · %2\$s",
        bytes = "%1\$d B",
        kilobytes = "%1\$s KB",
        megabytes = "%1\$s MB",
        unknown = "—"
    )

    @Test
    fun shouldFormatFolderAndBytes_whenSizeBelowOneKilobyte() {
        assertEquals(
            "100CANON · 512 B",
            formatPendingPhotoMeta("100CANON", 512L, labels, Locale.US)
        )
    }

    @Test
    fun shouldFormatFolderAndKilobytes_whenSizeBelowOneMegabyte() {
        assertEquals(
            "100CANON · 2.0 KB",
            formatPendingPhotoMeta("100CANON", 2048L, labels, Locale.US)
        )
    }

    @Test
    fun shouldFormatFolderAndMegabytes_whenSizeIsLarge() {
        assertEquals(
            "100CANON · 24.0 MB",
            formatPendingPhotoMeta("100CANON", 24L * 1024L * 1024L, labels, Locale.US)
        )
    }

    @Test
    fun shouldUseLocalizedDecimalSeparator_whenLocaleUsesComma() {
        assertEquals(
            "100K · 24,0 MB",
            formatPendingPhotoMeta("100K", 24L * 1024L * 1024L, labels, Locale.GERMANY)
        )
    }

    @Test
    fun shouldFallBackToPlaceholder_whenFolderIsBlank() {
        assertEquals(
            "— · 1.0 MB",
            formatPendingPhotoMeta("", 1024L * 1024L, labels, Locale.US)
        )
    }

    @Test
    fun shouldShowFolderOnly_whenSizeIsUnknown() {
        assertEquals("100CANON", formatPendingPhotoMeta("100CANON", null, labels, Locale.US))
        assertEquals("100CANON", formatPendingPhotoMeta("100CANON", 0L, labels, Locale.US))
    }

    @Test
    fun shouldFormatSeparatorThroughResourcePattern() {
        val custom = labels.copy(separator = "%1\$s (%2\$s)")

        assertEquals(
            "100CANON (24.0 MB)",
            formatPendingPhotoMeta("100CANON", 24L * 1024L * 1024L, custom, Locale.US)
        )
    }

    @Test
    fun shouldMapManagerPendingPhoto_toPresentationItem() {
        val photo = PendingPhoto(
            id = "snapshot:row",
            name = "DSC0001.ARW",
            folder = "100CANON",
            sizeBytes = 24L * 1024L * 1024L
        )

        assertEquals(
            PendingPhotoItem("snapshot:row", "DSC0001.ARW", "100CANON", 24L * 1024L * 1024L),
            toPendingPhotoItem(photo)
        )
    }

    @Test
    fun shouldMapActionableAndRecordPendingFlags() {
        val photo = PendingPhoto(
            id = "snapshot:row",
            name = "DSC0001.ARW",
            folder = "100CANON",
            sizeBytes = null,
            actionable = false,
            downloadedWaitingForRecord = true
        )

        val item = toPendingPhotoItem(photo)

        assertFalse(item.actionable)
        assertTrue(item.downloadedWaitingForRecord)
    }
}
