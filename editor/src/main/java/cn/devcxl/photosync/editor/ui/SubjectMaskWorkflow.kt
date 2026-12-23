package cn.devcxl.photosync.editor.ui

import java.io.File
import java.io.InputStream

import android.content.Context
import android.view.View

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.PresetSubjectGate
import cn.devcxl.photosync.editor.domain.SubjectBackgroundMode
import cn.devcxl.photosync.editor.domain.SubjectOps
import cn.devcxl.photosync.editor.render.SubjectComposite
import cn.devcxl.photosync.editor.settings.EditorSettings
import cn.devcxl.photosync.editor.settings.DeviceMemoryTier

/**
 * Runs the asynchronous half of `AI -> 主体`: model installation, MODNet inference and the commit of
 * the resulting `SubjectOps`.
 *
 * [EditorSubjectController] keeps the synchronous policy (mode chips, ORIGINAL resets, dial release);
 * this workflow owns the pending-dial state, the install/download prompts and every coroutine that
 * can outlive one tap. Every async branch captures a monotonic flow generation; mode/color changes,
 * cancel and new work both cancel the carrier jobs and bump the generation so a late inference can
 * never commit its old graph or mutate the newer flow's state.
 */
internal class SubjectMaskWorkflow(
    private val context: Context,
    private val installer: SubjectModelInstaller,
    private val inference: SubjectInferenceRunner,
    private val composites: SubjectCompositeRefresher,
    private val undoController: EditorUndoController,
    private val committer: SubjectGraphCommitter,
    private val scope: CoroutineScope
) {

    @Volatile
    private var job: Job? = null
    @Volatile
    private var flowGeneration: Long = 0L

    private var pendingMode: SubjectBackgroundMode? = null
    private var pendingColor: Int = SubjectOps.DEFAULT_BG_COLOR_ARGB

    /** Dial values waiting for the first mask inference/load, applied when it commits. */
    private var pendingGrading: SubjectOps? = null

    /** True while a mask prompt/download/inference/load is already covering pending dial values. */
    private var awaitingMask = false

    /** Flow generation whose prompt most recently selected local SAF import. */
    private var pendingImportGeneration: Long? = null

    /** Actual control that started the current subject flow, when one was available. */
    private var promptAnchor: View? = null
    @Volatile
    private var released: Boolean = false

    /** Stops the in-flight download/inference; the graph is left as it was. */
    fun cancel() {
        if (released) return
        val active = job?.isActive == true
        if (active) Timber.i("Subject mask flow cancelled")
        invalidateRunningWork()
        resetPendingState()
    }

    /** Invalidates the current flow before a mode/color selection that may commit directly. */
    fun cancelPendingForModeChange() {
        invalidateRunningWork()
        resetPendingState()
    }

    /** Releases the tool-owned jobs; the shared ORT manager stays alive. */
    fun release() {
        if (released) return
        cancel()
        released = true
        composites.reset()
    }

    /**
     * Computes this photo's own `SubjectMask` after a preset carried subject parameters.
     *
     * Presets copy `SubjectOps` values but never the source photo's mask, so applying one on a photo
     * without a mask must run the standard-tier segmentation once. It is deliberately silent: a
     * missing model file or a low-RAM device skips the inference (the preset still applies its
     * ordinary grading) instead of interrupting the user with a download sheet.
     */
    fun ensureMaskForPreset() {
        if (released) return
        val graph = undoController.currentGraph
        // A preset is an independent operation: discard any stale slider pending values/flow so the
        // preset parameters can never be overwritten by an old pending grading snapshot.
        val generation = invalidateRunningWork()
        resetPendingState()
        if (!PresetSubjectGate.needsMask(graph)) return
        if (EditorSettings(context).resolveMemoryTier(context) != DeviceMemoryTier.STANDARD) {
            Timber.i("Subject preset mask skipped: the device is in the low-memory tier")
            return
        }
        if (!installer.isInstalled()) {
            Timber.i("Subject preset mask skipped: the MODNet model is not installed")
            return
        }
        pendingMode = graph.subject.bgMode
        pendingColor = graph.subject.bgColorArgb
        awaitingMask = true
        startWork(generation) { currentGeneration ->
            generateWithModel(
                installer.modelFile(),
                graph,
                graph.subject.bgMode,
                graph.subject.bgColorArgb,
                currentGeneration
            )
        }
    }

    /**
     * Handles one dial value of [subject] (blur or a foreground/background offset).
     *
     * A mask-less photo first runs the shared MODNet inference and applies the pending values when
     * it commits; an existing mask is an immediate, coalesced graph write.
     */
    fun requestAdjustment(subject: SubjectOps, anchor: View? = null) {
        if (released) return
        promptAnchor = anchor
        val graph = undoController.currentGraph
        val target = committer.applyGrading(target = graph.subject, grading = subject)
        pendingGrading = target
        if (graph.subject.maskRef.isNotBlank()) {
            if (awaitingMask) return
            val generation = invalidateRunningWork()
            pendingMode = graph.subject.bgMode
            pendingColor = graph.subject.bgColorArgb
            awaitingMask = true
            startWork(generation) { currentGeneration ->
                val loadingGraph = undoController.currentGraph
                val composite = composites.load(loadingGraph)
                currentCoroutineContext().ensureActive()
                if (!isCurrentFlow(currentGeneration)) return@startWork
                if (composite == null) {
                    recoverMissingMask(undoController.currentGraph)
                    return@startWork
                }
                if (!isCurrentFlow(currentGeneration)) return@startWork
                val current = undoController.currentGraph
                val pending = pendingGrading
                val merged = pending?.let { committer.applyGrading(current.subject, it) }
                    ?: committer.applyGrading(current.subject, subject)
                committer.stage(composite)
                if (!isCurrentFlow(currentGeneration)) return@startWork
                commitGrading(current.copy(subject = merged))
                clearPendingAfterCommit()
            }
            return
        }
        if (job?.isActive == true || awaitingMask) return
        val mode = target.bgMode
        val color = target.bgColorArgb
        val generation = invalidateRunningWork()
        pendingMode = mode
        pendingColor = color
        awaitingMask = true
        if (!installer.isInstalled()) {
            showPromptForFlow(generation, graph, mode, color, promptAnchor)
            return
        }
        startWork(generation) { currentGeneration ->
            generateWithModel(installer.modelFile(), graph, mode, color, currentGeneration)
        }
    }

    /** Rebuilds the cut-out after reopening the editor, or falls back to `ORIGINAL`. */
    fun restore(graph: EditGraph) {
        if (!graph.subject.requiresMaskProcessing()) return
        if (graph.subject.maskRef.isBlank()) {
            if (graph.subject.bgMode != SubjectBackgroundMode.ORIGINAL) {
                val generation = invalidateRunningWork()
                if (isCurrentFlow(generation)) {
                    awaitingMask = false
                    committer.commit(
                        graph.copy(subject = graph.subject.copy(bgMode = SubjectBackgroundMode.ORIGINAL)),
                        null
                    )
                }
            }
            return
        }
        val generation = invalidateRunningWork()
        pendingMode = graph.subject.bgMode
        pendingColor = graph.subject.bgColorArgb
        awaitingMask = true
        startWork(generation) { currentGeneration ->
            val composite = composites.load(graph)
            currentCoroutineContext().ensureActive()
            if (!isCurrentFlow(currentGeneration)) return@startWork
            val current = undoController.currentGraph
            val base = if (composite == null) {
                current.subject.copy(bgMode = SubjectBackgroundMode.ORIGINAL)
            } else {
                current.subject
            }
            val pending = pendingGrading
            val merged = pending?.let { committer.applyGrading(base, it) } ?: base
            commitOnMain(currentGeneration, current.copy(subject = merged), composite)
        }
    }

    /** Persists a user-selected `.onnx` file and continues the pending mask generation. */
    fun importModel(input: InputStream) {
        if (released) {
            runCatching { input.close() }
            return
        }
        val graph = undoController.currentGraph
        val mode = pendingMode ?: graph.subject.bgMode
        val color = pendingColor
        pendingImportGeneration = null
        val generation = invalidateRunningWork()
        pendingMode = mode
        pendingColor = color
        awaitingMask = true
        installer.importWithHandoff(
            input = input,
            onReady = { model, barToken ->
                if (isCurrentFlow(generation)) {
                    generateWithModel(model, graph, mode, color, generation, barToken)
                }
            },
            onFailed = {
                if (isCurrentFlow(generation)) {
                    clearPendingIfCurrent(generation)
                    installer.showUnavailable()
                    promptModelInstall(generation, graph, mode, color)
                }
            }
        )
    }

    /** Clears pending target state when the SAF picker returns without a stream. */
    fun importModelCancelled() {
        val selected = pendingImportGeneration
        pendingImportGeneration = null
        if (selected == null || selected != flowGeneration) return
        clearPendingIfCurrent(selected)
    }

    /** Loads the existing mask of [graph] and applies [mode] / [color]. */
    fun applyExistingMask(
        graph: EditGraph,
        mode: SubjectBackgroundMode,
        color: Int = graph.subject.bgColorArgb,
        anchor: View? = null
    ) {
        val generation = invalidateRunningWork()
        pendingMode = mode
        pendingColor = color
        promptAnchor = anchor
        awaitingMask = true
        startWork(generation) { currentGeneration ->
            val composite = composites.load(graph)
            currentCoroutineContext().ensureActive()
            if (!isCurrentFlow(currentGeneration)) return@startWork
            if (composite == null) {
                generateMask(graph.copy(subject = graph.subject.copy(maskRef = "")), mode, color, anchor)
                return@startWork
            }
            val current = undoController.currentGraph
            val base = current.subject.copy(
                bgMode = mode,
                bgColorArgb = color
            )
            val pending = pendingGrading
            val merged = pending?.let { committer.applyGrading(base, it) } ?: base
            commitOnMain(currentGeneration, current.copy(subject = merged), composite)
        }
    }

    /** Starts a mask inference for [graph] after ensuring the model is available. */
    fun generateMask(
        graph: EditGraph,
        mode: SubjectBackgroundMode,
        color: Int,
        anchor: View? = null
    ) {
        val generation = invalidateRunningWork()
        pendingMode = mode
        pendingColor = color
        promptAnchor = anchor
        awaitingMask = true
        if (!installer.isInstalled()) {
            showPromptForFlow(generation, graph, mode, color, anchor)
            return
        }
        startWork(generation) { currentGeneration ->
            generateWithModel(
                installer.modelFile(),
                graph,
                mode,
                color,
                currentGeneration
            )
        }
    }

    private fun recoverMissingMask(current: EditGraph) {
        val generation = invalidateRunningWork()
        pendingMode = current.subject.bgMode
        pendingColor = current.subject.bgColorArgb
        awaitingMask = true
        if (!installer.isInstalled()) {
            showPromptForFlow(
                generation,
                current,
                current.subject.bgMode,
                current.subject.bgColorArgb,
                promptAnchor
            )
            return
        }
        startWork(generation) { currentGeneration ->
            generateWithModel(
                installer.modelFile(),
                current,
                current.subject.bgMode,
                current.subject.bgColorArgb,
                currentGeneration
            )
        }
    }

    private fun showPromptForFlow(
        generation: Long,
        graph: EditGraph,
        mode: SubjectBackgroundMode,
        color: Int,
        anchor: View?
    ) {
        if (!isCurrentFlow(generation)) return
        val shown = installer.showPrompt(
            onDownload = {
                if (isCurrentFlow(generation)) {
                    downloadModel(generation, graph, mode, color)
                }
            },
            onDismiss = { clearPendingAfterPrompt(generation) },
            trigger = anchor ?: promptAnchor,
            onImportSelected = {
                if (isCurrentFlow(generation)) pendingImportGeneration = generation
            }
        )
        if (!shown) clearPendingIfCurrent(generation)
    }

    private fun downloadModel(
        generation: Long,
        graph: EditGraph,
        mode: SubjectBackgroundMode,
        color: Int
    ) {
        if (!isCurrentFlow(generation)) return
        pendingMode = mode
        pendingColor = color
        awaitingMask = true
        installer.downloadWithHandoff(
            onReady = { model, barToken ->
                if (isCurrentFlow(generation)) {
                    generateWithModel(model, graph, mode, color, generation, barToken)
                }
            },
            onFailed = {
                if (isCurrentFlow(generation)) {
                    installer.showUnavailable()
                    promptModelInstall(generation, graph, mode, color)
                }
            }
        )
    }

    private fun promptModelInstall(
        generation: Long,
        graph: EditGraph,
        mode: SubjectBackgroundMode,
        color: Int
    ) {
        if (!isCurrentFlow(generation)) return
        val shown = installer.showPrompt(
            onDownload = {
                if (isCurrentFlow(generation)) {
                    downloadModel(generation, graph, mode, color)
                }
            },
            onDismiss = { clearPendingAfterPrompt(generation) },
            trigger = promptAnchor,
            onImportSelected = {
                if (isCurrentFlow(generation)) pendingImportGeneration = generation
            }
        )
        if (!shown) clearPendingIfCurrent(generation)
    }

    private fun clearPendingAfterPrompt(generation: Long) {
        if (!isCurrentFlow(generation)) return
        if (!installer.isInstalled() && !installer.isBusy()) {
            clearPendingIfCurrent(generation)
        }
    }

    private fun clearPendingIfCurrent(generation: Long) {
        if (!isCurrentFlow(generation)) return
        awaitingMask = false
        pendingMode = null
        pendingColor = undoController.currentGraph.subject.bgColorArgb
        pendingGrading = null
        pendingImportGeneration = null
    }

    private suspend fun generateWithModel(
        modelFile: File,
        graph: EditGraph,
        mode: SubjectBackgroundMode,
        color: Int,
        generation: Long,
        handoffBarToken: Long? = null
    ) {
        if (!isCurrentFlow(generation)) return
        val result = try {
            if (handoffBarToken != null) {
                withContext(SubjectInferenceHandoff(handoffBarToken)) {
                    inference.run(modelFile)
                }
            } else {
                inference.run(modelFile)
            }
        } catch (cancelled: CancellationException) {
            if (isCurrentFlow(generation)) clearPendingIfCurrent(generation)
            throw cancelled
        } catch (error: Throwable) {
            if (isCurrentFlow(generation)) clearPendingIfCurrent(generation)
            throw error
        }
        if (result == null) {
            if (isCurrentFlow(generation)) clearPendingIfCurrent(generation)
            return
        }
        // A canceled install/inference coroutine must not commit its late result over a newer run.
        currentCoroutineContext().ensureActive()
        if (!isModeCurrent(generation, mode)) return
        val current = undoController.currentGraph
        val base = current.subject.copy(
            maskRef = result.maskRef,
            bgMode = mode,
            bgColorArgb = color
        )
        val graded = pendingGrading?.let { committer.applyGrading(target = base, grading = it) } ?: base
        if (!isModeCurrent(generation, mode)) return
        commitOnMain(generation, current.copy(subject = graded), result.composite)
    }

    /** Commits one coalesced dial tick; the undo snapshot merges inside the 300 ms window. */
    private fun commitGrading(graph: EditGraph) {
        committer.commitGrading(graph)
    }

    private fun commitOnMain(generation: Long, graph: EditGraph, composite: SubjectComposite?) {
        if (!isCurrentFlow(generation)) return
        committer.commit(graph, composite)
        clearPendingAfterCommit()
    }

    private fun clearPendingAfterCommit() {
        pendingMode = null
        pendingColor = undoController.currentGraph.subject.bgColorArgb
        pendingGrading = null
        awaitingMask = false
        pendingImportGeneration = null
    }

    private fun startWork(generation: Long, block: suspend (Long) -> Unit) {
        if (released) return
        val launched = scope.launch(start = CoroutineStart.LAZY) {
            try {
                block(generation)
            } catch (cancelled: CancellationException) {
                Timber.i(cancelled, "Subject mask work cancelled")
                if (isCurrentFlow(generation)) clearPendingIfCurrent(generation)
                throw cancelled
            } catch (error: Throwable) {
                if (isCurrentFlow(generation)) clearPendingIfCurrent(generation)
                throw error
            }
        }
        job = launched
        launched.invokeOnCompletion {
            if (job === launched) job = null
        }
        launched.start()
    }

    private fun invalidateRunningWork(): Long {
        flowGeneration++
        job?.cancel()
        job = null
        installer.cancel()
        return flowGeneration
    }

    private fun resetPendingState() {
        pendingMode = null
        pendingColor = undoController.currentGraph.subject.bgColorArgb
        pendingGrading = null
        awaitingMask = false
        promptAnchor = null
        pendingImportGeneration = null
    }

    private fun isCurrentFlow(generation: Long): Boolean = generation == flowGeneration

    private fun isModeCurrent(generation: Long, mode: SubjectBackgroundMode): Boolean {
        if (!isCurrentFlow(generation)) return false
        val desired = pendingMode ?: undoController.currentGraph.subject.bgMode
        return mode == desired
    }
}
