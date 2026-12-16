package cn.devcxl.photosync.editor.ui

import android.app.Activity
import android.view.View
import android.view.ViewGroup

import org.robolectric.Robolectric
import org.robolectric.android.controller.ActivityController

/**
 * Minimal attached window for Robolectric focus tests.
 *
 * Production focus anchors require a view to be attached to a live window and measured; an inflated
 * view that was never added to a window is intentionally rejected by [EditorModalFocusAnchors].
 */
internal class EditorTestWindow {
    private val controller: ActivityController<Activity> =
        Robolectric.buildActivity(Activity::class.java).create()
    private val activity: Activity
        get() = controller.get()

    fun attach(view: View) {
        activity.setContentView(
            view,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        controller.start().resume().visible()
    }

    fun close() {
        runCatching { activity.finish() }
        runCatching { controller.pause().stop().destroy() }
    }
}
