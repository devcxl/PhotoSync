package cn.devcxl.photosync.editor.ui

import java.io.File
import java.io.InputStream

import android.content.Context

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.domain.AiAssetKind
import cn.devcxl.photosync.editor.domain.AiAssetStore
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditParameterKey
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.PresetSubjectGate
import cn.devcxl.photosync.editor.domain.SkyAssetType
import cn.devcxl.photosync.editor.domain.SkyCustomAsset
import cn.devcxl.photosync.editor.domain.SkyCustomAssetStore
import cn.devcxl.photosync.editor.domain.SkyOps
import cn.devcxl.photosync.editor.render.EditorPreviewSession
import cn.devcxl.photosync.editor.render.EditorSource
import cn.devcxl.photosync.editor.render.SkySourceProxy
import cn.devcxl.photosync.editor.settings.EditorSettings
import cn.devcxl.photosync.editor.ui.panels.AiInferenceBarController
import cn.devcxl.photosync.editor.vision.ClassicSkySegmenter
import cn.devcxl.photosync.editor.vision.SkyMask
import cn.devcxl.photosync.editor.vision.SkyMaskCodec
import cn.devcxl.photosync.editor.vision.SkySegmenter

/**
 * Owns the `AI -> 天空` workflow from a chip tap to the committed `EditGraph`.
 *
 * ## Flow
 * 1. Choosing the original sky is a plain graph write and needs no mask.
 * 2. Choosing a procedural/custom sky reuses `sky.maskRef` when it still exists, otherwise runs the
 *    zero-model [ClassicSkySegmenter] on the `1024px` proxy once.
 * 3. A result under `3 %` coverage shows the gentle capsule and **keeps the graph untouched**, so a
 *    photo without a readable sky is never painted over.
 * 4. The mask PNG goes through the content-addressed [AiAssetStore]; switching asset or moving a
 *    slider is one coalesced [EditParameterKey.AI_SKY] undo transaction.
 *
 * SAF imports are re-encoded to a JPEG capped at `4096 px` and stored by SHA-256 in
 * [SkyCustomAssetStore]; a long press deletes one asset without touching unrelated photos.
 *
 * Every asynchronous import/segmentation task is bound to an operation generation and validates
 * both that generation and the custom asset's continued existence before mutating graph, UI or
 * feedback state. Shared progress-bar cleanup is tokenized so a superseded sky task never hides a
 * newer AI task's progress.
 */
