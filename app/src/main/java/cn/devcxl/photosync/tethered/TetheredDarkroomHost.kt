package cn.devcxl.photosync.tethered

import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

import android.content.Context

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.R
import cn.devcxl.photosync.adapter.PhotoPagerAdapter
import cn.devcxl.photosync.data.PhotoDao
import cn.devcxl.photosync.data.entity.PhotoEntity
import cn.devcxl.photosync.editor.contract.EditStore
import cn.devcxl.photosync.editor.contract.EditorHostRegistry
import cn.devcxl.photosync.editor.contract.PhotoEditRecord
import cn.devcxl.photosync.editor.storage.AiAssetKind
import cn.devcxl.photosync.editor.storage.AiAssetStore
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditGraphJsonCodec
import cn.devcxl.photosync.editor.domain.SkyOps
import cn.devcxl.photosync.editor.domain.SubjectOps
import cn.devcxl.photosync.editor.render.BackgroundPreviewRenderer
import cn.devcxl.photosync.editor.render.TetheredSkyPresetPreparer
import cn.devcxl.photosync.editor.render.TetheredSubjectPresetPreparer
import cn.devcxl.photosync.gallery.resolveEffectivePreviewPath
import cn.devcxl.photosync.utils.ExtensionUtils

/**
 * Executes unified preset selections for `MainActivity`: updates the active tethered preset so new
 * incoming photos automatically match, and renders the current photo with an inline chip spinner.
 */
