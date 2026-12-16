package cn.devcxl.photosync.editor.ui

import java.io.InputStream

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/**
 * Routes the next SAF document selection to whichever AI tool asked for it.
 *
 * The launcher is registered once per activity, while the pending importer changes between the
 * subject/erase `.onnx` model sheets and the sky JPEG picker; a cancelled picker simply drops the
 * pending importer. Stream ownership transfers to the importer's asynchronous consumer; the
 * launcher only closes it here when invocation itself fails synchronously.
 */
internal class EditorModelImportLauncher(
    private val activity: ComponentActivity,
    private val openStream: (Uri) -> InputStream? = { activity.contentResolver.openInputStream(it) }
) {

    private var pendingImport: ((InputStream) -> Unit)? = null

    private val launcher = activity.registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val importer = pendingImport
        pendingImport = null
        dispatchSelectedUri(uri, importer)
    }

    /** Dispatches a picker result through the ownership-transferring stream helper. */
    internal fun dispatchSelectedUri(uri: Uri?, importer: ((InputStream) -> Unit)?) {
        if (uri == null || importer == null) return
        EditorImportStreams.dispatch(
            open = { openStream(uri) },
            importer = importer
        )
    }

    /** Opens the document picker and hands the chosen stream to [importer]. */
    fun launch(importer: (InputStream) -> Unit) {
        pendingImport = importer
        launcher.launch(arrayOf("application/octet-stream", "*/*"))
    }
}
