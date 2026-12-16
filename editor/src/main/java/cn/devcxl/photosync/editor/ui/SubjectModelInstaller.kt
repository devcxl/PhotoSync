package cn.devcxl.photosync.editor.ui

import java.io.File
import java.io.InputStream

import android.content.Context
import android.view.View

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import timber.log.Timber

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.ui.panels.AiInferenceBarController
import cn.devcxl.photosync.editor.vision.AiModelCatalog
import cn.devcxl.photosync.editor.vision.AiModelDownloadCancellation
import cn.devcxl.photosync.editor.vision.AiModelDownloadManager
import cn.devcxl.photosync.editor.vision.AiModelFailureUiCopy
import cn.devcxl.photosync.editor.vision.AiModelInstallUi
import cn.devcxl.photosync.editor.ui.workspace.EditorModalRequest
import cn.devcxl.photosync.editor.ui.workspace.EditorModalRequester

/**
 * Owns the on-demand MODNet install flow of the subject tool.
 *
 * Download and SAF import share the multi-mirror [AiModelDownloadManager]; both report progress on
 * the editor's non-blocking inference bar and hand a verified model file to the caller. A failure
 * is logged, dismissed from the bar and reported through the shared [AiModelFailureUiCopy] wording,
 * the same sentence the settings page shows, before [onFailed] reopens the install prompt.
 */
