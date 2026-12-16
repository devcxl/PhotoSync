package cn.devcxl.photosync.editor.ui.workspace

import java.io.InputStream

import android.os.SystemClock
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View

import androidx.appcompat.view.ContextThemeWrapper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.domain.BaseLook
import cn.devcxl.photosync.editor.domain.CropRect
import cn.devcxl.photosync.editor.render.CanvasLetterbox
import cn.devcxl.photosync.editor.render.CanvasRect
import cn.devcxl.photosync.editor.ui.gesture.CanvasTransform
import cn.devcxl.photosync.editor.ui.gesture.EditorGroup
import cn.devcxl.photosync.editor.ui.gesture.EditorTool
import cn.devcxl.photosync.editor.ui.widgets.CropOverlayView

/**
 * Seam under test: [EditorWorkspaceController] with the real landscape layout and a recording fake
 * host. Verifies resize continuity and the atomic update order (cancel gestures -> apply final
 * sizes and read rect -> update renderer transform/viewport -> update all four overlays -> single
 * redraw) without starting GL, MediaPipe or a database.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi")
class EditorCanvasResizeContinuityTest {

    private lateinit var binding: ActivityEditorBinding
    private lateinit var host: RecordingResizeHost
    private lateinit var controller: EditorWorkspaceController
    private var windowWidthDp: Float = 800f
    private var windowHeightDp: Float = 360f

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
        host = RecordingResizeHost(binding)
        controller = EditorWorkspaceController(binding, host)
    }

    @Test
    fun shouldPreserveRelativeZoomAndImageCenterAcrossDrawerWindowAndInsetsResizes() {
        controller.bind()
        applyMetrics(800f, 360f)
        val aspect = 1.5f
        host.previewAspect = aspect
        controller.onCanvasTransformChanged(CanvasTransform(scale = 2.5f, offsetX = 0.15f, offsetY = -0.12f))

        assertResizePreservesCenter("drawer open") { controller.setDrawerExpanded(true) }
        assertResizePreservesCenter("window + insets") {
            applyMetrics(
                1024f,
                640f,
                EditorWorkspaceInsets(left = 32f, top = 24f, right = 0f, bottom = 16f)
            )
        }
        assertResizePreservesCenter("drawer close") { controller.setDrawerExpanded(false) }
        assertResizePreservesCenter("drawer reopen") { controller.setDrawerExpanded(true) }

        // Fit scale + no pan must simply re-center on the new canvas.
        controller.onCanvasTransformChanged(CanvasTransform())
        host.clear()
        controller.setDrawerExpanded(false)
        assertEquals(CanvasTransform(), controller.canvasTransform)
        overlays().forEach { (name, overlay) ->
            assertEquals("$name fit transform", CanvasTransform(), overlay.canvasTransform)
        }
        assertSingleRedrawBatch()
    }

    @Test
    fun shouldNotResetOrCancel_whenCanvasRectIsUnchanged() {
        controller.bind()
        applyMetrics(800f, 360f)
        layoutRoot(800f, 360f)
        host.previewAspect = 1.5f
        val rect = controller.canvasRectPx
        val transform = CanvasTransform(scale = 2.5f, offsetX = 0.15f, offsetY = -0.12f)
        controller.onCanvasTransformChanged(transform)
        overlays().forEach { (_, overlay) -> overlay.applyCanvasGeometry(rect, transform) }

        host.clear()
        // Start a real crop handle drag so an unchanged rect callback must not cancel it.
        binding.cropOverlayView.apply {
            frameAspect = 1.5f
            tool = EditorTool.CROP
            group = EditorGroup.GEOMETRY
            cropRect = CropRect(0.2f, 0.2f, 0.8f, 0.8f)
        }
        val listener = RecordingCropListener()
        binding.cropOverlayView.listener = listener
        val image = CanvasLetterbox.imageRect(rect, 1.5f, transform.scale, transform.offsetX, transform.offsetY)
        val localX = image.x + 0.2f * image.width - rect.x
        val localY = image.y + 0.2f * image.height - rect.y
        assertTrue(dispatchTouch(MotionEvent.ACTION_DOWN, localX, localY))
        assertTrue(dispatchTouch(MotionEvent.ACTION_MOVE, localX + 0.1f * image.width, localY))
        assertEquals(1, listener.changes.size)
        assertEquals(0, listener.finished)

        // Repeated same-size callback and configuration callback with the same safe rect.
        applyMetrics(800f, 360f)
        controller.onConfigurationChanged()
        layoutRoot(800f, 360f)

        assertTrue("unchanged rect must not cancel/redraw", host.events.isEmpty())
        assertEquals(0, listener.finished)
        assertEquals(1, listener.changes.size)
        assertEquals(transform, controller.canvasTransform)
        overlays().forEach { (name, overlay) ->
            assertEquals("$name rect", rect, overlay.canvasRect)
            assertEquals("$name transform", transform, overlay.canvasTransform)
        }

        // The original touch sequence still owns the drag.
        assertTrue(dispatchTouch(MotionEvent.ACTION_MOVE, localX + 0.2f * image.width, localY))
        assertEquals(2, listener.changes.size)
    }

    @Test
    fun shouldKeepHiddenCanvasResizeUnchanged_whenSingleWindowDrawerWidthChanges() {
        controller.bind()
        applyMetrics(500f, 260f)
        controller.setDrawerExpanded(true)
        layoutRoot(windowWidthDp, windowHeightDp)
        assertTrue(controller.canvasRectPx.isEmpty)
        val hiddenRect = controller.canvasRectPx
        val transform = CanvasTransform(scale = 2.0f, offsetX = 0.1f, offsetY = -0.1f)
        controller.onCanvasTransformChanged(transform)
        overlays().forEach { (_, overlay) ->
            overlay.applyCanvasGeometry(overlay.canvasRect, transform)
        }
        host.clear()

        // Width-only change in single-window drawer state leaves the hidden rect identical.
        applyMetrics(540f, 260f)

        assertEquals(listOf("layout"), host.events)
        assertEquals(hiddenRect, controller.canvasRectPx)
        assertEquals(transform, controller.canvasTransform)
        overlays().forEach { (_, overlay) ->
            assertTrue(overlay.canvasRect.isEmpty)
            assertEquals(transform, overlay.canvasTransform)
        }
        assertEquals(0, host.redrawCount)
    }

    @Test
    fun shouldStaySafeInEmptyCanvasAndRecoverLastCenter_whenSingleWindowSwitches() {
        controller.bind()
        applyMetrics(500f, 260f)
        val visibleRect = controller.canvasRectPx
        assertFalse(visibleRect.isEmpty)
        val transform = CanvasTransform(scale = 2.5f, offsetX = 0.15f, offsetY = -0.12f)
        controller.onCanvasTransformChanged(transform)
        host.clear()

        controller.setDrawerExpanded(true)
        layoutRoot(windowWidthDp, windowHeightDp)
        assertTrue(controller.canvasRectPx.isEmpty)
        assertEquals("hiding the canvas must not reset zoom", transform, controller.canvasTransform)
        overlays().forEach { (_, overlay) ->
            assertTrue(overlay.canvasRect.isEmpty)
            assertEquals(transform, overlay.canvasTransform)
        }
        assertSingleRedrawBatch()

        // Resize while hidden: no divide-by-zero and transform survives.
        applyMetrics(480f, 280f)
        assertTrue(controller.canvasRectPx.isEmpty)
        assertEquals(transform, controller.canvasTransform)
        assertTrue(controller.canvasTransform.scale.isFinite())
        assertTrue(controller.canvasTransform.offsetX.isFinite())
        assertTrue(controller.canvasTransform.offsetY.isFinite())

        host.clear()
        controller.setDrawerExpanded(false)
        layoutRoot(windowWidthDp, windowHeightDp)
        val newRect = controller.canvasRectPx
        assertFalse(newRect.isEmpty)
        val expected = transform.resized(visibleRect, newRect, 1.5f)
        assertTransformEquals(expected, controller.canvasTransform)
        overlays().forEach { (_, overlay) ->
            assertEquals(newRect, overlay.canvasRect)
            assertTransformEquals(expected, overlay.canvasTransform)
        }
        assertSingleRedrawBatch()
        assertSameImageCenter(visibleRect, newRect, 1.5f, transform, controller.canvasTransform)
    }

    @Test
    fun shouldPreserveNavigationDrawerAndScrollState_whenCanvasResizes() {
        controller.bind()
        applyMetrics(800f, 360f)
        controller.selectCategory(EditorGroup.COLOR)
        controller.selectTool(EditorTool.HSL)
        controller.setDrawerExpanded(true)
        layoutRoot(windowWidthDp, windowHeightDp)
        host.clear()

        applyMetrics(1024f, 640f)

        assertEquals(EditorGroup.COLOR, controller.selectedGroup)
        assertEquals(EditorTool.HSL, controller.selectedTool)
        assertTrue(controller.isDrawerExpanded)
        assertTrue(host.categorySelections.isEmpty())
        assertTrue(host.toolSelections.isEmpty())
        assertTrue(host.drawerEvents.isEmpty())
    }

    @Test
    fun shouldApplyAtomicOrderAndSingleRedraw_whenCanvasRectChanges() {
        controller.bind()
        applyMetrics(800f, 360f)
        host.previewAspect = 1.5f
        controller.onCanvasTransformChanged(CanvasTransform(scale = 2.0f, offsetX = 0.1f, offsetY = -0.1f))
        host.clear()

        controller.setDrawerExpanded(true)
        layoutRoot(windowWidthDp, windowHeightDp)

        assertEquals(listOf("cancel", "layout", "rect", "transform", "redraw"), host.events)
        assertEquals(1, host.redrawCount)
        assertEquals(1, host.canvasRects.size)
        assertEquals(1, host.transforms.size)
        val newRect = controller.canvasRectPx
        assertEquals(1, host.overlaySnapshotsAtRedraw.size)
        val redrawOverlays = host.overlaySnapshotsAtRedraw.single()
        assertEquals(4, redrawOverlays.size)
        redrawOverlays.forEach { snapshot ->
            assertEquals(newRect, snapshot.rect)
            assertTransformEquals(controller.canvasTransform, snapshot.transform)
        }
        assertEquals(newRect.width.toInt(), binding.canvasContainer.layoutParams.width)
        assertEquals(newRect.height.toInt(), binding.canvasContainer.layoutParams.height)
    }

    private fun assertResizePreservesCenter(label: String, action: () -> Unit) {
        val oldRect = controller.canvasRectPx
        val oldTransform = controller.canvasTransform
        host.clear()
        action()
        layoutRoot(windowWidthDp, windowHeightDp)
        val newRect = controller.canvasRectPx
        val expected = oldTransform.resized(oldRect, newRect, host.previewAspect)
        assertTransformEquals(expected, controller.canvasTransform)
        overlays().forEach { (name, overlay) ->
            assertEquals("$label $name rect", newRect, overlay.canvasRect)
            assertTransformEquals(expected, overlay.canvasTransform, "$label $name transform")
        }
        assertSingleRedrawBatch(label)
        if (newRect != oldRect) {
            assertSameImageCenter(oldRect, newRect, host.previewAspect, oldTransform, controller.canvasTransform, label)
        }
    }

    private fun assertSingleRedrawBatch(label: String = "") {
        assertEquals("$label redraw count", 1, host.redrawCount)
        assertEquals("$label rect apply", 1, host.canvasRects.size)
        assertEquals("$label transform apply", 1, host.transforms.size)
        assertEquals(
            "$label event order",
            listOf("cancel", "layout", "rect", "transform", "redraw"),
            host.events
        )
        assertEquals("$label overlays aligned at redraw", 1, host.overlaySnapshotsAtRedraw.size)
    }

    private fun assertSameImageCenter(
        oldRect: CanvasRect,
        newRect: CanvasRect,
        aspect: Float,
        oldTransform: CanvasTransform,
        newTransform: CanvasTransform,
        label: String = ""
    ) {
        val oldImage = CanvasLetterbox.imageRect(
            oldRect,
            aspect,
            oldTransform.scale,
            oldTransform.offsetX,
            oldTransform.offsetY
        )
        val newImage = CanvasLetterbox.imageRect(
            newRect,
            aspect,
            newTransform.scale,
            newTransform.offsetX,
            newTransform.offsetY
        )
        val oldU = (oldRect.x + oldRect.width / 2f - oldImage.x) / oldImage.width
        val oldV = (oldRect.y + oldRect.height / 2f - oldImage.y) / oldImage.height
        val newU = (newRect.x + newRect.width / 2f - newImage.x) / newImage.width
        val newV = (newRect.y + newRect.height / 2f - newImage.y) / newImage.height
        assertEquals("$label center u", oldU, newU, 1e-3f)
        assertEquals("$label center v", oldV, newV, 1e-3f)
    }

    private fun assertTransformEquals(
        expected: CanvasTransform,
        actual: CanvasTransform,
        label: String = ""
    ) {
        assertEquals("$label scale", expected.scale, actual.scale, 1e-3f)
        assertEquals("$label offsetX", expected.offsetX, actual.offsetX, 1e-3f)
        assertEquals("$label offsetY", expected.offsetY, actual.offsetY, 1e-3f)
    }

    private fun overlays(): List<Pair<String, OverlayGeometry>> = listOf(
        "crop" to OverlayGeometry(
            binding.cropOverlayView,
            { binding.cropOverlayView.canvasRect },
            { binding.cropOverlayView.canvasTransform }
        ),
        "liquify" to OverlayGeometry(
            binding.liquifyBrushOverlayView,
            { binding.liquifyBrushOverlayView.canvasRect },
            { binding.liquifyBrushOverlayView.canvasTransform }
        ),
        "body" to OverlayGeometry(
            binding.bodyGuideOverlayView,
            { binding.bodyGuideOverlayView.canvasRect },
            { binding.bodyGuideOverlayView.canvasTransform }
        ),
        "inpaint" to OverlayGeometry(
            binding.inpaintBrushOverlayView,
            { binding.inpaintBrushOverlayView.canvasRect },
            { binding.inpaintBrushOverlayView.canvasTransform }
        )
    )

    private fun dispatchTouch(action: Int, x: Float, y: Float): Boolean {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, x, y, 0)
        return try {
            binding.cropOverlayView.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun applyMetrics(
        widthDp: Float,
        heightDp: Float,
        insets: EditorWorkspaceInsets = EditorWorkspaceInsets.None
    ) {
        windowWidthDp = widthDp
        windowHeightDp = heightDp
        controller.updateWindowMetrics(widthDp, heightDp, insets)
    }

    private fun layoutRoot(widthDp: Float, heightDp: Float) {
        listOf(
            binding.cropOverlayView,
            binding.liquifyBrushOverlayView,
            binding.bodyGuideOverlayView,
            binding.inpaintBrushOverlayView
        ).forEach { it.visibility = View.VISIBLE }
        val widthPx = px(widthDp)
        val heightPx = px(heightDp)
        val widthSpec = View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
        binding.root.measure(widthSpec, heightSpec)
        binding.root.layout(0, 0, widthPx, heightPx)
    }

    private fun px(dp: Float): Int = Math.round(dp * density)

    private data class OverlayGeometry(
        val view: View,
        val rect: () -> CanvasRect,
        val transform: () -> CanvasTransform
    ) {
        val canvasRect: CanvasRect get() = rect()
        val canvasTransform: CanvasTransform get() = transform()
        fun applyCanvasGeometry(canvasRect: CanvasRect, transform: CanvasTransform) {
            when (view) {
                is cn.devcxl.photosync.editor.ui.widgets.CropOverlayView ->
                    view.applyCanvasGeometry(canvasRect, transform)
                is cn.devcxl.photosync.editor.ui.widgets.LiquifyBrushOverlayView ->
                    view.applyCanvasGeometry(canvasRect, transform)
                is cn.devcxl.photosync.editor.ui.widgets.BodyGuideOverlayView ->
                    view.applyCanvasGeometry(canvasRect, transform)
                is cn.devcxl.photosync.editor.ui.widgets.InpaintBrushOverlayView ->
                    view.applyCanvasGeometry(canvasRect, transform)
            }
        }
    }

    private class RecordingResizeHost(
        private val binding: ActivityEditorBinding
    ) : EditorWorkspaceHost {
        var previewAspect: Float = 1.5f
        val events = mutableListOf<String>()
        val canvasRects = mutableListOf<CanvasRect>()
        val transforms = mutableListOf<CanvasTransform>()
        val categorySelections = mutableListOf<Pair<EditorGroup, EditorTool>>()
        val toolSelections = mutableListOf<EditorTool>()
        val drawerEvents = mutableListOf<Boolean>()
        val overlaySnapshotsAtRedraw = mutableListOf<List<OverlaySnapshot>>()
        var redrawCount = 0

        fun clear() {
            events.clear()
            canvasRects.clear()
            transforms.clear()
            categorySelections.clear()
            toolSelections.clear()
            drawerEvents.clear()
            overlaySnapshotsAtRedraw.clear()
            redrawCount = 0
        }

        override fun previewImageAspect(): Float = previewAspect

        override fun onCanvasRectChangeStarted(previousRect: CanvasRect, nextRect: CanvasRect) {
            events += "cancel"
            // Mirror the production host: safe-cancel every canvas gesture before sizes change.
            binding.cropOverlayView.cancelActiveGesture()
            binding.liquifyBrushOverlayView.cancelActiveGesture()
            binding.bodyGuideOverlayView.cancelActiveGesture()
            binding.inpaintBrushOverlayView.cancelActiveGesture()
        }

        override fun applyWorkspaceLayout(layout: EditorWorkspaceLayout) {
            events += "layout"
        }

        override fun applyCanvasRect(canvasRect: CanvasRect) {
            events += "rect"
            canvasRects += canvasRect
        }

        override fun applyCanvasTransform(transform: CanvasTransform) {
            events += "transform"
            transforms += transform
        }

        override fun requestCanvasRedraw() {
            events += "redraw"
            redrawCount++
            overlaySnapshotsAtRedraw += listOf(
                OverlaySnapshot(binding.cropOverlayView.canvasRect, binding.cropOverlayView.canvasTransform),
                OverlaySnapshot(
                    binding.liquifyBrushOverlayView.canvasRect,
                    binding.liquifyBrushOverlayView.canvasTransform
                ),
                OverlaySnapshot(
                    binding.bodyGuideOverlayView.canvasRect,
                    binding.bodyGuideOverlayView.canvasTransform
                ),
                OverlaySnapshot(
                    binding.inpaintBrushOverlayView.canvasRect,
                    binding.inpaintBrushOverlayView.canvasTransform
                )
            )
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

        override fun onUndoRequested() = Unit

        override fun onRedoRequested() = Unit

        override fun onCompareChanged(comparing: Boolean) = Unit

        override fun onBaseLookSelected(baseLook: BaseLook) = Unit

        override fun onSaveAndFinishRequested() = Unit

        override fun onExportRequested() = Unit

        override fun launchModelImport(importer: (InputStream) -> Unit) = Unit

        data class OverlaySnapshot(val rect: CanvasRect, val transform: CanvasTransform)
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
}
