package cn.devcxl.photosync.ptp.manager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the USB-first / PTP-fallback identity choice used by [AndroidDeviceSyncRecords].
 *
 * The USB descriptor serial stays authoritative, but an R100 with no permission-readable USB
 * serial must still reach one stable ledger key from the PTP DeviceInfo serial. Placeholder
 * values are rejected and leave the identity unstable (session-only).
 */
class DeviceSyncIdentitySelectionTest {

    private fun identity(
        usbSerial: String?,
        usbFailed: Boolean = false,
        ptpSerial: String? = null,
    ) = resolveSyncDeviceIdentity(
        manufacturer = "Canon",
        product = "EOS R100",
        usbSerial = usbSerial,
        usbSerialFailed = usbFailed,
        vendorId = 0x04a9,
        productId = 0x1234,
        ptpSerial = ptpSerial,
    )

    @Test
    fun shouldPreferUsbSerial_whenBothUsbAndPtpSerialsAreUsable() {
        val selected = identity(usbSerial = "USB-111", ptpSerial = "PTP-222")

        assertTrue(selected.stable)
        assertEquals("Canon_EOS R100_USB-111", selected.deviceKey)
    }

    @Test
    fun shouldFallBackToPtpSerial_whenUsbSerialIsUnavailable() {
        val selected = identity(usbSerial = null, usbFailed = true, ptpSerial = "PTP-222")

        assertTrue(selected.stable)
        assertEquals("Canon_EOS R100_ptp:5054502d323232", selected.deviceKey)
    }

    @Test
    fun shouldFallBackToPtpSerial_whenUsbSerialIsBlankOrAllZero() {
        for (placeholder in listOf("", "   ", "000000000000", "0")) {
            val selected = identity(usbSerial = placeholder, ptpSerial = " PTP-222 ")

            assertTrue("placeholder '$placeholder'", selected.stable)
            assertEquals("Canon_EOS R100_ptp:205054502d32323220", selected.deviceKey)
        }
    }

    @Test
    fun shouldUseDistinctKeys_whenUsbAndPtpSourcesReportTheSameSerialString() {
        val sameSerial = "SAME-1"
        val usbIdentity = identity(usbSerial = sameSerial, ptpSerial = "different")
        val ptpIdentity = identity(usbSerial = "0000", ptpSerial = sameSerial)

        assertTrue(usbIdentity.stable)
        assertTrue(ptpIdentity.stable)
        assertEquals("Canon_EOS R100_SAME-1", usbIdentity.deviceKey)
        assertEquals("Canon_EOS R100_ptp:53414d452d31", ptpIdentity.deviceKey)
        assertNotEquals(usbIdentity.deviceKey, ptpIdentity.deviceKey)
    }

    @Test
    fun shouldHexEncodePtpSerialSoSeparatorsAndCollisionProneValuesStayDistinct() {
        val pipe = identity(usbSerial = "0000", ptpSerial = "A|B")
        val space = identity(usbSerial = "0000", ptpSerial = "A B")
        val newline = identity(usbSerial = "0000", ptpSerial = "A|B\n")

        assertEquals("Canon_EOS R100_ptp:417c42", pipe.deviceKey)
        assertEquals("Canon_EOS R100_ptp:412042", space.deviceKey)
        assertEquals("Canon_EOS R100_ptp:417c420a", newline.deviceKey)
        assertNotEquals(pipe.deviceKey, space.deviceKey)
        assertNotEquals(pipe.deviceKey, newline.deviceKey)
        assertFalse(pipe.deviceKey.contains('|'))
        assertFalse(newline.deviceKey.contains('\n'))
    }

    @Test
    fun shouldKeepLongPtpSerialsDistinctWithoutTruncatingTheKey() {
        val prefix = "X".repeat(127)
        val first = identity(usbSerial = "0000", ptpSerial = prefix + "A")
        val second = identity(usbSerial = "0000", ptpSerial = prefix + "B")

        assertTrue(first.stable)
        assertTrue(second.stable)
        assertNotEquals(first.deviceKey, second.deviceKey)
        assertEquals("Canon_EOS R100_${ptpSerialKeyToken(prefix + "A")}", first.deviceKey)
    }

    @Test
    fun shouldStayUnstable_whenBothSerialsAreUnavailableOrPlaceholders() {
        for ((usb, failed) in listOf(
            null to true,
            null to false,
            "" to false,
            "0000" to false,
            "   " to false,
        )) {
            for (ptp in listOf(null, "", "   ", "00000000")) {
                val selected = identity(usbSerial = usb, usbFailed = failed, ptpSerial = ptp)

                assertFalse("usb=$usb ptp=$ptp", selected.stable)
            }
        }
    }

    @Test
    fun shouldKeepLegacyFallbackKey_whenUsbSerialReadWasDenied() {
        val selected = identity(usbSerial = null, usbFailed = true, ptpSerial = null)

        assertFalse(selected.stable)
        assertEquals("Canon_EOS R100_no-permission-1193:4660", selected.deviceKey)
    }
}
