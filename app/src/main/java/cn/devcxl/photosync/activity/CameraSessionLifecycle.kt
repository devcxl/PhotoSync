package cn.devcxl.photosync.activity

/**
 * Whether an `Activity` teardown must release the process-owned camera session.
 *
 * The session belongs to the process, not to a view (docs/adr/0001): a system-driven recreate
 * (rotation, theme, language, `recreate()`) must not tear down a healthy session, because the old
 * instance's `onDestroy` would close the initiator the new instance is about to use. Only a real
 * exit releases the camera.
 *
 * `isChangingConfigurations` is checked as well as `isFinishing`: a teardown that is part of a
 * configuration change keeps the session even if the instance reports itself as finishing.
 *
 * @param isFinishing Whether the activity is finishing for good.
 * @param isChangingConfigurations Whether the teardown is part of a configuration change.
 */
internal fun shouldReleaseCameraSessionOnDestroy(
    isFinishing: Boolean,
    isChangingConfigurations: Boolean
): Boolean = isFinishing && !isChangingConfigurations
