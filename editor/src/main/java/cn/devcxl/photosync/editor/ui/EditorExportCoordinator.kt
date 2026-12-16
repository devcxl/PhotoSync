package cn.devcxl.photosync.editor.ui

import java.io.File

import android.content.Context

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.contract.EditorHostRegistry
import cn.devcxl.photosync.editor.contract.GallerySink
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.export.BakeExporter
import cn.devcxl.photosync.editor.export.BakeOutputFormat
import cn.devcxl.photosync.editor.export.BakeOutputNaming
import cn.devcxl.photosync.editor.export.BakeRequest
import cn.devcxl.photosync.editor.export.BakeResult
import cn.devcxl.photosync.editor.settings.EditorSettings

/**
 * Runs the top-bar "导出" action: a full-resolution [BakeExporter] bake of the current graph,
 * published through the host [GallerySink].
 *
 * The coordinator owns the single-flight export guard, resets its exporting state on success,
 * failure, cancellation and exceptions, and routes every user-facing message through
 * [EditorFeedback] (the status slot) instead of Android toasts.
 *
 * @param context Editor context for settings, resources and the default exporter.
 * @param scope Lifetime scope; cancelled when the editor is destroyed.
 * @param filesDir Private files directory used by the default exporter.
 * @param onExportingChanged Toggles the non-blocking export lock/spinner/progress UI.
 * @param onFinished Called after the lock is released so history buttons can refresh.
 * @param feedback Inline feedback sink for start/finish/missing-sink messages.
 * @param bake Injectable bake engine; production uses [BakeExporter] on a default dispatcher.
 */
internal class EditorExportCoordinator(
    private val context: Context,
    private val scope: CoroutineScope,
    private val filesDir: File,
    private val onExportingChanged: (Boolean) -> Unit,
    private val onFinished: (Boolean) -> Unit,
    private val feedback: EditorFeedback = NoOpEditorFeedback,
    private val bake: suspend (GallerySink, BakeRequest) -> BakeResult = { sink, request ->
        BakeExporter(context, sink, filesDir).bake(request)
    }
) {

    /** True while a bake is in flight; used to reject duplicate export requests. */
    var isExporting: Boolean = false
        private set

    /**
     * Starts a bake for [graph].
     *
     * Duplicate calls while a bake is running are ignored. Missing gallery service and every
     * completion/failure/cancellation path release the export state; user-visible outcomes use
     * [feedback]. Scope cancellation (for example editor destruction) still resets the lock,
     * spinner and progress in `finally` but intentionally skips a completion/failure message.
     *
     * @param sourcePath Original JPEG/RAW file of the edited photo.
     * @param photoId Photo id, used for the fallback display name and to keep the photo registered
     *   as active while the bake runs.
     * @param isRaw True for a RAW source decoded through `:libraw`.
     * @param outputFormat Container to publish; defaults to [BakeOutputNaming.outputFormatFor], so
     *   transparent subject cut-outs land as `_edited.png` and opaque edits as `_edited.jpg`.
     */
    fun export(
        sourcePath: String,
        photoId: Long,
        isRaw: Boolean,
        graph: EditGraph,
        outputFormat: BakeOutputFormat = BakeOutputNaming.outputFormatFor(graph)
    ) {
        if (isExporting) return
        val sink = EditorHostRegistry.gallerySink
        if (sink == null) {
            feedback.show(R.string.editor_export_no_sink)
            return
        }
        if (!scope.isActive) {
            feedback.show(R.string.editor_export_failed)
            return
        }
        isExporting = true
        onExportingChanged(true)
        val request = BakeRequest(
            sourcePath = sourcePath,
            displayName = BakeOutputNaming.displayName(sourcePath, photoId, outputFormat),
            isRaw = isRaw,
            graph = graph,
            outputFormat = outputFormat,
            photoId = photoId,
            jpegQuality = EditorSettings(context).exportJpegQuality
        )
        scope.launch {
            var success = false
            var cancelled = false
            try {
                val result = bake(sink, request)
                success = result is BakeResult.Success
            } catch (cancelledError: CancellationException) {
                cancelled = true
                throw cancelledError
            } catch (error: Throwable) {
                Timber.e(error, "Export failed unexpectedly")
                success = false
            } finally {
                isExporting = false
                onExportingChanged(false)
                onFinished(success)
                if (!cancelled) {
                    feedback.show(
                        if (success) R.string.editor_export_done else R.string.editor_export_failed
                    )
                }
            }
        }
    }
}
