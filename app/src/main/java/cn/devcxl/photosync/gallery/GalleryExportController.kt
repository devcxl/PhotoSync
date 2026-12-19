package cn.devcxl.photosync.gallery

import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.util.LruCache
import android.view.View
import android.widget.PopupMenu

import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.App
import cn.devcxl.photosync.R
import cn.devcxl.photosync.data.PhotoDao
import cn.devcxl.photosync.data.entity.PhotoEntity
import cn.devcxl.photosync.databinding.ActivityMainBinding
import cn.devcxl.photosync.editor.contract.EditorHostRegistry
import cn.devcxl.photosync.editor.contract.GallerySink
import cn.devcxl.photosync.editor.contract.PhotoEditRecord
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditGraphJsonCodec
import cn.devcxl.photosync.editor.export.BakeExporter
import cn.devcxl.photosync.editor.export.BakeOutputNaming
import cn.devcxl.photosync.editor.export.BakeRequest
import cn.devcxl.photosync.editor.export.BakeResult
import cn.devcxl.photosync.editor.export.ExifCopier
import cn.devcxl.photosync.editor.settings.EditorSettings
import cn.devcxl.photosync.editor.vision.AiModelCatalog
import cn.devcxl.photosync.editor.vision.AiModelDownloadManager
import cn.devcxl.photosync.editor.vision.RawDenoiseResult
import cn.devcxl.photosync.editor.vision.RawDenoiseSpec
import cn.devcxl.photosync.editor.vision.RawDenoiser
import cn.devcxl.photosync.export.CameraDefaultJpegEncoder
import cn.devcxl.photosync.export.DenoiseRawExportPipeline
import cn.devcxl.photosync.export.MediaStoreGallerySink
import cn.devcxl.photosync.export.RawExportDenoiseSettings
import cn.devcxl.photosync.export.RawExportOutcome
import cn.devcxl.photosync.export.RawExportRequest
import cn.devcxl.photosync.utils.ExtensionUtils
import cn.devcxl.photosync.wrapper.LinearRawBuffer
import cn.devcxl.photosync.wrapper.RawWrapper

/**
 * Executes the gallery's edited-bake and original/RAW export flows for [Activity].
 *
 * Owned by `MainActivity`; the activity delegates the export button, the long-press export menu
 * and the legacy storage-permission result to this controller while keeping its own UI and
 * lifecycle handling.
 */
