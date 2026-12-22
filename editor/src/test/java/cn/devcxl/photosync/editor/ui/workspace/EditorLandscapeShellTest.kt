package cn.devcxl.photosync.editor.ui.workspace

import java.io.File
import java.io.InputStream

import android.content.ComponentName
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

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
import org.robolectric.shadows.ShadowLooper

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.domain.BaseLook
import cn.devcxl.photosync.editor.ui.EditorActivity
import cn.devcxl.photosync.editor.ui.gesture.EditorGroup
import cn.devcxl.photosync.editor.ui.gesture.EditorTool

/**
 * Seam under test: the real single landscape shell (`activity_editor.xml`) driven through
 * [EditorWorkspaceController] and a recording [EditorWorkspaceHost]. No GL renderer, MediaPipe
 * engine, ONNX session or database is started; assertions stay on observable shell geometry,
 * rail/drawer interaction and manifest/resource guards for ticket 02.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi")
class EditorLandscapeShellTest {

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
    fun shouldApplyEveryNormalMatrixSizeToShell_whenDrawerIsExpanded() {
        controller.bind()
        val scenes = listOf(
            NormalScene(640f, 320f, 48f, 244f, 348f, 276f),
            NormalScene(800f, 360f, 48f, 244f, 508f, 316f),
            NormalScene(915f, 412f, 48f, 244f, 623f, 368f),
            NormalScene(853f, 533f, 52f, 272f, 529f, 489f),
            NormalScene(1024f, 640f, 56f, 300f, 668f, 596f),
            NormalScene(1280f, 800f, 56f, 300f, 924f, 756f)
        )

        scenes.forEach { scene ->
            controller.updateWindowMetrics(scene.widthDp, scene.heightDp)
            controller.setDrawerExpanded(true)
            val layout = checkNotNull(controller.currentLayout)

            assertEquals(scene.widthDp, layout.safeWidth, TOLERANCE)
            assertEquals(scene.heightDp, layout.safeHeight, TOLERANCE)
            assertEquals(scene.railWidthDp, layout.railWidth, TOLERANCE)
            assertEquals(scene.drawerWidthDp, layout.drawerWidth, TOLERANCE)
            assertEquals(scene.canvasWidthDp, layout.canvasWidth, TOLERANCE)
            assertEquals(scene.canvasHeightDp, layout.canvasHeight, TOLERANCE)

            assertBounds(binding.editorTopBar, 0f, 0f, scene.widthDp, 44f)
            assertBounds(binding.editorTopBarBackground, 0f, 0f, scene.widthDp, 44f)
            assertBounds(
                binding.canvasContainer,
                0f,
                44f,
                scene.canvasWidthDp,
                scene.canvasHeightDp
            )
            assertBounds(
                binding.bottomPanel,
                scene.canvasWidthDp,
                44f,
                scene.drawerWidthDp,
                scene.canvasHeightDp
            )
            assertBounds(
                binding.categoryRail,
                scene.widthDp - scene.railWidthDp,
                44f,
                scene.railWidthDp,
                scene.canvasHeightDp
            )
            assertEquals(View.VISIBLE, binding.bottomPanel.visibility)
            assertEquals(View.VISIBLE, binding.categoryRail.visibility)
            assertEquals(View.VISIBLE, binding.canvasContainer.visibility)
        }
    }

    @Test
    fun shouldDeductInsetsAndKeepContentInsideSafeRect_whenWindowIs800x360WithInsets() {
        controller.bind()
        controller.updateWindowMetrics(
            windowWidthDp = 800f,
            windowHeightDp = 360f,
            insets = EditorWorkspaceInsets(left = 32f, top = 24f, bottom = 16f)
        )
        controller.setDrawerExpanded(true)

        val layout = checkNotNull(controller.currentLayout)
        assertEquals(EditorLayoutMode.NORMAL, layout.mode)
        assertEquals(EditorSizeTier.COMPACT, layout.tier)
        assertEquals(768f, layout.safeWidth, TOLERANCE)
        assertEquals(320f, layout.safeHeight, TOLERANCE)
        assertEquals(48f, layout.railWidth, TOLERANCE)
        assertEquals(244f, layout.drawerWidth, TOLERANCE)
        assertEquals(476f, layout.canvasWidth, TOLERANCE)
        assertEquals(276f, layout.canvasHeight, TOLERANCE)

        assertBounds(binding.editorTopBar, 32f, 24f, 768f, 44f)
        assertBounds(binding.editorTopBarBackground, 0f, 0f, 800f, 68f)
        assertBounds(binding.canvasContainer, 32f, 68f, 476f, 276f)
        assertBounds(binding.bottomPanel, 508f, 68f, 244f, 276f)
        assertBounds(binding.categoryRail, 752f, 68f, 48f, 276f)
        assertEquals(800f, boundsOf(binding.editorTopBar).right, TOLERANCE)
        assertEquals(68f, boundsOf(binding.editorTopBar).bottom, TOLERANCE)
    }

    @Test
    fun shouldPushCanvasAndHideDrawer_whenDrawerCollapses() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)

        assertBounds(binding.canvasContainer, 0f, 44f, 752f, 316f)
        assertEquals(View.GONE, binding.bottomPanel.visibility)

        controller.setDrawerExpanded(true)

        assertBounds(binding.canvasContainer, 0f, 44f, 508f, 316f)
        assertBounds(binding.bottomPanel, 508f, 44f, 244f, 316f)
        assertEquals(View.VISIBLE, binding.bottomPanel.visibility)
    }

    @Test
    fun shouldKeepTopBarGeometryAndChildOrderStable_whenDrawerToggles() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)
        controller.setDrawerExpanded(true)

        val topBarBefore = boundsOf(binding.editorTopBar)
        val topBarParamsBefore = binding.editorTopBar.layoutParams
        val orderBefore = topBarChildIds()
        val sizesBefore = topBarChildSizes()

        controller.setDrawerExpanded(false)
        controller.setDrawerExpanded(true)

        assertEquals(topBarBefore, boundsOf(binding.editorTopBar))
        assertEquals(topBarParamsBefore.width, binding.editorTopBar.layoutParams.width)
        assertEquals(topBarParamsBefore.height, binding.editorTopBar.layoutParams.height)
        assertEquals(orderBefore, topBarChildIds())
        assertEquals(sizesBefore, topBarChildSizes())
        assertEquals(44f, boundsOf(binding.editorTopBar).height, TOLERANCE)
    }

    @Test
    fun shouldProvideFixedTopBarSupportingGeometryAndExistingContentDescriptions() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)

        assertEquals(44f, boundsOf(binding.editorTopBar).height, TOLERANCE)
        assertEquals(
            listOf(
                R.id.btnDoneSlot,
                R.id.baseLookToggleSlot,
                R.id.editorStatusSlot,
                R.id.btnUndoSlot,
                R.id.btnRedoSlot,
                R.id.btnExportSlot,
                R.id.btnCompareSlot
            ),
            topBarChildIds()
        )

        listOf(
            binding.btnDone to R.id.btnDoneSlot,
            binding.btnUndo to R.id.btnUndoSlot,
            binding.btnRedo to R.id.btnRedoSlot,
            binding.btnExport to R.id.btnExportSlot,
            binding.btnCompare to R.id.btnCompareSlot
        ).forEach { (button, slotId) ->
            assertDpSize(button, 36f, 36f)
            val slot = binding.editorTopBar.findViewById<View>(slotId)
            assertDpSize(slot, 44f, 44f)
            assertNotNull("$slotId must expose a >=44dp touch target", slot.touchDelegate)
        }
        assertDpHeight(binding.baseLookToggleSlot, 44f)
        assertDpHeight(binding.baseLookToggle, 44f)
        assertTrue(
            "baseLookToggleSlot must not remap touches on the composite toggle",
            binding.baseLookToggleSlot.touchDelegate == null
        )

        val context = binding.root.context
        assertEquals(context.getString(R.string.editor_done), binding.btnDone.contentDescription)
        assertEquals(context.getString(R.string.editor_undo), binding.btnUndo.contentDescription)
        assertEquals(context.getString(R.string.editor_redo), binding.btnRedo.contentDescription)
        assertEquals(context.getString(R.string.editor_export), binding.btnExport.contentDescription)
        assertEquals(context.getString(R.string.editor_compare), binding.btnCompare.contentDescription)
        assertNotNull(binding.editorStatusSlot)
        val statusParams = binding.editorStatusSlot.layoutParams as LinearLayout.LayoutParams
        assertEquals(0, statusParams.width)
        assertEquals(1f, statusParams.weight, TOLERANCE)
    }

    @Test
    fun shouldKeepTopBarPaddingAndActionSpacingPerSpec() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)

        assertEquals(dpToPx(12f), binding.editorTopBar.paddingStart)
        assertEquals(dpToPx(12f), binding.editorTopBar.paddingEnd)

        val margins = listOf(
            binding.baseLookToggleSlot,
            binding.editorStatusSlot,
            binding.btnRedoSlot,
            binding.btnExportSlot,
            binding.btnCompareSlot
        ).map { (it.layoutParams as LinearLayout.LayoutParams).marginStart }
        margins.forEach { margin ->
            assertEquals("action groups must be separated by 8dp", dpToPx(8f), margin)
        }
    }

    @Test
    fun shouldDeliverEachBaseLookHalfClickWith44dpTargets_whenRawToggleVisible() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)
        binding.baseLookToggleSlot.visibility = View.VISIBLE
        binding.baseLookToggle.visibility = View.VISIBLE
        host.clear()

        val cameraDefault = binding.baseLookToggle.findViewById<TextView>(R.id.baseLookCameraDefault)
        val linearNeutral = binding.baseLookToggle.findViewById<TextView>(R.id.baseLookLinearNeutral)
        listOf(cameraDefault, linearNeutral).forEach { half ->
            assertTrue("${half.id} must be clickable", half.isClickable)
            assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, half.layoutParams.height)
            assertTrue("${half.id} width must be >= 44dp", half.minimumWidth >= dpToPx(44f))
            assertTrue("${half.id} height must be >= 44dp", half.minimumHeight >= dpToPx(44f))
        }
        assertEquals(dpToPx(44f), binding.baseLookToggle.layoutParams.height)

        val widthSpec = View.MeasureSpec.makeMeasureSpec(dpToPx(400f), View.MeasureSpec.AT_MOST)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(dpToPx(44f), View.MeasureSpec.EXACTLY)
        binding.baseLookToggle.measure(widthSpec, heightSpec)
        binding.baseLookToggle.layout(
            0,
            0,
            binding.baseLookToggle.measuredWidth,
            binding.baseLookToggle.measuredHeight
        )
        assertEquals(dpToPx(44f), cameraDefault.height)
        assertEquals(dpToPx(44f), linearNeutral.height)
        assertTrue(cameraDefault.width >= dpToPx(44f))
        assertTrue(linearNeutral.width >= dpToPx(44f))

        assertTrue(cameraDefault.performClick())
        assertEquals(listOf(BaseLook.CAMERA_DEFAULT), host.baseLooks)

        assertTrue(linearNeutral.performClick())
        assertEquals(
            listOf(BaseLook.CAMERA_DEFAULT, BaseLook.LINEAR_NEUTRAL),
            host.baseLooks
        )
    }

    @Test
    fun shouldDefaultToToneExposureWithRailOrderAndCollapsedDrawer() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)

        assertEquals(EditorGroup.TONE, controller.selectedGroup)
        assertEquals(EditorTool.EXPOSURE, controller.selectedTool)
        assertFalse(controller.isDrawerExpanded)
        assertTrue(binding.railTone.isSelected)
        assertFalse(binding.railPreset.isSelected)
        assertFalse(binding.railAi.isSelected)
        assertEquals(View.GONE, binding.bottomPanel.visibility)
        assertEquals(View.VISIBLE, binding.categoryRail.visibility)
        assertEquals(
            listOf(
                R.id.railPreset,
                R.id.railGeometry,
                R.id.railTone,
                R.id.railColor,
                R.id.railDetail,
                R.id.railPortrait,
                R.id.railAi
            ),
            (0 until binding.categoryRailItems.childCount)
                .map { binding.categoryRailItems.getChildAt(it).id }
        )
    }

    @Test
    fun shouldSwitchCategoryAndExpandDrawer_whenUnselectedRailItemClicked() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)
        host.clear()

        binding.railColor.performClick()

        assertEquals(EditorGroup.COLOR, controller.selectedGroup)
        assertEquals(EditorTool.TEMPERATURE, controller.selectedTool)
        assertTrue(controller.isDrawerExpanded)
        assertEquals(listOf(EditorGroup.COLOR to EditorTool.TEMPERATURE), host.categorySelections)
        assertEquals(listOf(true), host.drawerEvents)
        assertTrue(binding.railColor.isSelected)
        assertFalse(binding.railTone.isSelected)
        assertEquals(View.VISIBLE, binding.bottomPanel.visibility)
        assertBounds(binding.canvasContainer, 0f, 44f, 508f, 316f)

        binding.railColor.performClick()

        assertFalse(controller.isDrawerExpanded)
        assertEquals(listOf(true, false), host.drawerEvents)
        assertEquals(View.GONE, binding.bottomPanel.visibility)
        assertBounds(binding.canvasContainer, 0f, 44f, 752f, 316f)

        binding.railTone.performClick()

        assertEquals(EditorGroup.TONE, controller.selectedGroup)
        assertEquals(EditorTool.EXPOSURE, controller.selectedTool)
        assertTrue(controller.isDrawerExpanded)
        assertEquals(View.VISIBLE, binding.bottomPanel.visibility)
    }

    @Test
    fun shouldKeepRailItemsFullWidthAndAtLeast36dpTall() {
        val minimumHeight = binding.root.resources.getDimensionPixelSize(R.dimen.editor_rail_min_item_height)
        assertTrue(minimumHeight >= dpToPx(36f))

        val items = listOf(
            binding.railPreset,
            binding.railGeometry,
            binding.railTone,
            binding.railColor,
            binding.railDetail,
            binding.railPortrait,
            binding.railAi
        )
        items.forEach { item ->
            assertEquals(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (item.layoutParams as LinearLayout.LayoutParams).width
            )
            assertEquals(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                (item.layoutParams as LinearLayout.LayoutParams).height
            )
            assertTrue(item.minimumHeight >= dpToPx(36f))
        }
    }

    @Test
    fun shouldKeepNavigationAndDrawerState_whenSameControllerResizesAndInsetsChange() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)
        binding.railColor.performClick()

        controller.updateWindowMetrics(
            windowWidthDp = 800f,
            windowHeightDp = 360f,
            insets = EditorWorkspaceInsets(left = 32f, top = 24f, bottom = 16f)
        )
        assertEquals(EditorGroup.COLOR, controller.selectedGroup)
        assertEquals(EditorTool.TEMPERATURE, controller.selectedTool)
        assertTrue(controller.isDrawerExpanded)
        assertTrue(binding.railColor.isSelected)
        assertBounds(binding.editorTopBar, 32f, 24f, 768f, 44f)
        assertBounds(binding.canvasContainer, 32f, 68f, 476f, 276f)

        controller.updateWindowMetrics(1024f, 640f)

        assertEquals(EditorGroup.COLOR, controller.selectedGroup)
        assertEquals(EditorTool.TEMPERATURE, controller.selectedTool)
        assertTrue(controller.isDrawerExpanded)
        assertBounds(binding.canvasContainer, 0f, 44f, 668f, 596f)
        assertBounds(binding.bottomPanel, 668f, 44f, 300f, 596f)
        assertBounds(binding.categoryRail, 968f, 44f, 56f, 596f)
    }

    @Test
    fun shouldMatchFullAcceptanceMatrixAcrossNormalDegradedAndSingleWindow() {
        controller.bind()
        val matrix = listOf(
            MatrixScene(
                "640x320 compact", 640f, 320f, EditorWorkspaceInsets.None,
                EditorLayoutMode.NORMAL, EditorSizeTier.COMPACT,
                48f, 244f, 280f, 244f, 348f, 592f, 276f
            ),
            MatrixScene(
                "800x360 compact", 800f, 360f, EditorWorkspaceInsets.None,
                EditorLayoutMode.NORMAL, EditorSizeTier.COMPACT,
                48f, 244f, 280f, 244f, 508f, 752f, 316f
            ),
            MatrixScene(
                "915x412 compact", 915f, 412f, EditorWorkspaceInsets.None,
                EditorLayoutMode.NORMAL, EditorSizeTier.COMPACT,
                48f, 244f, 280f, 244f, 623f, 867f, 368f
            ),
            MatrixScene(
                "853x533 medium", 853f, 533f, EditorWorkspaceInsets.None,
                EditorLayoutMode.NORMAL, EditorSizeTier.MEDIUM,
                52f, 272f, 320f, 272f, 529f, 801f, 489f
            ),
            MatrixScene(
                "1024x640 expanded", 1024f, 640f, EditorWorkspaceInsets.None,
                EditorLayoutMode.NORMAL, EditorSizeTier.EXPANDED,
                56f, 300f, 360f, 300f, 668f, 968f, 596f
            ),
            MatrixScene(
                "1280x800 expanded", 1280f, 800f, EditorWorkspaceInsets.None,
                EditorLayoutMode.NORMAL, EditorSizeTier.EXPANDED,
                56f, 300f, 360f, 300f, 924f, 1224f, 756f
            ),
            MatrixScene(
                "600x300 degraded", 600f, 300f, EditorWorkspaceInsets.None,
                EditorLayoutMode.DEGRADED, EditorSizeTier.COMPACT,
                48f, 244f, 240f, 244f, 308f, 552f, 256f
            ),
            MatrixScene(
                "560x280 degraded threshold", 560f, 280f, EditorWorkspaceInsets.None,
                EditorLayoutMode.DEGRADED, EditorSizeTier.COMPACT,
                48f, 244f, 240f, 244f, 268f, 512f, 236f
            ),
            MatrixScene(
                "500x260 single window", 500f, 260f, EditorWorkspaceInsets.None,
                EditorLayoutMode.SINGLE_WINDOW, EditorSizeTier.COMPACT,
                48f, 0f, 0f, 500f, 0f, 452f, 216f
            ),
            MatrixScene(
                "800x360 inset safe rect",
                800f,
                360f,
                EditorWorkspaceInsets(left = 32f, top = 24f, bottom = 16f),
                EditorLayoutMode.NORMAL,
                EditorSizeTier.COMPACT,
                48f,
                244f,
                280f,
                244f,
                476f,
                720f,
                276f
            )
        )

        matrix.forEach { scene ->
            controller.updateWindowMetrics(scene.windowWidthDp, scene.windowHeightDp, scene.insets)
            controller.setDrawerExpanded(true)
            shadowIdle()
            val expanded = checkNotNull(controller.currentLayout)
            assertEquals(scene.name, scene.mode, expanded.mode)
            assertEquals(scene.name, scene.tier, expanded.tier)
            assertEquals(scene.name, scene.safeWidth, expanded.safeWidth, TOLERANCE)
            assertEquals(scene.name, scene.safeHeight, expanded.safeHeight, TOLERANCE)
            val singleWindow = scene.mode == EditorLayoutMode.SINGLE_WINDOW
            val expandedRail = if (singleWindow) 0f else scene.railWidthDp
            assertEquals(scene.name, expandedRail, expanded.railWidth, TOLERANCE)
            assertEquals(scene.name, scene.drawerBaseWidthDp, expanded.drawerBaseWidth, TOLERANCE)
            assertEquals(scene.name, scene.minimumCanvasWidthDp, expanded.minimumCanvasWidth, TOLERANCE)
            assertEquals(scene.name, scene.expandedDrawerWidthDp, expanded.drawerWidth, TOLERANCE)
            assertEquals(scene.name, scene.expandedCanvasWidthDp, expanded.canvasWidth, TOLERANCE)
            assertEquals(scene.name, scene.workspaceHeightDp, expanded.canvasHeight, TOLERANCE)

            val left = scene.insets.left
            val top = scene.insets.top
            assertBounds(binding.editorTopBar, left, top, scene.safeWidth, 44f)
            assertBounds(
                binding.editorTopBarBackground,
                0f,
                0f,
                scene.windowWidthDp,
                top + 44f
            )
            assertEquals(44f, expanded.topBarHeight, TOLERANCE)
            assertEquals(scene.workspaceHeightDp, expanded.workspaceHeight, TOLERANCE)
            assertBounds(
                binding.canvasContainer,
                left,
                top + 44f,
                scene.expandedCanvasWidthDp,
                scene.workspaceHeightDp
            )
            assertBounds(
                binding.bottomPanel,
                left + scene.expandedCanvasWidthDp,
                top + 44f,
                scene.expandedDrawerWidthDp,
                scene.workspaceHeightDp
            )
            assertBounds(
                binding.categoryRail,
                left + scene.safeWidth - expandedRail,
                top + 44f,
                expandedRail,
                scene.workspaceHeightDp
            )
            if (singleWindow) {
                assertEquals(View.GONE, binding.canvasContainer.visibility)
                assertEquals(View.GONE, binding.categoryRail.visibility)
                assertEquals(View.VISIBLE, binding.bottomPanel.visibility)
            } else {
                assertEquals(View.VISIBLE, binding.canvasContainer.visibility)
                assertEquals(View.VISIBLE, binding.categoryRail.visibility)
                assertEquals(View.VISIBLE, binding.bottomPanel.visibility)
                assertRectanglesMeetWithoutOverlap(scene)
            }
            assertTopBarContracts()
            assertRailReachable(expanded)

            controller.setDrawerExpanded(false)
            shadowIdle()
            val collapsed = checkNotNull(controller.currentLayout)
            val collapsedRail = scene.railWidthDp
            assertEquals(scene.name, collapsedRail, collapsed.railWidth, TOLERANCE)
            assertEquals(scene.name, 0f, collapsed.drawerWidth, TOLERANCE)
            assertEquals(scene.name, scene.collapsedCanvasWidthDp, collapsed.canvasWidth, TOLERANCE)
            assertEquals(scene.name, scene.workspaceHeightDp, collapsed.canvasHeight, TOLERANCE)
            assertBounds(
                binding.canvasContainer,
                left,
                top + 44f,
                scene.collapsedCanvasWidthDp,
                scene.workspaceHeightDp
            )
            assertBounds(
                binding.categoryRail,
                left + scene.safeWidth - collapsedRail,
                top + 44f,
                collapsedRail,
                scene.workspaceHeightDp
            )
            assertEquals(View.VISIBLE, binding.canvasContainer.visibility)
            assertEquals(View.VISIBLE, binding.categoryRail.visibility)
            assertEquals(View.GONE, binding.bottomPanel.visibility)
            assertTopBarContracts()
            assertRailReachable(collapsed)
        }
    }

    @Test
    @Config(fontScale = 1.3f)
    fun shouldKeepTopBarRailAndLargeTextReachableAtRequiredLargeFontSizes() {
        controller.bind()
        listOf(
            640f to 320f,
            800f to 360f,
            1024f to 640f
        ).forEach { (widthDp, heightDp) ->
            controller.updateWindowMetrics(widthDp, heightDp)
            controller.setDrawerExpanded(true)
            val layout = checkNotNull(controller.currentLayout)
            assertEquals(44f, layout.topBarHeight, TOLERANCE)
            assertEquals(heightDp - 44f, layout.canvasHeight, TOLERANCE)
            assertBounds(binding.editorTopBar, 0f, 0f, widthDp, 44f)
            assertTopBarContracts()
            assertNoUnexpectedTextClipping(binding.editorTopBar)
            assertRailReachable(layout)
        }
    }

    private fun assertRailReachable(layout: EditorWorkspaceLayout) {
        val rail = binding.categoryRail
        if (!layout.railVisible || layout.railWidth <= 0f) {
            assertEquals(View.GONE, rail.visibility)
            return
        }
        assertEquals(View.VISIBLE, rail.visibility)
        val railWidthPx = dpToPx(layout.railWidth)
        val railHeightPx = dpToPx(layout.workspaceRect.height)
        rail.measure(
            MeasureSpec.makeMeasureSpec(railWidthPx, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(railHeightPx, MeasureSpec.EXACTLY)
        )
        rail.layout(0, 0, railWidthPx, railHeightPx)
        shadowIdle()

        val items = listOf(
            binding.railPreset,
            binding.railGeometry,
            binding.railTone,
            binding.railColor,
            binding.railDetail,
            binding.railPortrait,
            binding.railAi
        )
        items.forEach { item ->
            assertEquals(railWidthPx, item.width)
            assertTrue(item.height >= dpToPx(36f))
            assertEquals(View.VISIBLE, item.visibility)
            assertNoUnexpectedTextClipping(item, allowedEllipsisIds = emptySet())
        }
        rail.scrollTo(0, 0)
        shadowIdle()
        assertEquals(0, rail.scrollY)
        assertTrue(binding.railPreset.top >= 0)
        rail.scrollTo(0, binding.categoryRailItems.height)
        shadowIdle()
        assertTrue(binding.railAi.bottom <= rail.scrollY + railHeightPx + 1)
        rail.scrollTo(0, 0)
        shadowIdle()
    }

    private fun assertTopBarContracts() {
        assertEquals(44f, boundsOf(binding.editorTopBar).height, TOLERANCE)
        assertEquals(
            listOf(
                R.id.btnDoneSlot,
                R.id.baseLookToggleSlot,
                R.id.editorStatusSlot,
                R.id.btnUndoSlot,
                R.id.btnRedoSlot,
                R.id.btnExportSlot,
                R.id.btnCompareSlot
            ),
            topBarChildIds()
        )
        listOf(
            binding.btnDone to R.id.btnDoneSlot,
            binding.btnUndo to R.id.btnUndoSlot,
            binding.btnRedo to R.id.btnRedoSlot,
            binding.btnExport to R.id.btnExportSlot,
            binding.btnCompare to R.id.btnCompareSlot
        ).forEach { (button, slotId) ->
            assertDpSize(button, 36f, 36f)
            val slot = binding.editorTopBar.findViewById<View>(slotId)
            assertDpSize(slot, 44f, 44f)
            assertNotNull("$slotId must expose a >=44dp touch target", slot.touchDelegate)
        }
        assertDpHeight(binding.baseLookToggleSlot, 44f)
        assertDpHeight(binding.baseLookToggle, 44f)
    }

    private fun assertRectanglesMeetWithoutOverlap(scene: MatrixScene) {
        val left = scene.insets.left
        val top = scene.insets.top
        val canvasRight = left + scene.expandedCanvasWidthDp
        assertBounds(binding.canvasContainer, left, top + 44f, scene.expandedCanvasWidthDp, scene.workspaceHeightDp)
        assertBounds(binding.bottomPanel, canvasRight, top + 44f, scene.expandedDrawerWidthDp, scene.workspaceHeightDp)
        assertBounds(
            binding.categoryRail,
            canvasRight + scene.expandedDrawerWidthDp,
            top + 44f,
            scene.railWidthDp,
            scene.workspaceHeightDp
        )
        assertTrue(
            "${scene.name}: canvas, drawer and rail must not overlap",
            scene.expandedCanvasWidthDp >= 0f &&
                scene.expandedDrawerWidthDp >= 0f &&
                scene.railWidthDp >= 0f
        )
    }

    private fun shadowIdle() {
        ShadowLooper.idleMainLooper()
    }

    @Test
    fun shouldDeclareSensorLandscapeRequiredConfigChangesAndAdjustResize() {
        val context = RuntimeEnvironment.getApplication()
        val info = context.packageManager.getActivityInfo(
            ComponentName(context, EditorActivity::class.java),
            0
        )
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, info.screenOrientation)
        val required = ActivityInfo.CONFIG_ORIENTATION or
            ActivityInfo.CONFIG_SCREEN_SIZE or
            ActivityInfo.CONFIG_SCREEN_LAYOUT or
            ActivityInfo.CONFIG_KEYBOARD_HIDDEN or
            ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE
        assertEquals(required, info.configChanges and required)
        val allowed = required or ActivityInfo.CONFIG_MCC or ActivityInfo.CONFIG_MNC
        assertEquals(
            "Only required window/layout configChanges may be declared; got ${info.configChanges}",
            0,
            info.configChanges and allowed.inv()
        )
        assertEquals(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
            info.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST
        )
        assertFalse(info.exported)
    }

    @Test
    fun shouldKeepOnlyOneActivityEditorLayoutResourceAndItIsHardLandscape() {
        val resDir = editorResDir()
        val defaultLayout = File(resDir, "layout/activity_editor.xml")
        assertTrue("activity_editor.xml must exist under res/layout: $defaultLayout", defaultLayout.isFile)

        val duplicates = resDir.walkTopDown()
            .filter { it.isFile && it.name.startsWith("activity_editor") && it != defaultLayout }
            .toList()
        assertTrue("Only one activity_editor layout/variant may exist; found $duplicates", duplicates.isEmpty())
        val layoutVariantDirs = resDir.listFiles()
            ?.filter { it.isDirectory && it.name.startsWith("layout-") }
            .orEmpty()
        assertTrue(
            "Orientation/alternate layout resource directories must be removed; found $layoutVariantDirs",
            layoutVariantDirs.isEmpty()
        )

        val uiDir = File(resDir.parentFile, "java/cn/devcxl/photosync/editor/ui")
        val orientationBranches = uiDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { source ->
                val text = source.readText()
                text.contains("Configuration.ORIENTATION_") ||
                    text.contains("layout-land") ||
                    text.contains("layout-port")
            }
            .map { it.relativeTo(uiDir).path }
            .toList()
        assertTrue(
            "No orientation layout branch may remain in editor UI sources: $orientationBranches",
            orientationBranches.isEmpty()
        )

        val context = ContextThemeWrapper(
            RuntimeEnvironment.getApplication(),
            androidx.appcompat.R.style.Theme_AppCompat_NoActionBar
        )
        val portraitContext = context.createConfigurationContext(
            Configuration(context.resources.configuration).apply {
                orientation = Configuration.ORIENTATION_PORTRAIT
            }
        )
        val portraitBinding = ActivityEditorBinding.inflate(LayoutInflater.from(portraitContext))
        assertEquals(R.id.editorRoot, portraitBinding.root.id)
        assertNotNull(portraitBinding.editorTopBar)
        assertNotNull(portraitBinding.categoryRail)
        assertNotNull(portraitBinding.canvasContainer)
    }

    private fun editorResDir(): File {
        val candidates = listOf(
            File("src/main/res"),
            File("editor/src/main/res")
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Cannot locate editor res from ${File(".").absolutePath}")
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

    private fun boundsOf(view: View): RectDp {
        val lp = view.layoutParams as FrameLayout.LayoutParams
        return RectDp(
            x = lp.leftMargin / density,
            y = lp.topMargin / density,
            width = lp.width / density,
            height = lp.height / density
        )
    }

    private fun assertBounds(view: View, x: Float, y: Float, width: Float, height: Float) {
        val actual = boundsOf(view)
        assertEquals("${view.id} x", x, actual.x, TOLERANCE)
        assertEquals("${view.id} y", y, actual.y, TOLERANCE)
        assertEquals("${view.id} width", width, actual.width, TOLERANCE)
        assertEquals("${view.id} height", height, actual.height, TOLERANCE)
        assertEquals(Gravity.TOP or Gravity.LEFT, (view.layoutParams as FrameLayout.LayoutParams).gravity)
    }

    private fun assertDpSize(view: View, widthDp: Float, heightDp: Float) {
        assertEquals("${view.id} width", dpToPx(widthDp), view.layoutParams.width)
        assertEquals("${view.id} height", dpToPx(heightDp), view.layoutParams.height)
    }

    private fun assertDpHeight(view: View, heightDp: Float) {
        assertEquals("${view.id} height", dpToPx(heightDp), view.layoutParams.height)
    }

    private fun dpToPx(dp: Float): Int = Math.round(dp * density)

    private data class MatrixScene(
        val name: String,
        val windowWidthDp: Float,
        val windowHeightDp: Float,
        val insets: EditorWorkspaceInsets,
        val mode: EditorLayoutMode,
        val tier: EditorSizeTier,
        val railWidthDp: Float,
        val drawerBaseWidthDp: Float,
        val minimumCanvasWidthDp: Float,
        val expandedDrawerWidthDp: Float,
        val expandedCanvasWidthDp: Float,
        val collapsedCanvasWidthDp: Float,
        val workspaceHeightDp: Float
    ) {
        val safeWidth: Float get() = windowWidthDp - insets.left - insets.right
        val safeHeight: Float get() = windowHeightDp - insets.top - insets.bottom
    }

    private data class NormalScene(
        val widthDp: Float,
        val heightDp: Float,
        val railWidthDp: Float,
        val drawerWidthDp: Float,
        val canvasWidthDp: Float,
        val canvasHeightDp: Float
    )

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
