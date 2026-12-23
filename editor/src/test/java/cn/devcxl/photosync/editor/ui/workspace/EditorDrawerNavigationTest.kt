package cn.devcxl.photosync.editor.ui.workspace

import java.io.File
import java.io.InputStream

import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.View.MeasureSpec
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry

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
import cn.devcxl.photosync.editor.cloud.CloudEditMode
import cn.devcxl.photosync.editor.cloud.CloudGeometryDigest
import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.domain.CloudEditLayerRef
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditParameterKey
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.GeometryOps
import cn.devcxl.photosync.editor.domain.InpaintTileEta
import cn.devcxl.photosync.editor.domain.LiquifyBrushMode
import cn.devcxl.photosync.editor.domain.LiquifyBrushSettings
import cn.devcxl.photosync.editor.domain.RawDenoiseOps
import cn.devcxl.photosync.editor.storage.SkyCustomAsset
import cn.devcxl.photosync.editor.domain.SkyOps
import cn.devcxl.photosync.editor.domain.SubjectBackgroundMode
import cn.devcxl.photosync.editor.lut.CubeLutStore
import cn.devcxl.photosync.editor.settings.InpaintQualityMode
import cn.devcxl.photosync.editor.ui.CloudGeometryGuard
import cn.devcxl.photosync.editor.ui.EditorCloudHost
import cn.devcxl.photosync.editor.ui.EditorTestWindow
import cn.devcxl.photosync.editor.ui.InpaintBrushMode
import cn.devcxl.photosync.editor.ui.gesture.CropHandleMath
import cn.devcxl.photosync.editor.ui.gesture.EditorGroup
import cn.devcxl.photosync.editor.ui.gesture.EditorTool
import cn.devcxl.photosync.editor.ui.panels.EditorPanelController
import cn.devcxl.photosync.editor.ui.panels.EditorPanelKey
import cn.devcxl.photosync.editor.ui.panels.EditorReadoutFormatter
import cn.devcxl.photosync.editor.ui.panels.EditorToolCatalog
import cn.devcxl.photosync.editor.ui.widgets.CloudPanelListener
import cn.devcxl.photosync.editor.ui.widgets.CloudPanelState
import cn.devcxl.photosync.editor.ui.widgets.CurveChannel
import cn.devcxl.photosync.editor.settings.DeviceMemoryTier
import cn.devcxl.photosync.editor.vision.SubjectMask

