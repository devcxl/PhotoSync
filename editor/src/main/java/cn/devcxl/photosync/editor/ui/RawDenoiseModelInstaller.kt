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
 *
 * Every download/import task owns its job, cooperative cancellation token and bar token. Starting a
 * new task clears the previous task's state before canceling it, and a task's cleanup only touches
 * shared state when its generation is still current, so a stale download token can never mask a
 * later import job.
 */
internal class RawDenoiseModelInstaller(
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

    private val spec: AiModelSpec = AiModelCatalog.RAW_DENOISE_TREENET_LIGHT
    private val taskLock = Any()
    private var job: Job? = null
    private var cancellation: AiModelDownloadCancellation? = null
    private var taskGeneration: Long = 0L
    private var activeBarToken: Long? = null
    private var pendingReady: (() -> Unit)? = null
    private var installStarted = false
    @Volatile
    private var released = false

    private data class TaskStart(val generation: Long, val previousJob: Job?)

    /** True when the verified artifact is already installed. */
    fun isInstalled(): Boolean = downloads.isInstalled(spec)

    /** True while a download or import task is active. */
    internal fun isBusy(): Boolean = synchronized(taskLock) { job?.isCompleted == false }

    /** Cancels an in-flight download/import; the panel's switch stays unchanged. */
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
            cancellation = null
            activeBarToken = null
            taskGeneration++
            installStarted = false
            pendingReady = null
        }
        if (previousJob?.isActive == true || previousCancellation != null) {
            Timber.i("RAW denoise model install cancelled (run=%s)", barToken ?: runId)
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

    /**
     * Shows the shared install sheet and remembers [onReady] until the artifact is verified.
     */
    fun requestInstall(onReady: () -> Unit) {
        if (released) return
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
                    onProgress = { ratio ->
                        if (isCurrentTask(generation) &&
                            inferenceBar.isRunCurrent(shownToken)
                        ) {
                            val percent = (ratio * 100).toInt().coerceIn(0, 100)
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
                if (!isCurrentTask(generation) || !inferenceBar.isRunCurrent(shownToken)) {
                    resetIfCurrent(generation)
                    return@launch
                }
                dismissTaskBar(generation, barToken)
                barToken = null
                if (result.isSuccess) {
                    finishInstall(generation)
                } else {
                    showFailure(generation, result.exceptionOrNull())
                }
            } catch (cancel: CancellationException) {
                Timber.i(cancel, "RAW denoise model download cancelled")
                resetIfCurrent(generation)
                throw cancel
            } catch (error: Throwable) {
                if (isCurrentTask(generation)) {
                    dismissTaskBar(generation, barToken)
                    barToken = null
                    showFailure(generation, error)
                }
            } finally {
                barToken?.let { inferenceBar.dismissIfCurrent(it) }
                clearTaskIfCurrent(generation)
            }
        }
        assignJob(generation, launched)
    }

    /** Imports a SAF-selected `.onnx` file and invokes the remembered readiness callback. */
    fun import(input: InputStream) {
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
                    val result = downloads.importLocalWithRunState(
                        spec = spec,
                        input = stream,
                        isRunCurrent = {
                            isCurrentTask(generation) && inferenceBar.isRunCurrent(shownToken)
                        },
                        runStateLock = inferenceBar.runStateLock,
                        commitRunIfCurrent = {
                            isCurrentTask(generation) &&
                                inferenceBar.commitRunIfCurrent(shownToken)
                        }
                    )
                    if (!isCurrentTask(generation) || !inferenceBar.isRunCurrent(shownToken)) {
                        resetIfCurrent(generation)
                        return@launchConsuming
                    }
                    dismissTaskBar(generation, barToken)
                    barToken = null
                    if (result.isSuccess) {
                        finishInstall(generation)
                    } else {
                        showFailure(generation, result.exceptionOrNull())
                    }
                } catch (cancel: CancellationException) {
                    Timber.i(cancel, "RAW denoise model import cancelled")
                    resetIfCurrent(generation)
                    throw cancel
                } catch (error: Throwable) {
                    if (isCurrentTask(generation)) {
                        dismissTaskBar(generation, barToken)
                        barToken = null
                        showFailure(generation, error)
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
            installStarted = true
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

    private fun finishInstall(generation: Long) {
        val ready: (() -> Unit)?
        synchronized(taskLock) {
            if (generation != taskGeneration) return
            installStarted = false
            ready = pendingReady
            pendingReady = null
            job = null
            cancellation = null
            activeBarToken = null
        }
        ready?.invoke()
    }

    private fun resetIfCurrent(generation: Long) {
        synchronized(taskLock) {
            if (generation != taskGeneration) return
            installStarted = false
            pendingReady = null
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

    private fun showFailure(generation: Long, error: Throwable?) {
        if (!isCurrentTask(generation)) return
        Timber.e(error, "The TreeNet Light artifact could not be installed")
        val reason = downloads.lastProbeResult(spec).failureReason
        val message = if (reason != null) {
            context.getString(AiModelFailureUiCopy.of(reason).messageRes)
        } else {
            context.getString(R.string.editor_subject_model_unavailable)
        }
        val accepted = synchronized(taskLock) {
            if (generation != taskGeneration) {
                false
            } else {
                installStarted = false
                pendingReady = null
                job = null
                cancellation = null
                activeBarToken = null
                true
            }
        }
        if (accepted) feedback.show(message)
    }
}
