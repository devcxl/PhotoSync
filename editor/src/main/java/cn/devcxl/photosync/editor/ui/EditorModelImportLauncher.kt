package cn.devcxl.photosync.editor.ui

import java.io.InputStream

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/**
 * Routes the next SAF document selection to whichever AI tool asked for it.
 *
 * The launcher is registered once per activity, while the pending importer changes between the
 * subject/erase `.onnx` model sheets and the sky JPEG picker; a cancelled picker, missing stream or
 * open failure invokes the pending cancellation callback. Stream ownership transfers to the
 * importer's asynchronous consumer; the launcher only closes it here when invocation itself fails
 * synchronously.
 */
internal class EditorModelImportLauncher(
    private val activity: ComponentActivity,
    private val openStream: (Uri) -> InputStream? = { activity.contentResolver.openInputStream(it) }
) {

    private data class PendingImport(
        val importer: (InputStream) -> Unit,
        val onCancelled: () -> Unit
    )

    private var pendingImport: PendingImport? = null

    private val launcher = activity.registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val pending = pendingImport
        pendingImport = null
        if (pending != null) {
            dispatchSelectedUri(uri, pending.importer, pending.onCancelled)
        }
    }

    /** Dispatches a picker result through the ownership-transferring stream helper. */
    internal fun dispatchSelectedUri(uri: Uri?, importer: ((InputStream) -> Unit)?) {
        dispatchSelectedUri(uri, importer, onCancelled = {})
    }

    /** Dispatches a picker result and reports cancellation/open failure through [onCancelled]. */
    internal fun dispatchSelectedUri(
        uri: Uri?,
        importer: ((InputStream) -> Unit)?,
        onCancelled: () -> Unit
    ) {
        if (uri == null || importer == null) {
            onCancelled()
            return
        }
        val owned = EditorImportStreams.dispatch(
            open = { openStream(uri) },
            importer = importer
        )
        if (owned == null) onCancelled()
    }

    /** Opens the document picker and hands the chosen stream to [importer]. */
    fun launch(importer: (InputStream) -> Unit, onCancelled: () -> Unit = {}) {
        pendingImport = PendingImport(importer, onCancelled)
        launcher.launch(arrayOf("application/octet-stream", "*/*"))
    }
}