/**
 * Seam under test: [EditorWorkspaceController] plus the real drawer-bound [EditorPanelController]
 * on the real `activity_editor.xml` layout with fake hosts and an injected IME seam. Covers the
 * ticket 04 navigation rules, fixed header, single scroll region, inline panels, scroll/sub-state
 * memory and Back priority without starting GL, MediaPipe or a database.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi")
class EditorDrawerNavigationTest {

    private lateinit var binding: ActivityEditorBinding
    private lateinit var undo: EditorUndoController
    private lateinit var panelHost: FakePanelHost
    private lateinit var workspaceHost: ConnectedWorkspaceHost
    private lateinit var panel: EditorPanelController
    private lateinit var controller: EditorWorkspaceController
    private lateinit var ime: FakeImeController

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
        undo = EditorUndoController()
        ime = FakeImeController()
        panelHost = FakePanelHost(undo, binding)
        panel = EditorPanelController(
            context = context,
            binding = binding,
            undoController = undo,
            host = panelHost,
            lutStore = CubeLutStore(File(application.filesDir, "drawer-test-luts")),
            owner = TestLifecycleOwner()
        )
        workspaceHost = ConnectedWorkspaceHost(panel)
        controller = EditorWorkspaceController(binding, workspaceHost, ime)
        panelHost.onToolChanged = { tool ->
            controller.syncPanelSelection(panel.currentGroup, tool)
        }
        panelHost.onModifiedStates = { states ->
            controller.updateCategoryModifiedStates(states)
        }
        panelHost.onSkySelectedHandler = { sky ->
            undo.onParameterDrag(undo.currentGraph.copy(sky = sky), EditParameterKey.AI_SKY)
            undo.onParameterRelease()
            panel.refresh()
        }
        installFakeCloudListener()
        controller.bind()
        panel.selectGroup(EditorGroup.TONE)
        layout(800f, 360f)
    }

    private fun installFakeCloudListener() {
        var state = CloudPanelState(
            mode = CloudEditMode.WHOLE_IMAGE,
            prompt = "",
            hasLayer = false,
            opacity = 100,
            featherPx = 16,
            supportsMask = false,
            softMaskWarning = false
        )
        binding.cloudPanelView.bindListener(object : CloudPanelListener {
            override fun onCloudModeSelected(mode: CloudEditMode) {
                state = state.copy(mode = mode)
                binding.cloudPanelView.renderCloudPanel(state)
            }

            override fun onCloudPromptChanged(text: String) {
                state = state.copy(prompt = text)
            }

            override fun onCloudGenerateClicked() = Unit

            override fun onCloudOpacityChanged(opacity: Int) = Unit

            override fun onCloudOpacityCommitted(opacity: Int) = Unit

            override fun onCloudFeatherChanged(featherPx: Int) {
                state = state.copy(featherPx = featherPx)
            }

            override fun onCloudRemoveLayerClicked() = Unit
        })
    }

    @Test
    fun shouldKeepSevenRailItemsInFixedOrderAndDefaultToToneExposureCollapsed() {
        assertEquals(EditorGroup.TONE, controller.selectedGroup)
        assertEquals(EditorTool.EXPOSURE, controller.selectedTool)
        assertFalse(controller.isDrawerExpanded)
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
            (0 until binding.categoryRailItems.childCount).map {
                binding.categoryRailItems.getChildAt(it).id
            }
        )
        assertTrue(binding.railTone.isSelected)
        assertFalse(binding.railColor.isSelected)
        assertTrue(binding.railTone.findViewById<View>(R.id.railToneDot).visibility != View.VISIBLE)
        assertTrue(binding.railColor.findViewById<View>(R.id.railColorDot).visibility != View.VISIBLE)
        assertEquals(View.GONE, binding.bottomPanel.visibility)
    }

    @Test
    fun shouldSwitchCategoryAndToggleDrawerOnRailClicks() {
        binding.railColor.performClick()
        layout(800f, 360f)

        assertEquals(EditorGroup.COLOR, controller.selectedGroup)
        assertEquals(EditorTool.TEMPERATURE, controller.selectedTool)
        assertTrue(controller.isDrawerExpanded)
        assertTrue(binding.railColor.isSelected)
        assertEquals(
            binding.root.context.getString(R.string.editor_tab_color),
            binding.drawerCategoryTitle.text.toString()
        )
        assertEquals(View.VISIBLE, binding.bottomPanel.visibility)

        binding.railColor.performClick()
        assertEquals(EditorGroup.COLOR, controller.selectedGroup)
        assertFalse(controller.isDrawerExpanded)
        assertEquals(View.GONE, binding.bottomPanel.visibility)

        binding.railColor.performClick()
        assertEquals(EditorGroup.COLOR, controller.selectedGroup)
        assertTrue(controller.isDrawerExpanded)
        assertEquals(View.VISIBLE, binding.bottomPanel.visibility)

        binding.railTone.performClick()
        assertEquals(EditorGroup.TONE, controller.selectedGroup)
        assertEquals(EditorTool.EXPOSURE, controller.selectedTool)
        assertTrue(controller.isDrawerExpanded)
    }

    @Test
    fun shouldMarkRailCategoryDotsFromGraphModifications() {
        val context = binding.root.context
        controller.setDrawerExpanded(true)
        layout(800f, 360f)
        modifyGraph { it.copy(tone = it.tone.copy(exposure = 0.5f)) }
        panel.refresh()
        assertEquals(View.VISIBLE, binding.railToneDot.visibility)
        assertEquals(View.GONE, binding.railColorDot.visibility)
        assertTrue(controller.isCategoryMarkedModified(EditorGroup.TONE))
        assertFalse(controller.isCategoryMarkedModified(EditorGroup.COLOR))

        modifyGraph {
            it.copy(
                color = it.color.copy(temp = 12),
                detail = it.detail.copy(clarity = 8),
                geometry = it.geometry.copy(rotate90 = 1),
                portrait = it.portrait.copy(skin = it.portrait.skin.copy(smooth = 20)),
                sky = it.sky.copy(relight = 15)
            )
        }
        panel.refresh()
        assertEquals(View.VISIBLE, binding.railColorDot.visibility)
        assertEquals(View.VISIBLE, binding.railDetailDot.visibility)
        assertEquals(View.VISIBLE, binding.railGeometryDot.visibility)
        assertEquals(View.VISIBLE, binding.railPortraitDot.visibility)
        assertEquals(View.VISIBLE, binding.railAiDot.visibility)
        assertEquals(View.VISIBLE, binding.railPresetDot.visibility)
        assertNotNull(context)

        modifyGraph { EditGraph() }
        panel.refresh()
        assertEquals(View.GONE, binding.railToneDot.visibility)
        assertEquals(View.GONE, binding.railColorDot.visibility)
        assertEquals(View.GONE, binding.railPresetDot.visibility)
    }

    @Test
    fun shouldScrollRailVerticallyToReachAllSevenItemsWhenHeightIsInsufficient() {
        layout(500f, 260f)
        controller.setDrawerExpanded(false)
        layout(500f, 260f)
        val rail = binding.categoryRail
        val railWidthPx = (48f * density).toInt()
        val railHeightPx = (216f * density).toInt()
        rail.measure(
            MeasureSpec.makeMeasureSpec(railWidthPx, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(railHeightPx, MeasureSpec.EXACTLY)
        )
        rail.layout(0, 0, railWidthPx, railHeightPx)
        ShadowLooper.idleMainLooper()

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
            assertTrue(item.height >= (36f * density).toInt())
        }
        assertTrue(binding.categoryRailItems.height > railHeightPx)
        rail.scrollTo(0, binding.categoryRailItems.height - railHeightPx)
        assertTrue(rail.scrollY > 0)
        assertTrue(binding.railAi.bottom <= rail.scrollY + railHeightPx + 1)
    }

    @Test
    fun shouldKeepFixedHeaderOutsideScrollWithTitleCloseAndOrderedSlots() {
        controller.setDrawerExpanded(true)
        controller.selectCategory(EditorGroup.AI)
        controller.selectTool(EditorTool.AI_SUBJECT)
        layout(800f, 360f)
        val header = binding.drawerHeader
        assertEquals(R.id.aiInferenceBar, (header.getChildAt(0) as ViewGroup).id)
        assertEquals(R.id.drawerCloseRow, header.getChildAt(1).id)
        assertEquals(R.id.subToolChipScroll, header.getChildAt(2).id)
        assertEquals(R.id.aspectChipScroll, header.getChildAt(3).id)
        assertEquals(View.GONE, binding.aiInferenceBar.visibility)
        assertEquals(View.VISIBLE, binding.drawerCloseRow.visibility)
        assertEquals(
            binding.root.context.getString(R.string.editor_tab_ai),
            binding.drawerCategoryTitle.text.toString()
        )
        assertEquals(
            binding.root.context.getString(R.string.editor_drawer_close),
            binding.btnDrawerClose.contentDescription
        )
        assertFalse(isDescendant(binding.drawerScroll, binding.drawerHeader))

        val headerTopBefore = header.top
        val headerBottomBefore = header.bottom
        assertTrue(binding.drawerHeader.bottom <= binding.drawerScroll.top + 1)
        val maxScroll = binding.drawerContent.height - binding.drawerScroll.height
        assertTrue(maxScroll > 20)
        binding.drawerScroll.scrollTo(0, maxScroll.coerceAtMost(80))
        ShadowLooper.idleMainLooper()
        assertTrue(binding.drawerScroll.scrollY > 0)
        assertEquals(headerTopBefore, header.top)
        assertEquals(headerBottomBefore, header.bottom)

        workspaceHost.drawerEvents.clear()
        binding.btnDrawerClose.performClick()
        assertFalse(controller.isDrawerExpanded)
        assertEquals(EditorGroup.AI, controller.selectedGroup)
        assertEquals(EditorTool.AI_SUBJECT, controller.selectedTool)
        assertEquals(listOf(false), workspaceHost.drawerEvents)
    }

    private fun isDescendant(root: ViewGroup, target: View): Boolean {
        for (index in 0 until root.childCount) {
            val child = root.getChildAt(index)
            if (child === target) return true
            if (child is ViewGroup && isDescendant(child, target)) return true
        }
        return false
    }

    @Test
    fun shouldKeepAspectChipsOnlyForCropAndScrollSelectedSubToolIntoView() {
        controller.setDrawerExpanded(true)
        controller.selectCategory(EditorGroup.COLOR)
        layout(800f, 360f)
        controller.selectTool(EditorTool.LUT)
        layout(800f, 360f)
        ShadowLooper.idleMainLooper()
        layout(800f, 360f)

        val subScroll = binding.subToolChipScroll
        val subContainer = binding.subToolChipContainer
        assertTrue(subContainer.width > subScroll.width - subScroll.paddingLeft - subScroll.paddingRight)
        val viewport = subScroll.width - subScroll.paddingLeft - subScroll.paddingRight
        val lutChip = findByText(subContainer, R.string.editor_tool_lut)
        assertNotNull(lutChip)
        assertTrue(subScroll.scrollX > 0)
        assertTrue(lutChip!!.left >= subScroll.scrollX)
        assertTrue(lutChip.right <= subScroll.scrollX + viewport)

        subScroll.scrollTo(0, 0)
        ShadowLooper.idleMainLooper()
        assertEquals(0, subScroll.scrollX)
        subScroll.scrollTo(subContainer.width, 0)
        ShadowLooper.idleMainLooper()
        val lastChip = subContainer.getChildAt(subContainer.childCount - 1)
        assertTrue(lastChip.right <= subScroll.scrollX + viewport + 1)

        controller.selectTool(EditorTool.CURVE)
        layout(800f, 360f)
        ShadowLooper.idleMainLooper()
        layout(800f, 360f)
        val curveChip = findByText(subContainer, R.string.editor_tool_curve)
        assertNotNull(curveChip)
        assertTrue(curveChip!!.left >= subScroll.scrollX)
        assertTrue(curveChip.right <= subScroll.scrollX + viewport)

        controller.selectCategory(EditorGroup.GEOMETRY)
        layout(800f, 360f)
        assertEquals(View.VISIBLE, binding.aspectChipScroll.visibility)
        assertEquals(EditorTool.CROP, controller.selectedTool)
        controller.selectTool(EditorTool.STRAIGHTEN)
        layout(800f, 360f)
        assertEquals(View.GONE, binding.aspectChipScroll.visibility)
    }

    @Test
    fun shouldShowModificationSuffixAndResetToolOnDoubleTapAndLongPress() {
        controller.setDrawerExpanded(true)
        controller.selectCategory(EditorGroup.TONE)
        layout(800f, 360f)
        modifyGraph { it.copy(tone = it.tone.copy(brightness = 40)) }
        panel.refresh()
        ShadowLooper.idleMainLooper()
        val brightnessChip = findByText(
            binding.subToolChipContainer,
            R.string.editor_tool_brightness_modified
        ) ?: findByText(binding.subToolChipContainer, R.string.editor_tool_brightness)
        assertNotNull(brightnessChip)
        assertTrue(brightnessChip!!.text.endsWith("•"))

        doubleTap(brightnessChip)
        ShadowLooper.idleMainLooper()
        assertEquals(0, undo.currentGraph.tone.brightness)
        assertEquals(0, undo.currentGraph.tone.exposure.toInt())

        modifyGraph { it.copy(tone = it.tone.copy(contrast = 35)) }
        panel.refresh()
        ShadowLooper.idleMainLooper()
        val contrastChip = findByText(
            binding.subToolChipContainer,
            R.string.editor_tool_contrast_modified
        ) ?: findByText(binding.subToolChipContainer, R.string.editor_tool_contrast)
        assertNotNull(contrastChip)
        longPress(contrastChip!!)
        ShadowLooper.idleMainLooper()
        assertEquals(0, undo.currentGraph.tone.contrast)
    }

    @Test
    fun shouldFollowCloudAvailabilityForChipPanelAndFallback() {
        panelHost.cloudAvailable = false
        controller.setDrawerExpanded(true)
        controller.selectCategory(EditorGroup.AI)
        layout(800f, 360f)
        assertNull(findByText(binding.subToolChipContainer, R.string.editor_tool_ai_cloud))
        assertEquals(View.GONE, binding.cloudPanelView.visibility)

        panelHost.cloudAvailable = true
        panel.refreshCloudAvailability()
        layout(800f, 360f)
        assertNotNull(findByText(binding.subToolChipContainer, R.string.editor_tool_ai_cloud))

        controller.selectTool(EditorTool.AI_CLOUD)
        layout(800f, 360f)
        assertEquals(EditorTool.AI_CLOUD, controller.selectedTool)
        assertEquals(View.VISIBLE, binding.cloudPanelView.visibility)

        panelHost.cloudAvailable = false
        panel.refreshCloudAvailability()
        layout(800f, 360f)
        assertEquals(EditorGroup.AI, controller.selectedGroup)
        assertEquals(EditorTool.AI_SUBJECT, controller.selectedTool)
        assertEquals(EditorTool.AI_SUBJECT, panel.currentTool)
        assertNull(findByText(binding.subToolChipContainer, R.string.editor_tool_ai_cloud))
        assertEquals(View.GONE, binding.cloudPanelView.visibility)
    }

    @Test
    fun shouldClearLockedAspectWhenCropToolIsReset() {
        panelHost.previewAspectValue = 3f / 2f
        controller.setDrawerExpanded(true)
        controller.selectCategory(EditorGroup.GEOMETRY)
        layout(800f, 360f)
        panel.applyAspectPreset(EditorReadoutFormatter.presets.last())
        assertNotNull(panel.lockedAspect)
        assertFalse(undo.currentGraph.geometry.crop.isIdentity())
        ShadowLooper.idleMainLooper()

        val cropChip = findByText(binding.subToolChipContainer, R.string.editor_tool_crop_modified)
            ?: findByText(binding.subToolChipContainer, R.string.editor_tool_crop)
        assertNotNull(cropChip)
        doubleTap(cropChip!!)
        ShadowLooper.idleMainLooper()

        assertEquals(EditorTool.CROP, controller.selectedTool)
        assertNull(panel.lockedAspect)
        assertTrue(undo.currentGraph.geometry.crop.isIdentity())
    }

    @Test
    fun shouldKeepLockedAspectAndCloudCrop_whenCropResetConflictIsCancelled() {
        val cloudHost = installCloudGeometryGuard()
        seedCroppedCloudGeometry()
        val cropBefore = undo.currentGraph.geometry.crop
        val layerBefore = undo.currentGraph.cloudLayer

        doubleTap(cropChip())
        ShadowLooper.idleMainLooper()

        assertNotNull("conflict sheet must ask before dropping cloud framing", cloudHost.conflictRemove)
        assertNotNull(cloudHost.conflictCancel)
        assertNotNull(panel.lockedAspect)
        assertEquals(cropBefore, undo.currentGraph.geometry.crop)
        assertFalse(undo.currentGraph.geometry.crop.isIdentity())

        cloudHost.conflictCancel!!.invoke()
        ShadowLooper.idleMainLooper()

        assertEquals(cropBefore, undo.currentGraph.geometry.crop)
        assertEquals(layerBefore, undo.currentGraph.cloudLayer)
        assertNotNull(panel.lockedAspect)

        // The cancelled reset target must be discarded: reaching the abandoned identity crop later
        // (for example via undo/redo) must not clear the lock by mistake.
        undo.resetTo(EditGraph(geometry = GeometryOps()))
        panel.refresh()
        assertNotNull(panel.lockedAspect)
    }

    @Test
    fun shouldNotClearLockedAspectLater_whenCropResetConflictIsBlockedByAnotherModal() {
        val cloudHost = installCloudGeometryGuard()
        seedCroppedCloudGeometry()
        val cropBefore = undo.currentGraph.geometry.crop
        cloudHost.modalAvailable = false

        doubleTap(cropChip())
        ShadowLooper.idleMainLooper()

        assertNull("blocked conflict must not store a dialog callback", cloudHost.conflictRemove)
        assertNull(cloudHost.conflictCancel)
        assertEquals(cropBefore, undo.currentGraph.geometry.crop)
        assertFalse(undo.currentGraph.geometry.crop.isIdentity())
        assertNotNull(panel.lockedAspect)

        // The rejected reset target must not remain pending: reaching the identity crop later
        // (for example via undo/redo) must not clear the lock by mistake.
        undo.resetTo(EditGraph(geometry = GeometryOps()))
        panel.refresh()
        assertNotNull(panel.lockedAspect)
    }

    @Test
    fun shouldClearLockedAspectAndCloudLayer_whenCropResetConflictIsConfirmed() {
        val renderedLocks = mutableListOf<Float?>()
        val cloudHost = installCloudGeometryGuard {
            binding.cropOverlayView.lockedAspect = panel.lockedAspect
            renderedLocks += panel.lockedAspect
        }
        seedCroppedCloudGeometry()

        doubleTap(cropChip())
        ShadowLooper.idleMainLooper()

        assertNotNull("conflict sheet must ask before dropping cloud framing", cloudHost.conflictRemove)
        assertNotNull(panel.lockedAspect)
        assertNotNull(undo.currentGraph.cloudLayer)
        assertFalse(undo.currentGraph.geometry.crop.isIdentity())

        binding.cropOverlayView.lockedAspect = panel.lockedAspect
        assertNotNull("overlay must hold the old lock before confirm", binding.cropOverlayView.lockedAspect)
        cloudHost.conflictRemove!!.invoke()
        ShadowLooper.idleMainLooper()

        assertNull(undo.currentGraph.cloudLayer)
        assertTrue(undo.currentGraph.geometry.crop.isIdentity())
        assertNull(panel.lockedAspect)
        assertNull("render must see the cleared lock", binding.cropOverlayView.lockedAspect)
        assertTrue(renderedLocks.isNotEmpty())
        assertNull(renderedLocks.last())
    }

    @Test
    fun shouldReleaseIdempotentlyAndIgnoreLateRefresh() {
        panelHost.cloudAvailable = true
        controller.selectCategory(EditorGroup.AI)
        controller.selectTool(EditorTool.AI_RAW_DENOISE)
        layout(800f, 360f)
        assertEquals(View.VISIBLE, binding.rawDenoisePanel.root.visibility)
        assertFalse(binding.rawDenoisePanel.rawDenoiseSwitch.isChecked)

        var refreshed = 0
        panel.onControlsRefreshed = { refreshed++ }
        panel.refresh()
        assertEquals(1, refreshed)

        panel.release()
        panel.release()
        undo.resetTo(EditGraph(rawDenoise = RawDenoiseOps(enabled = true, strength = 70)))
        panel.refresh()
        ShadowLooper.idleMainLooper()

        assertEquals(1, refreshed)
        assertEquals(View.VISIBLE, binding.rawDenoisePanel.root.visibility)
        assertFalse(binding.rawDenoisePanel.rawDenoiseSwitch.isChecked)
    }

    @Test
    fun shouldShowAllSevenCategoryToolsWithInlineControlsWithoutClipping() {
        assertAllToolsLayoutWithoutClipping(800f, 360f)
    }

    @Test
    fun shouldShowAllCategoryToolsWithoutClippingAcrossFullSizeMatrix() {
        val scenarios = listOf(
            MatrixScene("640x320 compact", 640f, 320f),
            MatrixScene("800x360 compact", 800f, 360f),
            MatrixScene("915x412 compact", 915f, 412f),
            MatrixScene("853x533 medium", 853f, 533f),
            MatrixScene("1024x640 expanded", 1024f, 640f),
            MatrixScene("1280x800 expanded", 1280f, 800f),
            MatrixScene("600x300 degraded", 600f, 300f),
            MatrixScene("560x280 degraded threshold", 560f, 280f),
            MatrixScene("500x260 single-window drawer", 500f, 260f),
            MatrixScene(
                "800x360 inset safe rect",
                800f,
                360f,
                EditorWorkspaceInsets(left = 32f, top = 24f, bottom = 16f)
            )
        )
        scenarios.forEach { scene ->
            assertAllToolsLayoutWithoutClipping(scene.widthDp, scene.heightDp, scene.insets)
        }
    }

    @Test
    @Config(fontScale = 1.3f)
    fun shouldShowAllSevenCategoryToolsWithoutClippingAt640x320WithLargeFont() {
        assertAllToolsLayoutWithoutClipping(640f, 320f)
    }

    @Test
    @Config(fontScale = 1.3f)
    fun shouldShowAllCategoryToolsWithoutClippingAtRequiredLargeFontSizes() {
        listOf(
            MatrixScene("640x320", 640f, 320f),
            MatrixScene("800x360", 800f, 360f),
            MatrixScene("1024x640", 1024f, 640f)
        ).forEach { scene ->
            assertAllToolsLayoutWithoutClipping(scene.widthDp, scene.heightDp)
        }
    }

    @Test
    @Config(fontScale = 1.3f)
    fun shouldWrapDrawerHintsAndWorkloadWithoutClippingAtCompactLargeFont() {
        panelHost.cloudAvailable = true
        controller.setDrawerExpanded(true)
        controller.selectCategory(EditorGroup.AI)
        controller.selectTool(EditorTool.AI_ERASE)
        layout(640f, 320f)
        ShadowLooper.idleMainLooper()

        binding.inpaintPanelView.setEmptyHintVisible(true)
        layout(640f, 320f)
        ShadowLooper.idleMainLooper()
        val emptyHint = binding.inpaintPanelView.findViewById<TextView>(R.id.inpaintEmptyHint)
        assertEquals(View.VISIBLE, emptyHint.visibility)
        assertNoUnexpectedTextClipping(binding.bottomPanel)
        assertTextViewNotTruncated(emptyHint)

        binding.inpaintPanelView.setWorkload(
            InpaintTileEta.of(12, DeviceMemoryTier.STANDARD, null)
        )
        layout(640f, 320f)
        ShadowLooper.idleMainLooper()
        val workloadHint = binding.inpaintPanelView.findViewById<TextView>(R.id.inpaintWorkloadHint)
        assertEquals(View.VISIBLE, workloadHint.visibility)
        assertNoUnexpectedTextClipping(binding.bottomPanel)
        assertTextViewNotTruncated(workloadHint)
    }

    private fun assertAllToolsLayoutWithoutClipping(
        widthDp: Float,
        heightDp: Float,
        insets: EditorWorkspaceInsets = EditorWorkspaceInsets.None
    ) {
        panelHost.cloudAvailable = true
        assertDrawerTextViewsAllowWrap(binding.bottomPanel)
        controller.setDrawerExpanded(true)
        layout(widthDp, heightDp, insets)
        val context = binding.root.context
        EditorGroup.entries.forEach { group ->
            controller.selectCategory(group)
            layout(widthDp, heightDp, insets)
            val tools = EditorToolCatalog.toolsFor(group)
            assertTrue("$group must expose tools", tools.isNotEmpty())
            tools.forEach { spec ->
                controller.selectTool(spec.tool)
                layout(widthDp, heightDp, insets)
                ShadowLooper.idleMainLooper()
                layout(widthDp, heightDp, insets)

                assertEquals(spec.tool, controller.selectedTool)
                assertEquals(group, controller.selectedGroup)
                assertEquals(
                    context.getString(spec.labelRes),
                    binding.activeToolLabel.text.toString()
                )
                assertExpectedControlsVisible(group, spec.tool)
                assertNoHorizontalOrVerticalOverflow(binding.bottomPanel)
                assertVerticalLinearChildrenDoNotOverlap(binding.bottomPanel)
                assertNoUnexpectedTextClipping(binding.bottomPanel)
                assertHorizontalChipsReachableAndSelectedVisible()
                assertScrollTopAndBottomReachable()
                assertTrue(binding.drawerContent.paddingBottom >= (12f * density).toInt())
                assertEquals(View.VISIBLE, binding.drawerCloseRow.visibility)
            }
        }
    }

    private fun assertHorizontalChipsReachableAndSelectedVisible() {
        assertChipRowSelectedAndReachable(
            binding.subToolChipScroll,
            binding.subToolChipContainer
        )
        if (binding.aspectChipScroll.visibility == View.VISIBLE) {
            assertChipRowSelectedAndReachable(
                binding.aspectChipScroll,
                binding.aspectChipContainer
            )
        }
    }

    private data class MatrixScene(
        val name: String,
        val widthDp: Float,
        val heightDp: Float,
        val insets: EditorWorkspaceInsets = EditorWorkspaceInsets.None
    )

    @Test
    fun shouldRememberScrollAndSubSelectionsPerCategoryAndTool() {
        panelHost.cloudAvailable = true
        controller.setDrawerExpanded(true)
        layout(800f, 360f)
        controller.selectCategory(EditorGroup.AI)
        controller.selectTool(EditorTool.AI_SUBJECT)
        layout(800f, 360f)
        assertScrollableEnoughFor(EditorTool.AI_SUBJECT)
        val subjectScroll = scrollableOffsetForSubject()
        binding.drawerScroll.scrollTo(0, subjectScroll)
        ShadowLooper.idleMainLooper()
        assertEquals(subjectScroll, binding.drawerScroll.scrollY)

        controller.selectTool(EditorTool.AI_RAW_DENOISE)
        layout(800f, 360f)
        ShadowLooper.idleMainLooper()
        layout(800f, 360f)
        assertEquals(0, binding.drawerScroll.scrollY)

        undo.resetTo(EditGraph(rawDenoise = RawDenoiseOps(enabled = true, strength = 70)))
        panel.refresh()
        layout(800f, 360f)
        binding.rawDenoisePanel.rawDenoiseIsoManualChip.performClick()
        panel.refresh()
        layout(800f, 360f)
        assertEquals(View.VISIBLE, binding.rawDenoisePanel.rawDenoiseIsoSelectorRow.visibility)
        assertEquals(View.VISIBLE, binding.rawDenoisePanel.rawDenoiseIsoOptionScroll.visibility)

        controller.selectTool(EditorTool.AI_SUBJECT)
        layout(800f, 360f)
        ShadowLooper.idleMainLooper()
        layout(800f, 360f)
        assertEquals(subjectScroll, binding.drawerScroll.scrollY)

        controller.selectTool(EditorTool.AI_RAW_DENOISE)
        layout(800f, 360f)
        ShadowLooper.idleMainLooper()
        assertEquals(View.VISIBLE, binding.rawDenoisePanel.rawDenoiseIsoSelectorRow.visibility)
        assertEquals(View.VISIBLE, binding.rawDenoisePanel.rawDenoiseIsoOptionScroll.visibility)
        val rawStateAfter = panel.subSelections.get(
            EditorPanelKey(EditorGroup.AI, EditorTool.AI_RAW_DENOISE)
        )
        assertEquals(true, rawStateAfter.rawIsoManual)
        assertEquals(true, rawStateAfter.rawIsoExpanded)

        assertHslCurveAndSplitRememberSubSelections()
        assertLiquifyAndInpaintRememberSubSelections()
        assertPresetSkyAndCloudStateRestores()
    }

    @Test
    fun shouldApplyPendingScrollOnlyAfterNewLayoutAndRecordActualScrollY() {
        panelHost.cloudAvailable = true
        controller.setDrawerExpanded(true)
        controller.selectCategory(EditorGroup.AI)
        layout(800f, 360f)
        val maxScroll = binding.drawerContent.height - binding.drawerScroll.height
        assertTrue("AI subject must be scrollable", maxScroll > 60)
        val target = 60
        binding.drawerScroll.scrollTo(0, target)
        ShadowLooper.idleMainLooper()
        assertEquals(target, binding.drawerScroll.scrollY)

        controller.selectCategory(EditorGroup.TONE)
        assertEquals(target, controller.rememberedScrollY(EditorGroup.AI, EditorTool.AI_SUBJECT))
        // Early post runs while the old AI content is still measured; the pending top restore for
        // TONE must survive until TONE has actually been laid out.
        ShadowLooper.idleMainLooper()
        assertEquals(0, controller.pendingScrollTarget)
        relayoutDrawer()
        ShadowLooper.idleMainLooper()
        assertEquals(0, binding.drawerScroll.scrollY)
        assertEquals(null, controller.pendingScrollTarget)

        controller.selectCategory(EditorGroup.AI)
        assertEquals(target, controller.pendingScrollTarget)
        ShadowLooper.idleMainLooper()
        assertEquals(
            "pending target must not be cleared by a post before the new layout",
            target,
            controller.pendingScrollTarget
        )
        assertEquals(0, binding.drawerScroll.scrollY)
        relayoutDrawer()
        ShadowLooper.idleMainLooper()
        assertEquals(null, controller.pendingScrollTarget)
        assertEquals(target, binding.drawerScroll.scrollY)

        // Resize while a restore is pending must not truncate against the old content height.
        controller.selectCategory(EditorGroup.TONE)
        relayoutDrawer()
        ShadowLooper.idleMainLooper()
        controller.selectCategory(EditorGroup.AI)
        assertEquals(target, controller.pendingScrollTarget)
        controller.updateWindowMetrics(900f, 340f)
        ShadowLooper.idleMainLooper()
        assertEquals(target, controller.pendingScrollTarget)
        relayoutDrawer()
        ShadowLooper.idleMainLooper()
        assertEquals(target, binding.drawerScroll.scrollY)
    }

    @Test
    fun shouldSaveActualScrollYInsteadOfPendingTarget_whenSelectionChangesBeforeLayout() {
        panelHost.cloudAvailable = true
        controller.setDrawerExpanded(true)
        controller.selectCategory(EditorGroup.AI)
        layout(800f, 360f)
        val target = 40
        binding.drawerScroll.scrollTo(0, target)
        ShadowLooper.idleMainLooper()
        assertEquals(target, binding.drawerScroll.scrollY)

        controller.selectCategory(EditorGroup.TONE)
        layout(800f, 360f)
        assertEquals(target, controller.rememberedScrollY(EditorGroup.AI, EditorTool.AI_SUBJECT))

        controller.selectCategory(EditorGroup.AI)
        assertEquals(target, controller.pendingScrollTarget)
        // Actual scrollY is still 0 on the old short content; changing selection before layout
        // must save the actual value, not the pending target.
        controller.selectCategory(EditorGroup.TONE)
        assertEquals(0, controller.rememberedScrollY(EditorGroup.AI, EditorTool.AI_SUBJECT))
    }

    @Test
    fun shouldScrollSelectedSubToolChipOnlyAfterLayoutWhenPostArrivesEarly() {
        controller.setDrawerExpanded(true)
        controller.selectCategory(EditorGroup.COLOR)
        controller.selectTool(EditorTool.LUT)
        assertTrue(panel.isSubToolChipScrollPending)
        ShadowLooper.idleMainLooper()
        assertTrue(
            "early post must not drop the pending chip scroll",
            panel.isSubToolChipScrollPending
        )
        assertTrue(binding.subToolChipContainer.getChildAt(0).width == 0)

        relayoutDrawer()
        ShadowLooper.idleMainLooper()
        assertFalse(panel.isSubToolChipScrollPending)
        val scroll = binding.subToolChipScroll
        val viewport = scroll.width - scroll.paddingLeft - scroll.paddingRight
        val lutChip = findByText(binding.subToolChipContainer, R.string.editor_tool_lut)
        assertNotNull(lutChip)
        assertTrue(scroll.scrollX > 0)
        assertTrue(lutChip!!.left >= scroll.scrollX)
        assertTrue(lutChip.right <= scroll.scrollX + viewport)
    }

    @Test
    fun shouldScrollSelectedAspectChipOnlyAfterLayoutWhenPostArrivesEarly() {
        panelHost.previewAspectValue = 3f / 2f
        controller.setDrawerExpanded(true)
        controller.selectCategory(EditorGroup.GEOMETRY)
        panel.applyAspectPreset(EditorReadoutFormatter.presets.last())
        assertTrue(panel.isAspectChipScrollPending)
        ShadowLooper.idleMainLooper()
        assertTrue(
            "early post must not drop the pending aspect chip scroll",
            panel.isAspectChipScrollPending
        )

        // Use a narrower drawer width in this pending test so the last aspect chip must scroll.
        relayoutDrawer(drawerWidthOverrideDp = 180f)
        ShadowLooper.idleMainLooper()
        assertFalse(panel.isAspectChipScrollPending)
        assertEquals(View.VISIBLE, binding.aspectChipScroll.visibility)
        val scroll = binding.aspectChipScroll
        val viewport = scroll.width - scroll.paddingLeft - scroll.paddingRight
        val selectedChip = findByText(
            binding.aspectChipContainer,
            R.string.editor_aspect_sixteen_nine
        )
        assertNotNull(selectedChip)
        assertTrue(scroll.scrollX > 0)
        assertTrue(selectedChip!!.left >= scroll.scrollX)
        assertTrue(selectedChip.right <= scroll.scrollX + viewport)
    }

    @Test
    fun shouldKeepEditGraphUndoDrawerSelectionAndScroll_whenModalOpensAndCloses() {
        modifyGraph { it.copy(tone = it.tone.copy(exposure = 0.5f)) }
        val graphBefore = undo.currentGraph
        val depthBefore = undo.undoDepth
        controller.selectCategory(EditorGroup.COLOR)
        controller.selectTool(EditorTool.HSL)
        controller.setDrawerExpanded(true)
        layout(800f, 360f)
        binding.drawerScroll.scrollTo(0, 60)
        val scrollBefore = binding.drawerScroll.scrollY
        workspaceHost.drawerEvents.clear()

        assertTrue(
            controller.requestModal(
                EditorModalRequest.PresetNameInput(
                    titleRes = R.string.editor_preset_save_title,
                    initialName = null,
                    onConfirm = {}
                )
            )
        )

        assertTrue(controller.isModalActive)
        assertEquals(graphBefore, undo.currentGraph)
        assertEquals(depthBefore, undo.undoDepth)
        assertEquals(EditorGroup.COLOR, controller.selectedGroup)
        assertEquals(EditorTool.HSL, controller.selectedTool)
        assertTrue(controller.isDrawerExpanded)
        assertEquals(scrollBefore, binding.drawerScroll.scrollY)
        assertTrue(workspaceHost.drawerEvents.isEmpty())

        assertTrue(controller.handleBackPressed())
        ShadowLooper.idleMainLooper()

        assertFalse(controller.isModalActive)
        assertEquals(graphBefore, undo.currentGraph)
        assertEquals(depthBefore, undo.undoDepth)
        assertEquals(EditorGroup.COLOR, controller.selectedGroup)
        assertEquals(EditorTool.HSL, controller.selectedTool)
        assertTrue(controller.isDrawerExpanded)
        assertEquals(scrollBefore, binding.drawerScroll.scrollY)
    }

    @Test
    fun shouldExposeClickedRotateAndAspectControlsAsVisibleGeometryModalAnchors() {
        val window = EditorTestWindow()
        window.attach(binding.root)
        try {
            val widthPx = Math.round(800f * density)
            val heightPx = Math.round(360f * density)
            binding.root.measure(
                View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
            )
            binding.root.layout(0, 0, widthPx, heightPx)
            controller.setDrawerExpanded(true)
            controller.selectCategory(EditorGroup.GEOMETRY)
            controller.selectTool(EditorTool.ROTATE90)
            layout(800f, 360f)

            val rotate = binding.rotateFlipPanel.btnRotateCw
            assertTrue(rotate.performClick())
            assertSame(rotate, panel.geometryModalAnchor())

            controller.selectTool(EditorTool.CROP)
            layout(800f, 360f)
            val aspectChip = binding.aspectChipContainer.getChildAt(1)
            assertNotNull(aspectChip)
            assertTrue(aspectChip.performClick())
            assertSame(aspectChip, panel.geometryModalAnchor())
        } finally {
            window.close()
        }
    }

    @Test
    fun shouldCloseImeThenDrawerThenReturnFalseForExitInPriorityOrder() {
        controller.setDrawerExpanded(true)
        controller.selectCategory(EditorGroup.COLOR)
        layout(800f, 360f)
        ime.visible = true
        workspaceHost.drawerEvents.clear()

        assertTrue(controller.handleBackPressed())
        assertEquals(1, ime.hideCalls)
        assertFalse(ime.visible)
        assertTrue(controller.isDrawerExpanded)
        assertTrue(workspaceHost.drawerEvents.isEmpty())

        assertTrue(controller.handleBackPressed())
        assertFalse(controller.isDrawerExpanded)
        assertEquals(EditorGroup.COLOR, controller.selectedGroup)
        assertEquals(EditorTool.TEMPERATURE, controller.selectedTool)
        assertEquals(listOf(false), workspaceHost.drawerEvents)

        assertFalse(controller.handleBackPressed())
        assertFalse(controller.handleBackPressed())
    }

    @Test
    fun shouldReturnToSingleWindowCanvasOnBackAndCloseWithoutLeavingEditor() {
        layout(500f, 260f)
        binding.railColor.performClick()
        layout(500f, 260f)
        assertTrue(controller.isDrawerExpanded)
        assertEquals(View.VISIBLE, binding.drawerCloseRow.visibility)

        ime.visible = true
        assertTrue(controller.handleBackPressed())
        assertEquals(1, ime.hideCalls)
        assertTrue(controller.isDrawerExpanded)

        assertTrue(controller.handleBackPressed())
        assertFalse(controller.isDrawerExpanded)
        assertEquals(EditorGroup.COLOR, controller.selectedGroup)
        assertEquals(EditorTool.TEMPERATURE, controller.selectedTool)
        assertEquals(View.VISIBLE, binding.canvasContainer.visibility)
        assertEquals(View.GONE, binding.bottomPanel.visibility)

        binding.railColor.performClick()
        layout(500f, 260f)
        workspaceHost.drawerEvents.clear()
        binding.btnDrawerClose.performClick()
        assertFalse(controller.isDrawerExpanded)
        assertEquals(EditorGroup.COLOR, controller.selectedGroup)
    }

    private fun assertHslCurveAndSplitRememberSubSelections() {
        controller.selectCategory(EditorGroup.COLOR)
        controller.selectTool(EditorTool.HSL)
        layout(800f, 360f)
        assertEquals(EditorTool.HSL, controller.selectedTool)
        val hsl = binding.colorPanels.hslPanelView
        val blueChip = findByText(hsl, R.string.editor_hsl_band_blue)
        assertNotNull(blueChip)
        blueChip!!.performClick()
        assertEquals(5, hsl.selectedBandIndex)

        controller.selectTool(EditorTool.CURVE)
        layout(800f, 360f)
        val curve = binding.colorPanels.curveEditorView
        val channelG = findByText(curve, R.string.editor_curve_channel_g)
        assertNotNull(channelG)
        channelG!!.performClick()
        assertEquals(CurveChannel.G, curve.selectedChannel)

        controller.selectTool(EditorTool.SPLIT_TONING)
        layout(800f, 360f)
        val split = binding.colorPanels.splitToningPanelView
        val shadows = findByText(split, R.string.editor_split_shadows)
        assertNotNull(shadows)
        shadows!!.performClick()
        assertEquals(1, split.selectedZoneIndex)

        controller.selectTool(EditorTool.HSL)
        layout(800f, 360f)
        assertEquals(5, hsl.selectedBandIndex)

        controller.selectTool(EditorTool.HSL)
        layout(800f, 360f)
        assertEquals(5, hsl.selectedBandIndex)

        controller.selectTool(EditorTool.CURVE)
        layout(800f, 360f)
        assertEquals(CurveChannel.G, curve.selectedChannel)
        assertSelectedChip(findByText(curve, R.string.editor_curve_channel_g)!!)

        controller.selectTool(EditorTool.SPLIT_TONING)
        layout(800f, 360f)
        assertEquals(1, split.selectedZoneIndex)
        assertSelectedChip(findByText(split, R.string.editor_split_shadows)!!)
    }

    private fun assertLiquifyAndInpaintRememberSubSelections() {
        controller.selectCategory(EditorGroup.GEOMETRY)
        controller.selectTool(EditorTool.LIQUIFY)
        layout(800f, 360f)
        val restoreChip = findByText(binding.liquifyPanel, R.string.editor_liquify_mode_restore)
        assertNotNull(restoreChip)
        restoreChip!!.performClick()
        assertEquals(LiquifyBrushMode.RESTORE, panelHost.lastLiquifySettings.mode)

        controller.selectTool(EditorTool.CROP)
        layout(800f, 360f)
        controller.selectTool(EditorTool.LIQUIFY)
        layout(800f, 360f)
        assertEquals(LiquifyBrushMode.RESTORE, panel.currentLiquifySettings.mode)
        assertSelectedChip(
            findByText(binding.liquifyPanel, R.string.editor_liquify_mode_restore)!!
        )
        val state = panel.subSelections.get(EditorPanelKey(EditorGroup.GEOMETRY, EditorTool.LIQUIFY))
        assertEquals(LiquifyBrushMode.RESTORE.name, state.liquifyMode)

        controller.selectCategory(EditorGroup.AI)
        controller.selectTool(EditorTool.AI_ERASE)
        layout(800f, 360f)
        binding.inpaintPanelView.findViewById<View>(R.id.inpaintModeEraseChip).performClick()
        binding.inpaintPanelView.findViewById<View>(R.id.inpaintQualityFastChip).performClick()
        assertEquals(InpaintBrushMode.ERASE, binding.inpaintPanelView.brushMode)
        assertEquals(InpaintQualityMode.FAST, binding.inpaintPanelView.qualityMode)

        controller.selectTool(EditorTool.AI_SUBJECT)
        layout(800f, 360f)
        controller.selectTool(EditorTool.AI_ERASE)
        layout(800f, 360f)
        assertEquals(InpaintBrushMode.ERASE, binding.inpaintPanelView.brushMode)
        assertEquals(InpaintQualityMode.FAST, binding.inpaintPanelView.qualityMode)
        val eraseState = panel.subSelections.get(EditorPanelKey(EditorGroup.AI, EditorTool.AI_ERASE))
        assertEquals(InpaintBrushMode.ERASE.name, eraseState.inpaintBrushMode)
        assertEquals(InpaintQualityMode.FAST.name, eraseState.inpaintQualityMode)
    }

    private fun assertPresetSkyAndCloudStateRestores() {
        controller.selectCategory(EditorGroup.PRESET)
        layout(800f, 360f)
        val presetKeyBefore = panel.currentPresetSelectedKey()
        assertNotNull(presetKeyBefore)
        controller.selectCategory(EditorGroup.AI)
        layout(800f, 360f)
        controller.selectCategory(EditorGroup.PRESET)
        layout(800f, 360f)
        assertEquals(presetKeyBefore, panel.currentPresetSelectedKey())
        val presetState = panel.subSelections.get(
            EditorPanelKey(EditorGroup.PRESET, EditorTool.PRESET)
        )
        assertEquals(null, presetState.presetActionRow)
        assertEquals(null, presetState.presetConfirmState)

        controller.selectCategory(EditorGroup.AI)
        controller.selectTool(EditorTool.AI_SKY)
        layout(800f, 360f)
        val skyChip = findByText(binding.skyPanel.root, R.string.editor_sky_clear_blue)
        assertNotNull(skyChip)
        skyChip!!.performClick()
        val selectedSky = findByText(binding.skyPanel.root, R.string.editor_sky_clear_blue)
        assertNotNull(selectedSky)
        assertSelectedChip(selectedSky!!)

        controller.selectTool(EditorTool.AI_SUBJECT)
        layout(800f, 360f)
        controller.selectTool(EditorTool.AI_SKY)
        layout(800f, 360f)
        val restoredSky = findByText(binding.skyPanel.root, R.string.editor_sky_clear_blue)
        assertNotNull(restoredSky)
        assertSelectedChip(restoredSky!!)
        val skyState = panel.subSelections.get(EditorPanelKey(EditorGroup.AI, EditorTool.AI_SKY))
        assertTrue(skyState.skySelection!!.startsWith("procedural|"))

        controller.selectTool(EditorTool.AI_CLOUD)
        layout(800f, 360f)
        val paintedChip = findByText(binding.cloudPanelView, R.string.editor_cloud_mode_painted)
        assertNotNull(paintedChip)
        paintedChip!!.performClick()
        assertSelectedChip(findByText(binding.cloudPanelView, R.string.editor_cloud_mode_painted)!!)

        controller.selectTool(EditorTool.AI_SUBJECT)
        layout(800f, 360f)
        controller.selectTool(EditorTool.AI_CLOUD)
        layout(800f, 360f)
        val restoredCloud = findByText(binding.cloudPanelView, R.string.editor_cloud_mode_painted)
        assertNotNull(restoredCloud)
        assertSelectedChip(restoredCloud!!)
        val cloudState = panel.subSelections.get(EditorPanelKey(EditorGroup.AI, EditorTool.AI_CLOUD))
        assertEquals(CloudEditMode.PAINTED_MASK.name, cloudState.cloudMode)
    }

    private fun assertExpectedControlsVisible(group: EditorGroup, tool: EditorTool) {
        when (tool) {
            EditorTool.PRESET -> assertVisible(binding.presetPanel.presetPanelRoot)
            EditorTool.CROP -> assertEquals(View.VISIBLE, binding.aspectChipScroll.visibility)
            EditorTool.STRAIGHTEN -> assertVisible(binding.dialSeekBar)
            EditorTool.ROTATE90 -> assertVisible(binding.rotateFlipPanel.rotateFlipPanelRoot)
            EditorTool.LIQUIFY -> assertVisible(binding.liquifyPanel)
            EditorTool.CURVE -> assertVisible(binding.colorPanels.curveEditorView)
            EditorTool.HSL -> assertVisible(binding.colorPanels.hslPanelView)
            EditorTool.SPLIT_TONING -> assertVisible(binding.colorPanels.splitToningPanelView)
            EditorTool.LUT -> assertVisible(binding.effectPanels.lutPanelView)
            EditorTool.SHARPEN -> assertVisible(binding.detailPanels.sharpenPanelView)
            EditorTool.NOISE_REDUCTION -> assertVisible(binding.detailPanels.noiseReductionPanelView)
            EditorTool.GRAIN -> assertVisible(binding.effectPanels.grainPanelView)
            EditorTool.VIGNETTE -> assertVisible(binding.effectPanels.vignettePanelView)
            EditorTool.SKIN_SMOOTH -> assertVisible(binding.portraitPanels.skinPanelView)
            EditorTool.FACE_RESHAPE -> assertVisible(binding.portraitPanels.faceReshapePanelView)
            EditorTool.BODY_RESHAPE -> assertVisible(binding.portraitPanels.bodyReshapePanelView)
            EditorTool.AI_SUBJECT -> assertVisible(binding.subjectPanel.root)
            EditorTool.AI_ERASE -> assertVisible(binding.inpaintPanelView)
            EditorTool.AI_SKY -> assertVisible(binding.skyPanel.root)
            EditorTool.AI_CLOUD -> assertVisible(binding.cloudPanelView)
            EditorTool.AI_RAW_DENOISE -> assertVisible(binding.rawDenoisePanel.root)
            else -> {
                if (group == EditorGroup.TONE) assertVisible(binding.dialSeekBar)
                if (tool != EditorTool.CROP) {
                    assertEquals(View.GONE, binding.aspectChipScroll.visibility)
                }
            }
        }
    }

    private fun assertScrollTopAndBottomReachable() {
        val scroll = binding.drawerScroll
        val header = binding.drawerHeader
        val headerTop = header.top
        val headerBottom = header.bottom
        assertTrue("fixed header must stay outside scroll", header.bottom <= scroll.top + 1)
        scroll.scrollTo(0, 0)
        ShadowLooper.idleMainLooper()
        assertEquals(0, scroll.scrollY)
        val maxScroll = (binding.drawerContent.height - scroll.height).coerceAtLeast(0)
        scroll.scrollTo(0, maxScroll)
        ShadowLooper.idleMainLooper()
        assertEquals(maxScroll, scroll.scrollY)
        val lastVisible = lastVisibleChild(binding.drawerContent)
        if (lastVisible != null) {
            val screenBottom = lastVisible.bottom - scroll.scrollY
            assertTrue(
                "last control ${lastVisible.id} must be fully visible at the bottom",
                screenBottom <= scroll.height + 1
            )
            val bottomGap = scroll.height - screenBottom
            assertTrue(
                "drawer bottom gap $bottomGap must stay >= 12dp",
                bottomGap >= (12f * density).toInt() - 1
            )
        }
        assertEquals("fixed header top moved while scrolling", headerTop, header.top)
        assertEquals("fixed header bottom moved while scrolling", headerBottom, header.bottom)
        scroll.scrollTo(0, 0)
        ShadowLooper.idleMainLooper()
    }

    private fun assertScrollableEnoughFor(tool: EditorTool) {
        val maxScroll = (binding.drawerContent.height - binding.drawerScroll.height)
        assertTrue("$tool should overflow the compact scroll viewport", maxScroll > 20 * density)
    }

    private fun scrollableOffsetForSubject(): Int {
        val maxScroll = (binding.drawerContent.height - binding.drawerScroll.height).coerceAtLeast(0)
        return minOf((60 * density).toInt(), maxScroll).coerceAtLeast(1)
    }

    private fun assertVisible(view: View) {
        assertEquals("${view.id} should be visible", View.VISIBLE, view.visibility)
        assertTrue("${view.id} should have size", view.width > 0 && view.height > 0)
    }

    private fun assertSelectedChip(chip: TextView) {
        assertTrue("chip '${chip.text}' must be selected", chip.isSelected)
        val drawable = chip.background as? GradientDrawable
        assertNotNull("chip '${chip.text}' must have a rounded chip background", drawable)
        assertEquals(
            "chip '${chip.text}' should use the selected accent background",
            ContextCompat.getColor(binding.root.context, R.color.editor_accent_blue),
            drawable!!.color?.defaultColor
        )
    }

    private fun assertNoHorizontalOrVerticalOverflow(root: View) {
        if (!isEffectivelyVisible(root)) return
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                val child = root.getChildAt(index)
                if (!isEffectivelyVisible(child)) continue
                if (root !is HorizontalScrollView) {
                    assertTrue(
                        "${child.id} left ${child.left} < 0 in ${root.id}",
                        child.left >= -1
                    )
                    assertTrue(
                        "${child.id} right ${child.right} > ${root.width} in ${root.id}",
                        child.right <= root.width + 1
                    )
                }
                if (root !is ScrollView) {
                    assertTrue(
                        "${child.id} top ${child.top} < 0 in ${root.id}",
                        child.top >= -1
                    )
                    assertTrue(
                        "${child.id} bottom ${child.bottom} > ${root.height} in ${root.id}",
                        child.bottom <= root.height + 1
                    )
                }
                if (child.isClickable) {
                    assertTrue("${child.id} clickable width must be > 0", child.width > 0)
                    assertTrue("${child.id} clickable height must be > 0", child.height > 0)
                }
                assertNoHorizontalOrVerticalOverflow(child)
            }
        }
    }

    private fun assertVerticalLinearChildrenDoNotOverlap(root: View) {
        if (!isEffectivelyVisible(root)) return
        if (root is ViewGroup) {
            if (root is LinearLayout && root.orientation == LinearLayout.VERTICAL) {
                var previousBottom = -1
                for (index in 0 until root.childCount) {
                    val child = root.getChildAt(index)
                    if (!isEffectivelyVisible(child)) continue
                    assertTrue(
                        "${child.id} overlaps previous sibling in ${root.id}",
                        child.top >= previousBottom - 1
                    )
                    previousBottom = child.bottom
                }
            }
            for (index in 0 until root.childCount) {
                assertVerticalLinearChildrenDoNotOverlap(root.getChildAt(index))
            }
        }
    }

    private fun isEffectivelyVisible(view: View): Boolean {
        var current: View? = view
        while (current != null) {
            if (current.visibility != View.VISIBLE) return false
            val parent = current.parent
            current = parent as? View
            if (current === binding.root) break
        }
        return true
    }

    private fun lastVisibleChild(group: ViewGroup): View? {
        for (index in group.childCount - 1 downTo 0) {
            val child = group.getChildAt(index)
            if (isEffectivelyVisible(child) && child.height > 0) return child
        }
        return null
    }

    private fun findByText(root: View, stringRes: Int): TextView? {
        val expected = binding.root.context.getString(stringRes)
        return findTextViews(root).firstOrNull { it.text.toString() == expected }
    }

    private fun findTextViews(root: View): List<TextView> {
        val result = mutableListOf<TextView>()
        if (root is TextView) result += root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                result += findTextViews(root.getChildAt(index))
            }
        }
        return result
    }

    private fun doubleTap(view: View) {
        val now = SystemClock.uptimeMillis()
        dispatchTouch(view, MotionEvent.ACTION_DOWN, now)
        dispatchTouch(view, MotionEvent.ACTION_UP, now + 20)
        dispatchTouch(view, MotionEvent.ACTION_DOWN, now + 100)
        dispatchTouch(view, MotionEvent.ACTION_UP, now + 120)
    }

    private fun longPress(view: View) {
        val now = SystemClock.uptimeMillis()
        dispatchTouch(view, MotionEvent.ACTION_DOWN, now)
        ShadowLooper.idleMainLooper(700, java.util.concurrent.TimeUnit.MILLISECONDS)
        dispatchTouch(view, MotionEvent.ACTION_UP, now + 700)
    }

    private fun dispatchTouch(view: View, action: Int, time: Long) {
        val event = MotionEvent.obtain(time, time, action, view.width / 2f, view.height / 2f, 0)
        try {
            view.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun installCloudGeometryGuard(onRender: () -> Unit = {}): FakeCloudHost {
        val cloudHost = FakeCloudHost(panel, onRender)
        CloudGeometryGuard(
            undoController = undo,
            host = { cloudHost },
            commit = { graph, parameterKey ->
                val applied = undo.onParameterDrag(graph, parameterKey)
                undo.onParameterRelease()
                cloudHost.onGraphCommitted(applied)
            }
        ).install(undo)
        return cloudHost
    }

    private fun seedCroppedCloudGeometry() {
        panelHost.previewAspectValue = 1.5f
        val geometry = GeometryOps(crop = CropHandleMath.centredWithAspect(16f / 9f, 1.5f))
        val layer = CloudEditLayerRef(
            imageRelPath = "edits/1/cloud_layer_${"a".repeat(64)}.png",
            sha256 = "a".repeat(64),
            opacity = 100,
            geometryDigest = CloudGeometryDigest.digest(geometry)
        )
        undo.resetTo(EditGraph(geometry = geometry, cloudLayer = layer))
        controller.setDrawerExpanded(true)
        controller.selectCategory(EditorGroup.GEOMETRY)
        layout(800f, 360f)
        panel.applyAspectPreset(EditorReadoutFormatter.presets.last())
        assertNotNull(panel.lockedAspect)
        ShadowLooper.idleMainLooper()
    }

    private fun cropChip(): TextView {
        val chip = findByText(binding.subToolChipContainer, R.string.editor_tool_crop_modified)
            ?: findByText(binding.subToolChipContainer, R.string.editor_tool_crop)
        return checkNotNull(chip) { "crop chip must be present in the geometry chip row" }
    }

    private fun modifyGraph(transform: (EditGraph) -> EditGraph) {
        undo.onParameterDrag(transform(undo.currentGraph), EditParameterKey.TONE_EXPOSURE)
        undo.onParameterRelease()
    }

    private fun layout(
        windowWidthDp: Float,
        windowHeightDp: Float,
        insets: EditorWorkspaceInsets = EditorWorkspaceInsets.None
    ) {
        controller.updateWindowMetrics(windowWidthDp, windowHeightDp, insets)
        // Run posted work before the manual layout pass to mirror a post arriving before the next
        // Choreographer frame; layout listeners must still apply pending work afterwards.
        ShadowLooper.idleMainLooper()
        relayoutDrawer()
        ShadowLooper.idleMainLooper()
    }

    private fun relayoutDrawer(drawerWidthOverrideDp: Float? = null) {
        val drawerWidthDp = drawerWidthOverrideDp ?: controller.currentLayout?.drawerWidth ?: 0f
        val drawerHeightDp = controller.currentLayout?.drawerRect?.height ?: 0f
        if (drawerWidthDp > 0f && drawerHeightDp > 0f) {
            val widthPx = Math.round(drawerWidthDp * density)
            val heightPx = Math.round(drawerHeightDp * density)
            binding.bottomPanel.measure(
                MeasureSpec.makeMeasureSpec(widthPx, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(heightPx, MeasureSpec.EXACTLY)
            )
            binding.bottomPanel.layout(0, 0, widthPx, heightPx)
        }
        val railWidthDp = controller.currentLayout?.railWidth ?: 0f
        val workspaceHeightDp = controller.currentLayout?.workspaceRect?.height ?: 0f
        if (railWidthDp > 0f && workspaceHeightDp > 0f) {
            val widthPx = Math.round(railWidthDp * density)
            val heightPx = Math.round(workspaceHeightDp * density)
            binding.categoryRail.measure(
                MeasureSpec.makeMeasureSpec(widthPx, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(heightPx, MeasureSpec.EXACTLY)
            )
            binding.categoryRail.layout(0, 0, widthPx, heightPx)
        }
    }

    private class FakeImeController : EditorImeController {
        var visible = false
        var hideCalls = 0

        override fun isImeVisible(): Boolean = visible

        override fun hideIme() {
            hideCalls++
            visible = false
        }
    }

    private class TestLifecycleOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this).apply {
            currentState = Lifecycle.State.RESUMED
        }

        override val lifecycle: Lifecycle
            get() = registry
    }

    private class ConnectedWorkspaceHost(
        private val panel: EditorPanelController
    ) : EditorWorkspaceHost {
        val drawerEvents = mutableListOf<Boolean>()

        override fun applyWorkspaceLayout(layout: EditorWorkspaceLayout) = Unit

        override fun onCategorySelected(group: EditorGroup, tool: EditorTool) {
            panel.selectGroup(group)
            if (tool != EditorTool.NONE && panel.currentTool != tool) panel.selectTool(tool)
        }

        override fun onToolSelected(tool: EditorTool) = panel.selectTool(tool)

        override fun onDrawerExpandedChanged(expanded: Boolean) {
            drawerEvents += expanded
        }

        override fun onUndoRequested() = Unit

        override fun onRedoRequested() = Unit

        override fun onCompareChanged(comparing: Boolean) = Unit

        override fun onBaseLookSelected(baseLook: cn.devcxl.photosync.editor.domain.BaseLook) = Unit

        override fun onSaveAndFinishRequested() = Unit

        override fun onExportRequested() = Unit

        override fun launchModelImport(importer: (InputStream) -> Unit) = Unit
    }

    private class FakeCloudHost(
        private val panel: EditorPanelController,
        private val onRender: () -> Unit = {}
    ) : EditorCloudHost {
        var modalAvailable = true
        var conflictRemove: (() -> Unit)? = null
        var conflictCancel: (() -> Unit)? = null

        override fun currentPostPassABitmap(): Bitmap? = null

        override fun paintedMaskBitmap(): Bitmap? = null

        override fun subjectMask(): SubjectMask? = null

        override fun showProgress(labelRes: Int, initialPercent: Int): Long = 1L

        override fun updateProgress(runId: Long, labelRes: Int, percent: Int) = Unit

        override fun hideProgress(runId: Long) = Unit

        override fun showFailure(runId: Long, labelRes: Int) = Unit

        override fun isProgressRunCurrent(runId: Long): Boolean = false

        override fun setProgressCancelHandler(runId: Long, handler: () -> Unit) = Unit

        override fun showFeedback(messageRes: Int) = Unit

        override fun showConsentDialog(onAccepted: () -> Unit) = Unit

        override fun showGeometryConflictDialog(
            onRemoveLayer: () -> Unit,
            onCancel: () -> Unit
        ) {
            conflictRemove = onRemoveLayer
            conflictCancel = onCancel
        }

        override fun requestGeometryConflictDialog(
            onRemoveLayer: () -> Unit,
            onCancel: () -> Unit
        ): Boolean {
            if (!modalAvailable) return false
            showGeometryConflictDialog(onRemoveLayer, onCancel)
            return true
        }

        override fun onGraphCommitted(graph: EditGraph) {
            panel.refresh()
            onRender()
        }

        override fun onGeometryChangeDiscarded(graph: EditGraph) {
            panel.discardPendingCropReset()
            panel.refresh()
            onRender()
        }

        override fun onCloudLayerPreviewChanged(layer: CloudEditLayerRef?) = Unit
    }

    private class FakePanelHost(
        private val undo: EditorUndoController,
        private val binding: ActivityEditorBinding
    ) : EditorPanelController.Host {
        var cloudAvailable = true
        var previewAspectValue = 16f / 9f
        var lastLiquifySettings = LiquifyBrushSettings()
        var onToolChanged: (EditorTool) -> Unit = {}
        var onModifiedStates: (Map<EditorGroup, Boolean>) -> Unit = {}
        var onSkySelectedHandler: (SkyOps) -> Unit = {}

        override fun onEditorToolChanged(tool: EditorTool) = onToolChanged(tool)

        override fun onGraphEdited(graph: EditGraph, parameterKey: EditParameterKey) = Unit

        override fun onGraphCommitted(graph: EditGraph, parameterKey: EditParameterKey) = Unit

        override fun onResetAllRequested(): Boolean {
            undo.resetTo(EditGraph())
            return true
        }

        override fun previewAspect(): Float = previewAspectValue

        override fun onLiquifySettingsChanged(settings: LiquifyBrushSettings) {
            lastLiquifySettings = settings
        }

        override fun onLiquifyResetRequested() = Unit

        override fun onLutImportRequested() = Unit

        override fun onSubjectModeRequested(mode: SubjectBackgroundMode) = Unit

        override fun onSubjectColorRequested(argb: Int) = Unit

        override fun isCloudToolAvailable(): Boolean = cloudAvailable

        override fun onSkySelected(sky: SkyOps) = onSkySelectedHandler(sky)

        override fun onSkyAdjusted(sky: SkyOps) = Unit

        override fun onSkyAdjustmentStopped() = Unit

        override fun onSkyImportRequested() = Unit

        override fun onSkyDeleteRequested(sha256: String) = Unit

        override fun skyCustomAssets(): List<SkyCustomAsset> = emptyList()

        override fun skyHasSky(): Boolean = true

        override fun isLinearRawSource(): Boolean = true

        override fun effectiveRawDenoiseIso(): Float? = null

        override fun isRawDenoiseModelInstalled(): Boolean = true

        override fun requestRawDenoiseModel(onReady: () -> Unit) = onReady()

        override fun defaultRawDenoiseStrength(): Int = 70

        override fun onModifiedStatesChanged(states: Map<EditorGroup, Boolean>) =
            onModifiedStates(states)
    }
}