internal class EditorSkyController(
    private val context: Context,
    filesDir: File,
    private val photoId: Long,
    private val undoController: EditorUndoController,
    private val previewSession: EditorPreviewSession,
    private val inferenceBar: AiInferenceBarController,
    private val scope: CoroutineScope,
    private val onGraphEdited: (EditGraph, EditParameterKey) -> Unit,
    private val onGraphCommitted: (EditGraph, EditParameterKey) -> Unit,
    private val onUiRefresh: () -> Unit,
    private val feedback: EditorFeedback = NoOpEditorFeedback,
    private val segmenter: SkySegmenter = ClassicSkySegmenter(),
    private val sourceProvider: () -> EditorSource? = { previewSession.source }
) {

    private val assetStore = AiAssetStore(filesDir)
    private val customStore = SkyCustomAssetStore(filesDir)
    private var job: Job? = null
    private var activeSegmentationSky: SkyOps? = null
    private var activeImportGeneration: Long? = null
    private var operationGeneration: Long = 0L
    private val importDeletedShas = mutableMapOf<Long, MutableSet<String>>()
    private val lastCompletedImportGenerationBySha = mutableMapOf<String, Long>()
    private var activeSkyBarToken: Long? = null
    private var customAssets: List<SkyCustomAsset> = emptyList()
    private var hasSky: Boolean = true
    private var lastMaskRef: String = ""

    init {
        refreshAssets()
    }

    /** The imported skies currently offered by the panel. */
    fun assets(): List<SkyCustomAsset> = customAssets

    /** True when the last segmentation found a usable sky region. */
    fun lastSegmentationHasSky(): Boolean = hasSky

    /** Stops the running segmentation or import; the graph is left as it was. */
    fun cancel() {
        val barToken = activeSkyBarToken
        job?.cancel()
        job = null
        activeSegmentationSky = null
        activeImportGeneration = null
        operationGeneration++
        dismissSkyProgress(barToken)
    }

    /** Handles a sky chip tap. */
    fun select(sky: SkyOps) {
        if (sky.assetType == SkyAssetType.NONE) {
            cancelActiveSegmentation(dismissProgress = true)
            commit(SkyOps())
            return
        }
        if (sky.assetType == SkyAssetType.CUSTOM && !customStore.contains(sky.assetSha256)) {
            return
        }
        val graph = undoController.currentGraph
        val existingMask = graph.sky.maskRef.ifBlank { lastMaskRef }
        if (existingMask.isNotBlank()) {
            cancelActiveSegmentation(dismissProgress = true)
            if (sky.assetType == SkyAssetType.CUSTOM && !customStore.contains(sky.assetSha256)) {
                return
            }
            commit(sky.copy(maskRef = existingMask))
            return
        }
        ensureMaskAndApply(sky)
    }

    /** Handles one slider tick. */
    fun adjust(sky: SkyOps) {
        if (sky.assetType == SkyAssetType.NONE) return
        val graph = undoController.currentGraph
        if (graph.sky.maskRef.isBlank()) {
            ensureMaskAndApply(sky)
            return
        }
        val updated = graph.copy(sky = sky.copy(maskRef = graph.sky.maskRef))
        val applied = undoController.onParameterDrag(updated, EditParameterKey.AI_SKY)
        onGraphEdited(applied, EditParameterKey.AI_SKY)
    }

    /** Seals the coalesced `AI_SKY` step when the user lifts the slider. */
    fun endAdjustment() {
        undoController.onParameterRelease()
        onGraphCommitted(undoController.currentGraph, EditParameterKey.AI_SKY)
    }

    /** Computes this photo's own mask after a preset carried sky parameters. */
    fun ensureMaskForPreset(graph: EditGraph) {
        if (!PresetSubjectGate.needsSkyMask(graph)) return
        select(graph.sky)
    }

    /** Restores the `< 3 %` state after reopening a photo that already has a sky mask. */
    fun restore(graph: EditGraph) {
        val maskRef = graph.sky.maskRef
        if (maskRef.isBlank()) return
        val barToken = activeSkyBarToken
        job?.cancel()
        job = null
        activeSegmentationSky = null
        activeImportGeneration = null
        val generation = ++operationGeneration
        dismissSkyProgress(barToken)
        job = scope.launch {
            val mask = withContext(Dispatchers.IO) { readMask(maskRef) } ?: return@launch
            if (generation != operationGeneration) return@launch
            lastMaskRef = maskRef
            hasSky = mask.coverageRatio >= SkyMask.MIN_USABLE_COVERAGE
            onUiRefresh()
        }
    }

    /** Reloads the imported sky library, for example after returning from the settings screen. */
    fun refreshAssets() {
        customAssets = customStore.list()
    }

    /**
     * Deletes the imported sky [sha256] after the drawer's inline confirmation.
     *
     * The panel owns the secondary confirmation row; this controller never opens a modal dialog,
     * keeping deletion non-modal and editable under the shared edit lock.
     */
    fun requestDeleteCustom(sha256: String) {
        deleteCustom(sha256)
    }

    /** Imports a user-selected JPEG and selects it on success. */
    fun importSky(input: InputStream) {
        cancelActiveSegmentation(dismissProgress = true)
        val generation = ++operationGeneration
        activeImportGeneration = generation
        job = scope.launch {
            if (!isCurrentImport(generation)) {
                handleStaleImport(generation, null)
                return@launch
            }
            val barToken = showSkyProgress(context.getString(R.string.editor_sky_importing))
            var produced: SkyCustomAsset? = null
            try {
                try {
                    withContext(Dispatchers.IO) {
                        produced = SkyImportPipeline.import(
                            input,
                            customStore,
                            EditorSettings(context).previewCacheJpegQuality
                        )
                    }
                } catch (cancel: CancellationException) {
                    handleStaleImport(generation, produced)
                    throw cancel
                }
                val imported = produced
                if (!isCurrentImport(generation)) {
                    handleStaleImport(generation, imported)
                    return@launch
                }
                if (imported == null) {
                    dismissSkyProgress(barToken)
                    clearActiveImport(generation)
                    feedback.show(R.string.editor_sky_import_failed)
                    return@launch
                }
                if (!customStore.contains(imported.sha256)) {
                    dismissSkyProgress(barToken)
                    clearActiveImport(generation)
                    return@launch
                }
                dismissSkyProgress(barToken)
                clearActiveImport(generation)
                job = null
                lastCompletedImportGenerationBySha[imported.sha256.lowercase()] = generation
                refreshAssets()
                feedback.show(R.string.editor_sky_imported)
                val graph = undoController.currentGraph
                val sky = graph.sky.copy(
                    assetType = SkyAssetType.CUSTOM,
                    assetIdOrRelPath = imported.relativePath,
                    assetSha256 = imported.sha256
                )
                select(sky)
            } finally {
                if (activeImportGeneration == generation) activeImportGeneration = null
                importDeletedShas.remove(generation)
            }
        }
    }

    private fun ensureMaskAndApply(sky: SkyOps) {
        cancelActiveSegmentation(dismissProgress = false)
        val generation = ++operationGeneration
        activeSegmentationSky = sky
        job = scope.launch {
            try {
                applySkyWhenMaskAvailable(sky, generation)
            } finally {
                if (operationGeneration == generation) {
                    activeSegmentationSky = null
                }
            }
        }
    }

    /**
     * Cancels the current segmentation/import task and advances [operationGeneration] so a late
     * result from the cancelled task can never overwrite a newer selection or delete action.
     */
    private fun cancelActiveSegmentation(dismissProgress: Boolean) {
        val barToken = activeSkyBarToken
        val hadActiveJob = job?.isActive == true
        job?.cancel()
        job = null
        activeSegmentationSky = null
        activeImportGeneration = null
        operationGeneration++
        if (dismissProgress && hadActiveJob) dismissSkyProgress(barToken)
    }

    /**
     * Invalidates an in-flight import after deleting [sha256] without cancelling its IO block, so
     * the stale callback can discard any newly re-created file via [handleStaleImport].
     */
    private fun invalidateActiveImport(sha256: String, dismissProgress: Boolean) {
        val generation = activeImportGeneration ?: return
        importDeletedShas.getOrPut(generation) { mutableSetOf() }.add(sha256)
        activeImportGeneration = null
        operationGeneration++
        if (dismissProgress) dismissSkyProgress(activeSkyBarToken)
    }

    private fun clearActiveImport(generation: Long) {
        if (activeImportGeneration == generation) activeImportGeneration = null
    }

    private fun isCurrentImport(generation: Long): Boolean =
        generation == operationGeneration && activeImportGeneration == generation

    private fun handleStaleImport(generation: Long, imported: SkyCustomAsset?) {
        val deleted = importDeletedShas.remove(generation) ?: return
        if (imported == null) return
        val sha = imported.sha256
        if (deleted.none { it.equals(sha, ignoreCase = true) }) return
        val activeImport = activeImportGeneration
        if (activeImport != null && activeImport != generation) return
        if ((lastCompletedImportGenerationBySha[sha.lowercase()] ?: -1L) > generation) return
        val graphSky = undoController.currentGraph.sky
        if (graphSky.assetType == SkyAssetType.CUSTOM &&
            graphSky.assetSha256.equals(sha, ignoreCase = true)
        ) {
            return
        }
        val activeSegmentation = activeSegmentationSky
        if (activeSegmentation != null &&
            activeSegmentation.assetType == SkyAssetType.CUSTOM &&
            activeSegmentation.assetSha256.equals(sha, ignoreCase = true)
        ) {
            return
        }
        if (customStore.contains(sha)) customStore.delete(sha)
    }

    private fun showSkyProgress(label: CharSequence): Long {
        val token = inferenceBar.show(label)
        activeSkyBarToken = token
        return token
    }

    private fun dismissSkyProgress(token: Long?) {
        if (token == null) return
        inferenceBar.dismissIfCurrent(token)
        if (activeSkyBarToken == token) activeSkyBarToken = null
    }

    /**
     * Segments the current source and commits [sky] only when a usable mask exists.
     *
     * A `< 3 %` result is a neutral state, not a half-built sky group: any stale sky parameters are
     * reset to [SkyOps] and the gentle hint is shown, so the graph can never reference an empty mask.
     *
     * @return True when the sky was committed; false for a too-small or failed mask.
     */
    internal suspend fun applySkyWhenMaskAvailable(sky: SkyOps): Boolean {
        val generation = ++operationGeneration
        return applySkyWhenMaskAvailable(sky, generation)
    }

    private suspend fun applySkyWhenMaskAvailable(sky: SkyOps, generation: Long): Boolean {
        val barToken = showSkyProgress(context.getString(R.string.editor_sky_segmentation_label))
        val mask = withContext(Dispatchers.Default) { segment() }
        currentCoroutineContext().ensureActive()
        if (!isCurrentSegmentation(sky, generation)) {
            // Delete/selection already moved on; never touch the graph, UI state or a newer bar.
            if (generation == operationGeneration) dismissSkyProgress(barToken)
            return false
        }
        dismissSkyProgress(barToken)
        if (mask == null) {
            feedback.show(R.string.editor_sky_apply_failed)
            return false
        }
        val usableSky = mask.coverageRatio >= SkyMask.MIN_USABLE_COVERAGE
        if (!usableSky) {
            hasSky = false
            // The gentle hint is the whole action: a < 3 % sky must not paint over the frame, and a
            // leftover un-masked group must not survive as a half-applied edit.
            if (undoController.currentGraph.sky != SkyOps()) commit(SkyOps())
            feedback.show(R.string.editor_sky_no_sky_hint)
            onUiRefresh()
            return false
        }
        val payload = SkyMaskCodec.encode(mask) ?: return false
        if (!isCurrentSegmentation(sky, generation)) return false
        val reference = assetStore.write(photoId, AiAssetKind.SKY_MASK, payload) ?: return false
        if (!isCurrentSegmentation(sky, generation)) return false
        hasSky = true
        lastMaskRef = reference.relativePath
        commit(sky.copy(maskRef = reference.relativePath))
        onUiRefresh()
        return true
    }

    private fun isCurrentSegmentation(sky: SkyOps, generation: Long): Boolean {
        if (generation != operationGeneration) return false
        return when (sky.assetType) {
            SkyAssetType.CUSTOM -> customStore.contains(sky.assetSha256)
            else -> true
        }
    }

    private fun segment(): SkyMask? {
        val source = sourceProvider() ?: return null
        val image = SkySourceProxy.of(source) ?: return null
        val result = segmenter.segment(image).getOrElse { error ->
            if (error is OutOfMemoryError) {
                Timber.e(error, "OOM while segmenting the sky")
            } else {
                Timber.w(error, "Classic sky segmentation failed")
            }
            return null
        }
        if (!result.hasSky) Timber.i("Classic sky segmentation found less than 3 % sky")
        return result.mask
    }

    private fun readMask(maskRef: String): SkyMask? {
        val digest = SkyMaskCodec.digestFromRef(maskRef) ?: return null
        val payload = assetStore.read(maskRef, digest) ?: return null
        return SkyMaskCodec.decode(payload)
    }

    private fun commit(sky: SkyOps) {
        val graph = undoController.currentGraph.copy(sky = sky)
        val applied = undoController.onParameterDrag(graph, EditParameterKey.AI_SKY)
        undoController.onParameterRelease()
        onGraphCommitted(applied, EditParameterKey.AI_SKY)
    }

    /**
     * Deletes the imported sky [sha256] and resets the graph when it was the selected asset.
     *
     * Exposed to the module's tests; user-initiated deletion goes through the inline-confirmed
     * [requestDeleteCustom] path.
     */
    internal fun deleteCustom(sha256: String) {
        val deleted = customStore.delete(sha256)
        if (!deleted) {
            feedback.show(R.string.editor_sky_import_failed)
            return
        }
        val activeSky = activeSegmentationSky
        if (activeSky != null &&
            activeSky.assetType == SkyAssetType.CUSTOM &&
            activeSky.assetSha256.equals(sha256, ignoreCase = true)
        ) {
            cancelActiveSegmentation(dismissProgress = true)
        }
        invalidateActiveImport(sha256, dismissProgress = true)
        refreshAssets()
        val graph = undoController.currentGraph
        if (graph.sky.assetType == SkyAssetType.CUSTOM &&
            graph.sky.assetSha256.equals(sha256, ignoreCase = true)
        ) {
            commit(SkyOps())
        }
        onUiRefresh()
    }
}