internal class TetheredDarkroomHost(
    private val context: Context,
    private val scope: CoroutineScope,
    private val dao: PhotoDao,
    private val adapter: PhotoPagerAdapter,
    private val quickStrip: TetheredQuickStripController,
    private val currentIndex: () -> Int,
    private val editedMap: () -> Map<Long, PhotoEditRecord>,
    private val onGraphPersisted: (Long) -> Unit,
    private val onFeedback: (String) -> Unit,
    private val subjectPresetPreparer: TetheredSubjectPresetPreparer? = null,
    private val skyPresetPreparer: TetheredSkyPresetPreparer? = null,
    /** Test seam: dispatcher used for database, mask and save work; production uses IO. */
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val renderPreview:
        suspend (photoId: Long, sourcePath: String, isRaw: Boolean, graph: EditGraph) -> String? =
        { photoId, sourcePath, isRaw, graph ->
            BackgroundPreviewRenderer.render(
                context = context,
                filesDir = context.filesDir,
                cacheDir = context.cacheDir,
                photoId = photoId,
                sourcePath = sourcePath,
                isRaw = isRaw,
                graph = graph
            )
        }
) {

    private val store: EditStore?
        get() = EditorHostRegistry.editStore

    /** The portrait prewarm running for the preset strip, cancelled when the strip reopens. */
    private var prewarmJob: Job? = null

    /** Latest-wins token: a newer tap or lifecycle cancel invalidates every older apply job. */
    private val applyGeneration = AtomicLong(0L)
    private var applyJob: Job? = null
    private var applyArtifacts: UnpublishedArtifacts? = null

    /** The graph shown for the pager's current page, or a neutral one when unedited. */
    fun currentGraph(): EditGraph {
        val entity = adapter.getItem(currentIndex()) ?: return EditGraph()
        return graphOf(entity.id) ?: EditGraph()
    }

    /** Current photo id, or `null` when the library is empty. */
    fun currentPhotoId(): Long? = adapter.getItem(currentIndex())?.id

    /** Current photo path, or `null` when the library is empty. */
    fun currentPhotoPath(): String? = adapter.getItem(currentIndex())?.path

    /** True when the current photo has a rendered edited preview to compare against. */
    fun canCompareCurrent(): Boolean {
        val entity = adapter.getItem(currentIndex()) ?: return false
        return resolveEffectivePreviewPath(entity, editedMap()) != entity.path
    }

    /**
     * Activates [presetId] for tethered sync (or clears it when `null`), and renders [graph] onto
     * [photoId] when a photo is currently displayed.
     *
     * The `LiveTetherPreset` switch happens synchronously and never waits for the current photo.
     * Rendering obeys latest-wins: starting a new apply cancels the previous job immediately, and
     * only the latest generation may save or report success/failure.
     */
    fun selectPreset(photoId: Long?, graph: EditGraph?, presetId: String?, presetName: String?) {
        val currentStore = store ?: return
        currentStore.setLiveTetherPresetId(presetId)
        if (photoId == null || graph == null) {
            cancelPendingApply()
            val message = if (presetName != null) {
                context.getString(R.string.quick_strip_preset_selected_tether_only, presetName)
            } else {
                context.getString(R.string.quick_strip_preset_cleared)
            }
            onFeedback(message)
            return
        }
        val generation = supersedePendingApply()
        val successMessage = if (presetName != null) {
            context.getString(R.string.quick_strip_preset_applied_named, presetName)
        } else {
            context.getString(R.string.quick_strip_preset_cleared)
        }
        quickStrip.setApplyingPreset(active = true, presetId = presetId)
        val artifacts = UnpublishedArtifacts(
            photoId = photoId,
            filesDir = context.filesDir,
            keepGraph = graphOf(photoId),
            previousPreviewPath = editedMap()[photoId]?.previewCachePath
        )
        applyArtifacts = artifacts
        val job = scope.launch(start = CoroutineStart.LAZY) {
            runApply(generation, currentStore, photoId, graph, artifacts, successMessage)
        }
        applyJob = job
        job.start()
    }

    /**
     * Cancels the in-flight preset apply and discards its unpublished preview/mask files.
     *
     * Called when the user swipes to another photo, opens the editor, or the activity stops or is
     * destroyed. The saved edit row is never touched, so every consumer keeps reading the last
     * consistently persisted state.
     */
    fun cancelPendingApply() {
        supersedePendingApply()
        quickStrip.setApplyingPreset(active = false, presetId = null)
    }

    private fun supersedePendingApply(): Long {
        val generation = applyGeneration.incrementAndGet()
        val job = applyJob
        applyJob = null
        job?.cancel()
        val artifacts = applyArtifacts
        applyArtifacts = null
        artifacts?.let(::cleanupArtifacts)
        return generation
    }

    private fun cleanupArtifacts(artifacts: UnpublishedArtifacts) {
        val keepAssets = HashSet<String>()
        graphOf(artifacts.photoId)?.let { graph ->
            keepAssets += AiAssetStore(context.filesDir).referencedRelativePaths(graph)
        }
        val active = applyArtifacts
        if (active != null && active !== artifacts) keepAssets += active.writtenAssetPaths()
        artifacts.cleanup(keepAssets)
    }

    private suspend fun runApply(
        generation: Long,
        currentStore: EditStore,
        photoId: Long,
        graph: EditGraph,
        artifacts: UnpublishedArtifacts,
        successMessage: String
    ) {
        try {
            val saved = saveOnIo(currentStore, photoId, graph, generation, artifacts)
            ensureCurrent(generation)
            if (saved) {
                onGraphPersisted(photoId)
                onFeedback(successMessage)
            } else {
                onFeedback(context.getString(R.string.quick_strip_apply_failed))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (io: IOException) {
            Timber.e(io, "Failed to apply gallery preset for photoId=%d", photoId)
            if (isCurrent(generation)) onFeedback(context.getString(R.string.quick_strip_apply_failed))
        } catch (error: RuntimeException) {
            Timber.e(error, "Preset apply failed for photoId=%d", photoId)
            if (isCurrent(generation)) onFeedback(context.getString(R.string.quick_strip_apply_failed))
        } finally {
            cleanupArtifacts(artifacts)
            if (isCurrent(generation)) {
                applyJob = null
                if (applyArtifacts === artifacts) applyArtifacts = null
                quickStrip.setApplyingPreset(active = false, presetId = null)
            }
        }
    }

    private suspend fun ensureCurrent(generation: Long) {
        currentCoroutineContext().ensureActive()
        if (!isCurrent(generation)) throw CancellationException("Preset apply superseded")
    }

    private fun isCurrent(generation: Long): Boolean = applyGeneration.get() == generation

    /**
     * Starts the portrait analysis for the photo on screen in the background.
     *
     * The preset strip calls this when it opens: browsing the chips takes long enough for the
     * MediaPipe pass and the source decode to finish, so tapping a preset that carries face or body
     * reshaping only waits for the render instead of the whole analysis.
     *
     * A newer request cancels the previous one: only the photo currently on screen is worth warming.
     */
    fun prewarmCurrentPortrait() {
        val entity = adapter.getItem(currentIndex()) ?: return
        prewarmJob?.cancel()
        prewarmJob = scope.launch {
            val isRaw = ExtensionUtils.isRawExtension(ExtensionUtils.fileExtension(entity.path))
            BackgroundPreviewRenderer.prewarmPortrait(
                context = context,
                filesDir = context.filesDir,
                sourcePath = entity.path,
                isRaw = isRaw
            )
        }
    }

    private suspend fun saveOnIo(
        currentStore: EditStore,
        photoId: Long,
        graph: EditGraph,
        generation: Long,
        artifacts: UnpublishedArtifacts
    ): Boolean = try {
        val entity = withContext(ioDispatcher) { dao.getById(photoId) } ?: return false
        ensureCurrent(generation)
        val effectiveGraph = withContext(ioDispatcher) {
            ensureCurrent(generation)
            val withSubject = ensureSubjectMask(photoId, entity, graph, generation, artifacts)
            ensureCurrent(generation)
            ensureSkyMask(photoId, entity, withSubject, generation, artifacts)
        }
        ensureCurrent(generation)
        val previewPath = if (effectiveGraph.isIdentity()) {
            null
        } else {
            val isRaw = ExtensionUtils.isRawExtension(ExtensionUtils.fileExtension(entity.path))
            val rendered = renderPreview(photoId, entity.path, isRaw, effectiveGraph)
            if (rendered != null) artifacts.previewPath = rendered
            rendered ?: return false
        }
        ensureCurrent(generation)
        withContext(ioDispatcher) {
            ensureCurrent(generation)
            currentStore.saveEditForPhoto(photoId, effectiveGraph, previewCachePath = previewPath)
            artifacts.published = true
        }
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (io: IOException) {
        Timber.e(io, "Failed to persist gallery edit for photoId=%d", photoId)
        false
    } catch (error: RuntimeException) {
        Timber.e(error, "Database failure persisting gallery edit for photoId=%d", photoId)
        false
    }

    /**
     * Ensures the target photo has its own subject mask before a preset that carries `SubjectOps`
     * is rendered and saved.
     *
     * A mask already referenced by the graph is kept. Otherwise the preparer runs MODNet once; when
     * the device is `<= 4 GiB`, the model is missing or inference fails, the graph silently degrades
     * to the traditional grade. The prepared payload is persisted under the same `photoId` the edit
     * row will use, so the stored `maskRef` is valid immediately.
     */
    private suspend fun ensureSubjectMask(
        photoId: Long,
        entity: PhotoEntity,
        graph: EditGraph,
        generation: Long,
        artifacts: UnpublishedArtifacts
    ): EditGraph {
        if (!graph.subject.requiresMaskProcessing()) return graph
        if (graph.subject.maskRef.isNotBlank()) return graph
        val preparer = subjectPresetPreparer
        if (preparer == null) {
            Timber.i("No subject preparer; the gallery preset applies the traditional grade")
            return degradeSubject(graph)
        }
        val isRaw = ExtensionUtils.isRawExtension(ExtensionUtils.fileExtension(entity.path))
        val preparation = try {
            preparer.prepare(entity.path, isRaw, graph)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: RuntimeException) {
            Timber.w(error, "Subject preparation threw; applying the traditional grade")
            null
        }
        if (preparation == null) {
            Timber.i("Gallery preset subject effect degraded to the traditional grade")
            return degradeSubject(graph)
        }
        ensureCurrent(generation)
        val reference = AiAssetStore(context.filesDir)
            .write(photoId, AiAssetKind.SUBJECT_MASK, preparation.payload)
        if (reference == null) {
            Timber.w("Gallery preset subject mask could not be stored; applying the traditional grade")
            return degradeSubject(graph)
        }
        artifacts.assetWritten(reference.relativePath)
        return graph.copy(subject = graph.subject.copy(maskRef = reference.relativePath))
    }

    /**
     * Ensures the target photo has its own sky mask before a preset that carries `SkyOps` is saved.
     *
     * The mask already referenced by the graph is kept. Otherwise the zero-model classic segmenter
     * runs once on the `1024px` proxy; a `< 3 %` result or a failure clears `sky` and silently keeps
     * the traditional grade. The payload is stored under [photoId] so the saved `maskRef` is valid
     * immediately.
     */
    private suspend fun ensureSkyMask(
        photoId: Long,
        entity: PhotoEntity,
        graph: EditGraph,
        generation: Long,
        artifacts: UnpublishedArtifacts
    ): EditGraph {
        if (graph.sky.isIdentity() || graph.sky.maskRef.isNotBlank()) return graph
        val preparer = skyPresetPreparer ?: return graph.copy(sky = SkyOps())
        val isRaw = ExtensionUtils.isRawExtension(ExtensionUtils.fileExtension(entity.path))
        val preparation = try {
            preparer.prepare(entity.path, isRaw, graph)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: RuntimeException) {
            Timber.w(error, "Sky preparation threw; applying the traditional grade")
            null
        }
        if (preparation == null) {
            Timber.i("Gallery preset sky effect degraded to the traditional grade")
            return graph.copy(sky = SkyOps())
        }
        ensureCurrent(generation)
        val reference = AiAssetStore(context.filesDir)
            .write(photoId, AiAssetKind.SKY_MASK, preparation.payload)
        if (reference == null) {
            Timber.w("Gallery preset sky mask could not be stored; applying the traditional grade")
            return graph.copy(sky = SkyOps())
        }
        artifacts.assetWritten(reference.relativePath)
        return graph.copy(sky = graph.sky.copy(maskRef = reference.relativePath))
    }

    private fun degradeSubject(graph: EditGraph): EditGraph = graph.copy(subject = SubjectOps())

    private fun graphOf(photoId: Long): EditGraph? {
        val json = editedMap()[photoId]?.graphJson ?: return null
        return EditGraphJsonCodec.decode(json)
    }

    /**
     * Tracks files produced by one apply generation until its edit row is published.
     *
     * Failure, cancellation and a newer tap discard the freshly rendered preview and any mask
     * payload written for this generation, while the previously published preview file and the
     * payloads still referenced by the saved graph stay untouched.
     */
    private class UnpublishedArtifacts(
        val photoId: Long,
        private val filesDir: File,
        private val keepGraph: EditGraph?,
        private val previousPreviewPath: String?
    ) {
        var previewPath: String? = null
        var published: Boolean = false
        private val writtenAssets = LinkedHashSet<String>()

        fun assetWritten(relativePath: String) {
            writtenAssets += relativePath
        }

        fun writtenAssetPaths(): Set<String> = writtenAssets.toSet()

        fun cleanup(extraKeepAssets: Set<String> = emptySet()) {
            if (published) return
            val path = previewPath
            if (path != null && path != previousPreviewPath) {
                val file = File(path)
                if (file.exists() && !file.delete()) {
                    Timber.w("Unpublished preset preview could not be deleted")
                }
            }
            val store = AiAssetStore(filesDir)
            val keep = keepGraph?.let { store.referencedRelativePaths(it) }.orEmpty() + extraKeepAssets
            writtenAssets
                .filterNot { it in keep }
                .distinct()
                .forEach { store.delete(it) }
        }
    }
}
