package cn.devcxl.photosync.tethered

import java.io.File

import android.graphics.Bitmap

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber

import cn.devcxl.photosync.data.TetheredCloudScheduler
import cn.devcxl.photosync.editor.cloud.CloudConsentStore
import cn.devcxl.photosync.editor.cloud.CloudEditCommand
import cn.devcxl.photosync.editor.cloud.CloudEditError
import cn.devcxl.photosync.editor.cloud.CloudEditExecutor
import cn.devcxl.photosync.editor.cloud.CloudEditMode
import cn.devcxl.photosync.editor.cloud.CloudEditOutcome
import cn.devcxl.photosync.editor.cloud.CloudGeometryDigest
import cn.devcxl.photosync.editor.cloud.CloudProviderSource
import cn.devcxl.photosync.editor.cloud.PromptTemplate
import cn.devcxl.photosync.editor.cloud.TetherCloudFailureState
import cn.devcxl.photosync.editor.contract.EditStore
import cn.devcxl.photosync.editor.contract.PhotoEditRecord
import cn.devcxl.photosync.editor.domain.CloudEditLayerRef
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditGraphJsonCodec

/**
 * Runs automatic whole-image cloud edits for tethered photos on a single serial FIFO worker.
 *
 * The photo's local preset preview is already committed when [schedule] is called, so the USB ingest
 * thread never waits on this worker. Enqueue-time eligibility and the per-task execution checks are
 * both required: a photo taken while the cloud switch is off (or without consent, a valid provider
 * or a template) is never queued, and a queued task is re-validated against the live switch,
 * provider and current template body right before it starts. A skipped precondition, a
 * network/provider failure or a deleted photo never blocks the photos behind it. Failures only mark
 * the photo in [TetherCloudFailureState] and are never retried automatically.
 *
 * @param scope Dispatches the queue off the main thread; production passes the application IO scope.
 * @param editStore Reads the persisted local-preset graph and writes the cloud layer back.
 * @param photoExists Confirms the photo row still exists before uploading and before saving.
 * @param providers The live BYOK catalogue; drives the cloud switch and provider readiness checks.
 * @param consent Reads the dedicated auto-tether consent flag.
 * @param loadTemplates Reads the current prompt template catalogue on every task.
 * @param executorFactory Builds the per-photo cloud executor.
 * @param renderFrame Renders the Post-Pass A upload frame for the photo.
 * @param renderPreview Re-renders the gallery preview after the cloud layer is attached.
 * @param deletePhotoAssets Cleans a deleted photo's external assets when a result is discarded.
 * @param deleteAsset Deletes a single freshly published asset that was never attached to a row.
 * @param awaitStartupCleanup Waits for the cold-start orphan asset sweep before publishing.
 * @param onFailed Records the lightweight per-photo failure marker.
 * @param onSucceeded Clears the failure marker after a successful layer write.
 * @param onUpdated Notifies the gallery that the photo's edit row changed.
 */
