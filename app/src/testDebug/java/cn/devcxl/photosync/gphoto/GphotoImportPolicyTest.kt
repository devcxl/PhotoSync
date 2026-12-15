package cn.devcxl.photosync.gphoto

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** requireDrivers turns on the test-build session; it must not turn on directory import. */
class GphotoImportPolicyTest {

    @Test
    fun shouldStayReadOnly_whenDriversAreOnAndImportIsOff() {
        assertFalse(GphotoImportPolicy.enabled(importFlag = false, newStack = true))
    }

    @Test
    fun shouldStayDisabled_whenImportIsOnButTheNewStackIsNot() {
        assertFalse(GphotoImportPolicy.enabled(importFlag = true, newStack = false))
    }

    @Test
    fun shouldEnableOnly_whenBothSwitchesAreOn() {
        assertTrue(GphotoImportPolicy.enabled(importFlag = true, newStack = true))
    }
}
