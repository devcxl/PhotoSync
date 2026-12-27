package cn.devcxl.photosync.editor.ui.workspace

import android.view.View

import androidx.annotation.StringRes

import cn.devcxl.photosync.editor.vision.AiModelFailureReason
import cn.devcxl.photosync.editor.vision.AiModelInstallUiState
import cn.devcxl.photosync.editor.vision.AiModelSpec

/**
 * The only application modals allowed by the editor modal policy.
 *
 * System UI (SAF document picker, permission prompts and the IME) is deliberately not part of this
 * enum: it never occupies the application modal slot.
 */
enum class EditorModalKind {
    CLOUD_CONSENT,
    CLOUD_GEOMETRY_CONFLICT,
    PRESET_NAME_INPUT,
    AI_MODEL_INSTALL,
    CLOUD_AUTO_TETHER_CONSENT
}

/**
 * One request to present an approved application modal.
 *
 * Requests carry their business callbacks so the arbiter owns neither editor state nor network or
 * storage semantics, and a presenter can be replaced by a fake in tests.
 */
sealed interface EditorModalRequest {
    /** Which approved modal this request represents. */
    val kind: EditorModalKind

    /** Control that triggered the modal; focus returns here after it closes. */
    val trigger: View? get() = null

    /** One-time cloud privacy and cost disclosure; cancel closes without accepting or sending. */
    data class CloudConsent(
        val onAccept: () -> Unit,
        override val trigger: View? = null
    ) : EditorModalRequest {
        override val kind: EditorModalKind get() = EditorModalKind.CLOUD_CONSENT
    }

    /** Non-destructive cloud geometry guard; either remove the layer and apply or cancel the edit. */
    data class CloudGeometryConflict(
        val onRemoveLayer: () -> Unit,
        val onCancel: () -> Unit = {},
        override val trigger: View? = null
    ) : EditorModalRequest {
        override val kind: EditorModalKind get() = EditorModalKind.CLOUD_GEOMETRY_CONFLICT
    }

    /** Single-line preset save/rename name input; cancel closes without confirming. */
    data class PresetNameInput(
        @StringRes val titleRes: Int,
        val initialName: String?,
        val onConfirm: (String) -> Unit,
        val onCancel: () -> Unit = {},
        override val trigger: View? = null
    ) : EditorModalRequest {
        override val kind: EditorModalKind get() = EditorModalKind.PRESET_NAME_INPUT
    }

    /**
     * Automatic-sending disclosure shown when a preset carrying a cloud prompt template is first
     * enabled as the live tether preset. Cancel keeps the previous live preset untouched.
     */
    data class CloudAutoTetherConsent(
        val onAccept: () -> Unit,
        val onCancel: () -> Unit = {},
        override val trigger: View? = null
    ) : EditorModalRequest {
        override val kind: EditorModalKind get() = EditorModalKind.CLOUD_AUTO_TETHER_CONSENT
    }

    /** First-install confirmation shared by the subject, erase and RAW-denoise model artifacts. */
    data class AiModelInstall(
        val spec: AiModelSpec,
        val onDownload: () -> Unit,
        val onImport: () -> Unit,
        val onDismiss: () -> Unit = {},
        val failureReason: AiModelFailureReason? = null,
        val state: AiModelInstallUiState? = null,
        override val trigger: View? = null
    ) : EditorModalRequest {
        override val kind: EditorModalKind get() = EditorModalKind.AI_MODEL_INSTALL
    }
}

/**
 * Closable handle returned by a presenter so Back can dismiss the active modal.
 *
 * Implementations must close the underlying dialog as a cancel action, synchronously invoke any
 * cancel callback (when the request has one), and then invoke the dismissal callback passed to
 * [EditorModalPresenter.show].
 */
interface EditorModalHandle {
    /** Closes the modal as Back/cancel. */
    fun dismiss()
}

/**
 * Narrow routing seam for editor features that need to request an approved modal.
 *
 * Production routes every request into [EditorModalArbiter]; returning false means another modal is
 * active and the request was ignored (not queued).
 */
fun interface EditorModalRequester {
    fun request(request: EditorModalRequest): Boolean
}

/** Dialog presentation seam: production uses AlertDialogs, tests inject a recording fake. */
interface EditorModalPresenter {
    /**
     * Shows [request] and reports its dismissal through [onDismissed] exactly once.
     *
     * Called only after the arbiter has confirmed that no other application modal is open.
     */
    fun show(request: EditorModalRequest, onDismissed: () -> Unit): EditorModalHandle

    /**
     * Releases any active dialog/window owned by the presenter when the editor is destroyed.
     *
     * Implementations must dismiss silently without invoking business callbacks and be idempotent.
     */
    fun release() = Unit
}

