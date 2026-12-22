package cn.devcxl.photosync.editor.ui.workspace

import java.io.InputStream

import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout

import androidx.appcompat.view.ContextThemeWrapper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.domain.BaseLook
import cn.devcxl.photosync.editor.ui.gesture.EditorGroup
import cn.devcxl.photosync.editor.ui.gesture.EditorTool

/**
 * Seam under test: the real landscape shell driven through [EditorWorkspaceController] with a
 * recording fake host. Covers ticket 03 — degraded budgets (600x300, 560x280), single-window
 * mutual exclusion (500x260), state mapping across normal/degraded/single-window resize round
 * trips and single-window close/Back behavior without starting GL, MediaPipe or Room.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi")
class EditorDegradedSingleWindowTest {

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
    fun shouldApplyDegradedBudgetAt600x300_whenDrawerExpanded() {
        controller.bind()
        controller.updateWindowMetrics(600f, 300f)
        controller.setDrawerExpanded(true)

        val layout = checkNotNull(controller.currentLayout)
        assertEquals(EditorLayoutMode.DEGRADED, layout.mode)
        assertEquals(EditorSizeTier.COMPACT, layout.tier)
        assertEquals(48f, layout.railWidth, TOLERANCE)
        assertEquals(244f, layout.drawerBaseWidth, TOLERANCE)
        assertEquals(240f, layout.minimumCanvasWidth, TOLERANCE)
        assertEquals(244f, layout.drawerWidth, TOLERANCE)
        assertEquals(308f, layout.canvasWidth, TOLERANCE)
        assertEquals(256f, layout.canvasHeight, TOLERANCE)

        assertShellBounds(
            topBar = RectDp(0f, 0f, 600f, 44f),
            canvas = RectDp(0f, 44f, 308f, 256f),
            drawer = RectDp(308f, 44f, 244f, 256f),
            rail = RectDp(552f, 44f, 48f, 256f)
        )
        assertVisibleDrawerShell()
        assertEquals(View.VISIBLE, binding.drawerCloseRow.visibility)
    }

    @Test
    fun shouldApplyDegradedThresholdAt560x280_whenDrawerExpanded() {
        controller.bind()
        controller.updateWindowMetrics(560f, 280f)
        controller.setDrawerExpanded(true)

        val layout = checkNotNull(controller.currentLayout)
        assertEquals(EditorLayoutMode.DEGRADED, layout.mode)
        assertEquals(EditorSizeTier.COMPACT, layout.tier)
        assertEquals(48f, layout.railWidth, TOLERANCE)
        assertEquals(244f, layout.drawerWidth, TOLERANCE)
        assertEquals(268f, layout.canvasWidth, TOLERANCE)
        assertEquals(236f, layout.canvasHeight, TOLERANCE)

        assertShellBounds(
            topBar = RectDp(0f, 0f, 560f, 44f),
            canvas = RectDp(0f, 44f, 268f, 236f),
            drawer = RectDp(268f, 44f, 244f, 236f),
            rail = RectDp(512f, 44f, 48f, 236f)
        )
        assertVisibleDrawerShell()
    }

    @Test
    fun shouldStayNormalAt640x320_whenDrawerExpanded() {
        controller.bind()
        controller.updateWindowMetrics(640f, 320f)
        controller.setDrawerExpanded(true)

        val layout = checkNotNull(controller.currentLayout)
        assertEquals(EditorLayoutMode.NORMAL, layout.mode)
        assertEquals(EditorSizeTier.COMPACT, layout.tier)
        assertEquals(48f, layout.railWidth, TOLERANCE)
        assertEquals(244f, layout.drawerWidth, TOLERANCE)
        assertEquals(348f, layout.canvasWidth, TOLERANCE)
        assertEquals(276f, layout.canvasHeight, TOLERANCE)

        assertShellBounds(
            topBar = RectDp(0f, 0f, 640f, 44f),
            canvas = RectDp(0f, 44f, 348f, 276f),
            drawer = RectDp(348f, 44f, 244f, 276f),
            rail = RectDp(592f, 44f, 48f, 276f)
        )
        assertEquals(View.VISIBLE, binding.drawerCloseRow.visibility)
    }

    @Test
    fun shouldKeepSingleWindowCanvasAndDrawerExclusive_when500x260Toggles() {
        controller.bind()
        controller.updateWindowMetrics(500f, 260f)

        val canvasState = checkNotNull(controller.currentLayout)
        assertEquals(EditorLayoutMode.SINGLE_WINDOW, canvasState.mode)
        assertTrue(canvasState.canvasVisible)
        assertTrue(canvasState.railVisible)
        assertFalse(canvasState.drawerVisible)
        assertEquals(48f, canvasState.railWidth, TOLERANCE)
        assertEquals(0f, canvasState.drawerWidth, TOLERANCE)
        assertEquals(452f, canvasState.canvasWidth, TOLERANCE)
        assertEquals(216f, canvasState.canvasHeight, TOLERANCE)

        assertShellBounds(
            topBar = RectDp(0f, 0f, 500f, 44f),
            canvas = RectDp(0f, 44f, 452f, 216f),
            drawer = RectDp(500f, 44f, 0f, 216f),
            rail = RectDp(452f, 44f, 48f, 216f)
        )
        assertEquals(View.VISIBLE, binding.canvasContainer.visibility)
        assertEquals(View.VISIBLE, binding.categoryRail.visibility)
        assertEquals(View.GONE, binding.bottomPanel.visibility)
        assertEquals(View.GONE, binding.drawerCloseRow.visibility)
        assertNoCanvasDrawerOverlap()
        assertNoClipping(500f, 260f)

        val topBarBefore = boundsOf(binding.editorTopBar)
        val topBarChildrenBefore = topBarChildIds()
        val topBarChildSizesBefore = topBarChildSizes()

        controller.setDrawerExpanded(true)

        val drawerState = checkNotNull(controller.currentLayout)
        assertEquals(EditorLayoutMode.SINGLE_WINDOW, drawerState.mode)
        assertFalse(drawerState.canvasVisible)
        assertFalse(drawerState.railVisible)
        assertTrue(drawerState.drawerVisible)
        assertEquals(0f, drawerState.canvasWidth, TOLERANCE)
        assertEquals(0f, drawerState.railWidth, TOLERANCE)
        assertEquals(500f, drawerState.drawerWidth, TOLERANCE)
        assertEquals(216f, drawerState.canvasHeight, TOLERANCE)

        assertShellBounds(
            topBar = RectDp(0f, 0f, 500f, 44f),
            canvas = RectDp(0f, 44f, 0f, 216f),
            drawer = RectDp(0f, 44f, 500f, 216f),
            rail = RectDp(500f, 44f, 0f, 216f)
        )
        assertEquals(View.GONE, binding.canvasContainer.visibility)
        assertEquals(View.GONE, binding.categoryRail.visibility)
        assertEquals(View.VISIBLE, binding.bottomPanel.visibility)
        assertEquals(View.VISIBLE, binding.drawerCloseRow.visibility)
        assertNoCanvasDrawerOverlap()
        assertNoClipping(500f, 260f)

        assertEquals(topBarBefore, boundsOf(binding.editorTopBar))
        assertEquals(topBarChildrenBefore, topBarChildIds())
        assertEquals(topBarChildSizesBefore, topBarChildSizes())
        assertEquals(R.id.btnDrawerClose, binding.btnDrawerClose.id)
        assertNotNull(binding.btnDrawerClose.contentDescription)
        assertEquals(
            binding.root.context.getString(R.string.editor_drawer_close),
            binding.btnDrawerClose.contentDescription
        )
        assertDpSize(binding.btnDrawerClose, 44f, 44f)
    }

    @Test
    fun shouldReturnToSingleWindowCanvas_whenCloseControlOrBackUsed() {
        controller.bind()
        controller.updateWindowMetrics(500f, 260f)
        host.clear()

        binding.railColor.performClick()

        assertEquals(EditorGroup.COLOR, controller.selectedGroup)
        assertEquals(EditorTool.TEMPERATURE, controller.selectedTool)
        assertEquals(listOf(EditorGroup.COLOR to EditorTool.TEMPERATURE), host.categorySelections)
        assertTrue(controller.isDrawerExpanded)
        assertEquals(View.VISIBLE, binding.bottomPanel.visibility)
        assertEquals(View.GONE, binding.canvasContainer.visibility)
        assertEquals(View.GONE, binding.categoryRail.visibility)
        assertEquals(View.VISIBLE, binding.drawerCloseRow.visibility)

        binding.btnDrawerClose.performClick()

        assertFalse(controller.isDrawerExpanded)
        assertEquals(EditorGroup.COLOR, controller.selectedGroup)
        assertEquals(EditorTool.TEMPERATURE, controller.selectedTool)
        assertEquals(View.VISIBLE, binding.canvasContainer.visibility)
        assertEquals(View.VISIBLE, binding.categoryRail.visibility)
        assertEquals(View.GONE, binding.bottomPanel.visibility)
        assertEquals(View.GONE, binding.drawerCloseRow.visibility)
        assertEquals(listOf(true, false), host.drawerEvents)
        assertBounds(binding.canvasContainer, 0f, 44f, 452f, 216f)
        assertBounds(binding.categoryRail, 452f, 44f, 48f, 216f)

        binding.railColor.performClick()
        assertTrue(controller.isDrawerExpanded)
        assertEquals(View.VISIBLE, binding.bottomPanel.visibility)
        assertBounds(binding.bottomPanel, 0f, 44f, 500f, 216f)
        assertNoCanvasDrawerOverlap()

        assertTrue(controller.handleBackPressed())

        assertFalse(controller.isDrawerExpanded)
        assertEquals(EditorGroup.COLOR, controller.selectedGroup)
        assertEquals(EditorTool.TEMPERATURE, controller.selectedTool)
        assertEquals(View.VISIBLE, binding.canvasContainer.visibility)
        assertEquals(View.GONE, binding.bottomPanel.visibility)
        assertEquals(listOf(true, false, true, false), host.drawerEvents)
        assertBounds(binding.canvasContainer, 0f, 44f, 452f, 216f)

        assertFalse(controller.handleBackPressed())
        assertFalse(controller.isDrawerExpanded)
        assertNoCanvasDrawerOverlap()
    }

    @Test
    fun shouldPreserveSelectionAndDrawerMappingAcrossNormalDegradedSingleRoundTrip() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)
        controller.syncPanelSelection(EditorGroup.COLOR, EditorTool.HSL)
        controller.setDrawerExpanded(true)
        assertNormalDrawerOpen()

        host.clear()
        controller.updateWindowMetrics(600f, 300f)
        assertSingleLayoutApplied()
        assertEquals(EditorLayoutMode.DEGRADED, checkNotNull(controller.currentLayout).mode)
        assertTrue(controller.isDrawerExpanded)
        assertSelectionPreserved()
        assertBounds(binding.canvasContainer, 0f, 44f, 308f, 256f)
        assertBounds(binding.bottomPanel, 308f, 44f, 244f, 256f)

        host.clear()
        controller.updateWindowMetrics(560f, 280f)
        assertSingleLayoutApplied()
        assertEquals(EditorLayoutMode.DEGRADED, checkNotNull(controller.currentLayout).mode)
        assertTrue(controller.isDrawerExpanded)
        assertSelectionPreserved()
        assertBounds(binding.canvasContainer, 0f, 44f, 268f, 236f)
        assertBounds(binding.bottomPanel, 268f, 44f, 244f, 236f)

        host.clear()
        controller.updateWindowMetrics(500f, 260f)
        assertSingleLayoutApplied()
        val singleDrawer = checkNotNull(controller.currentLayout)
        assertEquals(EditorLayoutMode.SINGLE_WINDOW, singleDrawer.mode)
        assertTrue(singleDrawer.drawerExpanded)
        assertTrue(controller.isDrawerExpanded)
        assertTrue(host.drawerEvents.isEmpty())
        assertSelectionPreserved()
        assertFalse(singleDrawer.canvasVisible)
        assertTrue(singleDrawer.drawerVisible)
        assertBounds(binding.bottomPanel, 0f, 44f, 500f, 216f)
        assertEquals(View.GONE, binding.canvasContainer.visibility)
        assertEquals(View.GONE, binding.categoryRail.visibility)

        host.clear()
        assertTrue(controller.handleBackPressed())
        assertEquals(listOf(false), host.drawerEvents)
        assertSelectionPreserved()
        assertFalse(controller.isDrawerExpanded)
        assertBounds(binding.canvasContainer, 0f, 44f, 452f, 216f)
        assertEquals(View.VISIBLE, binding.categoryRail.visibility)

        host.clear()
        controller.updateWindowMetrics(800f, 360f)
        assertSingleLayoutApplied()
        val backToNormalCollapsed = checkNotNull(controller.currentLayout)
        assertEquals(EditorLayoutMode.NORMAL, backToNormalCollapsed.mode)
        assertFalse(controller.isDrawerExpanded)
        assertFalse(backToNormalCollapsed.drawerExpanded)
        assertSelectionPreserved()
        assertBounds(binding.canvasContainer, 0f, 44f, 752f, 316f)
        assertEquals(View.GONE, binding.bottomPanel.visibility)

        binding.railColor.performClick()
        assertTrue(controller.isDrawerExpanded)
        assertNormalDrawerOpen()
        assertSelectionPreserved()

        host.clear()
        controller.updateWindowMetrics(500f, 260f)
        assertSingleLayoutApplied()
        assertTrue(checkNotNull(controller.currentLayout).drawerVisible)
        assertSelectionPreserved()

        host.clear()
        controller.updateWindowMetrics(800f, 360f)
        assertSingleLayoutApplied()
        assertTrue(controller.isDrawerExpanded)
        assertTrue(checkNotNull(controller.currentLayout).drawerExpanded)
        assertNormalDrawerOpen()
        assertSelectionPreserved()
        assertTrue(host.drawerEvents.isEmpty())
    }

    @Test
    fun shouldApplyExactlyOneFinalLayoutPerThresholdResize() {
        controller.bind()
        host.clear()

        controller.updateWindowMetrics(640f, 320f)
        assertEquals(1, host.layouts.size)
        assertEquals(EditorLayoutMode.NORMAL, host.layouts.last().mode)

        controller.updateWindowMetrics(600f, 300f)
        assertEquals(2, host.layouts.size)
        assertEquals(EditorLayoutMode.DEGRADED, host.layouts.last().mode)

        controller.updateWindowMetrics(600f, 300f)
        assertEquals(2, host.layouts.size)

        controller.updateWindowMetrics(560f, 280f)
        assertEquals(3, host.layouts.size)
        assertEquals(EditorLayoutMode.DEGRADED, host.layouts.last().mode)

        controller.updateWindowMetrics(559f, 280f)
        assertEquals(4, host.layouts.size)
        assertEquals(EditorLayoutMode.SINGLE_WINDOW, host.layouts.last().mode)

        controller.updateWindowMetrics(560f, 279f)
        assertEquals(5, host.layouts.size)
        assertEquals(EditorLayoutMode.SINGLE_WINDOW, host.layouts.last().mode)

        controller.updateWindowMetrics(500f, 260f)
        assertEquals(6, host.layouts.size)
        assertEquals(EditorLayoutMode.SINGLE_WINDOW, host.layouts.last().mode)
        assertEquals(452f, host.layouts.last().canvasWidth, TOLERANCE)

        controller.updateWindowMetrics(640f, 320f)
        assertEquals(7, host.layouts.size)
        assertEquals(EditorLayoutMode.NORMAL, host.layouts.last().mode)

        host.clear()
        controller.setDrawerExpanded(true)
        assertEquals(1, host.layouts.size)
        assertEquals(listOf(true), host.drawerEvents)
    }

    @Test
    fun shouldDeductInsetsInSingleWindowModes_when500x260HasInsets() {
        controller.bind()
        controller.updateWindowMetrics(
            windowWidthDp = 500f,
            windowHeightDp = 260f,
            insets = EditorWorkspaceInsets(left = 16f, top = 24f, right = 0f, bottom = 16f)
        )

        var layout = checkNotNull(controller.currentLayout)
        assertEquals(EditorLayoutMode.SINGLE_WINDOW, layout.mode)
        assertEquals(484f, layout.safeWidth, TOLERANCE)
        assertEquals(220f, layout.safeHeight, TOLERANCE)
        assertEquals(436f, layout.canvasWidth, TOLERANCE)
        assertEquals(176f, layout.canvasHeight, TOLERANCE)
        assertBounds(binding.editorTopBar, 16f, 24f, 484f, 44f)
        assertBounds(binding.editorTopBarBackground, 0f, 0f, 500f, 68f)
        assertBounds(binding.canvasContainer, 16f, 68f, 436f, 176f)
        assertBounds(binding.categoryRail, 452f, 68f, 48f, 176f)
        assertNoClipping(500f, 260f)

        controller.setDrawerExpanded(true)
        layout = checkNotNull(controller.currentLayout)
        assertEquals(EditorLayoutMode.SINGLE_WINDOW, layout.mode)
        assertEquals(484f, layout.drawerWidth, TOLERANCE)
        assertEquals(176f, layout.canvasHeight, TOLERANCE)
        assertBounds(binding.editorTopBar, 16f, 24f, 484f, 44f)
        assertBounds(binding.bottomPanel, 16f, 68f, 484f, 176f)
        assertEquals(View.GONE, binding.canvasContainer.visibility)
        assertEquals(View.GONE, binding.categoryRail.visibility)
        assertNoClipping(500f, 260f)
    }

    private fun assertNormalDrawerOpen() {
        assertEquals(EditorLayoutMode.NORMAL, checkNotNull(controller.currentLayout).mode)
        assertBounds(binding.canvasContainer, 0f, 44f, 508f, 316f)
        assertBounds(binding.bottomPanel, 508f, 44f, 244f, 316f)
        assertBounds(binding.categoryRail, 752f, 44f, 48f, 316f)
    }

    private fun assertSelectionPreserved() {
        assertEquals(EditorGroup.COLOR, controller.selectedGroup)
        assertEquals(EditorTool.HSL, controller.selectedTool)
        assertTrue(binding.railColor.isSelected)
    }

    private fun assertSingleLayoutApplied() {
        assertEquals(1, host.layouts.size)
        assertEquals(controller.currentLayout, host.layouts.last())
    }

    private fun assertVisibleDrawerShell() {
        assertEquals(View.VISIBLE, binding.editorTopBar.visibility)
        assertEquals(View.VISIBLE, binding.canvasContainer.visibility)
        assertEquals(View.VISIBLE, binding.bottomPanel.visibility)
        assertEquals(View.VISIBLE, binding.categoryRail.visibility)
    }

    private fun assertNoCanvasDrawerOverlap() {
        val layout = checkNotNull(controller.currentLayout)
        assertFalse(
            "canvas and drawer must be mutually exclusive in single-window mode",
            layout.canvasVisible && layout.drawerVisible
        )
        if (binding.canvasContainer.visibility == View.VISIBLE &&
            binding.bottomPanel.visibility == View.VISIBLE
        ) {
            val canvas = boundsOf(binding.canvasContainer)
            val drawer = boundsOf(binding.bottomPanel)
            assertTrue(
                "visible canvas/drawer rectangles must not intersect",
                canvas.right <= drawer.x || drawer.right <= canvas.x
            )
        }
    }

    private fun assertNoClipping(windowWidthDp: Float, windowHeightDp: Float) {
        listOf(
            binding.editorTopBar,
            binding.canvasContainer,
            binding.bottomPanel,
            binding.categoryRail
        ).filter { it.visibility == View.VISIBLE }.forEach { view ->
            val bounds = boundsOf(view)
            assertTrue("${view.id} left clipped", bounds.x >= -TOLERANCE)
            assertTrue("${view.id} top clipped", bounds.y >= -TOLERANCE)
            assertTrue("${view.id} right clipped", bounds.right <= windowWidthDp + TOLERANCE)
            assertTrue("${view.id} bottom clipped", bounds.bottom <= windowHeightDp + TOLERANCE)
        }
    }

    private fun assertShellBounds(
        topBar: RectDp,
        canvas: RectDp,
        drawer: RectDp,
        rail: RectDp
    ) {
        assertBounds(binding.editorTopBar, topBar.x, topBar.y, topBar.width, topBar.height)
        assertBounds(binding.canvasContainer, canvas.x, canvas.y, canvas.width, canvas.height)
        assertBounds(binding.bottomPanel, drawer.x, drawer.y, drawer.width, drawer.height)
        assertBounds(binding.categoryRail, rail.x, rail.y, rail.width, rail.height)
        assertEquals(Gravity.TOP or Gravity.LEFT, frameParams(binding.editorTopBar).gravity)
        assertEquals(Gravity.TOP or Gravity.LEFT, frameParams(binding.canvasContainer).gravity)
        assertEquals(Gravity.TOP or Gravity.LEFT, frameParams(binding.bottomPanel).gravity)
        assertEquals(Gravity.TOP or Gravity.LEFT, frameParams(binding.categoryRail).gravity)
    }

    private fun assertBounds(view: View, x: Float, y: Float, width: Float, height: Float) {
        val params = frameParams(view)
        assertEquals("${view.id} x", x, params.leftMargin / density, TOLERANCE)
        assertEquals("${view.id} y", y, params.topMargin / density, TOLERANCE)
        assertEquals("${view.id} width", width, params.width / density, TOLERANCE)
        assertEquals("${view.id} height", height, params.height / density, TOLERANCE)
    }

    private fun frameParams(view: View): FrameLayout.LayoutParams =
        view.layoutParams as FrameLayout.LayoutParams

    private fun boundsOf(view: View): RectDp {
        val params = frameParams(view)
        return RectDp(
            x = params.leftMargin / density,
            y = params.topMargin / density,
            width = params.width / density,
            height = params.height / density
        )
    }

    private fun assertDpSize(view: View, widthDp: Float, heightDp: Float) {
        assertEquals("${view.id} width", widthDp, view.layoutParams.width / density, TOLERANCE)
        assertEquals("${view.id} height", heightDp, view.layoutParams.height / density, TOLERANCE)
    }

    private fun topBarChildIds(): List<Int> {
        val bar = binding.editorTopBar
        return (0 until bar.childCount).map { bar.getChildAt(it).id }
    }

    private fun topBarChildSizes(): List<Pair<Int, Int>> {
        val bar = binding.editorTopBar
        return (0 until bar.childCount).map {
            val child = bar.getChildAt(it)
            child.layoutParams.width to child.layoutParams.height
        }
    }

    private data class RectDp(
        val x: Float,
        val y: Float,
        val width: Float,
        val height: Float
    ) {
        val right: Float get() = x + width
        val bottom: Float get() = y + height
    }

    private class RecordingHost : EditorWorkspaceHost {
        val layouts = mutableListOf<EditorWorkspaceLayout>()
        val categorySelections = mutableListOf<Pair<EditorGroup, EditorTool>>()
        val toolSelections = mutableListOf<EditorTool>()
        val drawerEvents = mutableListOf<Boolean>()
        val baseLooks = mutableListOf<BaseLook>()

        fun clear() {
            layouts.clear()
            categorySelections.clear()
            toolSelections.clear()
            drawerEvents.clear()
            baseLooks.clear()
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

        override fun onUndoRequested() = Unit

        override fun onRedoRequested() = Unit

        override fun onCompareChanged(comparing: Boolean) = Unit

        override fun onBaseLookSelected(baseLook: BaseLook) {
            baseLooks += baseLook
        }

        override fun onSaveAndFinishRequested() = Unit

        override fun onExportRequested() = Unit

        override fun launchModelImport(importer: (InputStream) -> Unit) = Unit
    }

    private companion object {
        const val TOLERANCE = 0.001f
    }
}
