package cn.devcxl.photosync.activity

import cn.devcxl.photosync.ptp.manager.UsbPtpConnectionController

/**
 * The only place where a UI host's lifecycle may touch the process-owned camera session.
 *
 * The session belongs to the process, not to a view (docs/adr/0001). Refreshing detection is
 * always safe: attach events and resumes may change what is plugged in, but they must never open
 * a session, because a session locks the camera out of shooting until the user asks for it. A
 * teardown releases the camera only when it is a real exit; a system-driven recreate (rotation,
 * theme, language, `recreate()`) must leave a healthy session alone, otherwise the old instance's
 * `onDestroy` closes the initiator the new instance is about to use.
 *
 * Keeping the decision in one callable handler means the behavior can be driven end to end against
 * a real [UsbPtpConnectionController] instead of re-checking a boolean condition in isolation.
 */
internal class CameraSessionLifecycle(
    private val controller: UsbPtpConnectionController,
) {

    /** The host is being created; re-read presence but open nothing. */
    fun onHostCreated() {
        refreshDetectedCameras()
    }

    /** The host came back to the foreground; presence may have changed while it was away. */
    fun onHostResumed() {
        refreshDetectedCameras()
    }

    /** An attach broadcast arrived for this host; detection only, never a session. */
    fun onHostReceivedAttachIntent() {
        refreshDetectedCameras()
    }

    /**
     * The host is going away.
     *
     * @param isFinishing Whether the activity is finishing for good.
     * @param isChangingConfigurations Whether the teardown is part of a configuration change.
     */
    fun onHostDestroyed(isFinishing: Boolean, isChangingConfigurations: Boolean) {
        if (isFinishing && !isChangingConfigurations) {
            controller.disconnect("activity_finished")
        }
    }

    private fun refreshDetectedCameras() {
        controller.refreshAvailableCameras()
    }
}