/** Narrow callback surface the arbiter uses to keep editor chrome in sync with modal visibility. */
interface EditorModalHost {
    /** Called before the presenter shows the modal; cancels gestures and blocks editor input. */
    fun onModalWillShow(kind: EditorModalKind, trigger: View?)

    /** Called once the modal has closed, been cancelled or confirmed; restores background input. */
    fun onModalDismissed(kind: EditorModalKind, trigger: View?)
}

/**
 * Process-death restoration policy hook.
 *
 * Modals and their drafts are intentionally never restored after process death; ticket #79 owns
 * the actual editor navigation restoration and reads this policy instead of serializing modals.
 */
fun interface EditorModalRestorationPolicy {
    /** Returns the request to restore after process death, or `null` when nothing is restored. */
    fun restoredRequest(): EditorModalRequest?

    companion object {
        /** Default policy: no modal or draft survives process death. */
        val NeverRestore = EditorModalRestorationPolicy { null }
    }
}

/**
 * Single-slot arbiter for the approved application modals.
 *
 * While a modal is active every later request is ignored without invoking the presenter or queuing
 * work, regardless of its source or whether it is a duplicate/concurrent click. Closing, cancelling
 * or confirming the active modal releases the slot so the next request can show normally.
 */
class EditorModalArbiter(
    private val presenter: EditorModalPresenter,
    private val host: EditorModalHost
) {

    /** Currently active approved modal kind, or `null` when the editor is free. */
    var activeKind: EditorModalKind? = null
        private set

    /** Currently active request, or `null` when the editor is free. */
    var activeRequest: EditorModalRequest? = null
        private set

    /** True while an approved application modal owns the modal slot. */
    val isModalActive: Boolean
        get() = activeKind != null

    private var activeTrigger: View? = null
    private var activeHandle: EditorModalHandle? = null
    private var sessionToken: Int = 0
    private var dismissedToken: Int = -1
    private var released: Boolean = false

    /** True while an active presenter handle is registered (cleared on dismiss and release). */
    internal val hasActiveHandle: Boolean
        get() = activeHandle != null

    /**
     * Requests [request] to be shown when no application modal is active.
     *
     * @param trigger Fallback trigger control when [EditorModalRequest.trigger] is null.
     * @return True when the modal was shown, false when an active modal caused the request to be
     *   ignored or the arbiter has been released. Ignored requests are not queued or applied
     *   later.
     */
    fun request(request: EditorModalRequest, trigger: View? = null): Boolean {
        if (released || activeKind != null) return false
        val effectiveTrigger = trigger ?: request.trigger
        val token = ++sessionToken
        activeKind = request.kind
        activeRequest = request
        activeTrigger = effectiveTrigger
        activeHandle = null
        host.onModalWillShow(request.kind, effectiveTrigger)
        val handle = try {
            presenter.show(request) { onPresenterDismissed(token) }
        } catch (error: Throwable) {
            finish(token, cancelled = true)
            throw error
        }
        if (token == sessionToken && activeKind != null) {
            activeHandle = handle
        }
        return true
    }

    /**
     * Dismisses the active modal as a Back/cancel action.
     *
     * @return True when a modal was active and has been closed, false when there was none.
     */
    fun dismissActive(): Boolean {
        if (released) return false
        activeKind ?: return false
        val token = sessionToken
        val request = activeRequest
        val handle = activeHandle
        activeHandle = null
        handle?.dismiss()
        if (token == sessionToken && activeKind != null) {
            // A presenter that failed to report dismissal synchronously must not wedge the slot.
            cancelRequest(request)
            finish(token, cancelled = false)
        }
        return true
    }

    /**
     * Releases the modal slot for editor destruction without invoking host focus/layout callbacks
     * or business cancellation callbacks. Idempotent; later requests and late presenter
     * dismissals are ignored.
     */
    fun release() {
        if (released) return
        released = true
        sessionToken++
        dismissedToken = sessionToken
        activeKind = null
        activeRequest = null
        activeTrigger = null
        activeHandle = null
    }

    private fun onPresenterDismissed(token: Int) {
        finish(token, cancelled = false)
    }

    private fun finish(token: Int, cancelled: Boolean) {
        if (token != sessionToken) return
        val kind = activeKind ?: return
        if (dismissedToken == token) return
        dismissedToken = token
        val request = activeRequest
        val trigger = activeTrigger
        if (cancelled) cancelRequest(request)
        activeKind = null
        activeRequest = null
        activeTrigger = null
        activeHandle = null
        host.onModalDismissed(kind, trigger)
        if (request is EditorModalRequest.AiModelInstall) {
            request.onDismiss()
        }
    }

    private fun cancelRequest(request: EditorModalRequest?) {
        when (request) {
            is EditorModalRequest.CloudGeometryConflict -> request.onCancel()
            is EditorModalRequest.PresetNameInput -> request.onCancel()
            is EditorModalRequest.CloudAutoTetherConsent -> request.onCancel()
            else -> Unit
        }
    }
}
