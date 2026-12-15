package cn.devcxl.photosync.gphoto

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GphotoEventTestSwitchTest {

    @Test
    fun shouldStayDisabled_whenOnlyTheNewStackIsOn() {
        assertFalse(GphotoEventTestSwitch.enabled(
            eventFlag = false,
            importFlag = true,
            newStack = true,
        ))
    }

    @Test
    fun shouldStayDisabled_whenTheEventFlagIsOnWithoutTheNewStack() {
        assertFalse(GphotoEventTestSwitch.enabled(
            eventFlag = true,
            importFlag = true,
            newStack = false,
        ))
    }

    @Test
    fun shouldStayReadOnly_whenEventTestIsOnButImportIsOff() {
        assertFalse(GphotoEventTestSwitch.enabled(
            eventFlag = true,
            importFlag = false,
            newStack = true,
        ))
    }

    @Test
    fun shouldEnableOnly_whenBothSwitchesAreOn() {
        assertTrue(GphotoEventTestSwitch.enabled(
            eventFlag = true,
            importFlag = true,
            newStack = true,
        ))
    }
}
