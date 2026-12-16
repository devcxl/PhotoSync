package cn.devcxl.photosync.editor.ui

import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

import android.content.ContentResolver
import android.net.Uri

import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Routes the next SAF document selection to whichever AI tool asked for it.
 *
 * The launcher is registered once per activity, while the pending importer changes between the
 * subject/erase `.onnx` model sheets and the sky JPEG picker; a cancelled picker simply drops the
 * pending importer.
 */
internal class EditorModelImportLauncher(activity: ComponentActivity) {

    private var pendingImport: ((InputStream) -> Unit)? = null

    private val launcher = activity.registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val importer = pendingImport
        pendingImport = null
        if (uri == null || importer == null) return@registerForActivityResult
        deliverSelectedModelDocument(activity.contentResolver, uri, importer)
    }

    /** Opens the document picker and hands the chosen stream to [importer]. */
    fun launch(importer: (InputStream) -> Unit) {
        pendingImport = importer
        launcher.launch(arrayOf("application/octet-stream", "*/*"))
    }
}

/**
 * Opens [uri] through the real [ContentResolver] and transfers stream ownership to [importer].
 *
 * The importer consumes the stream asynchronously and is responsible for closing it, so the
 * launcher must not close the stream when the importer callback returns. If handing the stream to
 * the importer throws synchronously, it is closed here instead of leaking.
 */
internal fun deliverSelectedModelDocument(
    contentResolver: ContentResolver,
    uri: Uri?,
    importer: ((InputStream) -> Unit)?
) {
    if (uri == null || importer == null) return
    val stream = try {
        contentResolver.openInputStream(uri)
    } catch (error: Exception) {
        Timber.e(error, "The selected AI asset could not be opened")
        return
    } ?: return
    try {
        importer(stream)
    } catch (error: Throwable) {
        runCatching { stream.close() }
            .onFailure { closeError -> Timber.w(closeError, "Could not close the rejected AI asset stream") }
        Timber.e(error, "The selected AI asset could not be handed to its importer")
    }
}

/**
 * Launches an asynchronous import that owns [input] until [block] finishes.
 *
 * The stream is closed exactly once when the coroutine completes or is cancelled; if the scope is
 * already cancelled and the coroutine body never starts, the completion callback closes it instead
 * of leaking the descriptor.
 */
internal fun CoroutineScope.launchOwnedImport(
    input: InputStream,
    block: suspend CoroutineScope.(InputStream) -> Unit
): Job {
    val claimed = AtomicBoolean(false)
    val job = launch {
        if (claimed.compareAndSet(false, true)) {
            try {
                block(input)
            } finally {
                runCatching { input.close() }
                    .onFailure { error -> Timber.w(error, "Could not close an imported AI asset stream") }
            }
        }
    }
    job.invokeOnCompletion {
        if (claimed.compareAndSet(false, true)) {
            runCatching { input.close() }
                .onFailure { error ->
                    Timber.w(error, "Could not close an unused imported AI asset stream")
                }
        }
    }
    return job
}
