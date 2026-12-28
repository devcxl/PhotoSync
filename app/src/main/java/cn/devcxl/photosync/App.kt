package cn.devcxl.photosync

import java.io.File

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.IntentFilter
import android.hardware.usb.UsbManager

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import timber.log.Timber

import cn.devcxl.photosync.activity.MainLooperTransferStatusScheduler
import cn.devcxl.photosync.activity.PortraitEngineWarmup
import cn.devcxl.photosync.activity.TransferStatusController
import cn.devcxl.photosync.activity.TransferStatusUiState
import cn.devcxl.photosync.data.AppDatabase
import cn.devcxl.photosync.data.RoomEditStore
import cn.devcxl.photosync.data.RoomTetheredPhotoCommitter
import cn.devcxl.photosync.data.TetheredIngestResult
import cn.devcxl.photosync.data.TetheredPhotoIngestor
import cn.devcxl.photosync.data.settings.AppSettings
import cn.devcxl.photosync.gallery.clearPhotoEditCacheDir
import cn.devcxl.photosync.editor.R as EditorR
import cn.devcxl.photosync.editor.cloud.CloudConsentStore
import cn.devcxl.photosync.editor.cloud.CloudEditService
import cn.devcxl.photosync.editor.cloud.CloudProviderConfigStore
import cn.devcxl.photosync.editor.cloud.ConfigStoreCloudProviderSource
import cn.devcxl.photosync.editor.cloud.PromptTemplateStore
import cn.devcxl.photosync.editor.contract.EditorHostRegistry
import cn.devcxl.photosync.editor.domain.ActivePhotoEditRegistry
import cn.devcxl.photosync.editor.storage.AiAssetStore
import cn.devcxl.photosync.editor.domain.BuiltinPresets
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditGraphJsonCodec
import cn.devcxl.photosync.editor.render.BackgroundPreviewRenderer
import cn.devcxl.photosync.editor.render.ClassicTetheredSkyPresetPreparer
import cn.devcxl.photosync.editor.render.ModnetTetheredSubjectPresetPreparer
import cn.devcxl.photosync.editor.render.RecentEditorSourceCache
import cn.devcxl.photosync.editor.render.TetheredSkyPresetPreparer
import cn.devcxl.photosync.editor.render.TetheredSubjectPresetPreparer
import cn.devcxl.photosync.editor.settings.EditorSettings
import cn.devcxl.photosync.editor.vision.OrtSessionHost
import cn.devcxl.photosync.editor.vision.OrtSessionManager
import cn.devcxl.photosync.editor.settings.OrtSessionRuntimeConfig
import cn.devcxl.photosync.editor.vision.SkyMask
import cn.devcxl.photosync.editor.vision.SubjectMask
import cn.devcxl.photosync.export.MediaStoreGallerySink
import cn.devcxl.photosync.ptp.diagnostics.RollingPtpDiagnosticStore
import cn.devcxl.photosync.ptp.diagnostics.SharedPrefsDiagnosticSaltStore
import cn.devcxl.photosync.ptp.manager.ACTION_USB_PERMISSION
import cn.devcxl.photosync.ptp.manager.UsbCameraGateway
import cn.devcxl.photosync.ptp.manager.UsbPtpConnectionController
import cn.devcxl.photosync.settings.PromptTemplateReferenceLookup
import cn.devcxl.photosync.settings.PromptTemplateReferences
import cn.devcxl.photosync.receiver.UsbPermissionReceiver
import cn.devcxl.photosync.receiver.UsbReceiver
import cn.devcxl.photosync.tethered.TetheredCloudAutoEditor
import cn.devcxl.photosync.utils.ExtensionUtils
import cn.devcxl.photosync.wrapper.RawWrapper

/**
 * Application entry point for the PhotoSync app.
 *
 * Responsibilities:
 * - Initialize global SDKs (native Raw wrapper) and logging.
 * - Register USB broadcast receivers for device attach/detach and permission results.
 * - Wire the `:editor` host contracts and the tethered darkroom ingest pipeline.
 *
 * This class is intentionally lightweight; platform- or DI-based initialization can be
 * introduced later if needed.
 */
@Suppress("DEPRECATION")
class App : Application() {

