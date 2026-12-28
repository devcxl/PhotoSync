package cn.devcxl.photosync.activity

import kotlin.math.roundToInt

import java.io.File
import java.util.Collections

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.core.widget.ImageViewCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import androidx.viewpager2.widget.ViewPager2

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.App
import cn.devcxl.photosync.R
import cn.devcxl.photosync.adapter.FilmstripAdapter
import cn.devcxl.photosync.adapter.JpegSourceInfo
import cn.devcxl.photosync.adapter.PhotoContentVersion
import cn.devcxl.photosync.adapter.PhotoPagerAdapter
import cn.devcxl.photosync.adapter.PhotoRenderState
import cn.devcxl.photosync.adapter.PhotoViewerMode
import cn.devcxl.photosync.data.AppDatabase
import cn.devcxl.photosync.data.PhotoDao
import cn.devcxl.photosync.data.entity.PhotoEntity
import cn.devcxl.photosync.data.settings.AppSettings
import cn.devcxl.photosync.databinding.ActivityMainBinding
import cn.devcxl.photosync.editor.cloud.TetherCloudFailureState
import cn.devcxl.photosync.editor.contract.EditorHostRegistry
import cn.devcxl.photosync.editor.contract.EditorLaunchArgs
import cn.devcxl.photosync.editor.contract.PhotoEditRecord
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditGraphJsonCodec
import cn.devcxl.photosync.editor.ui.EditorActivity
import cn.devcxl.photosync.gallery.CameraHandleAvailability
import cn.devcxl.photosync.gallery.ConnectPillAction
import cn.devcxl.photosync.gallery.ConnectPillVisualState
import cn.devcxl.photosync.gallery.GalleryExportController
import cn.devcxl.photosync.gallery.LastViewedPhotoStore
import cn.devcxl.photosync.gallery.OriginalPreviewCache
import cn.devcxl.photosync.gallery.PhotoDeleteController
import cn.devcxl.photosync.gallery.PhotoFormatBadge
import cn.devcxl.photosync.gallery.PreviewDecodeSource
import cn.devcxl.photosync.gallery.PreviewDisplayDecision
import cn.devcxl.photosync.gallery.PreviewDisplaySource
import cn.devcxl.photosync.gallery.PreviewTaskRegistry
import cn.devcxl.photosync.gallery.discardPreviewArtifacts
import cn.devcxl.photosync.gallery.formatPhotoCounter
import cn.devcxl.photosync.gallery.formatPhotoDimensions
import cn.devcxl.photosync.gallery.formatPhotoFormatAndSize
import cn.devcxl.photosync.gallery.formatZoomBadge
import cn.devcxl.photosync.gallery.isPhotoExported
import cn.devcxl.photosync.gallery.isPhotoMarkedEdited
import cn.devcxl.photosync.gallery.isViewingLatestPhoto
import cn.devcxl.photosync.gallery.isZoomedScale
import cn.devcxl.photosync.gallery.resolveCameraHandleAvailability
import cn.devcxl.photosync.gallery.resolveConnectPillAction
import cn.devcxl.photosync.gallery.resolveConnectPillStyle
import cn.devcxl.photosync.gallery.resolveConnectPillUi
import cn.devcxl.photosync.gallery.resolveConnectionErrorLabel
import cn.devcxl.photosync.gallery.resolveEmptyStateUi
import cn.devcxl.photosync.gallery.resolveGalleryViewerMode
import cn.devcxl.photosync.gallery.resolvePhotoContentVersion
import cn.devcxl.photosync.gallery.resolvePhotoFormatBadge
import cn.devcxl.photosync.gallery.resolvePreviewDisplayDecision
import cn.devcxl.photosync.gallery.resolveZoomRatio
import cn.devcxl.photosync.gallery.restoreIndexForPhoto
import cn.devcxl.photosync.gallery.shouldAutoAdvanceOnNewPhoto
import cn.devcxl.photosync.gallery.shouldShowFilmstrip
import cn.devcxl.photosync.gallery.shouldShowOverlays
import cn.devcxl.photosync.ptp.manager.NonPtpCameraHint
import cn.devcxl.photosync.ptp.manager.UsbPtpConnectionState
import cn.devcxl.photosync.settings.SettingsActivity
import cn.devcxl.photosync.tethered.TetheredDarkroomCoordinator
import cn.devcxl.photosync.utils.ExtensionUtils
import cn.devcxl.photosync.wrapper.RawWrapper

class MainActivity : AppCompatActivity() {

    private val connectionController by lazy {
        (application as App).usbPtpConnectionController
    }

    /** The only lifecycle handle allowed to touch the process-owned camera session. */
    private val cameraSessionLifecycle by lazy { CameraSessionLifecycle(connectionController) }

    /** Typed tether/gallery settings; the only writer of the shared settings file's app keys. */
    private val appSettings by lazy { AppSettings(this) }

    companion object {
        private const val THUMBNAIL_MAX_EDGE_PX = 512
        private const val RAW_PREVIEW_MAX_EDGE_PX = 1200
        private const val FULL_PREVIEW_SCALE_FACTOR = 2
        private const val FULL_PREVIEW_MAX_EDGE_PX = 4096
        private const val PREFS_NAME = "photosync_prefs"
    }

    private lateinit var adapter: PhotoPagerAdapter
    private lateinit var filmstripAdapter: FilmstripAdapter
    private lateinit var darkroom: TetheredDarkroomCoordinator
    private val originalPreviewCache = OriginalPreviewCache()

    private lateinit var binding: ActivityMainBinding

    private lateinit var dao: PhotoDao
    private val knownPhotoIds = mutableSetOf<Long>()
    private var photoListInitialized: Boolean = false
    private val lastViewedPhoto: LastViewedPhotoStore by lazy {
        LastViewedPhotoStore(getSharedPreferences(PREFS_NAME, MODE_PRIVATE))
    }
    private var restoredLastViewedPhoto: Boolean = false

    private var connectionState: UsbPtpConnectionState = UsbPtpConnectionState.Idle
    private var remoteCaptureInFlight = false
    private var cameraPresent: Boolean = false
    private var nonPtpCameraHint: NonPtpCameraHint? = null
    private var userImmersive: Boolean = false
    private var currentPageZoomed: Boolean = false
    private var infoDrawerOpen: Boolean = false
    private var infoTargetPath: String? = null
    private var autoFollowEnabled: Boolean = true
    private var pendingNewPhotoCount: Int = 0
    private var filmstripCollapsed: Boolean = false
    private var portraitWarmupScheduled: Boolean = false
    private var lastBottomInsetPx: Int = 0
    @Volatile
    private var editedPhotoMap: Map<Long, PhotoEditRecord> = emptyMap()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val hideFeedbackRunnable = Runnable { hideInlineFeedback() }

