package cn.devcxl.photosync.editor.ui

import android.content.Context
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText

import androidx.appcompat.app.AlertDialog

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.ui.workspace.EditorModalHandle
import cn.devcxl.photosync.editor.ui.workspace.EditorModalPresenter
import cn.devcxl.photosync.editor.ui.workspace.EditorModalRequest

/**
 * Production [EditorModalPresenter] backed by the existing editor AlertDialogs.
 *
 * Only the four approved application modals are handled here; all of them dismiss through the
 * arbiter's single slot, and every dialog keeps its existing wording and callback semantics.
 * Each presentation wraps its callbacks so repeated dismiss/cancel notifications from the platform
 * dialog (which arrive asynchronously via the main looper) never double-fire business callbacks.
 *
 * @param context Themed context used to create dialogs.
 */
internal class AndroidEditorModalPresenter(
    private val context: Context
) : EditorModalPresenter {

    override fun show(
        request: EditorModalRequest,
        onDismissed: () -> Unit
    ): EditorModalHandle = when (request) {
        is EditorModalRequest.CloudConsent -> showConsent(request, onDismissed)
        is EditorModalRequest.CloudGeometryConflict -> showGeometryConflict(request, onDismissed)
        is EditorModalRequest.PresetNameInput -> showPresetNameInput(request, onDismissed)
        is EditorModalRequest.AiModelInstall -> showAiModelInstall(request, onDismissed)
    }

    private fun showConsent(
        request: EditorModalRequest.CloudConsent,
        onDismissed: () -> Unit
    ): EditorModalHandle {
        val callbacks = SessionCallbacks(onDismissed)
        val dialog = CloudDialogs.showConsent(
            context = context,
            onAccept = {
                request.onAccept()
                callbacks.dismissOnce()
            },
            onCancel = { callbacks.dismissOnce() },
            onDismiss = { callbacks.dismissOnce() }
        )
        center(dialog)
        // The disclosure stays non-cancellable for outside touches, but Back is explicitly the
        // cancel action: close without accepting and without sending anything.
        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode != KeyEvent.KEYCODE_BACK) return@setOnKeyListener false
            when (event.action) {
                KeyEvent.ACTION_DOWN -> true
                KeyEvent.ACTION_UP -> {
                    callbacks.dismissOnce()
                    if (dialog.isShowing) dialog.dismiss()
                    true
                }
                else -> false
            }
        }
        return dialogHandle(callbacks) {
            callbacks.dismissOnce()
            if (dialog.isShowing) dialog.dismiss()
        }
    }

    private fun showGeometryConflict(
        request: EditorModalRequest.CloudGeometryConflict,
        onDismissed: () -> Unit
    ): EditorModalHandle {
        val callbacks = SessionCallbacks(onDismissed)
        val dialog = CloudDialogs.showGeometryConflict(
            context = context,
            onRemoveLayer = {
                request.onRemoveLayer()
                callbacks.dismissOnce()
            },
            onCancel = {
                callbacks.cancelOnce { request.onCancel() }
                callbacks.dismissOnce()
            },
            onDismiss = { callbacks.dismissOnce() }
        )
        center(dialog)
        return dialogHandle(callbacks) {
            if (callbacks.isDismissed) return@dialogHandle
            callbacks.cancelOnce { request.onCancel() }
            callbacks.dismissOnce()
            if (dialog.isShowing) dialog.cancel()
        }
    }

    private fun showPresetNameInput(
        request: EditorModalRequest.PresetNameInput,
        onDismissed: () -> Unit
    ): EditorModalHandle {
        val callbacks = SessionCallbacks(onDismissed)
        val content = LayoutInflater.from(context)
            .inflate(R.layout.editor_preset_name_dialog, null)
        val input = content.findViewById<EditText>(R.id.editorPresetNameInput)
        val confirm = content.findViewById<View>(R.id.editorPresetNameConfirm)
        val cancel = content.findViewById<View>(R.id.editorPresetNameCancel)
        input.setText(request.initialName ?: "")
        input.setSelection(input.text?.length ?: 0)

        val dialog = AlertDialog.Builder(context)
            .setTitle(request.titleRes)
            .setView(content)
            .setOnCancelListener {
                callbacks.cancelOnce { request.onCancel() }
                callbacks.dismissOnce()
            }
            .setOnDismissListener { callbacks.dismissOnce() }
            .create()

        fun cancelCurrent() {
            callbacks.cancelOnce { request.onCancel() }
            callbacks.dismissOnce()
            if (dialog.isShowing) dialog.dismiss()
        }

        fun confirmCurrent() {
            if (callbacks.isDismissed) return
            val name = input.text?.toString()?.trim().orEmpty()
            if (dialog.isShowing) dialog.dismiss()
            if (name.isNotEmpty()) request.onConfirm(name)
            callbacks.dismissOnce()
        }

        confirm.setOnClickListener { confirmCurrent() }
        cancel.setOnClickListener { cancelCurrent() }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                confirmCurrent()
                true
            } else {
                false
            }
        }

        dialog.show()
        applyCenteredWindow(dialog)
        dialog.window?.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
        )
        input.requestFocus()
        return dialogHandle(callbacks) { cancelCurrent() }
    }

    private fun showAiModelInstall(
        request: EditorModalRequest.AiModelInstall,
        onDismissed: () -> Unit
    ): EditorModalHandle {
        val callbacks = SessionCallbacks(onDismissed)
        val dialog = AiModelPromptDialog.show(
            context = context,
            spec = request.spec,
            onDownload = {
                request.onDownload()
                callbacks.dismissOnce()
            },
            onImport = {
                request.onImport()
                callbacks.dismissOnce()
            },
            onDismiss = { callbacks.dismissOnce() },
            failureReason = request.failureReason,
            state = request.state,
            onCancel = { callbacks.dismissOnce() }
        )
        center(dialog)
        return dialogHandle(callbacks) {
            callbacks.dismissOnce()
            if (dialog.isShowing) dialog.cancel()
        }
    }

    private fun center(dialog: AlertDialog) {
        applyCenteredWindow(dialog)
    }

    private fun applyCenteredWindow(dialog: AlertDialog) {
        dialog.window?.setGravity(Gravity.CENTER)
    }

    private fun dialogHandle(
        callbacks: SessionCallbacks,
        dismissAction: () -> Unit
    ): EditorModalHandle = object : EditorModalHandle {
        override fun dismiss() {
            if (callbacks.isDismissed) return
            dismissAction()
        }
    }

    /** Idempotent per-dialog notifications so async platform dialog events cannot double fire. */
    private class SessionCallbacks(
        private val onDismissed: () -> Unit
    ) {
        private var dismissed = false
        private var cancelled = false

        val isDismissed: Boolean
            get() = dismissed

        fun dismissOnce() {
            if (dismissed) return
            dismissed = true
            onDismissed()
        }

        fun cancelOnce(action: () -> Unit) {
            if (cancelled || dismissed) return
            cancelled = true
            action()
        }
    }
}
