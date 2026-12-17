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
import cn.devcxl.photosync.editor.storage.AiAssetKind
import cn.devcxl.photosync.editor.storage.AiAssetStore
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditParameterKey
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.LiquifyMeshCodec
import cn.devcxl.photosync.editor.domain.PresetSubjectGate
import cn.devcxl.photosync.editor.domain.SkyAssetType
import cn.devcxl.photosync.editor.storage.SkyCustomAsset
import cn.devcxl.photosync.editor.storage.SkyCustomAssetStore
import cn.devcxl.photosync.editor.storage.SkyImportLease
import cn.devcxl.photosync.editor.domain.SkyOps
import cn.devcxl.photosync.editor.storage.StagedSkyJpegImport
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
    private val sourceProvider: () -> EditorSource? = { previewSession.source },
    private val customStore: SkyCustomAssetStore = SkyCustomAssetStore(filesDir),
    private val beforePublish: (() -> Unit)? = null
) {

    private val assetStore = AiAssetStore(filesDir)
    private val assetLock: Any = customStore.sharedState.lock
    @Volatile
    private var job: Job? = null
    @Volatile
    private var activeSegmentationSky: SkyOps? = null
    @Volatile
    private var activeImportGeneration: Long? = null
    @Volatile
    private var operationGeneration: Long = 0L
    @Volatile
    private var activeSkyBarToken: Long? = null
    private var customAssets: List<SkyCustomAsset> = emptyList()
    private var hasSky: Boolean = true
    private var lastMaskRef: String = ""
    @Volatile
    private var released: Boolean = false

    init {
        refreshAssets()
    }

    /** The imported skies currently offered by the panel. */
    fun assets(): List<SkyCustomAsset> = customAssets

    /** True when the last segmentation found a usable sky region. */
    fun lastSegmentationHasSky(): Boolean = hasSky

    /** Stops the running segmentation or import; the graph is left as it was. */
    fun cancel(runId: Long? = null) {
        if (runId != null) {
            synchronized(assetLock) {
                if (activeSkyBarToken != runId) return
            }
        }
        val previousJob: Job?
        val barToken: Long?
        synchronized(assetLock) {
            previousJob = job
            barToken = activeSkyBarToken
            job = null
            activeSegmentationSky = null
            activeImportGeneration = null
            operationGeneration++
        }
        if (previousJob?.isActive == true) {
            Timber.i("Sky operation cancelled (run=%s)", barToken ?: runId)
        }
        previousJob?.cancel()
        dismissSkyProgress(barToken)
    }

    /** Cancels every sky task and ignores late callbacks after editor destruction. */
    fun release() {
        if (released) return
        released = true
        cancel()
    }

    /** Handles a sky chip tap. */
    fun select(sky: SkyOps) {
        if (released) return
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
        if (released || sky.assetType == SkyAssetType.NONE) return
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
        if (released) return
        undoController.onParameterRelease()
        onGraphCommitted(undoController.currentGraph, EditParameterKey.AI_SKY)
    }

    /** Computes this photo's own mask after a preset carried sky parameters. */
    fun ensureMaskForPreset(graph: EditGraph) {
        if (released || !PresetSubjectGate.needsSkyMask(graph)) return
        select(graph.sky)
    }

    /** Restores the `< 3 %` state after reopening a photo that already has a sky mask. */
    fun restore(graph: EditGraph) {
        if (released) return
        val maskRef = graph.sky.maskRef
        if (maskRef.isBlank()) return
        val previousJob: Job?
        val barToken: Long?
        val generation: Long
        synchronized(assetLock) {
            previousJob = job
            barToken = activeSkyBarToken
            job = null
            activeSegmentationSky = null
            activeImportGeneration = null
            generation = ++operationGeneration
        }
        previousJob?.cancel()
        dismissSkyProgress(barToken)
        job = scope.launch {
            val mask = withContext(Dispatchers.IO) { readMask(maskRef) } ?: return@launch
            val stillCurrent = synchronized(assetLock) { generation == operationGeneration }
            if (!stillCurrent) return@launch
            lastMaskRef = maskRef
            hasSky = mask.coverageRatio >= SkyMask.MIN_USABLE_COVERAGE
            onUiRefresh()
        }
    }

    /** Reloads the imported sky library, for example after returning from the settings screen. */
    fun refreshAssets() {
        if (released) return
        customAssets = customStore.list()
    }

    /**
     * Deletes the imported sky [sha256] after the drawer's inline confirmation.
     *
     * The panel owns the secondary confirmation row; this controller never opens a modal dialog,
     * keeping deletion non-modal and editable under the shared edit lock.
     */
    fun requestDeleteCustom(sha256: String) {
        if (!released) deleteCustom(sha256)
    }

    /** Imports a user-selected JPEG and selects it on success. */
    fun importSky(input: InputStream) {
        if (released) {
            runCatching { input.close() }
            return
        }
        cancelActiveSegmentation(dismissProgress = true)
        val generation: Long
        val lease: SkyImportLease
        synchronized(assetLock) {
            generation = ++operationGeneration
            activeImportGeneration = generation
            lease = customStore.beginImportLease()
        }
        val launched = try {
            EditorImportStreams.launchConsuming(scope, input) { stream ->
                try {
                    importSkyOwned(stream, generation, lease.startDeleteSequence)
                } finally {
                    customStore.endImportLease(lease)
                }
            }
        } catch (error: Throwable) {
            customStore.endImportLease(lease)
            clearActiveImport(generation)
            throw error
        }
        synchronized(assetLock) {
            if (activeImportGeneration == generation) job = launched
        }
        launched.invokeOnCompletion {
            customStore.endImportLease(lease)
            clearActiveImport(generation)
        }
    }

    private suspend fun importSkyOwned(
        input: InputStream,
        generation: Long,
        startDeleteSequence: Long
    ) {
        if (!isImportCurrent(generation)) return
        val barToken = showSkyProgress(context.getString(R.string.editor_sky_importing))
        var staged: StagedSkyJpegImport? = null
        try {
            val prepared = try {
                withContext(Dispatchers.IO) {
                    currentCoroutineContext().ensureActive()
                    SkyImportPipeline.prepare(
                        input,
                        EditorSettings(context).previewCacheJpegQuality
                    )
                }
            } catch (cancel: CancellationException) {
                Timber.i(cancel, "Sky import cancelled while preparing the image")
                throw cancel
            } catch (error: Throwable) {
                Timber.e(error, "The selected sky could not be decoded")
                null
            }
            if (!isImportCurrent(generation)) {
                dismissSkyProgress(barToken)
                return
            }
            if (prepared == null) {
                val shouldReport = isImportCurrent(generation)
                dismissSkyProgress(barToken)
                if (shouldReport) feedback.show(R.string.editor_sky_import_failed)
                clearActiveImport(generation)
                return
            }
            val sha = LiquifyMeshCodec.sha256Hex(prepared.jpeg).lowercase()
            var rejectedBeforeStage = false
            var stagedInIo: StagedSkyJpegImport? = null
            val stagedResult = try {
                withContext(Dispatchers.IO) {
                    currentCoroutineContext().ensureActive()
                    synchronized(assetLock) {
                        if (!isImportAllowedLocked(generation, sha, startDeleteSequence)) {
                            rejectedBeforeStage = true
                            null
                        } else {
                            val created = customStore.stageJpeg(
                                prepared.jpeg,
                                prepared.width,
                                prepared.height,
                                startDeleteSequence
                            )
                            stagedInIo = created
                            created
                        }
                    }
                }
            } catch (cancel: CancellationException) {
                Timber.i(cancel, "Sky import cancelled while staging the asset")
                stagedInIo?.let { customStore.discardStaged(it) }
                throw cancel
            } catch (error: Throwable) {
                stagedInIo?.let { customStore.discardStaged(it) }
                Timber.e(error, "The selected sky could not be staged")
                null
            }
            if (stagedResult == null) {
                val shouldReport =
                    !rejectedBeforeStage && isImportAllowed(generation, sha, startDeleteSequence)
                dismissSkyProgress(barToken)
                if (shouldReport) feedback.show(R.string.editor_sky_import_failed)
                clearActiveImport(generation)
                return
            }
            staged = stagedResult
            if (beforePublish != null) {
                withContext(Dispatchers.IO) {
                    currentCoroutineContext().ensureActive()
                    beforePublish.invoke()
                }
            }
            var rejectedPublish = false
            val published = try {
                synchronized(assetLock) {
                    if (!isImportAllowedLocked(generation, sha, startDeleteSequence)) {
                        rejectedPublish = true
                        null
                    } else {
                        customStore.publishStaged(stagedResult)
                    }
                }
            } catch (error: Throwable) {
                Timber.e(error, "The selected sky could not be published")
                null
            }
            if (published == null) {
                val shouldReport =
                    !rejectedPublish && isImportAllowed(generation, sha, startDeleteSequence)
                dismissSkyProgress(barToken)
                if (shouldReport) feedback.show(R.string.editor_sky_import_failed)
                clearActiveImport(generation)
                return
            }
            val commitAllowed = synchronized(assetLock) {
                isImportAllowedLocked(generation, published.sha256, startDeleteSequence) &&
                    customStore.contains(published.sha256)
            }
            if (!commitAllowed) {
                dismissSkyProgress(barToken)
                clearActiveImport(generation)
                return
            }
            dismissSkyProgress(barToken)
            clearActiveImport(generation)
            refreshAssets()
            feedback.show(R.string.editor_sky_imported)
            val graph = undoController.currentGraph
            val sky = graph.sky.copy(
                assetType = SkyAssetType.CUSTOM,
                assetIdOrRelPath = published.relativePath,
                assetSha256 = published.sha256
            )
            select(sky)
        } finally {
            staged?.let { customStore.discardStaged(it) }
            if (isImportCurrent(generation)) {
                clearActiveImport(generation)
                dismissSkyProgress(barToken)
            }
        }
    }

    private fun ensureMaskAndApply(sky: SkyOps) {
        cancelActiveSegmentation(dismissProgress = false)
        val generation: Long
        synchronized(assetLock) {
            generation = ++operationGeneration
            activeSegmentationSky = sky
        }
        val launched = scope.launch {
            try {
                applySkyWhenMaskAvailable(sky, generation)
            } catch (cancelled: CancellationException) {
                Timber.i(cancelled, "Sky segmentation cancelled")
                throw cancelled
            } finally {
                synchronized(assetLock) {
                    if (operationGeneration == generation) {
                        activeSegmentationSky = null
                    }
                }
            }
        }
        synchronized(assetLock) {
            if (generation == operationGeneration) job = launched
        }
    }

    /**
     * Cancels the current segmentation/import task and advances [operationGeneration] so a late
     * result from the cancelled task can never overwrite a newer selection or delete action.
     */
    private fun cancelActiveSegmentation(dismissProgress: Boolean) {
        val previousJob: Job?
        val barToken: Long?
        synchronized(assetLock) {
            previousJob = job
            barToken = activeSkyBarToken
            job = null
            activeSegmentationSky = null
            activeImportGeneration = null
            operationGeneration++
        }
        previousJob?.cancel()
        if (dismissProgress) dismissSkyProgress(barToken)
    }

    private fun clearActiveImport(generation: Long) {
        synchronized(assetLock) {
            if (activeImportGeneration == generation) {
                activeImportGeneration = null
                job = null
            }
        }
    }

    private fun isImportCurrent(generation: Long): Boolean = synchronized(assetLock) {
        generation == operationGeneration && activeImportGeneration == generation
    }

    private fun isImportAllowed(
        generation: Long,
        sha256: String,
        startDeleteSequence: Long
    ): Boolean = synchronized(assetLock) {
        isImportAllowedLocked(generation, sha256, startDeleteSequence)
    }

    private fun isImportAllowedLocked(
        generation: Long,
        sha256: String,
        startDeleteSequence: Long
    ): Boolean {
        if (generation != operationGeneration || activeImportGeneration != generation) {
            return false
        }
        val deletedAt = customStore.sharedState.tombstoneSequenceLocked(sha256)
        return deletedAt <= startDeleteSequence
    }

    private fun showSkyProgress(label: CharSequence): Long {
        val token = inferenceBar.show(label)
        activeSkyBarToken = token
        inferenceBar.setCancelHandler(token) { cancel(token) }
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
        val generation = synchronized(assetLock) { ++operationGeneration }
        return applySkyWhenMaskAvailable(sky, generation)
    }

    private suspend fun applySkyWhenMaskAvailable(sky: SkyOps, generation: Long): Boolean {
        val barToken = showSkyProgress(context.getString(R.string.editor_sky_segmentation_label))
        val mask = withContext(Dispatchers.Default) { segment() }
        currentCoroutineContext().ensureActive()
        if (!isCurrentSegmentation(sky, generation)) {
            // Delete/selection already moved on; never touch the graph, UI state or a newer bar.
            val generationStillCurrent = synchronized(assetLock) {
                generation == operationGeneration
            }
            if (generationStillCurrent) dismissSkyProgress(barToken)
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

    private fun isCurrentSegmentation(sky: SkyOps, generation: Long): Boolean =
        synchronized(assetLock) {
            if (generation != operationGeneration) return@synchronized false
            when (sky.assetType) {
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
        if (released) return
        val key = sha256.trim().lowercase()
        var cancelJob: Job? = null
        var cancelBarToken: Long? = null
        var cancelSegmentation = false
        val deleted = synchronized(assetLock) {
            val result = customStore.delete(key)
            if (result) {
                val activeSky = activeSegmentationSky
                if (activeSky != null &&
                    activeSky.assetType == SkyAssetType.CUSTOM &&
                    activeSky.assetSha256.equals(key, ignoreCase = true)
                ) {
                    cancelSegmentation = true
                    cancelJob = job
                    cancelBarToken = activeSkyBarToken
                    job = null
                    activeSegmentationSky = null
                    activeImportGeneration = null
                    operationGeneration++
                }
            }
            result
        }
        if (!deleted) {
            feedback.show(R.string.editor_sky_import_failed)
            return
        }
        if (cancelSegmentation) {
            cancelJob?.cancel()
            dismissSkyProgress(cancelBarToken)
        }
        refreshAssets()
        val graph = undoController.currentGraph
        if (graph.sky.assetType == SkyAssetType.CUSTOM &&
            graph.sky.assetSha256.equals(key, ignoreCase = true)
        ) {
            commit(SkyOps())
        }
        onUiRefresh()
    }
}
