package cn.devcxl.photosync.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins when a device key may be treated as one camera's identity.
 *
 * A camera that does not expose a real serial number produces the same key on every unit of
 * that model. Records and identifiers must not be shared through such a key, because one
 * camera's imports would then suppress another camera's photos.
 */
class SyncDeviceIdentityTest {

    @Test
    fun shouldBeStable_whenTheSerialIsReal() {
        val identity = syncDeviceIdentity("Canon_EOS R5_4839201137", "4839201137")

        assertTrue(identity.stable)
        assertEquals("Canon_EOS R5_4839201137", identity.deviceKey)
    }

    @Test
    fun shouldBeUnstable_whenTheSerialCouldNotBeRead() {
        assertFalse(syncDeviceIdentity("no-permission-1193:4660", null).stable)
    }

    @Test
    fun shouldBeUnstable_whenTheSerialIsBlank() {
        assertFalse(syncDeviceIdentity("Canon_EOS R5_", "").stable)
        assertFalse(syncDeviceIdentity("Canon_EOS R5_   ", "   ").stable)
    }

    @Test
    fun shouldBeUnstable_whenTheSerialIsAnAllZeroPlaceholder() {
        assertFalse(syncDeviceIdentity("Canon_EOS R5_000000000000", "000000000000").stable)
        assertFalse(syncDeviceIdentity("Sony_ILCE-7M3_0", "0").stable)
    }

    @Test
    fun shouldRecognisePlaceholderSerials() {
        assertTrue(isPlaceholderSerial(null))
        assertTrue(isPlaceholderSerial(" "))
        assertTrue(isPlaceholderSerial("0000"))
        assertFalse(isPlaceholderSerial("000000000001"))
        assertFalse(isPlaceholderSerial("4839201137"))
    }
}
