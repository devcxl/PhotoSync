package cn.devcxl.photosync.editor.ui

import java.io.InputStream
import java.util.concurrent.atomic.AtomicReference

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.domain.EditParameterKey
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.LutRef
import cn.devcxl.photosync.editor.lut.CubeLutInfo
import cn.devcxl.photosync.editor.lut.CubeLutStore
import cn.devcxl.photosync.editor.render.EditorPreviewSession

/**
 * Drives the SAF `.cube` import flow: launches the system document picker, pre-bakes the document on
 * an IO dispatcher, binds the new LUT to the edit graph and reports progress through the status
 * slot.
 *
 * Destruction closes the in-flight input stream so a blocked synchronous read is interrupted,
 * re-checks cancellation before disk publication, deletes any cache written by a racing import
 * and ignores late callbacks.
 */
internal class EditorLutImportCoordinator(
    private val activity: ComponentActivity,
    private val lutStore: CubeLutStore,
    private val undoController: EditorUndoController,
    private val previewSession: EditorPreviewSession,
    private val feedback: EditorFeedback = NoOpEditorFeedback,
    private val onGraphChanged: () -> Unit
) {

    private val stateLock = Any()
    private var importJob: Job? = null
    private var importInProgress: Boolean = false
    @Volatile
    private var released: Boolean = false
    private val activeStreams = mutableSetOf<InputStream>()

    /** True once [release] has cancelled the in-flight import. */
    internal val isReleased: Boolean
        get() = released

    /** Current import job, exposed to deterministic teardown tests. */
    internal val activeImportJob: Job?
        get() = synchronized(stateLock) { importJob }

    private val launcher = activity.registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (released) {
            Timber.d("Ignoring late LUT picker result after editor destruction")
        } else if (uri == null) {
            Timber.d("LUT import cancelled")
        } else {
            import(uri)
        }
    }

    /** Opens the system picker; `.cube` has no registered MIME type, so every document is offered. */
    fun launch() {
        if (released) return
        launcher.launch(arrayOf(CUBE_MIME_FILTER))
    }

    /** Cancels every in-flight import and closes all active streams. Idempotent. */
    fun release() {
        if (released) return
        released = true
        val job: Job?
        val streams: List<InputStream>
        synchronized(stateLock) {
            job = importJob
            streams = activeStreams.toList()
            activeStreams.clear()
        }
        if (job?.isActive == true || streams.isNotEmpty()) {
            Timber.i("LUT import cancelled because the editor was destroyed")
        }
        streams.forEach { stream ->
            runCatching { stream.close() }
                .onFailure { error -> Timber.w(error, "Could not close the in-flight LUT stream") }
        }
        job?.cancel()
    }

    /** Starts importing [uri] through the application content resolver. */
    internal fun import(uri: Uri) {
        if (released) return
        val importedRef = AtomicReference<CubeLutInfo?>(null)
        var job: Job? = null
        synchronized(stateLock) {
            if (released) return
            if (importInProgress) {
                Timber.i("Rejected a parallel LUT import while another import is in progress")
                return
            }
            importInProgress = true
            val launched = activity.lifecycleScope.launch(start = CoroutineStart.LAZY) {
                if (released) return@launch
                feedback.show(R.string.editor_lut_importing)
                try {
                    val imported = withContext(Dispatchers.IO) {
                        if (released) return@withContext null
                        val activeJob = currentCoroutineContext()[Job]
                        EditorLutImporter.import(
                            resolver = activity.contentResolver,
                            store = lutStore,
                            uri = uri,
                            isCancelled = { released || activeJob?.isActive != true },
                            onStreamOpened = { stream -> registerActiveStream(stream) }
                        ).also(importedRef::set)
                    }
                    if (released || !currentCoroutineContext().isActive) {
                        imported?.let { cleanupUnpublishedLut(it) }
                        return@launch
                    }
                    if (imported == null) {
                        feedback.show(R.string.editor_lut_import_failed)
                        return@launch
                    }
                    bindLut(imported.id)
                    importedRef.set(null)
                    feedback.show(R.string.editor_lut_imported)
                } catch (cancelled: CancellationException) {
                    Timber.i(cancelled, "LUT import cancelled")
                    importedRef.get()?.let(::cleanupUnpublishedLut)
                    throw cancelled
                } finally {
                    clearActiveStreams()
                }
            }
            importJob = launched
            launched.invokeOnCompletion {
                synchronized(stateLock) {
                    if (importJob === launched) {
                        importJob = null
                        importInProgress = false
                    }
                }
            }
            job = launched
        }
        job?.start()
    }

    private fun registerActiveStream(stream: InputStream) {
        val closeImmediately = synchronized(stateLock) {
            if (released) {
                true
            } else {
                activeStreams += stream
                false
            }
        }
        if (closeImmediately) {
            runCatching { stream.close() }
                .onFailure { error -> Timber.w(error, "Could not close a cancelled LUT stream") }
        }
    }

    private fun clearActiveStreams() {
        synchronized(stateLock) { activeStreams.clear() }
    }

    private fun cleanupUnpublishedLut(info: CubeLutInfo) {
        runCatching { lutStore.delete(info.id) }
            .onFailure { error -> Timber.w(error, "Could not delete a cancelled LUT cache") }
    }

    private fun bindLut(id: String) {
        if (released) return
        val graph = undoController.currentGraph
        val withLut = graph.copy(color = graph.color.copy(lut = LutRef(id, DEFAULT_LUT_STRENGTH)))
        undoController.onParameterDrag(withLut, EditParameterKey.COLOR_LUT)
        undoController.onParameterRelease()
        previewSession.preloadLut(undoController.currentGraph)
        onGraphChanged()
    }

    private companion object {
        private const val DEFAULT_LUT_STRENGTH = 100
        private const val CUBE_MIME_FILTER = "*/*"
    }
}
