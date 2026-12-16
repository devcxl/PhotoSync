package cn.devcxl.photosync.editor.ui

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.domain.EditParameterKey
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.LutRef
import cn.devcxl.photosync.editor.lut.CubeLutStore
import cn.devcxl.photosync.editor.render.EditorPreviewSession

/**
 * Drives the SAF `.cube` import flow: launches the system document picker, pre-bakes the document on
 * an IO dispatcher, binds the new LUT to the edit graph and reports progress through toasts.
 */
internal class EditorLutImportCoordinator(
    private val activity: ComponentActivity,
    private val lutStore: CubeLutStore,
    private val undoController: EditorUndoController,
    private val previewSession: EditorPreviewSession,
    private val feedback: EditorFeedback = NoOpEditorFeedback,
    private val onGraphChanged: () -> Unit
) {

    private var importJob: Job? = null
    private var released: Boolean = false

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

    /** Cancels an in-flight import when the editor is destroyed. Idempotent. */
    fun release() {
        if (released) return
        released = true
        val job = importJob
        importJob = null
        if (job?.isActive == true) {
            Timber.i("LUT import cancelled because the editor was destroyed")
            job.cancel()
        }
    }

    private fun import(uri: Uri) {
        if (released) return
        importJob = activity.lifecycleScope.launch {
            feedback.show(R.string.editor_lut_importing)
            val imported = withContext(Dispatchers.IO) {
                EditorLutImporter.import(activity.contentResolver, lutStore, uri)
            }
            currentCoroutineContext().ensureActive()
            if (released) return@launch
            if (imported == null) {
                feedback.show(R.string.editor_lut_import_failed)
                return@launch
            }
            bindLut(imported.id)
            feedback.show(R.string.editor_lut_imported)
        }
    }

    private fun bindLut(id: String) {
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
