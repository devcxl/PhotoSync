package cn.devcxl.photosync.editor.ui.workspace

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.View
import android.view.Window

import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

/**
 * Narrow seam around the platform IME visibility and hide operations.
 *
 * Production uses [AndroidEditorImeController] reading root window insets. Tests can supply a fake
 * implementation through the [EditorWorkspaceController] constructor so the Back priority
 * (IME -> drawer -> exit) is deterministic without a real soft keyboard.
 */
interface EditorImeController {

    /**
     * True when the soft keyboard is currently visible.
     */
    fun isImeVisible(): Boolean

    /**
     * Requests the soft keyboard to hide.
     */
    fun hideIme()
}

/**
 * Default [EditorImeController] backed by the view's root window insets and insets controller.
 *
 * @param view Any attached view of the editor window (usually the root view).
 */
class AndroidEditorImeController(private val view: View) : EditorImeController {

    override fun isImeVisible(): Boolean {
        val insets = ViewCompat.getRootWindowInsets(view) ?: return false
        return insets.isVisible(WindowInsetsCompat.Type.ime())
    }

    override fun hideIme() {
        val window = findWindow(view) ?: return
        WindowCompat.getInsetsController(window, view).hide(WindowInsetsCompat.Type.ime())
    }

    private fun findWindow(view: View): Window? {
        var context: Context? = view.context
        while (context is ContextWrapper) {
            if (context is Activity) return context.window
            context = context.baseContext
        }
        return null
    }
}