class TetheredCloudAutoEditor(
    private val scope: CoroutineScope,
    private val editStore: EditStore,
    private val photoExists: suspend (Long) -> Boolean,
    private val providers: CloudProviderSource,
    private val consent: CloudConsentStore,
    private val loadTemplates: () -> List<PromptTemplate>,
    private val executorFactory: (Long) -> CloudEditExecutor,
    private val renderFrame: suspend (String, Boolean, EditGraph) -> Bitmap?,
    private val renderPreview: suspend (Long, String, Boolean, EditGraph) -> String?,
    private val deletePhotoAssets: (Long) -> Unit = {},
    private val deleteAsset: (String) -> Unit = {},
    private val awaitStartupCleanup: suspend () -> Unit = {},
    private val onFailed: (Long) -> Unit = { TetherCloudFailureState.markFailed(it) },
    private val onSucceeded: (Long) -> Unit = { TetherCloudFailureState.clear(it) },
    private val onUpdated: (Long) -> Unit = {}
) : TetheredCloudScheduler {

    private val queueLock = Any()
    private val pending = ArrayDeque<TetherCloudTask>()
    private var workerRunning = false

    override fun schedule(photoId: Long, templateId: String, sourcePath: String, isRaw: Boolean) {
        if (photoId <= 0L || templateId.isBlank() || sourcePath.isBlank()) return
        if (!isEligibleNow(templateId)) return
        synchronized(queueLock) {
            pending.addLast(
                TetherCloudTask(
                    photoId = photoId,
                    templateId = templateId,
                    sourcePath = sourcePath,
                    isRaw = isRaw
                )
            )
            if (workerRunning) return
            workerRunning = true
        }
        scope.launch { drainQueue() }
    }

    private fun isEligibleNow(templateId: String): Boolean {
        if (!providers.isCloudEnabled()) return false
        if (!consent.isAutoTetherAccepted()) return false
        if (currentTemplate(templateId) == null) return false
        return runCatching { providers.createProvider().isSuccess }.getOrDefault(false)
    }

    private suspend fun drainQueue() {
        while (true) {
            val next = synchronized(queueLock) {
                val task = pending.removeFirstOrNull()
                if (task == null) workerRunning = false
                task
            } ?: return
            try {
                process(next)
            } catch (cancelled: CancellationException) {
                if (!currentCoroutineContext().isActive) {
                    synchronized(queueLock) {
                        pending.clear()
                        workerRunning = false
                    }
                    throw cancelled
                }
                // A single task cancelled its own coroutine; keep the rest of the queue moving.
                Timber.w(cancelled, "Tethered cloud auto edit cancelled")
                if (photoStillExists(next.photoId)) onFailed(next.photoId)
            } catch (error: Exception) {
                Timber.e(error, "Tethered cloud auto edit failed unexpectedly")
                if (photoStillExists(next.photoId)) onFailed(next.photoId)
            }
        }
    }

    private suspend fun process(task: TetherCloudTask) {
        if (!providers.isCloudEnabled()) return
        if (!consent.isAutoTetherAccepted()) return
        val template = currentTemplate(task.templateId) ?: return
        val providerReady = runCatching { providers.createProvider().isSuccess }.getOrDefault(false)
        if (!providerReady) return
        if (!photoExists(task.photoId)) return
        val record = editStore.getEditForPhoto(task.photoId)
        val graph = if (record == null) {
            EditGraph()
        } else {
            EditGraphJsonCodec.decode(record.graphJson) ?: run {
                Timber.w("Tethered cloud edit skipped: the persisted graph could not be decoded")
                return
            }
        }
        val frame = renderFrame(task.sourcePath, task.isRaw, graph) ?: run {
            Timber.w("Tethered cloud edit failed: the upload frame could not be rendered")
            onFailed(task.photoId)
            return
        }
        val outcome = try {
            if (!photoExists(task.photoId)) return
            awaitStartupCleanup()
            executorFactory(task.photoId).execute(
                CloudEditCommand(
                    mode = CloudEditMode.WHOLE_IMAGE,
                    prompt = template.prompt,
                    geometry = graph.geometry,
                    source = frame,
                    negativePrompt = null
                )
            ) {}
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Timber.e(error, "Tethered cloud edit failed")
            CloudEditOutcome.Failed(CloudEditError.Unknown(error))
        } finally {
            if (!frame.isRecycled) frame.recycle()
        }
        when (outcome) {
            is CloudEditOutcome.Applied -> applyLayer(task, layer = outcome.layer)
            is CloudEditOutcome.Failed, is CloudEditOutcome.InvalidInput -> {
                if (photoStillExists(task.photoId)) onFailed(task.photoId)
            }
            // A switch/provider change after the precondition check is a skip, not a failed edit.
            CloudEditOutcome.ConsentRequired, CloudEditOutcome.ProviderUnavailable -> Unit
        }
    }

    private fun currentTemplate(templateId: String): PromptTemplate? =
        runCatching { loadTemplates() }.getOrElse { error ->
            Timber.w(error, "Prompt template catalogue could not be read for a tethered cloud edit")
            emptyList()
        }.firstOrNull { it.id == templateId && it.prompt.isNotBlank() }

    private suspend fun applyLayer(task: TetherCloudTask, layer: CloudEditLayerRef) {
        val photoId = task.photoId
        if (!photoExists(photoId)) {
            deletePhotoAssets(photoId)
            return
        }
        val recordBefore = editStore.getEditForPhoto(photoId)
        val currentGraph = graphOf(recordBefore) ?: return
        if (!CloudGeometryDigest.matches(layer, currentGraph.geometry)) {
            Timber.w("Discarding a tethered cloud result produced for a different geometry")
            deleteUnreferencedLayerAssets(layer, currentGraph)
            return
        }
        val updated = currentGraph.copy(cloudLayer = layer)
        val previewPath = renderPreview(photoId, task.sourcePath, task.isRaw, updated)
        if (previewPath == null) {
            Timber.w("Tethered cloud edit failed: the result preview could not be rendered")
            deleteUnreferencedLayerAssets(layer, currentGraph)
            if (photoStillExists(photoId)) onFailed(photoId)
            return
        }
        if (!photoExists(photoId)) {
            deletePhotoAssets(photoId)
            deleteFileQuietly(previewPath)
            return
        }
        // A user save during the preview render owns the newer record; discard this stale result
        // instead of overwriting it with the graph read before the render.
        val recordAfter = editStore.getEditForPhoto(photoId)
        if (recordAfter != recordBefore) {
            Timber.w("Discarding a tethered cloud result superseded by a newer edit")
            deleteUnreferencedLayerAssets(layer, currentGraph)
            deleteFileQuietly(previewPath)
            return
        }
        editStore.saveEditForPhoto(photoId, updated, previewPath)
        onSucceeded(photoId)
        onUpdated(photoId)
    }

    /** Decodes a persisted record; a missing record is the neutral graph of a cloud-only preset. */
    private fun graphOf(record: PhotoEditRecord?): EditGraph? {
        if (record == null) return EditGraph()
        return EditGraphJsonCodec.decode(record.graphJson)
    }

    private fun deleteUnreferencedLayerAssets(layer: CloudEditLayerRef, oldGraph: EditGraph) {
        val referenced = buildSet {
            oldGraph.cloudLayer?.let { existing ->
                add(existing.imageRelPath)
                existing.maskRelPath?.let(::add)
            }
        }
        if (layer.imageRelPath !in referenced) deleteAsset(layer.imageRelPath)
        layer.maskRelPath?.takeIf { it !in referenced }?.let(deleteAsset)
    }

    private fun deleteFileQuietly(path: String) {
        runCatching { File(path).delete() }
    }

    private suspend fun photoStillExists(photoId: Long): Boolean = try {
        photoExists(photoId)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Timber.w(error, "Tethered cloud edit could not verify the photo row")
        true
    }

    private data class TetherCloudTask(
        val photoId: Long,
        val templateId: String,
        val sourcePath: String,
        val isRaw: Boolean
    )
}
