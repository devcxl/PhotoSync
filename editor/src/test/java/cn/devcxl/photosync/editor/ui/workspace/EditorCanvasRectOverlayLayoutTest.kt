package cn.devcxl.photosync.editor.ui.workspace

import android.os.SystemClock
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout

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

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.render.CanvasRect
import cn.devcxl.photosync.editor.ui.gesture.EditorGroup
import cn.devcxl.photosync.editor.ui.gesture.EditorTool

/**
 * Seam under test: the real landscape layout driven through [EditorWorkspaceController] and a fake
 * host. Verifies the canvas container, GL surface and all four tool overlays share one canvas
 * rectangle for every acceptance breakpoint, drawer state, insets and single-window mode, without
 * starting GL, MediaPipe or Room.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi")
class EditorCanvasRectOverlayLayoutTest {

    private lateinit var binding: ActivityEditorBinding
    private lateinit var host: RecordingHost
    private lateinit var controller: EditorWorkspaceController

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
        host = RecordingHost()
        controller = EditorWorkspaceController(binding, host)
    }

    @Test
    fun shouldShareExactCanvasRectAcrossContainerGlSurfaceAndFourOverlays() {
        controller.bind()
        val scenes = listOf(
            Scene(640f, 320f, EditorWorkspaceInsets.None, drawerExpanded = false, canvasW = 592f, canvasH = 276f),
            Scene(640f, 320f, EditorWorkspaceInsets.None, drawerExpanded = true, canvasW = 348f, canvasH = 276f),
            Scene(800f, 360f, EditorWorkspaceInsets.None, drawerExpanded = false, canvasW = 752f, canvasH = 316f),
            Scene(800f, 360f, EditorWorkspaceInsets.None, drawerExpanded = true, canvasW = 508f, canvasH = 316f),
            Scene(1024f, 640f, EditorWorkspaceInsets.None, drawerExpanded = false, canvasW = 968f, canvasH = 596f),
            Scene(1024f, 640f, EditorWorkspaceInsets.None, drawerExpanded = true, canvasW = 668f, canvasH = 596f),
            Scene(
                800f, 360f,
                EditorWorkspaceInsets(left = 32f, top = 24f, right = 0f, bottom = 16f),
                drawerExpanded = false, canvasW = 720f, canvasH = 276f
            ),
            Scene(
                800f, 360f,
                EditorWorkspaceInsets(left = 32f, top = 24f, right = 0f, bottom = 16f),
                drawerExpanded = true, canvasW = 476f, canvasH = 276f
            ),
            Scene(600f, 300f, EditorWorkspaceInsets.None, drawerExpanded = true, canvasW = 308f, canvasH = 256f),
            Scene(560f, 280f, EditorWorkspaceInsets.None, drawerExpanded = true, canvasW = 268f, canvasH = 236f)
        )

        scenes.forEach { scene ->
            controller.updateWindowMetrics(scene.windowW, scene.windowH, scene.insets)
            controller.setDrawerExpanded(scene.drawerExpanded)
            layoutRoot(scene.windowW, scene.windowH)

            val left = scene.insets.left
            val top = scene.insets.top + 44f
            val expected = CanvasRect(
                x = px(left).toFloat(),
                y = px(top).toFloat(),
                width = px(scene.canvasW).toFloat(),
                height = px(scene.canvasH).toFloat()
            )
            assertCanvasRect(scene, expected)
        }
    }

    @Test
    fun shouldHideAndDisableCanvasCoordinates_whenSingleWindowDrawerIsOpen() {
        controller.bind()
        controller.updateWindowMetrics(500f, 260f)
        layoutRoot(500f, 260f)

        val canvasState = CanvasRect(
            0f,
            px(44f).toFloat(),
            px(452f).toFloat(),
            px(216f).toFloat()
        )
        assertCanvasRect(
            Scene(500f, 260f, EditorWorkspaceInsets.None, false, 452f, 216f),
            canvasState
        )
        assertEquals(View.VISIBLE, binding.canvasContainer.visibility)

        controller.setDrawerExpanded(true)
        layoutRoot(500f, 260f)

        assertEquals(View.GONE, binding.canvasContainer.visibility)
        assertEquals(View.GONE, binding.categoryRail.visibility)
        assertEquals(View.VISIBLE, binding.bottomPanel.visibility)
        assertEquals(0, binding.canvasContainer.layoutParams.width)
        assertTrue(controller.canvasRectPx.isEmpty)
        overlayRects().forEach { (overlay, rect) ->
            assertTrue("${overlay.id} must be inactive while hidden", rect.isEmpty)
        }
        assertFalse(
            binding.cropOverlayView.dispatchTouchEvent(
                MotionEvent.obtain(
                    SystemClock.uptimeMillis(),
                    SystemClock.uptimeMillis(),
                    MotionEvent.ACTION_DOWN,
                    10f,
                    10f,
                    0
                )
            )
        )

        controller.setDrawerExpanded(false)
        layoutRoot(500f, 260f)
        assertCanvasRect(
            Scene(500f, 260f, EditorWorkspaceInsets.None, false, 452f, 216f),
            canvasState
        )
    }

    private fun assertCanvasRect(scene: Scene, expected: CanvasRect) {
        val container = binding.canvasContainer
        assertEquals("container x", expected.x, container.left.toFloat(), TOL)
        assertEquals("container y", expected.y, container.top.toFloat(), TOL)
        assertEquals("container width", expected.width, container.width.toFloat(), TOL)
        assertEquals("container height", expected.height, container.height.toFloat(), TOL)
        assertEquals(expected, controller.canvasRectPx)
        assertEquals(expected, host.canvasRects.last())

        listOf(
            binding.glSurfaceView,
            binding.cropOverlayView,
            binding.liquifyBrushOverlayView,
            binding.bodyGuideOverlayView,
            binding.inpaintBrushOverlayView
        ).forEach { child ->
            assertEquals("${child.id} local left", 0, child.left)
            assertEquals("${child.id} local top", 0, child.top)
            assertEquals("${child.id} local width", container.width, child.width)
            assertEquals("${child.id} local height", container.height, child.height)
        }
        overlayRects().forEach { (overlay, rect) ->
            assertEquals("${overlay.id} canvasRect", expected, rect)
        }

        val layout = checkNotNull(controller.currentLayout)
        val canvas = RectDp(
            expected.x / density,
            expected.y / density,
            expected.width / density,
            expected.height / density
        )
        val topBar = RectDp(
            layout.topBarRect.x,
            layout.topBarRect.y,
            layout.topBarRect.width,
            layout.topBarRect.height
        )
        assertFalse("canvas must not intersect top bar", canvas.intersects(topBar))
        if (layout.railVisible) {
            assertFalse("canvas must not intersect rail", canvas.intersects(layout.railRect.toDp()))
        }
        if (layout.drawerVisible) {
            assertFalse("canvas must not intersect drawer", canvas.intersects(layout.drawerRect.toDp()))
        }
        assertEquals(
            "canvas height must equal safe height minus 44dp",
            layout.safeHeight - 44f,
            canvas.height,
            TOL
        )
        assertTrue(
            "canvas right must stop before rail/drawer",
            canvas.right <= layout.railRect.x + TOL || !layout.railVisible
        )
    }

    private fun overlayRects(): List<Pair<View, CanvasRect>> = listOf(
        binding.cropOverlayView as View to binding.cropOverlayView.canvasRect,
        binding.liquifyBrushOverlayView as View to binding.liquifyBrushOverlayView.canvasRect,
        binding.bodyGuideOverlayView as View to binding.bodyGuideOverlayView.canvasRect,
        binding.inpaintBrushOverlayView as View to binding.inpaintBrushOverlayView.canvasRect
    )

    private fun layoutRoot(windowWidthDp: Float, windowHeightDp: Float) {
        // Make every tool overlay visible so the layout pass measures/lays out all four exactly
        // like the active-tool state does in production.
        listOf(
            binding.cropOverlayView,
            binding.liquifyBrushOverlayView,
            binding.bodyGuideOverlayView,
            binding.inpaintBrushOverlayView
        ).forEach { it.visibility = View.VISIBLE }
        val widthPx = px(windowWidthDp)
        val heightPx = px(windowHeightDp)
        val widthSpec = View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
        binding.root.measure(widthSpec, heightSpec)
        binding.root.layout(0, 0, widthPx, heightPx)
    }

    private fun px(dp: Float): Int = Math.round(dp * density)

    private fun EditorRect.toDp(): RectDp =
        RectDp(x / density, y / density, width / density, height / density)

    private data class Scene(
        val windowW: Float,
        val windowH: Float,
        val insets: EditorWorkspaceInsets,
        val drawerExpanded: Boolean,
        val canvasW: Float,
        val canvasH: Float
    )

    private data class RectDp(
        val x: Float,
        val y: Float,
        val width: Float,
        val height: Float
    ) {
        val right: Float get() = x + width
        val bottom: Float get() = y + height

        fun intersects(other: RectDp): Boolean =
            x < other.right - TOL && right > other.x + TOL &&
                y < other.bottom - TOL && bottom > other.y + TOL
    }

    private class RecordingHost : EditorWorkspaceHost {
        val canvasRects = mutableListOf<CanvasRect>()

        override fun applyWorkspaceLayout(layout: EditorWorkspaceLayout) = Unit

        override fun applyCanvasRect(canvasRect: CanvasRect) {
            canvasRects += canvasRect
        }

        override fun onCategorySelected(group: EditorGroup, tool: EditorTool) = Unit

        override fun onToolSelected(tool: EditorTool) = Unit

        override fun onDrawerExpandedChanged(expanded: Boolean) = Unit

        override fun onUndoRequested() = Unit

        override fun onRedoRequested() = Unit

        override fun onCompareChanged(comparing: Boolean) = Unit

        override fun onBaseLookSelected(baseLook: cn.devcxl.photosync.editor.domain.BaseLook) = Unit

        override fun onSaveAndFinishRequested() = Unit

        override fun onExportRequested() = Unit

        override fun launchModelImport(importer: (java.io.InputStream) -> Unit) = Unit
    }

    private companion object {
        const val TOL = 0.001f
    }
}
