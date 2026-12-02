package cn.devcxl.photosync.ptp.camera.vendor

import org.junit.Assert.assertEquals
import org.junit.Test

import cn.devcxl.photosync.ptp.camera.SonyPropertySpec
import cn.devcxl.photosync.ptp.camera.sonyPropertyBlob
import cn.devcxl.photosync.ptp.protocol.PtpByteWriter

class SonyDevicePropertiesTest {

    @Test
    fun shouldParseCurrentValues_whenV3EnumerationCarriesSecondList() {
        val properties = SonyDeviceProperties.parse(
            sonyPropertyBlob(
                0x012c,
                SonyPropertySpec(0xd215, 0x0004, 0x8000),
                SonyPropertySpec(0xd222, 0x0004, 0x0011),
                SonyPropertySpec(0x5013, 0x0006, 1),
            ),
            0x012c,
        )

        assertEquals(0x8000L, properties[0xd215]?.currentValue)
        assertEquals(0x0011L, properties[0xd222]?.currentValue)
        assertEquals(1L, properties[0x5013]?.currentValue)
    }

    @Test
    fun shouldParseCurrentValues_whenV2EnumerationCarriesOneList() {
        val properties = SonyDeviceProperties.parse(
            sonyPropertyBlob(0x00c8, SonyPropertySpec(0xd215, 0x0004, 0x8000)),
            0x00c8,
        )

        assertEquals(0x8000L, properties[0xd215]?.currentValue)
    }

    @Test
    fun shouldKeepAlignment_whenBlobContainsRangeArrayAndStringProperties() {
        val writer = PtpByteWriter(512)
        writer.u32(4).u32(0)

        // Range-form property before the target.
        writer.u16(0xd000).u16(0x0004).u8(0).u8(1)
        writer.u16(0).u16(0).u8(1)
        writer.u16(0).u16(100).u16(1)

        // Array-form property before the target.
        writer.u16(0x5000).u16(0x4004).u8(0).u8(1)
        writer.u32(2).u16(1).u16(2)
        writer.u32(2).u16(3).u16(4)
        writer.u8(0)

        // String property before the target.
        writer.u16(0x5001).u16(0xffff).u8(0).u8(1)
        writePtpString(writer, "A")
        writePtpString(writer, "B")
        writer.u8(0)

        // The target must still be readable after all three layouts.
        writer.u16(0xd215).u16(0x0004).u8(1).u8(1)
        writer.u16(0).u16(0x8000).u8(2)
        writer.u16(1).u16(0x8000).u16(0)

        val properties = SonyDeviceProperties.parse(writer.build(), 0x012c)

        assertEquals(0L, properties[0xd000]?.currentValue)
        assertEquals(0L, properties[0x5000]?.currentValue)
        assertEquals(0x8000L, properties[0xd215]?.currentValue)
    }

    private fun writePtpString(writer: PtpByteWriter, value: String) {
        writer.u8(value.length + 1)
        value.forEach { writer.u16(it.code) }
        writer.u16(0)
    }
}
