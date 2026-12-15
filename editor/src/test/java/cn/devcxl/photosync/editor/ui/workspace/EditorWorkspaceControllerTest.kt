package cn.devcxl.photosync.editor.ui.workspace

import java.io.InputStream

import android.content.res.Configuration
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.MotionEvent

import androidx.appcompat.view.ContextThemeWrapper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.contract.EditorHostRegistry
import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.domain.BaseLook
import cn.devcxl.photosync.editor.ui.gesture.EditorGroup
import cn.devcxl.photosync.editor.ui.gesture.EditorTool

/**
 * Seam under test: [EditorWorkspaceController] bound to the real landscape editor layout and a
 * fake [EditorWorkspaceHost]. No GL renderer, MediaPipe engine, ONNX session or database is started;
 * the controller only computes the budget, owns navigation/chrome state and forwards callbacks.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land")
class EditorWorkspaceControllerTest {

    private lateinit var binding: ActivityEditorBinding
    private lateinit var host: FakeWorkspaceHost
    private lateinit var controller: EditorWorkspaceController

    @Before
    fun setUp() {
        val application = RuntimeEnvironment.getApplication()
        val context = ContextThemeWrapper(
            application,
            androidx.appcompat.R.style.Theme_AppCompat_NoActionBar
        )
        binding = ActivityEditorBinding.inflate(LayoutInflater.from(context))
        host = FakeWorkspaceHost()
        controller = EditorWorkspaceController(binding, host)
    }

    @Test
    fun shouldInflateRealLandscapeLayoutAndBindFakeHost_withoutStartingGlOrModels() {
        val landscapePanelWidth =
            binding.root.resources.getDimensionPixelSize(R.dimen.editor_side_panel_width)
        val editStoreBefore = EditorHostRegistry.editStore
        val gallerySinkBefore = EditorHostRegistry.gallerySink
        val ortBefore = EditorHostRegistry.ortSessionManager

        assertEquals(
            Configuration.ORIENTATION_LANDSCAPE,
            binding.root.resources.configuration.orientation
        )
        assertTrue(landscapePanelWidth > 0)
        assertEquals(landscapePanelWidth, binding.bottomPanel.layoutParams.width)

        controller.bind()

        assertNotNull(controller.currentLayout)
        assertTrue(host.layouts.isNotEmpty())
        assertEquals(R.id.editorRoot, binding.root.id)
        assertNotNull(binding.glSurfaceView)
        assertEquals(editStoreBefore, EditorHostRegistry.editStore)
        assertEquals(gallerySinkBefore, EditorHostRegistry.gallerySink)
        assertEquals(ortBefore, EditorHostRegistry.ortSessionManager)
        assertEquals(0, host.modelImports)
    }

    @Test
    fun shouldStartOnToneExposureWithCollapsedDrawer_byDefault() {
        assertEquals(EditorGroup.TONE, controller.selectedGroup)
        assertEquals(EditorTool.EXPOSURE, controller.selectedTool)
        assertFalse(controller.isDrawerExpanded)
        assertNull(controller.currentLayout)
    }

    @Test
    fun shouldRecalculateAndNotifyHost_whenWindowMetricsAndDrawerStateChange() {
        controller.bind()
        host.clear()
        controller.updateWindowMetrics(
            windowWidthDp = 800f,
            windowHeightDp = 360f,
            insets = EditorWorkspaceInsets.None
        )

        val collapsed = checkNotNull(controller.currentLayout)
        assertEquals(EditorLayoutMode.NORMAL, collapsed.mode)
        assertEquals(EditorSizeTier.COMPACT, collapsed.tier)
        assertEquals(0f, collapsed.drawerWidth)
        assertEquals(752f, collapsed.canvasWidth)
        assertEquals(316f, collapsed.canvasHeight)
        assertEquals(collapsed, host.layouts.last())

        controller.toggleDrawer()

        assertTrue(controller.isDrawerExpanded)
        val expanded = checkNotNull(controller.currentLayout)
        assertEquals(48f, expanded.railWidth)
        assertEquals(244f, expanded.drawerWidth)
        assertEquals(508f, expanded.canvasWidth)
        assertEquals(listOf(true), host.drawerEvents)

        controller.updateWindowMetrics(1024f, 640f)

        val resized = checkNotNull(controller.currentLayout)
        assertTrue(controller.isDrawerExpanded)
        assertEquals(EditorSizeTier.EXPANDED, resized.tier)
        assertEquals(56f, resized.railWidth)
        assertEquals(300f, resized.drawerWidth)
        assertEquals(668f, resized.canvasWidth)
        assertEquals(596f, resized.canvasHeight)
        assertEquals(resized, host.layouts.last())
    }

    @Test
    fun shouldKeepInsetsWhenDrawerToggles_whenWindowHasSystemInsets() {
        controller.bind()
        host.clear()
        val insets = EditorWorkspaceInsets(left = 32f, top = 24f, right = 0f, bottom = 16f)
        controller.updateWindowMetrics(800f, 360f, insets)

        controller.setDrawerExpanded(true)

        val layout = checkNotNull(controller.currentLayout)
        assertEquals(EditorLayoutMode.NORMAL, layout.mode)
        assertEquals(EditorSizeTier.COMPACT, layout.tier)
        assertEquals(48f, layout.railWidth)
        assertEquals(244f, layout.drawerWidth)
        assertEquals(476f, layout.canvasWidth)
        assertEquals(276f, layout.canvasHeight)
        assertEquals(32f, layout.topBarRect.x)
        assertEquals(24f, layout.topBarRect.y)
        assertEquals(800f, layout.topBarRect.right)
        assertEquals(68f, layout.topBarRect.bottom)
        assertEquals(32f, layout.canvasRect.x)
        assertEquals(68f, layout.canvasRect.y)
        assertEquals(344f, layout.canvasRect.bottom)
    }

    @Test
    fun shouldSwitchBetweenNormalDegradedAndSingleWindow_whenWindowIsResized() {
        controller.bind()
        controller.updateWindowMetrics(640f, 320f)
        assertEquals(EditorLayoutMode.NORMAL, checkNotNull(controller.currentLayout).mode)

        controller.updateWindowMetrics(600f, 300f)
        val degraded = checkNotNull(controller.currentLayout)
        assertEquals(EditorLayoutMode.DEGRADED, degraded.mode)
        assertEquals(48f, degraded.railWidth)
        assertEquals(0f, degraded.drawerWidth)
        assertEquals(552f, degraded.canvasWidth)
        assertEquals(256f, degraded.canvasHeight)

        controller.updateWindowMetrics(500f, 260f)
        val singleCanvas = checkNotNull(controller.currentLayout)
        assertEquals(EditorLayoutMode.SINGLE_WINDOW, singleCanvas.mode)
        assertEquals(452f, singleCanvas.canvasWidth)
        assertEquals(216f, singleCanvas.canvasHeight)

        controller.setDrawerExpanded(true)
        controller.updateWindowMetrics(500f, 260f)
        val singleDrawer = checkNotNull(controller.currentLayout)
        assertEquals(EditorLayoutMode.SINGLE_WINDOW, singleDrawer.mode)
        assertEquals(500f, singleDrawer.drawerWidth)
        assertEquals(0f, singleDrawer.canvasWidth)
        assertFalse(singleDrawer.canvasVisible)
        assertTrue(singleDrawer.drawerVisible)
    }

    @Test
    fun shouldPreserveDrawerStateAcrossThresholdTransitions() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)
        controller.setDrawerExpanded(true)
        assertTrue(controller.isDrawerExpanded)

        controller.updateWindowMetrics(500f, 260f)
        assertTrue(controller.isDrawerExpanded)
        assertEquals(500f, checkNotNull(controller.currentLayout).drawerWidth)

        controller.updateWindowMetrics(800f, 360f)
        assertTrue(controller.isDrawerExpanded)
        assertEquals(244f, checkNotNull(controller.currentLayout).drawerWidth)
    }

    @Test
    fun shouldUpdateNavigationStateAndNotifyHost_whenCategoryOrToolSelected() {
        controller.bind()
        host.clear()

        controller.selectCategory(EditorGroup.PRESET)

        assertEquals(EditorGroup.PRESET, controller.selectedGroup)
        assertEquals(EditorTool.PRESET, controller.selectedTool)
        assertEquals(listOf(EditorGroup.PRESET to EditorTool.PRESET), host.categorySelections)

        controller.selectTool(EditorTool.AI_SKY)

        assertEquals(EditorGroup.AI, controller.selectedGroup)
        assertEquals(EditorTool.AI_SKY, controller.selectedTool)
        assertEquals(listOf(EditorTool.AI_SKY), host.toolSelections)

        controller.syncPanelSelection(EditorGroup.COLOR, EditorTool.HSL)

        assertEquals(EditorGroup.COLOR, controller.selectedGroup)
        assertEquals(EditorTool.HSL, controller.selectedTool)
        assertEquals(1, host.categorySelections.size)
        assertEquals(1, host.toolSelections.size)
    }

    @Test
    fun shouldForwardTopBarChromeActionsToHost_whenBound() {
        controller.bind()
        host.clear()

        binding.btnUndo.performClick()
        binding.btnRedo.performClick()
        binding.btnExport.performClick()
        binding.btnDone.performClick()
        binding.baseLookToggle.onLookSelected?.invoke(BaseLook.LINEAR_NEUTRAL)
        dispatchCompareTouch(MotionEvent.ACTION_DOWN)
        dispatchCompareTouch(MotionEvent.ACTION_UP)

        assertEquals(1, host.undoRequests)
        assertEquals(1, host.redoRequests)
        assertEquals(1, host.exportRequests)
        assertEquals(1, host.saveRequests)
        assertEquals(listOf(BaseLook.LINEAR_NEUTRAL), host.baseLooks)
        assertEquals(listOf(true, false), host.compareEvents)
    }

    @Test
    fun shouldKeepProductionWorkspaceHostDefaultUnset_andAllowTestOverride() {
        val original = EditorHostRegistry.workspaceHostOverride
        try {
            assertNull(EditorHostRegistry.workspaceHostOverride)

            EditorHostRegistry.workspaceHostOverride = host

            assertSame(host, EditorHostRegistry.workspaceHostOverride)
        } finally {
            EditorHostRegistry.workspaceHostOverride = original
        }
    }

    @Test
    fun shouldNotReapplyUnchangedLayout_whenSameMetricsAreReportedTwice() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)
        host.clear()

        controller.updateWindowMetrics(800f, 360f)

        assertTrue(host.layouts.isEmpty())
    }

    private fun dispatchCompareTouch(action: Int) {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, 10f, 10f, 0)
        try {
            binding.btnCompare.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private class FakeWorkspaceHost : EditorWorkspaceHost {
        val layouts = mutableListOf<EditorWorkspaceLayout>()
        val categorySelections = mutableListOf<Pair<EditorGroup, EditorTool>>()
        val toolSelections = mutableListOf<EditorTool>()
        val drawerEvents = mutableListOf<Boolean>()
        val baseLooks = mutableListOf<BaseLook>()
        val compareEvents = mutableListOf<Boolean>()
        var undoRequests = 0
        var redoRequests = 0
        var saveRequests = 0
        var exportRequests = 0
        var modelImports = 0

        fun clear() {
            layouts.clear()
            categorySelections.clear()
            toolSelections.clear()
            drawerEvents.clear()
            baseLooks.clear()
            compareEvents.clear()
            undoRequests = 0
            redoRequests = 0
            saveRequests = 0
            exportRequests = 0
            modelImports = 0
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

        override fun onBaseLookSelected(baseLook: BaseLook) {
            baseLooks += baseLook
        }

        override fun onSaveAndFinishRequested() {
            saveRequests++
        }

        override fun onExportRequested() {
            exportRequests++
        }

        override fun launchModelImport(importer: (InputStream) -> Unit) {
            modelImports++
        }
    }
}