    private val editorLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val editedPath = result.data?.getStringExtra(EditorActivity.EXTRA_SOURCE_PATH)
        if (!editedPath.isNullOrBlank()) {
            invalidateCachedBitmapsForPath(editedPath)
        }
    }

    private val thumbnailCache: LruCache<String, Bitmap> by lazy { createBitmapCache(16) }
    private val fullBitmapCache: LruCache<String, Bitmap> by lazy { createBitmapCache(8) }
    private val thumbnailDecodes = PreviewTaskRegistry()
    private val fullPreviewDecodes = PreviewTaskRegistry()
    private val jpegSourceInfoCache = Collections.synchronizedMap(mutableMapOf<String, JpegSourceInfo>())

    @OptIn(ExperimentalCoroutinesApi::class)
    private val rawThumbnailDispatcher = Dispatchers.Default.limitedParallelism(1)
    private val previewLongEdgePx: Int by lazy {
        maxOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
            .coerceAtLeast(1)
    }

    private val exportController by lazy {
        GalleryExportController(
            activity = this,
            binding = binding,
            scope = lifecycleScope,
            dao = dao,
            mainHandler = mainHandler,
            photoCount = { adapter.itemCount },
            photoAt = { index -> adapter.getItem(index) },
            editedPhotoMap = { this@MainActivity.editedPhotoMap },
            fullBitmapCache = { this@MainActivity.fullBitmapCache },
            showFeedback = { message -> showInlineFeedback(message) }
        )
    }

    private val deleteController by lazy {
        PhotoDeleteController(
            activity = this,
            binding = binding,
            scope = lifecycleScope,
            dao = dao,
            appSettings = appSettings,
            connectionController = connectionController,
            connectionState = { connectionState },
            photoCount = { adapter.itemCount },
            photoAt = { index -> adapter.getItem(index) },
            onInvalidatePreviewCaches = ::invalidatePreviewCachesForDelete,
            showFeedback = { message -> showInlineFeedback(message) }
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyGalleryRuntimeSettings()
        setupWindowInsets()
        setupDao()
        setupAdapter()
        setupViewPager()
        setupFilmstrip()
        setupTetheredDarkroom()
        observeDatabase()
        observeConnectionState()
        observeTransferStatus()
        setupButtons()
        applySystemBarVisibility(showOverlays = true)
        cameraSessionLifecycle.onHostCreated()
    }

    /**
     * Wires the quick preset strip, the batch bake card and the press-and-hold compare.
     *
     * Must run after the adapters exist: the strip's callbacks read the pager's current graph, and the
     * compare controller pushes bitmaps into the pager.
     */
    private fun setupTetheredDarkroom() {
        darkroom = TetheredDarkroomCoordinator(
            context = this,
            binding = binding,
            owner = this,
            scope = lifecycleScope,
            dao = dao,
            adapter = adapter,
            originalPreviewCache = originalPreviewCache,
            currentIndex = { binding.viewPager.currentItem },
            editedMap = { editedPhotoMap },
            decodeOriginal = ::decodeOriginalPreview,
            onEditPersisted = ::onEditPersisted,
            onFeedback = { message -> showInlineFeedback(message) },
            subjectPresetPreparer = (application as? App)?.tetheredSubjectPreparer,
            skyPresetPreparer = (application as? App)?.tetheredSkyPreparer
        ).also { it.bind() }
    }

    /** Re-reads the edited record of [photoId] and repaints the pager, filmstrip and strip. */
    private fun onEditPersisted(photoId: Long) {
        val path = findPathByPhotoId(photoId)
        if (path != null) {
            invalidateCachedBitmapsForPath(path)
        }
        darkroom.refreshQuickStrip()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            val show = shouldShowOverlays(
                hasPhotos = adapter.itemCount > 0,
                userImmersive = userImmersive,
                isZoomed = currentPageZoomed
            )
            applySystemBarVisibility(showOverlays = show)
        }
    }

    private fun setupWindowInsets() {
        val safeChromeType =
            WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.navigationBars()

        val topBaseLeft = binding.topOverlayBar.paddingLeft
        val topBaseTop = binding.topOverlayBar.paddingTop
        val topBaseRight = binding.topOverlayBar.paddingRight
        val topBaseBottom = binding.topOverlayBar.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.topOverlayBar) { view, insets ->
            val safe = insets.getInsets(safeChromeType)
            view.updatePadding(
                left = topBaseLeft + safe.left,
                top = topBaseTop + safe.top,
                right = topBaseRight + safe.right,
                bottom = topBaseBottom
            )
            insets
        }

        val emptyBaseLeft = binding.emptyStateContainer.paddingLeft
        val emptyBaseRight = binding.emptyStateContainer.paddingRight
        ViewCompat.setOnApplyWindowInsetsListener(binding.emptyStateContainer) { view, insets ->
            val safe = insets.getInsets(safeChromeType)
            view.updatePadding(
                left = emptyBaseLeft + safe.left,
                top = safe.top,
                right = emptyBaseRight + safe.right,
                bottom = safe.bottom
            )
            insets
        }

        val zoomBaseStart = (binding.zoomBadge.layoutParams as ViewGroup.MarginLayoutParams).marginStart
        val zoomBaseBottom = (binding.zoomBadge.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin
        ViewCompat.setOnApplyWindowInsetsListener(binding.zoomBadge) { view, insets ->
            val safe = insets.getInsets(safeChromeType)
            val lp = view.layoutParams as ViewGroup.MarginLayoutParams
            lp.marginStart = zoomBaseStart + safe.left
            lp.bottomMargin = zoomBaseBottom + safe.bottom
            view.layoutParams = lp
            insets
        }

        val transferBaseEnd =
            (binding.transferStatusCard.layoutParams as ViewGroup.MarginLayoutParams).marginEnd
        ViewCompat.setOnApplyWindowInsetsListener(binding.transferStatusCard) { view, insets ->
            val safe = insets.getInsets(safeChromeType)
            val lp = view.layoutParams as ViewGroup.MarginLayoutParams
            lp.marginEnd = transferBaseEnd + safe.right
            view.layoutParams = lp
            insets
        }

        binding.topOverlayBar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            binding.infoDrawerPanel.post { alignInfoDrawerToToggle() }
        }

        val bannerBaseBottom =
            (binding.newPhotoBanner.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin
        ViewCompat.setOnApplyWindowInsetsListener(binding.newPhotoBanner) { _, insets ->
            val safe = insets.getInsets(safeChromeType)
            lastBottomInsetPx = safe.bottom
            updateNewPhotoBannerMargin(bannerBaseBottom)
            insets
        }

        val filmBaseLeft = binding.bottomFilmstripContainer.paddingLeft
        val filmBaseTop = binding.bottomFilmstripContainer.paddingTop
        val filmBaseRight = binding.bottomFilmstripContainer.paddingRight
        val filmBaseBottom = binding.bottomFilmstripContainer.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.bottomFilmstripContainer) { view, insets ->
            val safe = insets.getInsets(safeChromeType)
            view.updatePadding(
                left = filmBaseLeft + safe.left,
                top = filmBaseTop,
                right = filmBaseRight + safe.right,
                bottom = filmBaseBottom + safe.bottom
            )
            insets
        }
    }

    private fun updateNewPhotoBannerMargin(baseMarginPx: Int = resources.getDimensionPixelSize(R.dimen.banner_margin_default)) {
        val lp = binding.newPhotoBanner.layoutParams as ViewGroup.MarginLayoutParams
        val bottomVisible = binding.bottomFilmstripContainer.visibility == View.VISIBLE
        lp.bottomMargin = if (bottomVisible) baseMarginPx else baseMarginPx + lastBottomInsetPx
        binding.newPhotoBanner.layoutParams = lp
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            cameraSessionLifecycle.onHostReceivedAttachIntent()
        }
    }

    override fun onResume() {
        super.onResume()
        // The settings page may have changed the auto-follow switch or the screen-on policy while
        // this activity was stopped; re-read both so they apply without a restart.
        applyGalleryRuntimeSettings()
        // Attach broadcasts can be missed while the app is not running; the button state
        // is derived from what is actually plugged in.
        cameraSessionLifecycle.onHostResumed()
        schedulePortraitEngineWarmup()
    }

    /**
     * Warms the process-wide MediaPipe portrait engine once, after the first frame is drawn.
     *
     * Waiting for the first pre-draw plus the posted runnable keeps engine initialization off the
     * startup/first-frame path; `App` owns the process-wide once guard.
     */
    private fun schedulePortraitEngineWarmup() {
        if (portraitWarmupScheduled) return
        portraitWarmupScheduled = true
        val warmup = (application as? App)?.portraitEngineWarmup ?: return
        val root = binding.root
        root.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                root.viewTreeObserver.removeOnPreDrawListener(this)
                root.post { warmup.warmOnce() }
                return true
            }
        })
    }

    /**
     * Applies the tether/gallery settings that affect the current window.
     *
     * The auto-follow switch is also mirrored in the top bar toggle, so an external change must
     * repaint that toggle instead of silently disagreeing with the stored value.
     */
    private fun applyGalleryRuntimeSettings() {
        val followed = appSettings.autoFollowEnabled
        if (followed != autoFollowEnabled) {
            autoFollowEnabled = followed
            if (::binding.isInitialized) updateAutoFollowAppearance()
        }
        binding.root.keepScreenOn = appSettings.keepScreenOn
    }

    override fun onStop() {
        if (::darkroom.isInitialized) darkroom.cancelPendingApply()
        super.onStop()
    }

    override fun onPause() {
        super.onPause()
        // Covers the session where the user never swiped: the pager callback alone would not record
        // the photo that was restored on launch.
        adapter.getItem(binding.viewPager.currentItem)?.id?.let(lastViewedPhoto::save)
    }

    private fun setupDao() {
        dao = AppDatabase.getInstance(this).photoDao()
    }

    private fun setupAdapter() {
        adapter = PhotoPagerAdapter(
            renderStateProvider = { path -> renderStateForPath(path) },
            onBindRequest = { path, position ->
                ensurePhotoForPosition(path, position)
            },
            jpegSourceInfoProvider = { path -> getJpegSourceInfo(path) },
            isCurrentPageProvider = { position -> position == binding.viewPager.currentItem },
            isJpegProvider = { path ->
                val entity = entityForPath(path)
                entity != null &&
                    resolveGalleryViewerMode(entity, editedPhotoMap, isJpegPath(path)) ==
                    PhotoViewerMode.JPEG_TILED
            },
            onPhotoScaleChanged = { _, position, scale, minScale ->
                onCurrentPhotoScaleChanged(position, scale, minScale)
            },
            onPhotoTap = {
                onPhotoCanvasTap()
            }
        )
    }

    private fun setupViewPager() {
        binding.viewPager.adapter = adapter
        (binding.viewPager.getChildAt(0) as? RecyclerView)?.let { recyclerView ->
            (recyclerView.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
            recyclerView.itemAnimator = null
        }
        binding.viewPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                adapter.getItem(position)?.id?.let(lastViewedPhoto::save)
                darkroom.cancelPendingApply()
                darkroom.endCompare()
                currentPageZoomed = false
                binding.zoomBadge.visibility = View.GONE
                if (position >= adapter.itemCount - 1) {
                    pendingNewPhotoCount = 0
                }
                adapter.updatePrimaryPosition(position)
                filmstripAdapter.updateSelectedPosition(position)
                if (position in 0 until filmstripAdapter.itemCount) {
                    binding.filmstripRecyclerView.smoothScrollToPosition(position)
                }
                prefetchAround(position)
                renderPhotoChrome()
                renderNewPhotoBanner()
                updateOverlaysVisibility()
                darkroom.refreshQuickStrip(darkroomGraphFor(position))
            }
        })
    }

    /**
     * Graph of the page at [position], as the quick strip needs it.
     *
     * Reading through the edited map keeps the strip in sync with the pager without a second store
     * query per swipe.
     */
    private fun darkroomGraphFor(position: Int): EditGraph {
        val entity = adapter.getItem(position) ?: return EditGraph()
        val json = editedPhotoMap[entity.id]?.graphJson ?: return EditGraph()
        return EditGraphJsonCodec.decode(json) ?: EditGraph()
    }

    private fun setupFilmstrip() {
        filmstripAdapter = FilmstripAdapter(
            thumbnailProvider = { path -> cachedThumbnailForPath(path) },
            onThumbnailRequest = { path -> ensureThumbnail(path) },
            onItemClick = { position ->
                if (position in 0 until adapter.itemCount) {
                    binding.viewPager.setCurrentItem(position, true)
                }
            },
            hasEditPreviewProvider = { photoId -> editedPhotoMap.containsKey(photoId) }
        )
        binding.filmstripRecyclerView.apply {
            layoutManager = LinearLayoutManager(this@MainActivity, RecyclerView.HORIZONTAL, false)
            adapter = filmstripAdapter
            (itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        }
    }

    private fun onPhotoCanvasTap() {
        if (adapter.itemCount == 0) return
        userImmersive = !userImmersive
        updateOverlaysVisibility()
    }

    private fun onCurrentPhotoScaleChanged(position: Int, scale: Float, minScale: Float) {
        if (position != binding.viewPager.currentItem) return
        val zoomed = isZoomedScale(scale, minScale)
        if (zoomed) {
            val ratio = resolveZoomRatio(scale, minScale)
            binding.zoomBadge.text = formatZoomBadge(ratio)
            binding.zoomBadge.visibility = View.VISIBLE
        } else {
            binding.zoomBadge.visibility = View.GONE
        }
        if (currentPageZoomed != zoomed) {
            currentPageZoomed = zoomed
            updateOverlaysVisibility()
        }
    }

    private fun updateOverlaysVisibility() {
        val hasPhotos = adapter.itemCount > 0
        if (!hasPhotos) {
            userImmersive = false
            currentPageZoomed = false
            binding.zoomBadge.visibility = View.GONE
        }
        val show = shouldShowOverlays(
            hasPhotos = hasPhotos,
            userImmersive = userImmersive,
            isZoomed = currentPageZoomed
        )
        animateTopOverlay(show)
        animateBottomFilmstrip(shouldShowFilmstrip(hasPhotos, show))
        val hasDrawer = show && infoDrawerOpen && hasPhotos
        if (hasDrawer) {
            alignInfoDrawerToToggle()
        }
        binding.infoDrawerPanel.visibility = if (hasDrawer) View.VISIBLE else View.GONE
        renderNewPhotoBanner()
        applySystemBarVisibility(showOverlays = show)
    }

    private fun applySystemBarVisibility(showOverlays: Boolean) {
        val controller = WindowCompat.getInsetsController(window, binding.root)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.statusBars())
        if (showOverlays) {
            controller.show(WindowInsetsCompat.Type.navigationBars())
        } else {
            controller.hide(WindowInsetsCompat.Type.navigationBars())
        }
    }

    private fun animateBottomFilmstrip(show: Boolean) {
        val bar = binding.bottomFilmstripContainer
        bar.animate().cancel()
        if (show) {
            updateFilmstripCollapseState()
            if (bar.visibility != View.VISIBLE) {
                bar.alpha = 0f
                bar.translationY = 24f
                bar.visibility = View.VISIBLE
            }
            bar.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(200)
                .withEndAction(null)
                .start()
        } else if (bar.visibility == View.VISIBLE) {
            bar.animate()
                .alpha(0f)
                .translationY(24f)
                .setDuration(180)
                .withEndAction {
                    bar.visibility = View.GONE
                    updateNewPhotoBannerMargin()
                }
                .start()
        }
        updateNewPhotoBannerMargin()
    }

    private fun updateFilmstripCollapseState() {
        binding.filmstripRecyclerView.visibility =
            if (filmstripCollapsed) View.GONE else View.VISIBLE
        binding.filmstripToggleHandle.setText(
            if (filmstripCollapsed) R.string.filmstrip_expand else R.string.filmstrip_collapse
        )
    }

    private fun animateTopOverlay(show: Boolean) {
        val bar = binding.topOverlayBar
        bar.animate().cancel()
        if (show) {
            if (bar.visibility != View.VISIBLE) {
                bar.alpha = 0f
                bar.translationY = -20f
                bar.visibility = View.VISIBLE
            }
            bar.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(200)
                .withEndAction(null)
                .start()
        } else if (bar.visibility == View.VISIBLE) {
            bar.animate()
                .alpha(0f)
                .translationY(-20f)
                .setDuration(180)
                .withEndAction { bar.visibility = View.GONE }
                .start()
        }
    }

    private fun showInlineFeedback(message: String) {
        mainHandler.removeCallbacks(hideFeedbackRunnable)
        val pill = binding.inlineFeedbackPill
        pill.animate().cancel()
        pill.text = message
        if (pill.visibility != View.VISIBLE) {
            pill.alpha = 0f
            pill.visibility = View.VISIBLE
        }
        pill.animate().alpha(1f).setDuration(160).withEndAction(null).start()
        mainHandler.postDelayed(hideFeedbackRunnable, 2200L)
    }

    private fun hideInlineFeedback() {
        val pill = binding.inlineFeedbackPill
        if (pill.visibility != View.VISIBLE) return
        pill.animate()
            .alpha(0f)
            .setDuration(180)
            .withEndAction { pill.visibility = View.GONE }
            .start()
    }

    /**
     * Jumps to the photo the previous session was showing.
     *
     * Runs once per process on the first list emission, so a later import can never drag the pager
     * back to an old photo. A saved id that no longer exists leaves the pager at its default.
     */
    private fun restoreLastViewedPhoto(items: List<PhotoEntity>) {
        val index = restoreIndexForPhoto(lastViewedPhoto.load(), items.map { it.id }) ?: return
        if (index == binding.viewPager.currentItem) return
        binding.viewPager.setCurrentItem(index, false)
    }

    private fun observeDatabase() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                dao.getAllFlow().collect { list ->
                    val previousCount = adapter.itemCount
                    val previousIndex = binding.viewPager.currentItem
                    val itemsCopy = list.toList()
                    adapter.updateItems(itemsCopy)
                    filmstripAdapter.updateItems(itemsCopy)
                    if (!restoredLastViewedPhoto) {
                        restoredLastViewedPhoto = true
                        restoreLastViewedPhoto(itemsCopy)
                    }
                    evictCachesForRemovedItems(list)
                    val newlyAdded = if (!photoListInitialized) {
                        knownPhotoIds.addAll(list.map { it.id })
                        photoListInitialized = true
                        emptyList()
                    } else {
                        val added = list.filter { it.id !in knownPhotoIds }
                        knownPhotoIds.clear()
                        knownPhotoIds.addAll(list.map { it.id })
                        added
                    }
                    if (newlyAdded.isNotEmpty()) {
                        val targetIdx = list.indexOfLast { it.id == newlyAdded.last().id }
                        val wasLatest = isViewingLatestPhoto(previousIndex, previousCount)
                        if (targetIdx >= 0 && shouldAutoAdvanceOnNewPhoto(autoFollowEnabled, currentPageZoomed, wasLatest)) {
                            binding.viewPager.setCurrentItem(targetIdx, previousCount > 0)
                            pendingNewPhotoCount = 0
                        } else {
                            pendingNewPhotoCount += newlyAdded.size
                        }
                    }
                    if (list.isNotEmpty()) {
                        val currentIndex = binding.viewPager.currentItem.coerceIn(0, list.size - 1)
                        adapter.updatePrimaryPosition(currentIndex)
                        filmstripAdapter.updateSelectedPosition(currentIndex)
                        if (previousCount == 0) {
                            binding.filmstripRecyclerView.scrollToPosition(currentIndex)
                        } else {
                            binding.filmstripRecyclerView.smoothScrollToPosition(currentIndex)
                        }
                        prefetchAround(currentIndex)
                    } else {
                        pendingNewPhotoCount = 0
                    }
                    renderPhotoChrome()
                    renderNewPhotoBanner()
                    updateOverlaysVisibility()
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                EditorHostRegistry.editStore?.observeEditedPhotoMap()?.collect { newMap ->
                    val oldMap = editedPhotoMap
                    editedPhotoMap = newMap
                    val changedPhotoIds = (oldMap.keys + newMap.keys).filter { id ->
                        oldMap[id] != newMap[id]
                    }
                    for (photoId in changedPhotoIds) {
                        val path = findPathByPhotoId(photoId)
                        if (path != null) {
                            invalidateCachedBitmapsForPath(path)
                        }
                    }
                    renderPhotoChrome()
                    if (adapter.itemCount > 0) {
                        darkroom.refreshQuickStrip(darkroomGraphFor(binding.viewPager.currentItem))
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                TetherCloudFailureState.failedPhotoIds.collect {
                    renderPhotoChrome()
                }
            }
        }
    }

    private fun renderNewPhotoBanner() {
        val visible = pendingNewPhotoCount > 0 && adapter.itemCount > 0 && !userImmersive
        if (visible) {
            binding.newPhotoBanner.text =
                getString(R.string.new_photo_banner_count, pendingNewPhotoCount)
            updateNewPhotoBannerMargin()
            binding.newPhotoBanner.visibility = View.VISIBLE
        } else {
            binding.newPhotoBanner.visibility = View.GONE
        }
    }

    private fun updateAutoFollowAppearance() {
        binding.autoFollowToggleButton.setBackgroundResource(
            if (autoFollowEnabled) R.drawable.bg_toggle_pill_on else R.drawable.bg_toggle_pill
        )
        val tintColor = ContextCompat.getColor(
            this,
            if (autoFollowEnabled) R.color.toggle_on_text else R.color.darkroom_text_secondary
        )
        binding.autoFollowIcon.setColorFilter(tintColor)
        binding.autoFollowLabel.setTextColor(tintColor)
    }

    private fun observeConnectionState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    var lastState: UsbPtpConnectionState? = null
                    connectionController.connectionState.collect { state ->
                        connectionState = state
                        renderUsbConnectionState(state, lastState)
                        lastState = state
                        renderConnectButton()
                        renderRemoteShutter()
                        renderEmptyState()
                        renderInfoDrawer()
                    }
                }
                launch {
                    connectionController.availableCameras.collect { cameras ->
                        cameraPresent = cameras.isNotEmpty()
                        renderConnectButton()
                        renderRemoteShutter()
                        renderEmptyState()
                    }
                }
                launch {
                    connectionController.nonPtpCameraHint.collect { hint ->
                        nonPtpCameraHint = hint
                        renderConnectButton()
                        renderEmptyState()
                    }
                }
            }
        }
    }

    private fun renderRemoteShutter() {
        val available = connectionState is UsbPtpConnectionState.Connected &&
            connectionController.canRemoteCapture()
        binding.remoteShutterButton.visibility = if (available) View.VISIBLE else View.GONE
        binding.remoteShutterButton.isEnabled = available && !remoteCaptureInFlight
        binding.remoteShutterButton.alpha = if (binding.remoteShutterButton.isEnabled) 1.0f else 0.5f
    }

    private fun triggerRemoteCapture() {
        if (remoteCaptureInFlight) return
        if (connectionState !is UsbPtpConnectionState.Connected) return
        if (!connectionController.canRemoteCapture()) return
        remoteCaptureInFlight = true
        renderRemoteShutter()
        renderEmptyState()
        lifecycleScope.launch {
            val captured = connectionController.remoteCapture()
            remoteCaptureInFlight = false
            if (isDestroyed) return@launch
            renderRemoteShutter()
            renderEmptyState()
            showInlineFeedback(
                getString(
                    if (captured) {
                        R.string.feedback_remote_capture_sent
                    } else {
                        R.string.feedback_remote_capture_failed
                    }
                )
            )
        }
    }

    private fun renderConnectButton() {
        val ui = resolveConnectPillUi(connectionState, cameraPresent, nonPtpCameraHint)
        val style = resolveConnectPillStyle(ui.visualState)
        binding.connectButtonLabel.setText(ui.label)
        binding.connectButtonLabel.setTextColor(ContextCompat.getColor(this, style.textColorRes))
        binding.connectButton.isEnabled = ui.enabled
        binding.connectButton.setBackgroundResource(style.backgroundRes)
        binding.connectButton.alpha = if (ui.enabled || ui.visualState == ConnectPillVisualState.BUSY) {
            1.0f
        } else {
            0.78f
        }
        binding.connectStatusDot.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, style.dotColorRes))
    }

    private fun renderEmptyState() {
        val isEmpty = adapter.itemCount == 0
        binding.emptyStateContainer.visibility = if (isEmpty) View.VISIBLE else View.GONE
        if (!isEmpty) return

        val remoteCaptureAvailable = connectionState is UsbPtpConnectionState.Connected &&
            connectionController.canRemoteCapture()
        val ui = resolveEmptyStateUi(connectionState, cameraPresent, remoteCaptureAvailable, nonPtpCameraHint)
        binding.emptyTitleText.setText(ui.title)
        binding.emptyDescText.setText(ui.description)
        if (ui.actionLabel != null) {
            binding.emptyActionButton.setText(ui.actionLabel)
            binding.emptyActionButton.isEnabled = ui.actionEnabled && !remoteCaptureInFlight
            binding.emptyActionButton.visibility = View.VISIBLE
        } else {
            binding.emptyActionButton.visibility = View.GONE
        }
    }

    private fun renderPhotoChrome() {
        val count = adapter.itemCount
        val hasPhotos = count > 0
        binding.photoMetaPill.visibility = if (hasPhotos) View.VISIBLE else View.GONE
        binding.infoToggleButton.visibility = if (hasPhotos) View.VISIBLE else View.GONE
        binding.topBarSpacer.visibility = if (hasPhotos) View.GONE else View.VISIBLE
        binding.editButton.isEnabled = hasPhotos
        binding.editButton.alpha = if (hasPhotos) 1.0f else 0.35f
        binding.exportButton.isEnabled = hasPhotos
        binding.exportButton.alpha = if (hasPhotos) 1.0f else 0.35f
        binding.deleteButton.isEnabled = hasPhotos
        binding.deleteButton.alpha = if (hasPhotos) 1.0f else 0.35f
        renderEmptyState()
        renderRemoteShutter()

        if (!hasPhotos) {
            infoDrawerOpen = false
            updateInfoToggleAppearance()
            updateOverlaysVisibility()
            return
        }

        val index = binding.viewPager.currentItem.coerceIn(0, count - 1)
        val item = adapter.getItem(index) ?: return
        binding.photoCounterText.text = formatPhotoCounter(index, count)

        val exported = isPhotoExported(item.uriString)
        val edited = isPhotoMarkedEdited(item, editedPhotoMap)
        val aiFailed = TetherCloudFailureState.isFailed(item.id)
        binding.photoEditedBadge.visibility = if (edited) View.VISIBLE else View.GONE
        binding.photoExportedBadge.visibility = if (exported) View.VISIBLE else View.GONE
        binding.photoAiFailedBadge.visibility = if (aiFailed) View.VISIBLE else View.GONE
        if (binding.exportButtonSpinner.visibility != View.VISIBLE) {
            if (exported) {
                binding.exportButton.setBackgroundResource(R.drawable.bg_glass_icon_btn_exported)
                binding.exportButton.setImageResource(R.drawable.ic_check_24)
                ImageViewCompat.setImageTintList(
                    binding.exportButton,
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.exported_text))
                )
            } else {
                binding.exportButton.setBackgroundResource(R.drawable.bg_glass_icon_btn)
                binding.exportButton.setImageResource(R.drawable.ic_export_24)
                ImageViewCompat.setImageTintList(
                    binding.exportButton,
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.darkroom_text_primary))
                )
            }
        }
        updateInfoToggleAppearance()
        renderInfoDrawer()
    }

    private fun updateInfoToggleAppearance() {
        binding.infoToggleButton.setBackgroundResource(
            if (infoDrawerOpen) R.drawable.bg_toggle_pill_on else R.drawable.bg_glass_icon_btn
        )
        val colorRes = if (infoDrawerOpen) {
            R.color.toggle_on_text
        } else {
            R.color.darkroom_text_secondary
        }
        binding.infoToggleButton.imageTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, colorRes))
    }

    private fun alignInfoDrawerToToggle() {
        if (binding.infoToggleButton.visibility != View.VISIBLE || binding.topOverlayBar.width == 0) {
            return
        }
        val gapPx = resources.getDimensionPixelSize(R.dimen.info_drawer_top_gap)
        val lp = binding.infoDrawerPanel.layoutParams as ViewGroup.MarginLayoutParams
        val targetTop = binding.topOverlayBar.top + binding.infoToggleButton.bottom + gapPx
        val targetEnd = (binding.topOverlayBar.width - binding.infoToggleButton.right).coerceAtLeast(0)
        if (lp.topMargin != targetTop || lp.marginEnd != targetEnd) {
            lp.topMargin = targetTop
            lp.marginEnd = targetEnd
            binding.infoDrawerPanel.layoutParams = lp
        }
    }

    private fun renderInfoDrawer() {
        val count = adapter.itemCount
        if (count == 0 || !infoDrawerOpen) {
            binding.infoDrawerPanel.visibility = View.GONE
            return
        }
        val showOverlays = shouldShowOverlays(
            hasPhotos = true,
            userImmersive = userImmersive,
            isZoomed = currentPageZoomed
        )
        alignInfoDrawerToToggle()
        binding.infoDrawerPanel.visibility = if (showOverlays) View.VISIBLE else View.GONE
        val index = binding.viewPager.currentItem.coerceIn(0, count - 1)
        val item = adapter.getItem(index) ?: return
        infoTargetPath = item.path

        val handleText = when (
            resolveCameraHandleAvailability(
                objectHandle = item.objectHandle,
                isConnected = connectionState is UsbPtpConnectionState.Connected,
                cameraSupportsDelete = connectionController.canDeleteOnCamera()
            )
        ) {
            CameraHandleAvailability.AVAILABLE ->
                getString(R.string.info_handle_available, item.objectHandle)
            CameraHandleAvailability.NOT_CONNECTED ->
                getString(R.string.info_handle_not_connected, item.objectHandle)
            CameraHandleAvailability.NOT_SUPPORTED ->
                getString(R.string.info_handle_no_camera_support, item.objectHandle)
            CameraHandleAvailability.MISSING ->
                getString(R.string.info_handle_missing)
        }
        binding.infoHandleText.text = handleText

        val formatBadge = resolvePhotoFormatBadge(item.path)
        binding.infoFileNameText.text = item.name ?: getString(R.string.photo_default_name)
        when (formatBadge) {
            PhotoFormatBadge.RAW -> {
                binding.infoFormatBadge.visibility = View.VISIBLE
                binding.infoFormatBadge.setText(R.string.format_raw)
                binding.infoFormatBadge.setBackgroundResource(R.drawable.bg_badge_raw)
                binding.infoFormatBadge.setTextColor(
                    ContextCompat.getColor(this, R.color.badge_raw_text)
                )
            }
            PhotoFormatBadge.JPEG -> {
                binding.infoFormatBadge.visibility = View.VISIBLE
                binding.infoFormatBadge.setText(R.string.format_jpeg)
                binding.infoFormatBadge.setBackgroundResource(R.drawable.bg_badge_jpg)
                binding.infoFormatBadge.setTextColor(
                    ContextCompat.getColor(this, R.color.badge_jpg_text)
                )
            }
            PhotoFormatBadge.OTHER -> {
                binding.infoFormatBadge.visibility = View.GONE
            }
        }
        binding.infoResolutionText.text = getString(R.string.info_unknown_value)
        binding.infoFormatSizeText.text = formatPhotoFormatAndSize(formatBadge, 0L)

        val targetPath = item.path
        lifecycleScope.launch(Dispatchers.IO) {
            val sizeBytes = File(targetPath).let { if (it.exists()) it.length() else 0L }
            val jpegBounds = getJpegSourceInfo(targetPath)
            val fallbackBmp = if (jpegBounds == null) {
                fullBitmapCache.get(targetPath) ?: thumbnailCache.get(targetPath)
            } else null
            val resText = formatPhotoDimensions(
                width = jpegBounds?.width ?: fallbackBmp?.width,
                height = jpegBounds?.height ?: fallbackBmp?.height
            )
            val sizeText = formatPhotoFormatAndSize(formatBadge, sizeBytes)
            withContext(Dispatchers.Main) {
                if (infoTargetPath == targetPath) {
                    binding.infoResolutionText.text = resText
                    binding.infoFormatSizeText.text = sizeText
                }
            }
        }
    }

    private fun setupButtons() {
        binding.editButton.setOnClickListener { openEditorForCurrentPhoto() }
        binding.exportButton.setOnClickListener { exportController.exportCurrent() }
        binding.exportButton.setOnLongClickListener {
            exportController.showExportMenu()
            true
        }
        binding.deleteButton.setOnClickListener { deleteController.showDeleteConfirmDialog() }
        binding.settingsButton.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.connectButton.setOnClickListener { onConnectButtonClick() }
        binding.emptyActionButton.setOnClickListener {
            if (connectionState is UsbPtpConnectionState.Connected &&
                connectionController.canRemoteCapture()
            ) {
                triggerRemoteCapture()
            } else {
                connectionController.connectToAvailableCamera()
            }
        }
        binding.remoteShutterButton.setOnClickListener { triggerRemoteCapture() }
        binding.infoToggleButton.setOnClickListener {
            infoDrawerOpen = !infoDrawerOpen
            updateInfoToggleAppearance()
            renderInfoDrawer()
        }
        binding.autoFollowToggleButton.setOnClickListener {
            autoFollowEnabled = !autoFollowEnabled
            appSettings.autoFollowEnabled = autoFollowEnabled
            updateAutoFollowAppearance()
            val msgRes = if (autoFollowEnabled) {
                R.string.feedback_auto_follow_on
            } else {
                R.string.feedback_auto_follow_off
            }
            showInlineFeedback(getString(msgRes))
        }
        binding.newPhotoBanner.setOnClickListener {
            if (adapter.itemCount > 0) {
                binding.viewPager.setCurrentItem(adapter.itemCount - 1, true)
            }
            pendingNewPhotoCount = 0
            renderNewPhotoBanner()
        }
        binding.filmstripToggleHandle.setOnClickListener {
            filmstripCollapsed = !filmstripCollapsed
            updateFilmstripCollapseState()
        }
        binding.exportProgressCancel.setOnClickListener { exportController.cancelActiveExport() }
        updateAutoFollowAppearance()
    }

    private fun onConnectButtonClick() {
        when (resolveConnectPillAction(connectionState, cameraPresent)) {
            ConnectPillAction.CONFIRM_DISCONNECT -> showDisconnectConfirmDialog()
            ConnectPillAction.CONNECT -> connectionController.connectToAvailableCamera()
            ConnectPillAction.NONE -> Unit
        }
    }

    private fun showDisconnectConfirmDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_disconnect_title)
            .setMessage(R.string.dialog_disconnect_message)
            .setPositiveButton(R.string.dialog_disconnect_confirm) { _, _ ->
                connectionController.disconnect("user_request")
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    override fun onDestroy() {
        if (::darkroom.isInitialized) darkroom.cancelPendingApply()
        mainHandler.removeCallbacks(hideFeedbackRunnable)
        if (isFinishing && !isChangingConfigurations) {
            (application as App).clearTransferActive()
        }
        // The transfer listeners and download sink belong to `App`, not to this activity: clearing
        // them here would drop progress or stop the ingest pipeline as soon as the gallery is
        // recreated, and a transfer that finishes in the background must still end the card state.
        // The session belongs to the process, not to this activity (docs/adr/0001):
        // a system-driven recreate must not tear down a healthy session, so only a real
        // exit releases the camera.
        cameraSessionLifecycle.onHostDestroyed(isFinishing, isChangingConfigurations)
        super.onDestroy()
    }

    /** Renders the process-owned transfer state and re-applies it whenever the host restarts. */
    private fun observeTransferStatus() {
        val app = application as App
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.transferStatus.collect { state -> renderTransferStatus(state) }
            }
        }
    }

    private fun renderTransferStatus(state: TransferStatusUiState) {
        if (!state.visible) {
            binding.transferStatusCard.visibility = View.GONE
            return
        }
        binding.transferStatusCard.visibility = View.VISIBLE
        binding.transferPercentText.text = getString(R.string.sync_transfer_percent, state.percent)
        binding.progressBar.progress = state.percent
    }

    /**
     * Reacts to photos `App` committed: dismisses the transfer card and reveals the newest one.
     *
     * Subscribing instead of installing a second `FileDownloadedListener` is what keeps the tethered
     * ingest single-owner — the listener had to move to `App` so a background sync still lands.
     */
    private fun renderUsbConnectionState(
        state: UsbPtpConnectionState,
        previousState: UsbPtpConnectionState?
    ) {
        when (state) {
            is UsbPtpConnectionState.Connected -> {
                if (previousState !is UsbPtpConnectionState.Connected) {
                    showInlineFeedback(getString(R.string.toast_device_connected))
                }
            }
            is UsbPtpConnectionState.Disconnected -> {
                (application as App).clearTransferActive()
                if (state.reason == "no_device" && previousState !is UsbPtpConnectionState.Disconnected) {
                    showInlineFeedback(getString(R.string.toast_no_usb_device))
                } else if (state.reason == "user_request" &&
                    previousState !is UsbPtpConnectionState.Disconnected
                ) {
                    showInlineFeedback(getString(R.string.feedback_camera_disconnected))
                }
            }
            is UsbPtpConnectionState.Error -> {
                (application as App).clearTransferActive()
                if (state.reason == "permission_denied") {
                    showInlineFeedback(getString(R.string.usb_permission_denied))
                } else if (state.reason == "camera_storage_unavailable") {
                    showInlineFeedback(getString(R.string.feedback_storage_unavailable))
                } else if (previousState !is UsbPtpConnectionState.Error) {
                    showInlineFeedback(getString(resolveConnectionErrorLabel(state.reason)))
                }
                Timber.w("USB connection error: reason=%s detail=%s", state.reason, state.detail)
            }
            is UsbPtpConnectionState.PermissionRequested,
            is UsbPtpConnectionState.Connecting,
            is UsbPtpConnectionState.Disconnecting,
            UsbPtpConnectionState.Idle -> Unit
        }
    }

    private fun createBitmapCache(divisor: Int): LruCache<String, Bitmap> {
        val maxMemKb = (Runtime.getRuntime().maxMemory() / 1024).toInt()
        val cacheSize = (maxMemKb / divisor).coerceAtLeast(1024)
        return object : LruCache<String, Bitmap>(cacheSize) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
        }
    }

    /**
     * Drops per-path cache entries whose photo is no longer present in the database.
     *
     * The bitmap caches are bounded [LruCache]s, but [jpegSourceInfoCache] is a plain
     * map, so it would keep one entry per imported path for the whole session without
     * this eviction.
     */
    private fun evictCachesForRemovedItems(currentItems: List<PhotoEntity>) {
        val livePaths = currentItems.mapTo(mutableSetOf()) { it.path }
        val removed = jpegSourceInfoCache.keys.filter { it !in livePaths }
        removed.forEach { originalPreviewCache.remove(it) }
        jpegSourceInfoCache.keys.retainAll(livePaths)
        if (currentItems.isEmpty()) originalPreviewCache.clear()
    }

    private fun ensurePhotoForPosition(path: String, position: Int) {
        val isCurrentPage = position == binding.viewPager.currentItem
        if (shouldLoadThumbnail(isCurrentPage, isRawPath(path))) {
            ensureThumbnail(path)
        }
        // The full preview is only decoded for the page on screen; pager settling
        // still reports the outgoing position, so neighbours stay thumbnail-only.
        if (isCurrentPage) {
            ensureFullPreview(path)
        }
    }

    private fun prefetchAround(position: Int) {
        val current = adapter.getItem(position) ?: return
        ensureThumbnail(current.path)

        val previous = adapter.getItem(position - 1)
        val next = adapter.getItem(position + 1)
        previous?.takeUnless { isRawPath(it.path) }?.let { ensureThumbnail(it.path) }
        next?.takeUnless { isRawPath(it.path) }?.let { ensureThumbnail(it.path) }
    }

    private fun getJpegSourceInfo(path: String): JpegSourceInfo? {
        if (!isJpegPath(path)) return null
        jpegSourceInfoCache[path]?.let { return it }
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) return null
        return JpegSourceInfo(options.outWidth, options.outHeight).also {
            jpegSourceInfoCache[path] = it
        }
    }

    private fun isJpegPath(path: String): Boolean {
        return ExtensionUtils.isJpegExtension(ExtensionUtils.fileExtension(path))
    }

    private fun isRawPath(path: String): Boolean {
        return ExtensionUtils.isRawExtension(ExtensionUtils.fileExtension(path))
    }

    /**
     * Resolves where a preview decode should read from.
     *
     * Must be called where the adapter list and [editedPhotoMap] are consistent (the main
     * thread); the decode coroutine then works from this immutable snapshot only.
     */
    private fun snapshotPreviewDecodeSource(path: String): PreviewDecodeSource {
        val decision = previewDisplayDecisionForPath(path)
        return PreviewDecodeSource(
            path = path,
            previewOverridePath = decision?.previewPath,
            isPreviewUnavailable = decision?.source == PreviewDisplaySource.UNAVAILABLE
        )
    }

    private fun ensureThumbnail(path: String) {
        val source = snapshotPreviewDecodeSource(path)
        if (source.isPreviewUnavailable) {
            // The record owns this page: decoding the original would be exactly the fallback the
            // edit is meant to hide, and cached bitmaps predate the current record.
            discardCachedPreview(path)
            return
        }
        if (thumbnailCache.get(path) != null || fullBitmapCache.get(path) != null) return
        val task = thumbnailDecodes.begin(path) ?: return
        val isRaw = isRawPath(path)
        val dispatcher = if (isRaw) rawThumbnailDispatcher else Dispatchers.IO
        lifecycleScope.launch(dispatcher) {
            try {
                if (isRaw) {
                    Timber.d("start RAW thumbnail decode: %s", path)
                }
                val bitmap = decodeThumbnailBitmap(source) ?: return@launch
                if (isRaw) {
                    Timber.d("decoded RAW thumbnail bitmap %dx%d: %s", bitmap.width, bitmap.height, path)
                }
                withContext(Dispatchers.Main) {
                    val published = thumbnailDecodes.publishIfCurrent(task) {
                        thumbnailCache.put(path, bitmap)
                    }
                    if (!published) return@withContext
                    adapter.notifyPathChanged(path)
                    filmstripAdapter.notifyPathChanged(path)
                    if (infoDrawerOpen && infoTargetPath == path) {
                        renderInfoDrawer()
                    }
                }
            } finally {
                thumbnailDecodes.release(task)
            }
        }
    }

    private fun ensureFullPreview(path: String) {
        val source = snapshotPreviewDecodeSource(path)
        if (source.isPreviewUnavailable) {
            discardCachedPreview(path)
            return
        }
        if (fullBitmapCache.get(path) != null) return
        if (isRawPath(path) && source.previewOverridePath == null) return
        val task = fullPreviewDecodes.begin(path) ?: return
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val bitmap = decodeFullPreviewBitmap(source) ?: return@launch
                withContext(Dispatchers.Main) {
                    val published = fullPreviewDecodes.publishIfCurrent(task) {
                        fullBitmapCache.put(path, bitmap)
                    }
                    if (published) adapter.notifyPathChanged(path)
                }
            } finally {
                fullPreviewDecodes.release(task)
            }
        }
    }

    private fun decodeThumbnailBitmap(source: PreviewDecodeSource): Bitmap? {
        if (source.isPreviewUnavailable) return null
        val previewOverride = source.previewOverridePath
        if (previewOverride != null) {
            return decodeSampledBitmap(previewOverride, THUMBNAIL_MAX_EDGE_PX)
        }
        val path = source.path
        val ext = ExtensionUtils.fileExtension(path)
        return try {
            when {
                ExtensionUtils.isRawExtension(ext) -> {
                    val bmp = RawWrapper.decodeThumbnailBitmap(path, RAW_PREVIEW_MAX_EDGE_PX)
                    if (bmp == null) Timber.w("RAW thumbnail decode returned null: %s", path)
                    bmp
                }
                ExtensionUtils.isJpegExtension(ext) -> decodeSampledBitmap(path, THUMBNAIL_MAX_EDGE_PX)
                else -> {
                    Timber.w("unknown extension for thumbnail: ext=%s path=%s", ext, path)
                    null
                }
            }
        } catch (error: LinkageError) {
            Timber.w(error, "Native RAW thumbnail decode unavailable for path=%s", path)
            null
        } catch (e: Exception) {
            Timber.w(e, "decodeThumbnailBitmap failed for path=%s", path)
            null
        }
    }

    private fun decodeFullPreviewBitmap(source: PreviewDecodeSource): Bitmap? {
        if (source.isPreviewUnavailable) return null
        val previewOverride = source.previewOverridePath
        if (previewOverride != null) {
            val targetEdge = (previewLongEdgePx * FULL_PREVIEW_SCALE_FACTOR)
                .coerceAtMost(FULL_PREVIEW_MAX_EDGE_PX)
            return decodeSampledBitmap(previewOverride, targetEdge)
        }
        val path = source.path
        val ext = ExtensionUtils.fileExtension(path)
        return try {
            when {
                ExtensionUtils.isRawExtension(ext) -> RawWrapper.decodeThumbnailBitmap(path)
                ExtensionUtils.isJpegExtension(ext) -> {
                    val targetEdge = (previewLongEdgePx * FULL_PREVIEW_SCALE_FACTOR)
                        .coerceAtMost(FULL_PREVIEW_MAX_EDGE_PX)
                    decodeSampledBitmap(path, targetEdge)
                }
                else -> null
            }
        } catch (error: LinkageError) {
            Timber.w(error, "Native RAW full preview decode unavailable for path=%s", path)
            null
        } catch (e: Exception) {
            Timber.w(e, "decodeFullPreviewBitmap failed for path=%s", path)
            null
        }
    }

    private fun openEditorForCurrentPhoto() {
        if (adapter.itemCount == 0) return
        darkroom.cancelPendingApply()
        val index = binding.viewPager.currentItem.coerceIn(0, adapter.itemCount - 1)
        val entity = adapter.getItem(index) ?: return
        val args = EditorLaunchArgs(
            photoId = entity.id,
            sourcePath = entity.path,
            displayName = entity.name,
            isRaw = isRawPath(entity.path)
        )
        editorLauncher.launch(EditorActivity.createIntent(this, args))
    }

    /** Display decision for the library photo at [path], or `null` when it is not in the pager. */
    private fun previewDisplayDecisionForPath(path: String): PreviewDisplayDecision? =
        entityForPath(path)?.let { entity ->
            resolvePreviewDisplayDecision(entity, editedPhotoMap)
        }

    private fun entityForPath(path: String): PhotoEntity? {
        val index = adapter.indexOfPath(path)
        return if (index >= 0) adapter.getItem(index) else null
    }

    /**
     * Read state for one page.
     *
     * An unavailable preview must not read the bitmap caches: they may still hold the original or
     * a pre-edit preview decoded before the record changed. The explicit flag makes the pager clear
     * its surface and show the recovery message instead of either stale image.
     */
    private fun renderStateForPath(path: String): PhotoRenderState {
        val decision = previewDisplayDecisionForPath(path)
        // The record itself is the version source: it changes when an edit is saved, reset, or its
        // preview file is lost, and it stays equal across the decodes of one unchanged edit.
        val contentVersion = decision?.let(::resolvePhotoContentVersion)
            ?: PhotoContentVersion.Unspecified
        if (decision?.source == PreviewDisplaySource.UNAVAILABLE) {
            discardCachedPreview(path)
            return PhotoRenderState(
                thumbnail = null,
                full = null,
                isPreviewUnavailable = true,
                contentVersion = contentVersion
            )
        }
        return PhotoRenderState(
            thumbnail = thumbnailCache.get(path),
            full = fullBitmapCache.get(path),
            contentVersion = contentVersion
        )
    }

    private fun cachedThumbnailForPath(path: String): Bitmap? {
        if (previewDisplayDecisionForPath(path)?.source == PreviewDisplaySource.UNAVAILABLE) {
            discardCachedPreview(path)
            return null
        }
        return thumbnailCache.get(path)
    }

    private fun discardCachedPreview(path: String) {
        discardPreviewArtifacts(
            path = path,
            thumbnailDecodes = thumbnailDecodes,
            fullPreviewDecodes = fullPreviewDecodes,
            thumbnailCache = thumbnailCache,
            fullCache = fullBitmapCache
        )
    }

    private fun findPathByPhotoId(photoId: Long): String? {
        for (i in 0 until adapter.itemCount) {
            val item = adapter.getItem(i)
            if (item != null && item.id == photoId) return item.path
        }
        return null
    }

    private fun invalidateCachedBitmapsForPath(path: String) {
        // Revoking the decodes first makes every already running decode for this path stale: it
        // can neither publish its bitmap nor release the marker of the decode started below.
        thumbnailDecodes.invalidate(path)
        fullPreviewDecodes.invalidate(path)
        thumbnailCache.remove(path)
        fullBitmapCache.remove(path)
        originalPreviewCache.remove(path)
        jpegSourceInfoCache.remove(path)
        val idx = adapter.indexOfPath(path)
        if (idx >= 0) {
            ensurePhotoForPosition(path, idx)
        }
        adapter.notifyPathChanged(path)
        filmstripAdapter.notifyPathChanged(path)
        renderPhotoChrome()
    }

    private fun decodeSampledBitmap(path: String, targetLongEdge: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val srcLongEdge = maxOf(bounds.outWidth, bounds.outHeight)
        val scale = targetLongEdge.coerceAtLeast(1).toFloat() / srcLongEdge.toFloat()
        val reqWidth = (bounds.outWidth * scale).roundToInt().coerceAtLeast(1)
        val reqHeight = (bounds.outHeight * scale).roundToInt().coerceAtLeast(1)
        val options = BitmapFactory.Options().apply {
            inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, reqWidth, reqHeight)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return try {
            BitmapFactory.decodeFile(path, options)
        } catch (oom: OutOfMemoryError) {
            Timber.w(oom, "decodeSampledBitmap OOM for path=%s", path)
            null
        }
    }

    /**
     * Decodes the *original* pixels a press-and-hold compare shows.
     *
     * The pager normally displays the graded preview, so this deliberately bypasses
     * [snapshotPreviewDecodeSource] and reads the source file at the same preview resolution.
     * Blocking: called from an IO coroutine by
     * [cn.devcxl.photosync.gallery.BeforeAfterCompareController].
     */
    private fun decodeOriginalPreview(path: String): Bitmap? {
        val ext = ExtensionUtils.fileExtension(path)
        return try {
            when {
                ExtensionUtils.isRawExtension(ext) -> RawWrapper.decodeThumbnailBitmap(path)
                ExtensionUtils.isJpegExtension(ext) -> {
                    val targetEdge = (previewLongEdgePx * FULL_PREVIEW_SCALE_FACTOR)
                        .coerceAtMost(FULL_PREVIEW_MAX_EDGE_PX)
                    decodeSampledBitmap(path, targetEdge)
                }
                else -> null
            }
        } catch (oom: OutOfMemoryError) {
            Timber.w(oom, "decodeOriginalPreview OOM for path=%s", path)
            null
        } catch (error: LinkageError) {
            Timber.w(error, "Native RAW compare decode unavailable for path=%s", path)
            null
        }
    }

    private fun invalidatePreviewCachesForDelete(path: String) {
        thumbnailDecodes.invalidate(path)
        fullPreviewDecodes.invalidate(path)
        thumbnailCache.remove(path)
        fullBitmapCache.remove(path)
        jpegSourceInfoCache.remove(path)
    }

    @Suppress("DEPRECATION")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        exportController.onRequestPermissionsResult(requestCode, grantResults)
    }

}

@VisibleForTesting
internal fun shouldLoadThumbnail(isCurrentPage: Boolean, isRaw: Boolean): Boolean {
    return isCurrentPage || !isRaw
}

@VisibleForTesting
internal fun calculateInSampleSize(
    srcWidth: Int,
    srcHeight: Int,
    reqWidth: Int,
    reqHeight: Int
): Int {
    if (srcWidth <= 0 || srcHeight <= 0) return 1
    if (reqWidth <= 0 || reqHeight <= 0) return 1

    var inSampleSize = 1
    if (srcHeight > reqHeight || srcWidth > reqWidth) {
        val halfHeight = srcHeight / 2
        val halfWidth = srcWidth / 2

        while (halfHeight / inSampleSize >= reqHeight &&
            halfWidth / inSampleSize >= reqWidth
        ) {
            inSampleSize *= 2
        }
    }
    return inSampleSize.coerceAtLeast(1)
}