internal class SubjectModelInstaller(
    private val context: Context,
    filesDir: File,
    private val scope: CoroutineScope,
    private val inferenceBar: AiInferenceBarController,
    private val onImportRequested: () -> Unit,
    private val feedback: EditorFeedback = NoOpEditorFeedback,
    private val modalRequester: EditorModalRequester? = null,
    private val modalTrigger: () -> View? = { null },
    private val downloads: AiModelDownloadManager = AiModelDownloadManager(
        File(filesDir, AiModelCatalog.MODELS_DIR_NAME)
    ),
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate
) {

    private val spec = AiModelCatalog.MODNET_PORTRAIT
    private val taskLock = Any()
    private var job: Job? = null
    private var cancellation: AiModelDownloadCancellation? = null
    private var taskGeneration: Long = 0L
    private var activeBarToken: Long? = null
    @Volatile
    private var released: Boolean = false

    private data class TaskStart(val generation: Long, val previousJob: Job?)

    /** Absolute path of the installed model, whether or not it exists yet. */
    fun modelFile(): File = downloads.modelFile(spec)

    /** True when the verified model is already installed. */
    fun isInstalled(): Boolean = downloads.isInstalled(spec)

    /**
     * Cancels an in-flight download, import or the generation it handed over.
     *
     * Both the cooperative download token and the carrier job are cancelled so a download that has
     * handed over to the `onReady` inference job cannot commit its late result; a canceled
     * download still keeps its resumable `.part` file.
     */
    fun cancel(runId: Long? = null) {
        if (runId != null) {
            synchronized(taskLock) {
                if (activeBarToken != runId) return
            }
        }
        val previousJob: Job?
        val previousCancellation: AiModelDownloadCancellation?
        val barToken: Long?
        synchronized(taskLock) {
            previousJob = job
            previousCancellation = cancellation
            barToken = activeBarToken
            job = null
            cancellation = null
            activeBarToken = null
            taskGeneration++
        }
        if (previousJob?.isActive == true || previousCancellation != null) {
            Timber.i("Subject model install cancelled (run=%s)", barToken ?: runId)
        }
        previousCancellation?.cancel()
        previousJob?.cancel()
        barToken?.let { inferenceBar.dismissIfCurrent(it) }
    }

    /** Cancels the active download/import and ignores later callbacks after destruction. */
    fun release() {
        if (released) return
        cancel()
        released = true
    }

    /** True when a download, import or its hand-over is still running. */
    fun isBusy(): Boolean = synchronized(taskLock) { job?.isActive == true }

    /** Shows the shared reason sentence of the last real attempt, or the generic hint if none. */
    fun showUnavailable() {
        if (released) return
        val reason = downloads.lastProbeResult(spec).failureReason
        val message = if (reason != null) {
            context.getString(AiModelFailureUiCopy.of(reason).messageRes)
        } else {
            context.getString(R.string.editor_subject_model_unavailable)
        }
        feedback.show(message)
    }

    /**
     * Shows the shared download/SAF-import sheet, including the last failure reason if any.
     *
     * @return True when the prompt was shown, false when another application modal caused this
     *   request to be ignored. A rejected request drops its pending guard so a later tap can retry.
     */
    fun showPrompt(
        onDownload: () -> Unit,
        onDismiss: () -> Unit = {},
        trigger: View? = null,
        onImportSelected: () -> Unit = {}
    ): Boolean {
        if (released) {
            onDismiss()
            return false
        }
        val state = AiModelInstallUi.idle(
            spec = spec,
            installed = downloads.isInstalled(spec),
            partialBytes = downloads.partFile(spec).takeIf { it.isFile }?.length() ?: 0L,
            lastProbe = downloads.lastProbeResult(spec)
        )
        var importSelected = false
        val importAction = {
            importSelected = true
            onImportSelected()
            onImportRequested()
        }
        val dismissAction = {
            if (!importSelected) onDismiss()
        }
        val requester = modalRequester
        if (requester != null) {
            val shown = requester.request(
                EditorModalRequest.AiModelInstall(
                    spec = spec,
                    onDownload = onDownload,
                    onImport = importAction,
                    onDismiss = dismissAction,
                    state = state,
                    trigger = trigger ?: modalTrigger()
                )
            )
            if (!shown) onDismiss()
            return shown
        }
        AiModelPromptDialog.show(
            context = context,
            spec = spec,
            onDownload = onDownload,
            onImport = importAction,
            onDismiss = dismissAction,
            state = state
        )
        return true
    }

    /** Imports a user-selected `.onnx` and hands the verified file to [onReady]. */
    fun import(input: InputStream, onReady: suspend (File) -> Unit, onFailed: () -> Unit) {
        importWithHandoff(
            input = input,
            onReady = { file, _ -> onReady(file) },
            onFailed = onFailed
        )
    }

    /** Imports and hands the owning bar token to the inference continuation. */
    internal fun importWithHandoff(
        input: InputStream,
        onReady: suspend (File, Long) -> Unit,
        onFailed: () -> Unit
    ) {
        if (released) {
            runCatching { input.close() }
            return
        }
        val start = beginTask(newCancellation = null)
        val generation = start.generation
        val launched = try {
            EditorImportStreams.launchConsuming(scope, input) { stream ->
                var barToken: Long? = null
                try {
                    start.previousJob?.join()
                    if (!isCurrentTask(generation)) return@launchConsuming
                    val shownToken = showTaskBar(
                        generation,
                        context.getString(R.string.editor_subject_model_importing)
                    ) ?: return@launchConsuming
                    barToken = shownToken
                    postTaskProgress(generation, shownToken, IMPORT_PROGRESS)
                    val barCurrent = { isCurrentTask(generation) && inferenceBar.isRunCurrent(shownToken) }
                    val result = downloads.importLocalAnyWithRunState(
                        candidates = AiModelCatalog.importCandidates(spec),
                        input = stream,
                        isRunCurrent = barCurrent,
                        runStateLock = inferenceBar.runStateLock,
                        commitRunIfCurrent = {
                            isCurrentTask(generation) &&
                                inferenceBar.commitRunIfCurrent(shownToken)
                        }
                    )
                    if (!isCurrentTask(generation)) {
                        resetIfCurrent(generation)
                        return@launchConsuming
                    }
                    if (result.isSuccess) {
                        currentCoroutineContext().ensureActive()
                        onReady(result.getOrThrow(), shownToken)
                    } else {
                        if (!inferenceBar.isRunCurrent(shownToken)) {
                            resetIfCurrent(generation)
                            return@launchConsuming
                        }
                        dismissTaskBar(generation, barToken)
                        barToken = null
                        Timber.e(result.exceptionOrNull(), "The local MODNet model was rejected")
                        if (isCurrentTask(generation)) onFailed()
                    }
                } catch (cancel: CancellationException) {
                    Timber.i(cancel, "Local MODNet model import cancelled")
                    resetIfCurrent(generation)
                    throw cancel
                } catch (error: Throwable) {
                    if (isCurrentTask(generation)) {
                        dismissTaskBar(generation, barToken)
                        barToken = null
                        Timber.e(error, "The local MODNet model could not be imported")
                        onFailed()
                    }
                } finally {
                    barToken?.let { inferenceBar.dismissIfCurrent(it) }
                    clearTaskIfCurrent(generation)
                }
            }
        } catch (error: Throwable) {
            resetIfCurrent(generation)
            throw error
        }
        assignJob(generation, launched)
    }

    /** Downloads the model from the shared mirrors and hands the verified file to [onReady]. */
    fun download(onReady: suspend (File) -> Unit, onFailed: () -> Unit) {
        downloadWithHandoff(
            onReady = { file, _ -> onReady(file) },
            onFailed = onFailed
        )
    }

    /** Downloads and hands the owning bar token to the inference continuation. */
    internal fun downloadWithHandoff(
        onReady: suspend (File, Long) -> Unit,
        onFailed: () -> Unit
    ) {
        if (released) return
        val token = AiModelDownloadCancellation()
        val start = beginTask(token)
        val generation = start.generation
        val launched = scope.launch {
            var barToken: Long? = null
            try {
                start.previousJob?.join()
                if (!isCurrentTask(generation)) return@launch
                val shownToken = showTaskBar(
                    generation,
                    context.getString(R.string.editor_subject_model_downloading)
                ) ?: return@launch
                barToken = shownToken
                val result = downloads.downloadWithRunState(
                    spec = spec,
                    onProgress = { progress ->
                        if (isCurrentTask(generation) &&
                            inferenceBar.isRunCurrent(shownToken)
                        ) {
                            val percent = (progress * PROGRESS_SCALE).toInt().coerceIn(0, 100)
                            postTaskProgress(generation, shownToken, percent)
                        }
                    },
                    cancellation = token,
                    isRunCurrent = {
                        isCurrentTask(generation) && inferenceBar.isRunCurrent(shownToken)
                    },
                    runStateLock = inferenceBar.runStateLock,
                    commitRunIfCurrent = {
                        isCurrentTask(generation) &&
                            inferenceBar.commitRunIfCurrent(shownToken) &&
                            !token.isCancelled
                    }
                )
                if (!isCurrentTask(generation)) {
                    resetIfCurrent(generation)
                    return@launch
                }
                if (result.isSuccess) {
                    val model = result.getOrThrow()
                    val canHandOff = synchronized(taskLock) {
                        if (generation != taskGeneration) {
                            false
                        } else {
                            // The download token ends here; the handoff inference uses the same
                            // bar token and cancels through the carrier job itself.
                            cancellation = null
                            true
                        }
                    }
                    if (!canHandOff) {
                        dismissTaskBar(generation, barToken)
                        barToken = null
                        return@launch
                    }
                    currentCoroutineContext().ensureActive()
                    onReady(model, shownToken)
                } else {
                    if (!inferenceBar.isRunCurrent(shownToken)) {
                        resetIfCurrent(generation)
                        return@launch
                    }
                    dismissTaskBar(generation, barToken)
                    barToken = null
                    Timber.e(result.exceptionOrNull(), "The local MODNet model download failed")
                    if (isCurrentTask(generation)) onFailed()
                }
            } catch (cancel: CancellationException) {
                Timber.i(cancel, "MODNet model download cancelled")
                resetIfCurrent(generation)
                throw cancel
            } catch (error: Throwable) {
                if (isCurrentTask(generation)) {
                    dismissTaskBar(generation, barToken)
                    barToken = null
                    Timber.e(error, "The MODNet model download failed")
                    onFailed()
                }
            } finally {
                barToken?.let { inferenceBar.dismissIfCurrent(it) }
                clearTaskIfCurrent(generation)
            }
        }
        assignJob(generation, launched)
    }

    private fun beginTask(newCancellation: AiModelDownloadCancellation?): TaskStart {
        val previousJob: Job?
        val previousCancellation: AiModelDownloadCancellation?
        val previousBarToken: Long?
        val generation: Long
        synchronized(taskLock) {
            previousJob = job
            previousCancellation = cancellation
            previousBarToken = activeBarToken
            job = null
            cancellation = newCancellation
            activeBarToken = null
            generation = ++taskGeneration
        }
        previousCancellation?.cancel()
        previousJob?.cancel()
        previousBarToken?.let { inferenceBar.dismissIfCurrent(it) }
        return TaskStart(generation, previousJob)
    }

    private fun postTaskProgress(generation: Long, barToken: Long, percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        scope.launch(mainDispatcher) {
            val ownsBar = synchronized(taskLock) {
                generation == taskGeneration && activeBarToken == barToken
            }
            if (!ownsBar) return@launch
            inferenceBar.updateProgressIfCurrent(barToken, clamped)
        }
    }

    private fun assignJob(generation: Long, launched: Job) {
        val shouldCancel = synchronized(taskLock) {
            if (generation != taskGeneration) {
                true
            } else {
                if (!launched.isCompleted) job = launched
                false
            }
        }
        if (shouldCancel) launched.cancel()
    }

    private fun isCurrentTask(generation: Long): Boolean = synchronized(taskLock) {
        generation == taskGeneration
    }

    private fun showTaskBar(generation: Long, label: CharSequence): Long? {
        if (!isCurrentTask(generation)) return null
        val token = inferenceBar.show(label)
        val accepted = synchronized(taskLock) {
            if (generation == taskGeneration) {
                activeBarToken = token
                true
            } else {
                false
            }
        }
        if (!accepted) {
            inferenceBar.dismissIfCurrent(token)
            return null
        }
        inferenceBar.setCancelHandler(token) { cancel(token) }
        return token
    }

    private fun dismissTaskBar(generation: Long, token: Long?) {
        if (token == null) return
        inferenceBar.dismissIfCurrent(token)
        synchronized(taskLock) {
            if (generation == taskGeneration && activeBarToken == token) {
                activeBarToken = null
            }
        }
    }

    private fun resetIfCurrent(generation: Long) {
        synchronized(taskLock) {
            if (generation != taskGeneration) return
            job = null
            cancellation = null
            activeBarToken = null
        }
    }

    private fun clearTaskIfCurrent(generation: Long) {
        synchronized(taskLock) {
            if (generation != taskGeneration) return
            job = null
            cancellation = null
            activeBarToken = null
        }
    }

    private companion object {
        const val IMPORT_PROGRESS = 10
        const val PROGRESS_SCALE = 100.0f
    }
}
