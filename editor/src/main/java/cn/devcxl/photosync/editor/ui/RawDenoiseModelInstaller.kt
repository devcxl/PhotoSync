package cn.devcxl.photosync.editor.ui

import java.io.File
import java.io.InputStream

import android.content.Context
import android.view.View

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import timber.log.Timber

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.ui.panels.AiInferenceBarController
import cn.devcxl.photosync.editor.vision.AiModelCatalog
import cn.devcxl.photosync.editor.vision.AiModelDownloadCancellation
import cn.devcxl.photosync.editor.vision.AiModelDownloadManager
import cn.devcxl.photosync.editor.vision.AiModelFailureUiCopy
import cn.devcxl.photosync.editor.vision.AiModelInstallUi
import cn.devcxl.photosync.editor.vision.AiModelSpec
import cn.devcxl.photosync.editor.ui.workspace.EditorModalRequest
import cn.devcxl.photosync.editor.ui.workspace.EditorModalRequester

/**
 * Owns the on-demand install flow of the pinned TreeNet Light artifact.
 *
 * The flow is the same one every AI tool uses: [AiModelPromptDialog] first, then a multi-mirror
 * download or a SAF import, both reporting on the shared inference bar. Nothing starts before the
 * user confirms, and the panel's enable switch only flips after the file passed its size and
 * SHA-256 check.
 */
internal class RawDenoiseModelInstaller(
    private val context: Context,
    filesDir: File,
    private val scope: CoroutineScope,
    private val inferenceBar: AiInferenceBarController,
    private val onImportRequested: () -> Unit,
    private val feedback: EditorFeedback = NoOpEditorFeedback,
    private val modalRequester: EditorModalRequester? = null,
    private val modalTrigger: () -> View? = { null }
) {

    private val downloads = AiModelDownloadManager(File(filesDir, AiModelCatalog.MODELS_DIR_NAME))
    private val spec: AiModelSpec = AiModelCatalog.RAW_DENOISE_TREENET_LIGHT
    private var job: Job? = null
    private var cancellation: AiModelDownloadCancellation? = null
    private var pendingReady: (() -> Unit)? = null
    private var installStarted = false

    /** True when the verified artifact is already installed. */
    fun isInstalled(): Boolean = downloads.isInstalled(spec)

    /** Cancels an in-flight download/import; the panel's switch stays unchanged. */
    fun cancel() {
        val active = cancellation
        if (active != null) active.cancel() else job?.cancel()
        installStarted = false
        pendingReady = null
    }

    /**
     * Shows the shared install sheet and remembers [onReady] until the artifact is verified.
     */
    fun requestInstall(onReady: () -> Unit) {
        if (isInstalled()) {
            onReady()
            return
        }
        pendingReady = onReady
        val state = AiModelInstallUi.idle(
            spec = spec,
            installed = false,
            partialBytes = downloads.partFile(spec).takeIf { it.isFile }?.length() ?: 0L,
            lastProbe = downloads.lastProbeResult(spec)
        )
        val onDismiss = {
            // A positive/neutral button dismisses the sheet too; only a plain cancel may drop
            // the readiness callback before either install path had a chance to run.
            if (!installStarted) pendingReady = null
        }
        val onImport = {
            installStarted = true
            onImportRequested()
        }
        val requester = modalRequester
        if (requester != null) {
            val shown = requester.request(
                EditorModalRequest.AiModelInstall(
                    spec = spec,
                    onDownload = ::download,
                    onImport = onImport,
                    onDismiss = onDismiss,
                    state = state,
                    trigger = modalTrigger()
                )
            )
            if (!shown) {
                installStarted = false
                pendingReady = null
            }
            return
        }
        AiModelPromptDialog.show(
            context = context,
            spec = spec,
            onDownload = ::download,
            onImport = onImport,
            onDismiss = onDismiss,
            state = state
        )
    }

    /** Downloads the pinned artifact and invokes the remembered readiness callback. */
    fun download() {
        installStarted = true
        val cancellation = AiModelDownloadCancellation().also { this.cancellation = it }
        job = scope.launch {
            inferenceBar.show(context.getString(R.string.editor_subject_model_downloading))
            val result = downloads.download(
                spec = spec,
                onProgress = { ratio ->
                    inferenceBar.updateProgress((ratio * 100).toInt().coerceIn(0, 100))
                },
                cancellation = cancellation
            )
            inferenceBar.dismiss()
            if (result.isSuccess) {
                finishInstall()
            } else {
                showFailure(result.exceptionOrNull())
            }
        }
    }

    /** Imports a SAF-selected `.onnx` file and invokes the remembered readiness callback. */
    fun import(input: InputStream) {
        job?.cancel()
        job = EditorImportStreams.launchConsuming(scope, input) { stream ->
            inferenceBar.show(context.getString(R.string.editor_subject_model_importing))
            val result = downloads.importLocal(spec, stream)
            inferenceBar.dismiss()
            if (result.isSuccess) {
                finishInstall()
            } else {
                showFailure(result.exceptionOrNull())
            }
        }
    }

    private fun finishInstall() {
        installStarted = false
        val ready = pendingReady
        pendingReady = null
        ready?.invoke()
    }

    private fun showFailure(error: Throwable?) {
        Timber.e(error, "The TreeNet Light artifact could not be installed")
        val reason = downloads.lastProbeResult(spec).failureReason
        val message = if (reason != null) {
            context.getString(AiModelFailureUiCopy.of(reason).messageRes)
        } else {
            context.getString(R.string.editor_subject_model_unavailable)
        }
        feedback.show(message)
        installStarted = false
        pendingReady = null
    }
}
