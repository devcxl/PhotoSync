package cn.devcxl.photosync.activity

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Seam under test: [shouldReleaseCameraSessionOnDestroy] — the ADR 0001 rule that a camera session
 * belongs to the process and only a real activity exit releases it.
 *
 * These tests exist so a future edit cannot quietly turn any `onDestroy` into a disconnect: that
 * regression shows up as "connects, then immediately drops" after a rotation or theme change.
 */
class CameraSessionLifecycleTest {

    @Test
    fun shouldKeepCameraSession_whenActivityIsRecreatedForConfigurationChange() {
        assertFalse(
            shouldReleaseCameraSessionOnDestroy(
                isFinishing = false,
                isChangingConfigurations = true
            )
        )
    }

    @Test
    fun shouldKeepCameraSession_whenSystemDestroysActivityWithoutFinishingIt() {
        assertFalse(
            shouldReleaseCameraSessionOnDestroy(
                isFinishing = false,
                isChangingConfigurations = false
            )
        )
    }

    @Test
    fun shouldReleaseCameraSession_whenUserReallyLeavesTheActivity() {
        assertTrue(
            shouldReleaseCameraSessionOnDestroy(
                isFinishing = true,
                isChangingConfigurations = false
            )
        )
    }

    @Test
    fun shouldKeepCameraSession_whenFinishCoincidesWithConfigurationChange() {
        assertFalse(
            shouldReleaseCameraSessionOnDestroy(
                isFinishing = true,
                isChangingConfigurations = true
            )
        )
    }
}
