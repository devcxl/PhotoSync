package cn.devcxl.photosync.editor.ui

import androidx.annotation.StringRes

/**
 * Non-blocking inline feedback surface of the editor.
 *
 * Production routes every non-export message into the top bar status slot via
 * [cn.devcxl.photosync.editor.ui.workspace.EditorStatusSlot]; tests inject a recording fake to
 * assert the shown wording without touching Android toasts.
 */
interface EditorFeedback {
    /** Shows the localized string [messageRes]. */
    fun show(@StringRes messageRes: Int)

    /** Shows an already localized [message]. */
    fun show(message: CharSequence)
}

/** No-op feedback used by tests that do not care about inline messages. */
object NoOpEditorFeedback : EditorFeedback {
    override fun show(@StringRes messageRes: Int) = Unit

    override fun show(message: CharSequence) = Unit
}