    private val usbReceiver: UsbReceiver = UsbReceiver()
    private val usbPermissionReceiver: UsbPermissionReceiver = UsbPermissionReceiver()
    private val usbEventFilter = IntentFilter().apply {
        addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
    }
    private val usbPermissionFilter = IntentFilter().apply {
        addAction(ACTION_USB_PERMISSION)
    }

    /** Long-lived scope for work that must survive an activity recreate. */
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Photo ids committed by the tethered ingestor, replayed to `:editor` and `MainActivity`.
     *
     * `DROP_OLDEST` with a small buffer keeps a burst of syncs from suspending the USB reader when
     * nobody is collecting (app in background).
     */
    private val tetheredPhotoEvents = MutableSharedFlow<Long>(
        extraBufferCapacity = TETHERED_EVENT_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /** The `LiveTetherPreset` ingest path, or `null` when the database is unavailable. */
    @Volatile
    private var tetheredIngestor: TetheredPhotoIngestor? = null

    /** Completes once the cold-start staging cleanup and orphan asset sweep have finished. */
    private val startupAssetCleanup = CompletableDeferred<Unit>()

    private val transferStatusController = TransferStatusController(
        scheduler = MainLooperTransferStatusScheduler(),
    )

    /** Main-thread transfer card state shared by the process and the gallery activity. */
    internal val transferStatus: StateFlow<TransferStatusUiState> = transferStatusController.state

    /** Process-wide always-on rolling USB/PTP diagnostic log store (`2 × 256 KB` cap). */
    val ptpDiagnosticStore: RollingPtpDiagnosticStore by lazy {
        RollingPtpDiagnosticStore(
            directory = File(cacheDir, RollingPtpDiagnosticStore.DIR_NAME),
            saltStore = SharedPrefsDiagnosticSaltStore(this)
        )
    }

    /**
     * Test-only replacement for the USB camera gateway.
     *
     * Instrumentation tests install a scripted [UsbCameraGateway] here before anything touches
     * [usbPtpConnectionController]; release builds never set it. Keeping the seam here lets the
     * full `MainActivity` connection → sync → ingest flow run without physical USB hardware.
     */
    @Volatile
    private var testCameraGatewayFactory: (() -> UsbCameraGateway)? = null

    @Volatile
    private var usbControllerInitialized = false

    /** Installs [factory] before the first [usbPtpConnectionController] access. */
    internal fun installTestCameraGatewayFactory(factory: (() -> UsbCameraGateway)?) {
        check(!usbControllerInitialized) {
            "usbPtpConnectionController is already initialized"
        }
        testCameraGatewayFactory = factory
    }

    val usbPtpConnectionController: UsbPtpConnectionController by lazy {
        usbControllerInitialized = true
        val controller = testCameraGatewayFactory?.let { factory ->
            UsbPtpConnectionController(factory(), Dispatchers.IO, ptpDiagnosticStore)
        } ?: UsbPtpConnectionController(this, diagnosticSink = ptpDiagnosticStore)
        configureTetheredSync(controller)
        controller
    }

    /** Typed tether/gallery settings, shared by the ingest pipeline and the gallery. */
    private val appSettings by lazy { AppSettings(this) }

    /** Typed editor/AI settings; the single resolver for every AI runtime policy. */
    private val editorSettings by lazy { EditorSettings(this) }

    /**
     * Process-wide ORT session owner shared with `:editor`.
     *
     * Construction is deliberately cheap: no model is loaded and no scheduler thread is started
     * until the first AI tool calls `withSession`. `App.onCreate` injects the instance into
     * [OrtSessionHost] so every editor tool reuses one manager instead of creating its own.
     *
     * The policy closure re-reads [EditorSettings] before every inference, so a tier override,
     * thread-count or idle-release change applies to the next AI action without a restart.
     */
    val ortSessionManager: OrtSessionManager by lazy {
        OrtSessionManager(
            tier = editorSettings.resolveMemoryTier(this),
            runtimePolicy = {
                OrtSessionRuntimeConfig(
                    tier = editorSettings.resolveMemoryTier(this),
                    intraOpThreads = editorSettings.intraOpThreads,
                    idleTimeoutMs = editorSettings.idleRelease.timeoutMs
                )
            }
        )
    }

    /**
     * Computes a new photo's own subject mask for a `LiveTetherPreset` that carries `SubjectOps`.
     *
     * Shares the process-wide ORT manager, so a tethered ingest can never open a second native
     * session next to an open editor. Construction is cheap; the first `prepare` touches ORT.
     */
    val tetheredSubjectPreparer: TetheredSubjectPresetPreparer by lazy {
        ModnetTetheredSubjectPresetPreparer(
            context = this,
            filesDir = filesDir,
            sessions = ortSessionManager
        )
    }

    /**
     * Computes a new photo's own sky mask for a `LiveTetherPreset` that carries `SkyOps`.
     *
     * The classic segmenter is the zero-model P3 implementation: no download and no ORT session, so
     * it can run inside the serialized ingest queue even on a `<= 4 GiB` device.
     */
    val tetheredSkyPreparer: TetheredSkyPresetPreparer by lazy {
        ClassicTetheredSkyPresetPreparer()
    }

    /** Photo ids that arrived from the camera while the app was already running. */
    val syncedPhotoEvents: SharedFlow<Long> = tetheredPhotoEvents.asSharedFlow()

    /**
     * Warms the process-wide MediaPipe portrait engine once after the main screen's first frame.
     *
     * The single instance keeps the attempt process-wide; the background scope outlives Activity
     * recreation, and `BackgroundPreviewRenderer` still initializes lazily if this attempt fails.
     */
    internal val portraitEngineWarmup: PortraitEngineWarmup by lazy {
        PortraitEngineWarmup(
            scope = applicationScope,
            warmEngine = { BackgroundPreviewRenderer.warmPortraitEngine(this, filesDir) }
        )
    }

    companion object {
        private var instance: App? = null
        private const val TETHERED_EVENT_BUFFER = 16

        /** Preferences file the editor's `LiveTetherPreset` lives in. */
        const val EDITOR_PREFS_NAME = "photosync_editor_prefs"

        fun get(): App = checkNotNull(instance) { "App.get() was called before Application.onCreate" }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        Timber.plant(Timber.DebugTree())

        val db = AppDatabase.getInstance(this)
        val editStore = RoomEditStore(
            photoEditDao = db.photoEditDao(),
            userPresetDao = db.userPresetDao(),
            liveTetherPrefs = getSharedPreferences(EDITOR_PREFS_NAME, MODE_PRIVATE),
            onClearPhotoEditCache = { photoId -> clearPhotoEditCacheDir(cacheDir, photoId) },
            builtinNameResolver = ::resolveBuiltinPresetName,
            onClearPhotoExternalAssets = { photoId ->
                AiAssetStore(filesDir).deletePhotoAssets(photoId)
            },
            livePresetEnabled = { appSettings.livePresetEnabled }
        )
        EditorHostRegistry.editStore = editStore
        PromptTemplateReferences.lookup = PromptTemplateReferenceLookup { templateId ->
            editStore.presetsReferencingCloudTemplate(templateId)
        }
        EditorHostRegistry.gallerySink = MediaStoreGallerySink(contentResolver)
        EditorHostRegistry.tetheredPhotoEvents = syncedPhotoEvents
        // Inject the singleton before any editor tool is constructed. Touching the lazy value only
        // builds the lightweight wrapper; the manager loads no model until its first withSession.
        OrtSessionHost.sessionManager = ortSessionManager
        applicationScope.launch {
            try {
                File(cacheDir, TetheredPhotoIngestor.STAGING_DIR_NAME).deleteRecursively()
                seedPresets(editStore)
                collectOrphanAiAssets(db)
            } finally {
                startupAssetCleanup.complete(Unit)
            }
        }
        val cloudAutoEditor = createTetheredCloudAutoEditor(editStore, db)
        tetheredIngestor = createIngestor(editStore, cloudAutoEditor)

        try {
            val ver = RawWrapper.version()
            Timber.i("Loaded LibRaw version: %s", ver)
        } catch (error: LinkageError) {
            // Missing ABI libraries (for example the x86_64 emulator test build) throw
            // UnsatisfiedLinkError / NoClassDefFoundError; keep the app usable for non-native flows.
            Timber.w(error, "Raw native library unavailable; RAW and Bake features are disabled")
        } catch (e: Exception) {
            Timber.e(e, "Failed to load LibRaw")
        }
        // Provide explicit export policy for dynamically registered receivers per Android 12+ requirements
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, usbEventFilter, Context.RECEIVER_NOT_EXPORTED)
            registerReceiver(usbPermissionReceiver, usbPermissionFilter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(usbReceiver, usbEventFilter)
            registerReceiver(usbPermissionReceiver, usbPermissionFilter)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            RecentEditorSourceCache.shared.onMemoryPressure()
            BackgroundPreviewRenderer.onMemoryPressure()
            ortSessionManager.onMemoryPressure()
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        RecentEditorSourceCache.shared.onMemoryPressure()
        BackgroundPreviewRenderer.onMemoryPressure()
        ortSessionManager.onMemoryPressure()
    }

    /**
     * Wires the process-wide download sink.
     *
     * The path and the listener live here, not in `MainActivity`: a sync that finishes while the
     * editor is in the foreground must still be committed, so the pipeline cannot depend on the
     * gallery activity being alive.
     */
    private fun configureTetheredSync(controller: UsbPtpConnectionController) {
        val downloadDir = externalCacheDir ?: cacheDir.also {
            Timber.w("externalCacheDir unavailable; falling back to internal cacheDir for sync")
        }
        controller.setFileDownloadPath(downloadDir.absolutePath)
        controller.setFileTransferListener { _, totalBytes, transferredBytes ->
            transferStatusController.onProgress(totalBytes, transferredBytes)
        }
        controller.setFileDownloadedListener { fileHandle, file, _ ->
            transferStatusController.onFinished(true)
            val ingestor = tetheredIngestor
            if (ingestor == null) {
                Timber.w("Tethered ingest pipeline is unavailable; the photo was not imported")
            } else {
                ingestInBackground(ingestor, file, fileHandle)
            }
        }
    }

    /** Clears the transfer card state when a session disconnects, errors out or exits. */
    fun clearTransferActive() {
        transferStatusController.clear()
    }

    private fun resolveBuiltinPresetName(id: String): String {
        val resId = when (id) {
            BuiltinPresets.CLEAN_PORTRAIT_ID -> EditorR.string.editor_preset_builtin_clean_portrait
            BuiltinPresets.FILM_CHROME_ID -> EditorR.string.editor_preset_builtin_film_chrome
            BuiltinPresets.WARM_SUNSET_ID -> EditorR.string.editor_preset_builtin_warm_sunset
            BuiltinPresets.COOL_NORDIC_ID -> EditorR.string.editor_preset_builtin_cool_nordic
            BuiltinPresets.MONO_SILVER_ID -> EditorR.string.editor_preset_builtin_mono_silver
            else -> return id
        }
        return getString(resId)
    }

    private fun ingestInBackground(ingestor: TetheredPhotoIngestor, file: File, objectHandle: Int) {
        val ext = ExtensionUtils.fileExtension(file.name)
        val isRaw = ExtensionUtils.isRawExtension(ext)
        val isJpeg = ExtensionUtils.isJpegExtension(ext)
        applicationScope.launch {
            val result = ingestor.onFileDownloaded(
                file = file,
                objectHandle = objectHandle,
                isRaw = isRaw,
                isJpeg = isJpeg
            )
            if (result is TetheredIngestResult.Ingested) {
                tetheredPhotoEvents.tryEmit(result.photoId)
            }
        }
    }

    private fun createTetheredCloudAutoEditor(
        editStore: RoomEditStore,
        db: AppDatabase
    ): TetheredCloudAutoEditor {
        val providers = ConfigStoreCloudProviderSource(CloudProviderConfigStore(this))
        val consent = CloudConsentStore(this)
        val templateStore = PromptTemplateStore(this)
        val assets = AiAssetStore(filesDir)
        return TetheredCloudAutoEditor(
            scope = applicationScope,
            editStore = editStore,
            photoExists = { photoId -> db.photoDao().getById(photoId) != null },
            providers = providers,
            consent = consent,
            loadTemplates = { templateStore.loadTemplates() },
            executorFactory = { photoId -> CloudEditService.forAutoTether(this, photoId, providers) },
            renderFrame = { sourcePath, isRaw, graph ->
                BackgroundPreviewRenderer.renderCloudUploadFrame(
                    context = this,
                    filesDir = filesDir,
                    sourcePath = sourcePath,
                    isRaw = isRaw,
                    graph = graph
                )
            },
            renderPreview = { photoId, sourcePath, isRaw, graph ->
                BackgroundPreviewRenderer.render(
                    context = this,
                    filesDir = filesDir,
                    cacheDir = cacheDir,
                    photoId = photoId,
                    sourcePath = sourcePath,
                    isRaw = isRaw,
                    graph = graph
                )
            },
            deletePhotoAssets = { photoId -> assets.deletePhotoAssets(photoId) },
            deleteAsset = { relativePath -> assets.delete(relativePath) },
            awaitStartupCleanup = { startupAssetCleanup.await() }
        )
    }

    private fun createIngestor(
        editStore: RoomEditStore,
        cloudAutoEditor: TetheredCloudAutoEditor
    ): TetheredPhotoIngestor =
        TetheredPhotoIngestor(
            editStore = editStore,
            committer = RoomTetheredPhotoCommitter(
                database = AppDatabase.getInstance(this),
                cacheDir = cacheDir,
                filesDir = filesDir
            ),
            stagingDir = cacheDir,
            renderPreview = { sourcePath, isRaw, graph, outDir ->
                renderTetheredPreview(sourcePath, isRaw, graph, outDir)
            },
            renderPreviewWithSubject = { sourcePath, isRaw, graph, subjectMask, outDir ->
                renderTetheredPreview(sourcePath, isRaw, graph, outDir, subjectMask)
            },
            subjectPreparer = tetheredSubjectPreparer,
            skyPreparer = tetheredSkyPreparer,
            renderPreviewWithAi = { sourcePath, isRaw, graph, subjectMask, skyMask, outDir ->
                renderTetheredPreview(sourcePath, isRaw, graph, outDir, subjectMask, skyMask)
            },
            livePresetApplyAi = { appSettings.livePresetApplyAi },
            cloudScheduler = cloudAutoEditor
        )

    private suspend fun renderTetheredPreview(
        sourcePath: String,
        isRaw: Boolean,
        graph: EditGraph,
        outDir: File,
        subjectMask: SubjectMask? = null,
        skyMask: SkyMask? = null
    ): File? = BackgroundPreviewRenderer.renderToDir(
        context = this,
        filesDir = filesDir,
        outDir = outDir,
        sourcePath = sourcePath,
        isRaw = isRaw,
        graph = graph,
        subjectMaskOverride = subjectMask,
        skyMaskOverride = skyMask
    )

    private suspend fun seedPresets(editStore: RoomEditStore) {
        try {
            editStore.seedBuiltinPresets()
        } catch (e: RuntimeException) {
            Timber.e(e, "Failed to seed the built-in preset library")
        }
    }

    /**
     * Sweeps AI payloads that no persisted edit row references any more.
     *
     * Cold start is the only moment when no editor session is expected to exist yet, but the sweep
     * still runs asynchronously and an editor or bake can start while it is in flight. The
     * [ActivePhotoEditRegistry] snapshot therefore exempts every photo that is actively held at the
     * moment the sweep starts. A row that fails to decode aborts the sweep: an unreadable graph may
     * still own its bytes, and a failed read must never be mistaken for "no references".
     */
    private suspend fun collectOrphanAiAssets(db: AppDatabase) {
        try {
            val rows = db.photoEditDao().getAllEdits()
            val graphs = rows.mapNotNull { row ->
                EditGraphJsonCodec.decode(row.graphJson).also { graph ->
                    if (graph == null) {
                        Timber.w("AI asset GC skipped: a persisted edit graph could not be decoded")
                    }
                }
            }
            if (graphs.size != rows.size) return
            val store = AiAssetStore(filesDir)
            val referenced = graphs.flatMapTo(HashSet()) { graph ->
                store.referencedRelativePaths(graph)
            }
            val report = store.collectOrphanAssets(
                referencedRelativePathsProvider = { referenced },
                activePhotoIds = ActivePhotoEditRegistry.snapshot()
            )
            if (report.deletedFiles > 0) {
                Timber.i(
                    "AI asset GC removed %d orphan files (%d bytes) from %d photo directories",
                    report.deletedFiles,
                    report.reclaimedBytes,
                    report.scannedPhotoDirectories
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            Timber.e(e, "AI asset GC failed")
        }
    }

    override fun onTerminate() {
        super.onTerminate()
        BackgroundPreviewRenderer.shutdown()
        unregisterReceiver(usbReceiver)
        unregisterReceiver(usbPermissionReceiver)
    }
}
