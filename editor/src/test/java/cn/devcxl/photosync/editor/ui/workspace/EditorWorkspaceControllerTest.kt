package cn.devcxl.photosync.editor.ui.workspace

import cn.devcxl.photosync.editor.vision.OrtSessionHost

import java.io.InputStream

import android.content.res.Configuration
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.View.MeasureSpec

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
import org.robolectric.shadows.ShadowLooper

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.contract.EditorHostRegistry
import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.domain.BaseLook
import cn.devcxl.photosync.editor.ui.EditorTestWindow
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
        val editStoreBefore = EditorHostRegistry.editStore
        val gallerySinkBefore = EditorHostRegistry.gallerySink
        val ortBefore = OrtSessionHost.sessionManager

        assertEquals(
            Configuration.ORIENTATION_LANDSCAPE,
            binding.root.resources.configuration.orientation
        )

        controller.bind()

        assertNotNull(controller.currentLayout)
        assertTrue(host.layouts.isNotEmpty())
        assertEquals(R.id.editorRoot, binding.root.id)
        assertNotNull(binding.glSurfaceView)
        assertNotNull(binding.editorTopBar)
        assertNotNull(binding.canvasContainer)
        assertNotNull(binding.categoryRail)
        assertEquals(editStoreBefore, EditorHostRegistry.editStore)
        assertEquals(gallerySinkBefore, EditorHostRegistry.gallerySink)
        assertEquals(ortBefore, OrtSessionHost.sessionManager)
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
    fun shouldIgnoreHiddenMandatoryGestureTopInset_whilePreservingCutoutAndSystemBars() {
        val hiddenStatusWithGesture = androidx.core.view.WindowInsetsCompat.Builder()
            .setInsets(
                androidx.core.view.WindowInsetsCompat.Type.mandatorySystemGestures(),
                androidx.core.graphics.Insets.of(0, 72, 0, 48)
            )
            .setInsets(
                androidx.core.view.WindowInsetsCompat.Type.displayCutout(),
                androidx.core.graphics.Insets.of(84, 0, 0, 0)
            )
            .build()

        val extracted = EditorWorkspaceController.extractWorkspaceInsetsPx(hiddenStatusWithGesture)
        assertEquals(84f, extracted.left)
        assertEquals(0f, extracted.top)
        assertEquals(0f, extracted.right)
        assertEquals(0f, extracted.bottom)

        val visibleBars = androidx.core.view.WindowInsetsCompat.Builder()
            .setInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars(),
                androidx.core.graphics.Insets.of(0, 48, 0, 32)
            )
            .build()
        val withBars = EditorWorkspaceController.extractWorkspaceInsetsPx(visibleBars)
        assertEquals(48f, withBars.top)
        assertEquals(32f, withBars.bottom)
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
    fun shouldHit44dpTopBarTargetsAtCornersEdgesAndCenter_viaRealTouchDispatch() {
        val testWindow = EditorTestWindow()
        testWindow.attach(binding.root)
        try {
            controller.bind()
            assertTopBarTouchTargetsThroughRealDispatch()
        } finally {
            testWindow.close()
        }
    }

    private fun assertTopBarTouchTargetsThroughRealDispatch() {
        val scenarios = listOf(
            "default" to EditorWorkspaceInsets.None,
            "insets" to EditorWorkspaceInsets(left = 32f, top = 24f, bottom = 16f)
        )
        scenarios.forEach { (label, insets) ->
            layoutRootForTouch(800f, 360f, insets)
            val topBarRect = rectInRoot(binding.editorTopBar)

            val actions = listOf(
                TopBarAction(binding.btnDoneSlot, "done $label") { host.saveRequests },
                TopBarAction(binding.btnUndoSlot, "undo $label") { host.undoRequests },
                TopBarAction(binding.btnRedoSlot, "redo $label") { host.redoRequests },
                TopBarAction(binding.btnExportSlot, "export $label") { host.exportRequests }
            )
            actions.forEach { action ->
                val slotRect = rectInRoot(action.slot)
                pointsWithin44dp(slotRect).forEach { (x, y) ->
                    host.clear()
                    tapAt(slotRect.left + x, slotRect.top + y)
                    assertEquals(
                        "${action.name} tap at ($x,$y) should trigger once",
                        1,
                        action.requests()
                    )
                    assertOtherTopBarActionsStayIdle(action.name, action.slot)
                }
            }

            val compareSlotRect = rectInRoot(binding.btnCompareSlot)
            pointsWithin44dp(compareSlotRect).forEach { (x, y) ->
                host.clear()
                val xRoot = compareSlotRect.left + x
                val yRoot = compareSlotRect.top + y
                dispatchAt(MotionEvent.ACTION_DOWN, xRoot, yRoot)
                assertEquals("compare $label down at ($x,$y)", listOf(true), host.compareEvents)
                dispatchAt(MotionEvent.ACTION_UP, xRoot, yRoot)
                ShadowLooper.idleMainLooper()
                assertEquals(
                    "compare $label up at ($x,$y)",
                    listOf(true, false),
                    host.compareEvents
                )
                assertOtherTopBarActionsStayIdle("compare $label", binding.btnCompareSlot)
            }

            // Outside the 44dp slots: top bar padding and the canvas area below must not trigger.
            host.clear()
            tapAt(topBarRect.left + dp(2f), topBarRect.top + topBarRect.height() / 2f)
            assertNoTopBarActionTriggered("top bar padding $label")
            val doneRect = rectInRoot(binding.btnDoneSlot)
            tapAt(doneRect.exactCenterX(), topBarRect.bottom + dp(2f))
            assertNoTopBarActionTriggered("canvas below top bar $label")
        }
    }

    private fun pointsWithin44dp(rect: android.graphics.Rect): List<Pair<Float, Float>> {
        val width = rect.width().toFloat()
        val height = rect.height().toFloat()
        assertEquals("slot width must be 44dp", dp(44f), width, 0.5f)
        assertEquals("slot height must be 44dp", dp(44f), height, 0.5f)
        return listOf(
            dp(1f) to dp(1f),
            width - dp(1f) to dp(1f),
            dp(1f) to height - dp(1f),
            width - dp(1f) to height - dp(1f),
            dp(2f) to height / 2f,
            width / 2f to dp(2f),
            width / 2f to height / 2f,
            width - dp(2f) to height / 2f,
            width / 2f to height - dp(2f)
        )
    }

    private fun assertNoTopBarActionTriggered(label: String) {
        assertEquals("$label triggered Done", 0, host.saveRequests)
        assertEquals("$label triggered Undo", 0, host.undoRequests)
        assertEquals("$label triggered Redo", 0, host.redoRequests)
        assertEquals("$label triggered Export", 0, host.exportRequests)
        assertTrue("$label triggered Compare", host.compareEvents.isEmpty())
    }

    private fun assertOtherTopBarActionsStayIdle(name: String, activeSlot: View) {
        if (activeSlot !== binding.btnDoneSlot) assertEquals("$name touched Done", 0, host.saveRequests)
        if (activeSlot !== binding.btnUndoSlot) assertEquals("$name touched Undo", 0, host.undoRequests)
        if (activeSlot !== binding.btnRedoSlot) assertEquals("$name touched Redo", 0, host.redoRequests)
        if (activeSlot !== binding.btnExportSlot) assertEquals("$name touched Export", 0, host.exportRequests)
        if (activeSlot !== binding.btnCompareSlot) {
            assertTrue("$name touched Compare", host.compareEvents.isEmpty())
        }
    }

    private data class TopBarAction(
        val slot: View,
        val name: String,
        val requests: () -> Int
    )

    private fun layoutRootForTouch(
        widthDp: Float,
        heightDp: Float,
        insets: EditorWorkspaceInsets = EditorWorkspaceInsets.None
    ) {
        controller.updateWindowMetrics(widthDp, heightDp, insets)
        val widthPx = Math.round(widthDp * density)
        val heightPx = Math.round(heightDp * density)
        binding.root.measure(
            MeasureSpec.makeMeasureSpec(widthPx, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(heightPx, MeasureSpec.EXACTLY)
        )
        binding.root.layout(0, 0, widthPx, heightPx)
        ShadowLooper.idleMainLooper()
    }

    private fun tapAt(x: Float, y: Float) {
        dispatchAt(MotionEvent.ACTION_DOWN, x, y)
        dispatchAt(MotionEvent.ACTION_UP, x, y)
        ShadowLooper.idleMainLooper()
    }

    private fun dispatchAt(action: Int, x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, x, y, 0)
        try {
            binding.root.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun rectInRoot(view: View): android.graphics.Rect {
        var left = 0
        var top = 0
        var current: View? = view
        while (current != null && current !== binding.root) {
            left += current.left
            top += current.top
            current = current.parent as? View
        }
        return android.graphics.Rect(left, top, left + view.width, top + view.height)
    }

    private fun dp(value: Float): Float = value * density

    private val density: Float
        get() = binding.root.resources.displayMetrics.density

    @Test
    fun shouldKeepProductionWorkspaceHostDefaultUnset_andAllowTestOverride() {
        val original = EditorWorkspaceHost.hostOverride
        try {
            assertNull(EditorWorkspaceHost.hostOverride)

            EditorWorkspaceHost.hostOverride = host

            assertSame(host, EditorWorkspaceHost.hostOverride)
        } finally {
            EditorWorkspaceHost.hostOverride = original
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