internal class GalleryExportController(
    private val activity: Activity,
    private val binding: ActivityMainBinding,
    private val scope: CoroutineScope,
    private val dao: PhotoDao,
    private val mainHandler: Handler,
    private val photoCount: () -> Int,
    private val photoAt: (Int) -> PhotoEntity?,
    private val editedPhotoMap: () -> Map<Long, PhotoEditRecord>,
    private val fullBitmapCache: () -> LruCache<String, Bitmap>,
    private val showFeedback: (String) -> Unit,
) {

    private val gallerySink: GallerySink by lazy {
        MediaStoreGallerySink(activity.contentResolver)
    }

    /** Typed editor/AI settings, read for the export quality of the gallery's RAW save path. */
    private val editorSettings by lazy { EditorSettings(activity) }

    /** Verified model files; the installed check is a file-size test, never a model load. */
    private val rawDenoiseModels by lazy {
        AiModelDownloadManager(File(activity.filesDir, AiModelCatalog.MODELS_DIR_NAME))
    }

    /** Process-wide denoiser, sharing the single ORT session with the editor. */
    private val rawDenoiser by lazy {
        RawDenoiser(
            sessionManager = (activity.application as App).ortSessionManager,
            models = rawDenoiseModels
        )
    }

    /** Direct RAW export pipeline: linear decode, optional AI denoise, streaming JPEG + EXIF. */
    private val rawDenoisePipeline by lazy {
        DenoiseRawExportPipeline(
            gallery = gallerySink,
            decodeLinear = { path ->
                try {
                    RawWrapper.decodeToLinearRgba16F(path, 0)
                } catch (error: LinkageError) {
                    Timber.w(error, "Native RAW decode unavailable; falling back to legacy export")
                    null
                }
            },
            denoise = ::denoiseRawBuffer,
            encoder = CameraDefaultJpegEncoder(),
            exifMetadata = { path ->
                try {
                    RawWrapper.extractExifMetadata(path)
                } catch (error: LinkageError) {
                    Timber.w(error, "Native RAW EXIF extraction unavailable")
                    null
                }
            },
            ioDispatcher = rawExportDispatcher
        )
    }

    /** The in-flight original-export job, cancelled by the progress overlay's cancel action. */
    private var exportJob: Job? = null

    private var pendingExportIndex: Int? = null
    private var pendingExportBake: Boolean = false

    @OptIn(ExperimentalCoroutinesApi::class)
    private val rawExportDispatcher = Dispatchers.IO.limitedParallelism(1)

    companion object {
        private const val REQ_WRITE_STORAGE = 2001
        private const val JPEG_MIME = GallerySink.JPEG_MIME
        private const val MENU_EXPORT_BAKED = 1
        private const val MENU_EXPORT_ORIGINAL = 2
        private const val EXPORT_OVERLAY_FADE_MS = 180L
        private val exportDateFormat = ThreadLocal.withInitial {
            SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
        }
    }

    fun exportCurrent() {
        if (photoCount() == 0) {
            showFeedback(activity.getString(R.string.toast_no_exportable_photos))
            return
        }
        val index = binding.viewPager.currentItem.coerceIn(0, photoCount() - 1)
        val hasRealEdit = editedGraphFor(index)?.let { !it.isIdentity() } == true
        requestExport(index, bakeEdited = hasRealEdit)
    }

    fun showExportMenu() {
        if (photoCount() == 0) {
            showFeedback(activity.getString(R.string.toast_no_exportable_photos))
            return
        }
        val index = binding.viewPager.currentItem.coerceIn(0, photoCount() - 1)
        val hasRealEdit = editedGraphFor(index)?.let { !it.isIdentity() } == true
        val menu = PopupMenu(activity, binding.exportButton)
        menu.menu.add(0, MENU_EXPORT_BAKED, 0, R.string.export_menu_edited).isEnabled = hasRealEdit
        menu.menu.add(0, MENU_EXPORT_ORIGINAL, 1, R.string.export_menu_original)
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_EXPORT_BAKED -> requestExport(index, bakeEdited = true)
                MENU_EXPORT_ORIGINAL -> requestExport(index, bakeEdited = false)
            }
            true
        }
        menu.show()
    }

    /** Cancels the in-flight original export; the overlay is dismissed by the job's own finally. */
    fun cancelActiveExport() {
        val job = exportJob ?: return
        if (!job.isActive) return
        binding.exportProgressCancel.isEnabled = false
        job.cancel()
    }

    /**
     * Resumes the export that was waiting for the legacy storage permission.
     *
     * Called by the activity after its `super.onRequestPermissionsResult` so the callback order is
     * unchanged.
     */
    fun onRequestPermissionsResult(requestCode: Int, grantResults: IntArray) {
        if (requestCode == REQ_WRITE_STORAGE) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            val idx = pendingExportIndex
            val bakeEdited = pendingExportBake
            pendingExportIndex = null
            pendingExportBake = false
            if (granted && idx != null) {
                exportIndex(idx, bakeEdited)
            } else if (!granted) {
                showFeedback(activity.getString(R.string.toast_storage_permission_denied))
            }
        }
    }

    private fun requestExport(index: Int, bakeEdited: Boolean) {
        if (Build.VERSION.SDK_INT <= 28) {
            val granted = ContextCompat.checkSelfPermission(
                activity,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                pendingExportIndex = index
                pendingExportBake = bakeEdited
                ActivityCompat.requestPermissions(
                    activity,
                    arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                    REQ_WRITE_STORAGE
                )
                return
            }
        }
        exportIndex(index, bakeEdited)
    }

    private fun editedGraphFor(index: Int): EditGraph? {
        val entity = photoAt(index) ?: return null
        val record = editedPhotoMap()[entity.id] ?: return null
        return EditGraphJsonCodec.decode(record.graphJson)
    }

    private fun setExportProgressState(
        active: Boolean,
        showOverlay: Boolean = false,
        titleRes: Int = R.string.export_progress_baking_title,
        subtitle: String = "",
        cancellable: Boolean = false
    ) {
        binding.exportButton.isEnabled = !active
        binding.exportButton.setImageDrawable(
            if (active) null else ContextCompat.getDrawable(activity, R.drawable.ic_export_24)
        )
        binding.exportButtonSpinner.visibility = if (active) View.VISIBLE else View.GONE
        val overlay = binding.exportProgressOverlay
        overlay.animate().cancel()
        if (active && showOverlay) {
            binding.exportProgressTitle.setText(titleRes)
            binding.exportProgressSubtitle.text = subtitle
            binding.exportProgressBar.isIndeterminate = true
            binding.exportProgressBar.progress = 0
            binding.exportProgressCancel.visibility = if (cancellable) View.VISIBLE else View.GONE
            binding.exportProgressCancel.isEnabled = true
            overlay.alpha = 0f
            overlay.visibility = View.VISIBLE
            overlay.animate().alpha(1f).setDuration(EXPORT_OVERLAY_FADE_MS).withEndAction(null).start()
        } else if (overlay.visibility == View.VISIBLE) {
            binding.exportProgressCancel.visibility = View.GONE
            overlay.animate()
                .alpha(0f)
                .setDuration(EXPORT_OVERLAY_FADE_MS)
                .withEndAction { overlay.visibility = View.GONE }
                .start()
        }
    }

    /**
     * Paints the RAW denoise phase percentage into the existing export overlay.
     *
     * Called from the pipeline dispatcher, so the repaint is marshalled to the main thread.
     */
    private fun updateRawExportProgress(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        mainHandler.post {
            if (binding.exportProgressOverlay.visibility != View.VISIBLE) return@post
            binding.exportProgressBar.isIndeterminate = false
            binding.exportProgressBar.progress = clamped
            binding.exportProgressSubtitle.text =
                activity.getString(R.string.export_progress_denoise_detail, clamped)
        }
    }

    /** Switches the overlay back to the indeterminate legacy decode after a fallback. */
    private fun resetExportProgressToLegacy(displayName: String) {
        mainHandler.post {
            if (binding.exportProgressOverlay.visibility != View.VISIBLE) return@post
            binding.exportProgressBar.isIndeterminate = true
            binding.exportProgressBar.progress = 0
            binding.exportProgressSubtitle.text = displayName
        }
    }

    private fun bakeEditedPhoto(entity: PhotoEntity, graph: EditGraph) {
        val displayEntityName = entity.name ?: activity.getString(R.string.photo_default_name)
        setExportProgressState(
            active = true,
            showOverlay = true,
            titleRes = R.string.export_progress_baking_title,
            subtitle = activity.getString(R.string.export_progress_baking_detail_named, displayEntityName)
        )
        scope.launch {
            try {
                val sink = EditorHostRegistry.gallerySink ?: gallerySink
                val outputFormat = BakeOutputNaming.outputFormatFor(graph)
                val result = BakeExporter(activity, sink, activity.filesDir).bake(
                    BakeRequest(
                        sourcePath = entity.path,
                        displayName = BakeOutputNaming.displayName(entity.path, entity.id, outputFormat),
                        isRaw = isRawPath(entity.path),
                        graph = graph,
                        outputFormat = outputFormat,
                        photoId = entity.id,
                        jpegQuality = editorSettings.exportJpegQuality
                    )
                )
                when (result) {
                    is BakeResult.Success -> {
                        result.uri?.let { uri ->
                            try {
                                dao.updateUriString(entity.id, uri.toString())
                            } catch (e: Exception) {
                                Timber.w(e, "Failed to persist baked uriString for photo id=%d", entity.id)
                            }
                        }
                        showFeedback(activity.getString(R.string.toast_baked_saved, result.displayName))
                    }
                    is BakeResult.Failure -> {
                        Timber.w(result.cause, "Bake export failed: %s", result.reason)
                        showFeedback(activity.getString(R.string.toast_bake_failed))
                    }
                }
            } finally {
                setExportProgressState(active = false)
            }
        }
    }

    private fun exportIndex(index: Int, bakeEdited: Boolean = false) {
        val entity = photoAt(index) ?: return
        if (bakeEdited) {
            bakeEditedPhoto(entity, editedGraphFor(index) ?: EditGraph())
            return
        }
        val displayEntityName = entity.name ?: activity.getString(R.string.photo_default_name)
        val isRaw = isRawPath(entity.path)
        setExportProgressState(
            active = true,
            showOverlay = isRaw,
            titleRes = R.string.export_progress_original_title,
            subtitle = displayEntityName,
            cancellable = isRaw
        )
        exportJob = scope.launch(Dispatchers.IO) {
            try {
                exportOriginalInBackground(entity)
            } catch (cancel: CancellationException) {
                Timber.i("Original export was cancelled by the user")
                throw cancel
            } finally {
                withContext(NonCancellable + Dispatchers.Main) {
                    setExportProgressState(active = false)
                }
            }
        }
    }

    private suspend fun exportOriginalInBackground(entity: PhotoEntity) {
        val path = entity.path
        if (path.isEmpty()) {
            withContext(Dispatchers.Main) {
                showFeedback(activity.getString(R.string.toast_export_failed_invalid_path))
            }
            return
        }
        val ext = ExtensionUtils.fileExtension(path)
        val displayName = makeOutputName(entity.name, "_export")
        val saved = exportOriginalUri(path, ext, displayName)
        currentCoroutineContext().ensureActive()
        if (saved != null) {
            try {
                dao.updateUriString(entity.id, saved.toString())
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                Timber.w(e, "Failed to persist exported uriString for photo id=%d", entity.id)
            }
        }
        withContext(Dispatchers.Main) {
            val msg = if (saved != null) {
                activity.getString(R.string.toast_saved_to_gallery, displayName)
            } else {
                activity.getString(R.string.toast_save_failed)
            }
            showFeedback(msg)
        }
    }

    private suspend fun exportOriginalUri(path: String, ext: String, displayName: String): Uri? = try {
        when {
            ExtensionUtils.isJpegExtension(ext) -> saveFileToGalleryByCopying(File(path), displayName)
            ExtensionUtils.isRawExtension(ext) -> exportOriginalRawUri(path, displayName)
            else -> null
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (e: Exception) {
        Timber.e(e, "exportOriginalUri: save failed")
        null
    }

    /**
     * Exports one RAW photo through AI denoise when the gate allows it, then falls back to the
     * legacy eight-bit path without blocking the export (spec §7.2–§7.4).
     */
    private suspend fun exportOriginalRawUri(path: String, displayName: String): Uri? {
        val request = RawExportRequest(
            path = path,
            displayName = displayName,
            settings = RawExportDenoiseSettings(
                mode = editorSettings.aiRawDenoiseExportMode,
                isoThreshold = editorSettings.aiRawDenoiseIsoThreshold,
                strength = editorSettings.aiRawDenoiseStrength,
                jpegQuality = editorSettings.exportJpegQuality
            ),
            modelInstalled = rawDenoiseModels.isInstalled(AiModelCatalog.RAW_DENOISE_TREENET_LIGHT),
            deviceTier = editorSettings.resolveMemoryTier(activity)
        )
        return when (val outcome = rawDenoisePipeline.export(request, ::updateRawExportProgress)) {
            is RawExportOutcome.Saved -> outcome.uri
            is RawExportOutcome.Legacy -> {
                if (outcome.showModelHint) {
                    showFeedback(activity.getString(R.string.export_progress_denoise_model_hint))
                }
                resetExportProgressToLegacy(displayName)
                exportLegacyRawUri(path, displayName)
            }
        }
    }

    /** The pre-AI RAW export: decode one 8-bit bitmap and save it with shooting EXIF. */
    private suspend fun exportLegacyRawUri(path: String, displayName: String): Uri? {
        val cachedBmp = fullBitmapCache().get(path)
        val bmp = cachedBmp ?: withContext(rawExportDispatcher) {
            try {
                RawWrapper.decodeToBitmap(path)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: LinkageError) {
                Timber.w(error, "Native RAW decode unavailable, falling back to null")
                null
            } catch (e: Exception) {
                Timber.w(e, "RAW decode failed, falling back to null")
                null
            }
        }
        return try {
            currentCoroutineContext().ensureActive()
            bmp?.let { saveBitmapToGallery(it, displayName, rawSourcePath = path) }
        } finally {
            if (cachedBmp == null) bmp?.recycle()
        }
    }

    /**
     * Runs the process-wide denoiser on `Dispatchers.Default` and persists the measured per-tile
     * time of the successful run, which is the only source of the ETA shown by the AI pages.
     */
    private suspend fun denoiseRawBuffer(
        source: LinearRawBuffer,
        strength: Int,
        spec: RawDenoiseSpec,
        onProgress: (completedTiles: Int, tileCount: Int) -> Unit
    ): RawDenoiseResult {
        val result = withContext(Dispatchers.Default) {
            rawDenoiser.run(
                source = source,
                strength = strength,
                denoiseSpec = spec,
                onProgress = onProgress
            )
        }
        if (result is RawDenoiseResult.Success && result.tiles > 0 && result.elapsedMs > 0L) {
            val tier = editorSettings.resolveMemoryTier(activity)
            editorSettings.setMeasuredRawDenoiseTileMs(
                tier,
                spec.tier.name,
                result.elapsedMs / result.tiles
            )
        }
        return result
    }

    private fun isRawPath(path: String): Boolean {
        return ExtensionUtils.isRawExtension(ExtensionUtils.fileExtension(path))
    }

    private fun makeOutputName(name: String?, suffix: String): String {
        return if (!name.isNullOrBlank()) {
            name.substringBeforeLast('.') + "$suffix.jpg"
        } else {
            val timestamp = exportDateFormat.get()?.format(Date()) ?: System.currentTimeMillis()
            val tail = if (suffix == "_edited") "_edited" else ""
            "IMG_$timestamp$tail.jpg"
        }
    }

    private fun saveBitmapToGallery(
        bitmap: Bitmap,
        displayName: String,
        rawSourcePath: String? = null
    ): Uri? {
        val rawMetadata = rawSourcePath?.let { src ->
            try {
                RawWrapper.extractExifMetadata(src)
            } catch (error: LinkageError) {
                Timber.w(error, "Native RAW EXIF extraction unavailable")
                null
            } catch (e: Exception) {
                Timber.w(e, "Failed to extract RAW EXIF metadata")
                null
            }
        }
        val outWidth = bitmap.width
        val outHeight = bitmap.height
        return gallerySink.save(
            displayName = displayName,
            mime = JPEG_MIME,
            write = { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, editorSettings.exportJpegQuality, out)) {
                    throw IOException("JPEG compress failed")
                }
            },
            writeExif = if (rawMetadata != null) {
                { exifWriter ->
                    ExifCopier.applyFromRawMetadata(
                        metadata = rawMetadata,
                        target = exifWriter,
                        outputWidth = outWidth,
                        outputHeight = outHeight
                    )
                }
            } else {
                null
            }
        )
    }

    // 直接复制文件至相册（用于JPEG等已经是目标格式的文件）
    private fun saveFileToGalleryByCopying(
        srcFile: File,
        displayName: String,
        mime: String = JPEG_MIME
    ): Uri? {
        return gallerySink.save(
            displayName = displayName,
            mime = mime,
            write = { out ->
                srcFile.inputStream().use { input -> input.copyTo(out) }
            }
        )
    }
}
