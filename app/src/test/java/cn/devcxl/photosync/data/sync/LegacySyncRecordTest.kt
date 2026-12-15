package cn.devcxl.photosync.data.sync

import cn.devcxl.photosync.data.entity.SyncDevice

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pins how the legacy `SyncDevice` row is read after an upgrade.
 *
 * The three states the migration spec distinguishes cannot collapse into one: a device that
 * never synced must get a card baseline, a device whose record is empty or broken must ask,
 * and a synced device must never be trusted through handles the new stack cannot resolve.
 */
class LegacySyncRecordTest {

    private fun record(syncAt: Long?, idList: String?): SyncDevice = SyncDevice(
        deviceUUID = "canon-eos-r5",
        deviceName = "EOS R5",
        productName = "Canon EOS R5",
        manufacturerName = "Canon",
        vendorId = 0x04a9,
        productId = 0x1234,
        serialNumber = "4839201137",
        version = "1.0",
        syncIdList = idList,
        isSyncing = false,
        syncAt = syncAt,
        updatedAt = 10,
        createdAt = 5,
    )

    @Test
    fun shouldReportNoRecord_whenTheDeviceRowIsMissing() {
        assertEquals(LegacySyncRecord.NoRecord, classifyLegacySyncRecord(null))
    }

    @Test
    fun shouldReportNoRecord_whenTheRowWasCreatedButNeverSynced() {
        assertEquals(LegacySyncRecord.NoRecord, classifyLegacySyncRecord(record(syncAt = null, idList = "")))
    }

    @Test
    fun shouldReportEmpty_whenTheSyncedRecordHoldsNoHandle() {
        assertEquals(LegacySyncRecord.Empty, classifyLegacySyncRecord(record(syncAt = 100, idList = "")))
        assertEquals(LegacySyncRecord.Empty, classifyLegacySyncRecord(record(syncAt = 100, idList = "   ")))
    }

    @Test
    fun shouldReportPresent_whenTheSyncedRecordHoldsHandles() {
        assertEquals(
            LegacySyncRecord.Present(handles = listOf(1, 2, 3)),
            classifyLegacySyncRecord(record(syncAt = 100, idList = "1,2,3")),
        )
        assertEquals(
            LegacySyncRecord.Present(handles = listOf(7, Int.MAX_VALUE)),
            classifyLegacySyncRecord(record(syncAt = 100, idList = " 7 , 2147483647 ")),
        )
    }

    @Test
    fun shouldKeepSignedHighBitHandles_whenTheOldStackWroteNegativeInts() {
        // The old writer uses List<Int>.toString(), so a high-bit handle is a negative token.
        // 0xFFFFFFFF (-1) is PTP's reserved all-objects value and is rejected separately.
        val highBit = listOf(Int.MIN_VALUE, -2_147_483_646, -2)

        assertEquals(
            LegacySyncRecord.Present(handles = highBit),
            classifyLegacySyncRecord(record(syncAt = 100, idList = "-2147483648,-2147483646,-2")),
        )
    }

    @Test
    fun shouldReportCorrupt_whenTheSyncedRecordHasANonNumericToken() {
        assertEquals(
            LegacySyncRecord.Corrupt("invalid_token"),
            classifyLegacySyncRecord(record(syncAt = 100, idList = "1,foo,3")),
        )
    }

    @Test
    fun shouldReportCorrupt_whenTheSyncedRecordHasAnEmptySlot() {
        assertEquals(
            LegacySyncRecord.Corrupt("empty_slot"),
            classifyLegacySyncRecord(record(syncAt = 100, idList = "1,,3")),
        )
    }

    @Test
    fun shouldReportCorrupt_whenTheSyncedRecordRepeatsAHandle() {
        assertEquals(
            LegacySyncRecord.Corrupt("duplicate_handle"),
            classifyLegacySyncRecord(record(syncAt = 100, idList = "4,4")),
        )
    }

    @Test
    fun shouldReportCorrupt_whenTheSyncedRecordHasNoListAtAll() {
        assertEquals(
            LegacySyncRecord.Corrupt("missing_list"),
            classifyLegacySyncRecord(record(syncAt = 100, idList = null)),
        )
    }

    @Test
    fun shouldReportCorrupt_whenAHandleIsReservedOrOutsideTheSignedIntRange() {
        assertEquals(
            LegacySyncRecord.Corrupt("reserved_handle"),
            classifyLegacySyncRecord(record(syncAt = 100, idList = "0")),
        )
        assertEquals(
            LegacySyncRecord.Corrupt("reserved_handle"),
            classifyLegacySyncRecord(record(syncAt = 100, idList = "-1")),
        )
        // The old writer never emits an unsigned spelling; a huge positive token is a bad
        // row rather than a high-bit handle.
        assertEquals(
            LegacySyncRecord.Corrupt("out_of_range"),
            classifyLegacySyncRecord(record(syncAt = 100, idList = "4294967295")),
        )
    }

    @Test
    fun shouldLeaveTheRecordUnchanged_whenClassifying() {
        val original = record(syncAt = 100, idList = "1,2,3")
        val before = original.copy()

        classifyLegacySyncRecord(original)

        assertEquals(before, original)
    }
}
