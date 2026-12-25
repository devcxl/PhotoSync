package cn.devcxl.photosync.editor.ui.workspace

import java.io.InputStream

import android.os.SystemClock
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View

import androidx.appcompat.view.ContextThemeWrapper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.domain.BaseLook
import cn.devcxl.photosync.editor.domain.CropRect
import cn.devcxl.photosync.editor.render.CanvasLetterbox
import cn.devcxl.photosync.editor.ui.EditorTestWindow
import cn.devcxl.photosync.editor.ui.gesture.EditorGroup
import cn.devcxl.photosync.editor.ui.gesture.EditorTool
import cn.devcxl.photosync.editor.ui.widgets.CropOverlayView
import cn.devcxl.photosync.editor.vision.AiModelCatalog

/**
 * Seam under test: [EditorWorkspaceController] + [EditorModalArbiter] + fake presenter/host/IME on
 * the real landscape layout. Covers ticket #77: the approved application modals share one slot,
 * later requests are ignored (not queued/stacked), modal opening cancels gestures and compare,
 * blocks background input with a scrim without recomputing layout, Back priority and focus restore,
 * configuration retention, and the never-restore-after-process-death policy.
 *
 * No GL renderer, MediaPipe/ONNX session, database or real dialog is started.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi")
class EditorModalArbitrationTest {

    private lateinit var binding: ActivityEditorBinding
    private lateinit var host: RecordingHost
    private lateinit var presenter: FakeModalPresenter
    private lateinit var ime: FakeImeController
    private lateinit var controller: EditorWorkspaceController
    private lateinit var testWindow: EditorTestWindow
    private var windowWidthDp = 800f
    private var windowHeightDp = 360f

    private val density: Float
        get() = binding.root.resources.displayMetrics.density

    @Before
    fun setUp() {
        val application = RuntimeEnvironment.getApplication()
        val context = ContextThemeWrapper(
            application,
            androidx.appcompat.R.style.Theme_AppCompat_NoActionBar
        )
        binding = ActivityEditorBinding.inflate(LayoutInflater.from(context))
        testWindow = EditorTestWindow()
        testWindow.attach(binding.root)
        host = RecordingHost()
        presenter = FakeModalPresenter()
        ime = FakeImeController()
        controller = EditorWorkspaceController(
            binding = binding,
            host = host,
            imeController = ime,
            modalPresenter = presenter
        )
    }

    @After
    fun tearDown() {
        testWindow.close()
    }

    @Test
    fun shouldAllowOnlyTheApprovedKindsThroughOneSlot_andReopenAfterClose() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)

        assertEquals(
            listOf(
                EditorModalKind.CLOUD_CONSENT,
                EditorModalKind.CLOUD_GEOMETRY_CONFLICT,
                EditorModalKind.PRESET_NAME_INPUT,
                EditorModalKind.AI_MODEL_INSTALL,
                EditorModalKind.CLOUD_AUTO_TETHER_CONSENT
            ),
            EditorModalKind.values().toList()
        )

        val requests = listOf(
            EditorModalRequest.CloudConsent(onAccept = {}),
            EditorModalRequest.CloudGeometryConflict(onRemoveLayer = {}, onCancel = {}),
            EditorModalRequest.PresetNameInput(
                titleRes = R.string.editor_preset_save_title,
                initialName = null,
                onConfirm = {}
            ),
            EditorModalRequest.AiModelInstall(
                spec = AiModelCatalog.MODNET_PORTRAIT,
                onDownload = {},
                onImport = {}
            ),
            EditorModalRequest.CloudAutoTetherConsent(onAccept = {}, onCancel = {})
        )

        requests.forEach { request ->
            assertTrue(controller.requestModal(request))
            assertTrue(controller.isModalActive)
            assertEquals(request.kind, controller.activeModalKind)
            assertEquals(View.VISIBLE, binding.editorModalScrim.visibility)
            assertSame(request, presenter.latestRequest)

            presenter.completeLatest()

            assertFalse(controller.isModalActive)
            assertNull(controller.activeModalKind)
            assertEquals(View.GONE, binding.editorModalScrim.visibility)
        }
        assertEquals(5, presenter.requests.size)
    }

    @Test
    fun shouldIgnoreDuplicateAndConcurrentRequestsWithoutQueueingOrStacking() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)
        var consentAcceptCount = 0
        val first = EditorModalRequest.CloudConsent(onAccept = { consentAcceptCount++ })
        assertTrue(controller.requestModal(first))
        assertTrue(controller.isModalActive)
        assertEquals(View.VISIBLE, binding.editorModalScrim.visibility)

        val attempts = listOf(
            EditorModalRequest.CloudConsent(onAccept = {}),
            EditorModalRequest.CloudGeometryConflict(onRemoveLayer = {}, onCancel = {}),
            EditorModalRequest.PresetNameInput(
                titleRes = R.string.editor_preset_save_title,
                initialName = null,
                onConfirm = {}
            ),
            EditorModalRequest.AiModelInstall(
                spec = AiModelCatalog.MODNET_PORTRAIT,
                onDownload = {},
                onImport = {}
            )
        )
        attempts.forEach { assertFalse(controller.requestModal(it)) }

        assertEquals(1, presenter.requests.size)
        assertEquals(EditorModalKind.CLOUD_CONSENT, controller.activeModalKind)
        assertEquals(0, consentAcceptCount)

        presenter.completeLatest()

        assertFalse(controller.isModalActive)
        // Ignored requests must not be queued and replayed after the active modal closes.
        assertEquals(1, presenter.requests.size)
        assertEquals(0, consentAcceptCount)

        val next = EditorModalRequest.CloudGeometryConflict(onRemoveLayer = {}, onCancel = {})
        assertTrue(controller.requestModal(next))
        assertEquals(2, presenter.requests.size)
        assertEquals(EditorModalKind.CLOUD_GEOMETRY_CONFLICT, controller.activeModalKind)
    }

    @Test
    fun shouldIgnoreModalRequestedFromInsideConfirmCallback_thenReleaseAfterDismiss() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)
        var nestedResult: Boolean? = null
        val consent = EditorModalRequest.CloudConsent(
            onAccept = {
                nestedResult = controller.requestModal(
                    EditorModalRequest.PresetNameInput(
                        titleRes = R.string.editor_preset_save_title,
                        initialName = null,
                        onConfirm = {}
                    )
                )
            }
        )
        assertTrue(controller.requestModal(consent))

        presenter.acceptLatest()

        assertEquals(false, nestedResult)
        assertEquals(1, presenter.requests.size)
        assertFalse(controller.isModalActive)
        assertTrue(
            controller.requestModal(
                EditorModalRequest.PresetNameInput(
                    titleRes = R.string.editor_preset_save_title,
                    initialName = null,
                    onConfirm = {}
                )
            )
        )
        assertEquals(2, presenter.requests.size)
    }

    @Test
    fun shouldReleaseSlotOnBackCancelAndConfirmForEveryKind() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)

        // Back/cancel handle path.
        assertTrue(
            controller.requestModal(
                EditorModalRequest.CloudGeometryConflict(
                    onRemoveLayer = {},
                    onCancel = {}
                )
            )
        )
        assertTrue(controller.handleBackPressed())
        assertFalse(controller.isModalActive)
        assertTrue(
            controller.requestModal(
                EditorModalRequest.PresetNameInput(
                    titleRes = R.string.editor_preset_rename_title,
                    initialName = "Old",
                    onConfirm = {}
                )
            )
        )
        assertTrue(controller.handleBackPressed())
        assertFalse(controller.isModalActive)

        // Confirm path releases and the next request can open.
        var confirmed: String? = null
        assertTrue(
            controller.requestModal(
                EditorModalRequest.PresetNameInput(
                    titleRes = R.string.editor_preset_save_title,
                    initialName = "Old",
                    onConfirm = { confirmed = it }
                )
            )
        )
        presenter.confirmLatest("New Name")
        assertEquals("New Name", confirmed)
        assertFalse(controller.isModalActive)
        assertTrue(
            controller.requestModal(
                EditorModalRequest.CloudConsent(onAccept = {})
            )
        )
        assertEquals(EditorModalKind.CLOUD_CONSENT, controller.activeModalKind)
    }

    @Test
    fun shouldNotAcceptOrSendCloudRequest_whenConsentIsCancelled() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)
        var accepted = 0
        var sent = 0
        val request = EditorModalRequest.CloudConsent(
            onAccept = {
                accepted++
                sent++
            }
        )
        assertTrue(controller.requestModal(request))

        // Cancel/close path: presenter handle dismissal (Back/cancel) invokes no accept callback.
        assertTrue(controller.handleBackPressed())

        assertEquals(0, accepted)
        assertEquals(0, sent)
        assertFalse(controller.isModalActive)
    }

    @Test
    fun shouldCancelInFlightCanvasGestureAndCompare_whenModalOpens() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)
        controller.selectCategory(EditorGroup.GEOMETRY)
        controller.selectTool(EditorTool.CROP)
        controller.setDrawerExpanded(true)
        layoutRoot(800f, 360f)
        controller.updateWindowMetrics(800f, 360f)
        binding.drawerScroll.scrollTo(0, 64)
        val scrollBefore = binding.drawerScroll.scrollY

        binding.cropOverlayView.apply {
            visibility = View.VISIBLE
            frameAspect = 1.5f
            tool = EditorTool.CROP
            group = EditorGroup.GEOMETRY
            cropRect = CropRect(0.2f, 0.2f, 0.8f, 0.8f)
        }
        val listener = RecordingCropListener()
        binding.cropOverlayView.listener = listener
        val rect = controller.canvasRectPx
        val image = CanvasLetterbox.imageRect(
            rect,
            1.5f,
            controller.canvasTransform.scale,
            controller.canvasTransform.offsetX,
            controller.canvasTransform.offsetY
        )
        val localX = image.x + 0.2f * image.width - rect.x
        val localY = image.y + 0.2f * image.height - rect.y
        assertTrue(dispatchCropTouch(MotionEvent.ACTION_DOWN, localX, localY))
        assertTrue(dispatchCropTouch(MotionEvent.ACTION_MOVE, localX + 0.1f * image.width, localY))
        assertEquals(1, listener.changes.size)
        assertEquals(0, listener.finished)

        // Simulate a held compare in progress before the modal request arrives.
        controller.setComparing(true)
        assertTrue(controller.statusSlot.isComparing)
        host.clear()

        val layoutBefore = controller.currentLayout
        val rectBefore = controller.canvasRectPx
        val transformBefore = controller.canvasTransform
        assertTrue(
            controller.requestModal(
                EditorModalRequest.CloudConsent(onAccept = {})
            )
        )

        assertEquals("handle drag must seal on modal open", 1, listener.finished)
        val changesAfterCancel = listener.changes.toList()
        assertFalse(
            "stale touch sequence must be ignored while modal owns input",
            dispatchCropTouch(MotionEvent.ACTION_MOVE, localX + 0.2f * image.width, localY)
        )
        assertEquals(changesAfterCancel, listener.changes)
        assertEquals(1, listener.finished)

        assertFalse(controller.statusSlot.isComparing)
        assertFalse(controller.statusSlot.content == EditorStatusSlotContent.COMPARE)
        assertTrue("compare must restore After", host.compareEvents.lastOrNull() == false)
        assertEquals(layoutBefore, controller.currentLayout)
        assertEquals(rectBefore, controller.canvasRectPx)
        assertEquals(transformBefore, controller.canvasTransform)
        assertTrue("modal must not recompute layout", host.layouts.isEmpty())
        assertEquals(EditorGroup.GEOMETRY, controller.selectedGroup)
        assertEquals(EditorTool.CROP, controller.selectedTool)
        assertTrue(controller.isDrawerExpanded)
        assertEquals(scrollBefore, binding.drawerScroll.scrollY)
        assertTrue(host.categorySelections.isEmpty())
        assertTrue(host.toolSelections.isEmpty())
        assertTrue(host.drawerEvents.isEmpty())
        assertEquals(0, host.undoRequests)
        assertEquals(0, host.redoRequests)
    }

    @Test
    fun shouldBlockCanvasDrawerAndTopBarInputAndKeepCenteredMaskWithoutRelayout() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)
        controller.setDrawerExpanded(true)
        layoutRoot(800f, 360f)
        controller.updateWindowMetrics(800f, 360f)
        host.clear()
        val layoutBefore = controller.currentLayout
        val rectBefore = controller.canvasRectPx
        val scrollBefore = binding.drawerScroll.scrollY

        assertTrue(
            controller.requestModal(
                EditorModalRequest.PresetNameInput(
                    titleRes = R.string.editor_preset_save_title,
                    initialName = null,
                    onConfirm = {}
                )
            )
        )
        host.compareEvents.clear()
        assertEquals(View.VISIBLE, binding.editorModalScrim.visibility)
        assertTrue(binding.editorModalScrim.isClickable)
        assertTrue(binding.editorModalScrim.isFocusable)
        assertEquals(layoutBefore, controller.currentLayout)
        assertEquals(rectBefore, controller.canvasRectPx)
        assertTrue(host.layouts.isEmpty())
        assertTrue(controller.isDrawerExpanded)
        assertEquals(scrollBefore, binding.drawerScroll.scrollY)

        // Top bar, rail and drawer close controls must ignore input while the modal is active.
        binding.btnUndo.performClick()
        binding.btnRedo.performClick()
        binding.btnExport.performClick()
        binding.btnDone.performClick()
        binding.railColor.performClick()
        binding.btnDrawerClose.performClick()
        controller.toggleDrawer()
        controller.selectTool(EditorTool.HSL)
        dispatchCompareTouch(MotionEvent.ACTION_DOWN, binding.btnCompare)
        dispatchCompareTouch(MotionEvent.ACTION_UP, binding.btnCompare)

        assertEquals(0, host.undoRequests)
        assertEquals(0, host.redoRequests)
        assertEquals(0, host.exportRequests)
        assertEquals(0, host.saveRequests)
        assertTrue(host.compareEvents.isEmpty())
        assertEquals(EditorGroup.TONE, controller.selectedGroup)
        assertEquals(EditorTool.EXPOSURE, controller.selectedTool)
        assertTrue(controller.isDrawerExpanded)
        assertTrue(host.categorySelections.isEmpty())
        assertTrue(host.toolSelections.isEmpty())
        assertTrue(host.drawerEvents.isEmpty())
        assertTrue(host.layouts.isEmpty())
        assertEquals(layoutBefore, controller.currentLayout)
        assertEquals(rectBefore, controller.canvasRectPx)
        assertTrue(host.compareEvents.none { it })
        assertFalse(controller.statusSlot.isComparing)

        presenter.completeLatest()
        assertEquals(View.GONE, binding.editorModalScrim.visibility)
        binding.btnUndo.performClick()
        assertEquals(1, host.undoRequests)
    }

    @Test
    fun shouldInterceptCanvasTouchesWithTheModalScrimWhileActive() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)
        layoutRoot(800f, 360f)
        controller.updateWindowMetrics(800f, 360f)
        val listener = RecordingCropListener()
        binding.cropOverlayView.apply {
            visibility = View.VISIBLE
            frameAspect = 1.5f
            group = EditorGroup.GEOMETRY
            tool = EditorTool.CROP
            cropRect = CropRect(0.2f, 0.2f, 0.8f, 0.8f)
            this.listener = listener
        }

        assertTrue(
            controller.requestModal(
                EditorModalRequest.CloudConsent(onAccept = {})
            )
        )
        layoutRoot(800f, 360f)

        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 200f, 150f, 0)
        val move = MotionEvent.obtain(now, now + 10, MotionEvent.ACTION_MOVE, 240f, 150f, 0)
        val up = MotionEvent.obtain(now, now + 20, MotionEvent.ACTION_UP, 240f, 150f, 0)
        try {
            assertTrue(binding.root.dispatchTouchEvent(down))
            assertTrue(binding.root.dispatchTouchEvent(move))
            assertTrue(binding.root.dispatchTouchEvent(up))
        } finally {
            down.recycle()
            move.recycle()
            up.recycle()
        }
        assertTrue("canvas overlay must not receive modal-period touches", listener.changes.isEmpty())
        assertEquals(0, listener.finished)
    }

    @Test
    fun shouldPrioritizeImeThenModalThenDrawerThenExit_andRestoreFocusToTrigger() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)
        controller.setDrawerExpanded(true)
        layoutRoot(800f, 360f)
        controller.updateWindowMetrics(800f, 360f)

        binding.btnExport.isFocusableInTouchMode = true
        assertTrue(binding.btnExport.requestFocus())
        assertSame(binding.btnExport, binding.root.findFocus())

        val request = EditorModalRequest.CloudConsent(onAccept = {})
        assertTrue(controller.requestModal(request, trigger = binding.btnExport))
        assertTrue(controller.isModalActive)
        assertTrue(controller.isDrawerExpanded)
        // Background focus is released while the modal owns focus.
        assertFalse(binding.btnExport.isFocused)

        ime.visible = true
        assertTrue(controller.handleBackPressed())
        assertEquals(1, ime.hideCalls)
        assertFalse(ime.visible)
        assertTrue(controller.isModalActive)
        assertTrue(controller.isDrawerExpanded)

        assertTrue(controller.handleBackPressed())
        assertFalse(controller.isModalActive)
        assertTrue("modal closes before the drawer", controller.isDrawerExpanded)
        assertSame(binding.btnExport, binding.root.findFocus())

        assertTrue(controller.handleBackPressed())
        assertFalse(controller.isDrawerExpanded)
        assertFalse(controller.handleBackPressed())
    }

    @Test
    fun shouldKeepModalAndDraftInputAcrossConfigurationChanges_andDeferBackgroundLayout() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)
        layoutRoot(800f, 360f)
        controller.updateWindowMetrics(800f, 360f)
        host.clear()
        val layoutBefore = controller.currentLayout

        var confirmed: String? = null
        assertTrue(
            controller.requestModal(
                EditorModalRequest.PresetNameInput(
                    titleRes = R.string.editor_preset_save_title,
                    initialName = "Draft Name",
                    onConfirm = { confirmed = it }
                )
            )
        )
        assertEquals(EditorModalKind.PRESET_NAME_INPUT, controller.activeModalKind)

        controller.updateWindowMetrics(1024f, 640f)
        controller.onConfigurationChanged()

        assertEquals(EditorModalKind.PRESET_NAME_INPUT, controller.activeModalKind)
        assertEquals(View.VISIBLE, binding.editorModalScrim.visibility)
        assertEquals("modal must stay on the pre-resize frame", layoutBefore, controller.currentLayout)
        assertTrue("background must not recompute layout while modal is open", host.layouts.isEmpty())
        assertEquals("Draft Name", presenter.latestRequest?.let {
            (it as? EditorModalRequest.PresetNameInput)?.initialName
        })

        presenter.confirmLatest("Renamed Preset")
        assertEquals("Renamed Preset", confirmed)
        assertFalse(controller.isModalActive)
        assertEquals(View.GONE, binding.editorModalScrim.visibility)
        // Deferred layout is applied once the modal is gone.
        assertEquals(1, host.layouts.size)
        assertEquals(EditorSizeTier.EXPANDED, checkNotNull(controller.currentLayout).tier)
    }

    @Test
    fun shouldNotRestoreModalOrDraftAfterProcessDeath_andPolicyDefaultsToNeverRestore() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)
        assertTrue(
            controller.requestModal(
                EditorModalRequest.AiModelInstall(
                    spec = AiModelCatalog.MODNET_PORTRAIT,
                    onDownload = {},
                    onImport = {},
                    onDismiss = {}
                )
            )
        )
        assertTrue(controller.isModalActive)
        assertNull(controller.modalRestorationPolicy.restoredRequest())
        assertNull(EditorModalRestorationPolicy.NeverRestore.restoredRequest())

        val application = RuntimeEnvironment.getApplication()
        val context = ContextThemeWrapper(
            application,
            androidx.appcompat.R.style.Theme_AppCompat_NoActionBar
        )
        val freshBinding = ActivityEditorBinding.inflate(LayoutInflater.from(context))
        val freshPresenter = FakeModalPresenter()
        val fresh = EditorWorkspaceController(
            binding = freshBinding,
            host = RecordingHost(),
            imeController = FakeImeController(),
            modalPresenter = freshPresenter
        )
        fresh.bind()
        fresh.updateWindowMetrics(800f, 360f)

        assertFalse(fresh.isModalActive)
        assertNull(fresh.activeModalKind)
        assertEquals(View.GONE, freshBinding.editorModalScrim.visibility)
        assertTrue(freshPresenter.requests.isEmpty())
        assertNull(fresh.modalRestorationPolicy.restoredRequest())
    }

    @Test
    fun shouldReleaseActiveModalSlotAndSkipFocusRestore_whenDestroyed() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)
        layoutRoot(800f, 360f)
        binding.btnExport.isFocusableInTouchMode = true
        assertTrue(binding.btnExport.requestFocus())
        assertTrue(
            controller.requestModal(
                EditorModalRequest.CloudConsent(onAccept = {}),
                trigger = binding.btnExport
            )
        )
        assertTrue(controller.hasActiveModalHandle)
        assertFalse(binding.btnExport.isFocused)
        host.clear()

        controller.release()
        controller.release()

        assertTrue(controller.isReleased)
        assertFalse(controller.isModalActive)
        assertNull(controller.activeModalKind)
        assertFalse(controller.hasActiveModalHandle)
        assertEquals(1, presenter.releaseCount)
        assertEquals(View.GONE, binding.editorModalScrim.visibility)
        assertFalse(binding.btnExport.isFocused)

        // A late platform dismissal after destruction must be ignored without focus/layout work.
        presenter.completeLatest()
        ShadowLooper.idleMainLooper()

        assertFalse(controller.isModalActive)
        assertTrue(host.layouts.isEmpty())
        assertTrue(host.compareEvents.isEmpty())
        assertFalse(binding.btnExport.isFocused)
        val requestsBefore = presenter.requests.size
        assertFalse(controller.requestModal(EditorModalRequest.CloudConsent(onAccept = {})))
        assertEquals(requestsBefore, presenter.requests.size)
        assertFalse(controller.handleBackPressed())
    }

    @Test
    fun shouldCancelQueuedFocusRestoreCallback_whenReleased() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)
        layoutRoot(800f, 360f)
        binding.btnExport.isFocusableInTouchMode = true
        binding.btnDone.isFocusableInTouchMode = true
        assertTrue(binding.btnExport.requestFocus())

        assertTrue(
            controller.requestModal(
                EditorModalRequest.CloudConsent(onAccept = {}),
                trigger = binding.btnExport
            )
        )
        presenter.completeLatest()

        assertTrue(controller.isFocusRestorePending)
        assertSame(binding.btnExport, binding.root.findFocus())
        assertTrue(binding.btnDone.requestFocus())
        assertSame(binding.btnDone, binding.root.findFocus())

        controller.release()
        ShadowLooper.idleMainLooper()

        assertFalse(controller.isFocusRestorePending)
        assertSame(binding.btnDone, binding.root.findFocus())
        assertFalse(binding.btnExport.isFocused)
    }

    private fun dispatchCropTouch(action: Int, x: Float, y: Float): Boolean {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, x, y, 0)
        return try {
            binding.cropOverlayView.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun dispatchCompareTouch(action: Int, target: View) {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, 10f, 10f, 0)
        try {
            target.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun layoutRoot(widthDp: Float, heightDp: Float) {
        val widthPx = Math.round(widthDp * density)
        val heightPx = Math.round(heightDp * density)
        val widthSpec = View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
        binding.root.measure(widthSpec, heightSpec)
        binding.root.layout(0, 0, widthPx, heightPx)
    }

    private class FakeModalPresenter : EditorModalPresenter {
        val requests = mutableListOf<EditorModalRequest>()
        var latestRequest: EditorModalRequest? = null
            private set
        private var latestDismiss: (() -> Unit)? = null

        override fun show(
            request: EditorModalRequest,
            onDismissed: () -> Unit
        ): EditorModalHandle {
            requests += request
            latestRequest = request
            latestDismiss = onDismissed
            return object : EditorModalHandle {
                override fun dismiss() {
                    when (request) {
                        is EditorModalRequest.CloudGeometryConflict -> request.onCancel()
                        is EditorModalRequest.PresetNameInput -> request.onCancel()
                        else -> Unit
                    }
                    onDismissed()
                }
            }
        }

        fun completeLatest() {
            latestDismiss?.invoke()
        }

        fun acceptLatest() {
            val request = latestRequest as EditorModalRequest.CloudConsent
            request.onAccept()
            latestDismiss?.invoke()
        }

        fun confirmLatest(name: String) {
            val request = latestRequest as EditorModalRequest.PresetNameInput
            request.onConfirm(name)
            latestDismiss?.invoke()
        }

        var releaseCount = 0
            private set

        override fun release() {
            releaseCount++
        }
    }

    private class FakeImeController : EditorImeController {
        var visible: Boolean = false
        var hideCalls: Int = 0

        override fun isImeVisible(): Boolean = visible

        override fun hideIme() {
            hideCalls++
            visible = false
        }
    }

    private class RecordingCropListener : CropOverlayView.Listener {
        val changes = mutableListOf<CropRect>()
        var finished = 0

        override fun onCropChanged(rect: CropRect) {
            changes += rect
        }

        override fun onCropChangeFinished() {
            finished++
        }
    }

    private class RecordingHost : EditorWorkspaceHost {
        val layouts = mutableListOf<EditorWorkspaceLayout>()
        val categorySelections = mutableListOf<Pair<EditorGroup, EditorTool>>()
        val toolSelections = mutableListOf<EditorTool>()
        val drawerEvents = mutableListOf<Boolean>()
        val compareEvents = mutableListOf<Boolean>()
        var undoRequests = 0
        var redoRequests = 0
        var saveRequests = 0
        var exportRequests = 0

        fun clear() {
            layouts.clear()
            categorySelections.clear()
            toolSelections.clear()
            drawerEvents.clear()
            compareEvents.clear()
            undoRequests = 0
            redoRequests = 0
            saveRequests = 0
            exportRequests = 0
        }

        override fun applyWorkspaceLayout(layout: EditorWorkspaceLayout) {
            layouts += layout
        }

        override fun onCategorySelected(group: EditorGroup, tool: EditorTool) {
            categorySelections += group to tool
        }

        override fun onToolSelected(tool: EditorTool) {
            toolSelections += tool
        }

        override fun onDrawerExpandedChanged(expanded: Boolean) {
            drawerEvents += expanded
        }

        override fun onUndoRequested() {
            undoRequests++
        }

        override fun onRedoRequested() {
            redoRequests++
        }

        override fun onCompareChanged(comparing: Boolean) {
            compareEvents += comparing
        }

        override fun onBaseLookSelected(baseLook: BaseLook) = Unit

        override fun onSaveAndFinishRequested() {
            saveRequests++
        }

        override fun onExportRequested() {
            exportRequests++
        }

        override fun launchModelImport(importer: (InputStream) -> Unit) = Unit
    }
}
