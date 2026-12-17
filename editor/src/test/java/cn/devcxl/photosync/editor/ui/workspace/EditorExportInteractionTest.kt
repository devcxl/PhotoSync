package cn.devcxl.photosync.editor.ui.workspace

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit

import android.app.Activity
import android.net.Uri
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.View.MeasureSpec
import android.widget.TextView

import androidx.appcompat.view.ContextThemeWrapper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowListPopupWindow
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowToast

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.contract.EditorHostRegistry
import cn.devcxl.photosync.editor.contract.ExifTagWriter
import cn.devcxl.photosync.editor.contract.GallerySink
import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.domain.BaseLook
import cn.devcxl.photosync.editor.domain.CropRect
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditParameterKey
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.LiquifyBrushSettings
import cn.devcxl.photosync.editor.storage.SkyCustomAsset
import cn.devcxl.photosync.editor.domain.SkyOps
import cn.devcxl.photosync.editor.domain.SubjectBackgroundMode
import cn.devcxl.photosync.editor.export.BakeResult
import cn.devcxl.photosync.editor.lut.CubeLutStore
import cn.devcxl.photosync.editor.render.CanvasLetterbox
import cn.devcxl.photosync.editor.render.CanvasRect
import cn.devcxl.photosync.editor.ui.EditorCanvasRedrawGate
import cn.devcxl.photosync.editor.ui.EditorEditLock
import cn.devcxl.photosync.editor.ui.EditorExportCoordinator
import cn.devcxl.photosync.editor.ui.EditorGestureFactory
import cn.devcxl.photosync.editor.ui.EditorGestureHost
import cn.devcxl.photosync.editor.ui.EditorHistoryCoordinator
import cn.devcxl.photosync.editor.ui.EditorPortraitHost
import cn.devcxl.photosync.editor.ui.gesture.CanvasTransform
import cn.devcxl.photosync.editor.ui.gesture.EditorGroup
import cn.devcxl.photosync.editor.ui.gesture.EditorTool
import cn.devcxl.photosync.editor.ui.panels.EditorPanelController
import cn.devcxl.photosync.editor.ui.widgets.BodyGuideOverlayView
import cn.devcxl.photosync.editor.ui.widgets.CropOverlayView
import cn.devcxl.photosync.editor.ui.widgets.InpaintBrushOverlayView
import cn.devcxl.photosync.editor.ui.widgets.LiquifyBrushOverlayView

/**
 * Seam under test: the real editor layout, [EditorWorkspaceController], [EditorPanelController] and
 * [EditorExportCoordinator] with a shared [EditorEditLock] and fake hosts/export runner. Verifies
 * ticket 08: no full-screen export overlay, non-blocking spinner/status progress, the locked control
 * set, preserved canvas/view/drawer navigation, inline completion/failure feedback and lock release
 * on every export outcome.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi")
class EditorExportInteractionTest {

    private lateinit var binding: ActivityEditorBinding
    private lateinit var editLock: EditorEditLock
    private lateinit var scheduler: FakeScheduler
    private lateinit var statusSlot: EditorStatusSlot
    private lateinit var undo: EditorUndoController
    private lateinit var panelHost: RecordingPanelHost
    private lateinit var panel: EditorPanelController
    private lateinit var workspaceHost: RecordingWorkspaceHost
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
        editLock = EditorEditLock()
        scheduler = FakeScheduler()
        statusSlot = EditorStatusSlot(binding, scheduler)
        undo = EditorUndoController().apply { editGuard = { editLock.allowsEdits() } }
        panelHost = RecordingPanelHost(undo)
        panel = EditorPanelController(
            context = context,
            binding = binding,
            undoController = undo,
            host = panelHost,
            lutStore = CubeLutStore(File(application.filesDir, "export-lock-luts")),
            owner = TestLifecycleOwner(),
            editLock = editLock
        )
        workspaceHost = RecordingWorkspaceHost(panel)
        controller = EditorWorkspaceController(
            binding = binding,
            host = workspaceHost,
            statusSlot = statusSlot,
            editLock = editLock
        )
        panel.onControlsRefreshed = { controller.refreshEditLockViews() }
        panelHost.onToolChanged = { tool ->
            controller.syncPanelSelection(panel.currentGroup, tool)
        }
        panelHost.onModifiedStates = { states ->
            controller.updateCategoryModifiedStates(states)
        }
    }

    @After
    fun tearDown() {
        ShadowLooper.idleMainLooper()
    }

    @Test
    fun shouldRemoveFullScreenExportOverlayFromLayoutAndResources() {
        prepare()
        val resources = binding.root.resources
        val pkg = binding.root.context.packageName
        assertEquals(0, resources.getIdentifier("exportProgressOverlay", "id", pkg))
        assertEquals(0, resources.getIdentifier("bg_editor_progress_card", "drawable", pkg))
        assertNotNull(binding.editorStatusSlot)
        assertNotNull(binding.canvasContainer)
    }

    @Test
    fun shouldShowSpinnerStickyProgressAndLockEditingControls_whenExporting() {
        prepare()
        binding.btnUndo.isEnabled = true
        binding.btnRedo.isEnabled = true
        binding.btnDone.isEnabled = true
        binding.rawDenoisePanel.rawDenoiseSwitch.isEnabled = false
        workspaceHost.clear()

        controller.setExporting(true)

        assertTrue(controller.isExporting)
        assertTrue(controller.isEditLocked)
        assertEquals(View.VISIBLE, binding.btnExportSpinner.visibility)
        assertFalse(binding.btnExport.isEnabled)
        assertNull(binding.btnExport.drawable)
        assertEquals(EditorStatusSlotContent.PROGRESS, statusSlot.content)
        assertEquals(
            binding.root.context.getString(R.string.editor_exporting),
            statusSlot.displayedText.toString()
        )
        assertEquals(View.VISIBLE, binding.editorStatusSlotText.visibility)
        assertTrue("sticky export progress must not schedule an auto-dismiss", scheduler.tasks.isEmpty())

        assertFalse(binding.btnUndo.isEnabled)
        assertFalse(binding.btnRedo.isEnabled)
        assertFalse(binding.btnDone.isEnabled)
        assertFalse(binding.baseLookToggle.isEnabled)
        assertFalse(binding.baseLookToggle.findViewById<View>(R.id.baseLookLinearNeutral).isEnabled)
        assertFalse(binding.dialSeekBar.isEnabled)
        assertFalse(binding.rotateFlipPanel.btnRotateCcw.isEnabled)
        assertFalse(binding.liquifyResetButton.isEnabled)
        assertFalse(binding.rawDenoisePanel.rawDenoiseSwitch.isEnabled)
        assertFalse(binding.rawDenoisePanel.rawDenoiseIsoManualChip.isEnabled)
        assertFalse(binding.presetPanel.presetSaveCurrentChip.isEnabled)

        assertTrue(binding.categoryRail.isEnabled)
        assertTrue(binding.drawerScroll.isEnabled)
        assertTrue(binding.subToolChipScroll.isEnabled)
        assertTrue(binding.drawerContent.isEnabled)
        assertTrue(binding.btnDrawerClose.isEnabled)
        assertEquals(View.VISIBLE, binding.canvasContainer.visibility)
        assertTrue(binding.cropOverlayView.editLocked)
        assertTrue(binding.liquifyBrushOverlayView.editLocked)
        assertTrue(binding.bodyGuideOverlayView.editLocked)
        assertTrue(binding.inpaintBrushOverlayView.editLocked)
        assertEquals(0, workspaceHost.exportRequests)
    }

    @Test
    fun shouldRejectUndoRedoDoneRepeatExportAndBaseLookButAllowCompareAndNavigation() {
        prepare()
        workspaceHost.clear()
        controller.setExporting(true)

        binding.btnUndo.performClick()
        binding.btnRedo.performClick()
        binding.btnDone.performClick()
        binding.btnExport.performClick()
        binding.baseLookToggle.onLookSelected?.invoke(BaseLook.LINEAR_NEUTRAL)

        assertTrue(workspaceHost.undoRequests.isEmpty())
        assertTrue(workspaceHost.redoRequests.isEmpty())
        assertEquals(0, workspaceHost.saveRequests)
        assertEquals(0, workspaceHost.exportRequests)
        assertTrue(workspaceHost.baseLooks.isEmpty())

        dispatchTouch(binding.btnCompare, MotionEvent.ACTION_DOWN)
        assertEquals(EditorStatusSlotContent.COMPARE, statusSlot.content)
        assertTrue(statusSlot.isComparing)
        assertEquals(listOf(true), workspaceHost.compareEvents)
        dispatchTouch(binding.btnCompare, MotionEvent.ACTION_UP)
        assertFalse(statusSlot.isComparing)
        assertEquals(listOf(true, false), workspaceHost.compareEvents)
        assertEquals(EditorStatusSlotContent.PROGRESS, statusSlot.content)
        assertEquals(
            binding.root.context.getString(R.string.editor_exporting),
            statusSlot.displayedText.toString()
        )

        binding.railColor.performClick()
        assertEquals(EditorGroup.COLOR, controller.selectedGroup)
        assertTrue(controller.isDrawerExpanded)
        assertEquals(
            listOf(EditorGroup.COLOR to EditorTool.TEMPERATURE),
            workspaceHost.categorySelections
        )
        binding.railColor.performClick()
        assertFalse(controller.isDrawerExpanded)

        controller.selectTool(EditorTool.HSL)
        assertEquals(EditorTool.HSL, controller.selectedTool)
        assertEquals(listOf(EditorTool.HSL), workspaceHost.toolSelections)

        binding.railGeometry.performClick()
        assertTrue(controller.isDrawerExpanded)
        binding.btnDrawerClose.performClick()
        assertFalse(controller.isDrawerExpanded)
        assertTrue(controller.isEditLocked)
    }

    @Test
    fun shouldRestoreControlStatesAndShowInlineFeedback_whenExportFinishesOrFails() {
        prepare()
        binding.btnUndo.isEnabled = false
        binding.btnRedo.isEnabled = true
        binding.btnDone.isEnabled = true
        binding.rawDenoisePanel.rawDenoiseSwitch.isEnabled = false
        workspaceHost.clear()

        controller.setExporting(true)
        assertFalse(binding.btnRedo.isEnabled)
        assertFalse(binding.rawDenoisePanel.rawDenoiseSwitch.isEnabled)

        controller.setExporting(false)
        assertFalse(controller.isExporting)
        assertFalse(controller.isEditLocked)
        assertEquals(View.GONE, binding.btnExportSpinner.visibility)
        assertTrue(binding.btnExport.isEnabled)
        assertNotNull(binding.btnExport.drawable)
        assertEquals(EditorStatusSlotContent.NONE, statusSlot.content)
        assertFalse("pre-lock disabled state must survive", binding.btnUndo.isEnabled)
        assertTrue(binding.btnRedo.isEnabled)
        assertTrue(binding.btnDone.isEnabled)
        assertFalse(binding.rawDenoisePanel.rawDenoiseSwitch.isEnabled)
        assertTrue(binding.dialSeekBar.isEnabled)
        assertFalse(binding.cropOverlayView.editLocked)

        controller.showFeedback(R.string.editor_export_done)
        assertEquals(EditorStatusSlotContent.FEEDBACK, statusSlot.content)
        assertEquals(
            binding.root.context.getString(R.string.editor_export_done),
            statusSlot.displayedText.toString()
        )
        assertEquals(1, scheduler.tasks.size)

        binding.btnExport.performClick()
        binding.btnDone.performClick()
        assertEquals(1, workspaceHost.exportRequests)
        assertEquals(1, workspaceHost.saveRequests)

        controller.setExporting(true)
        controller.setExporting(false)
        controller.showFeedback(R.string.editor_export_failed)
        assertEquals(EditorStatusSlotContent.FEEDBACK, statusSlot.content)
        assertEquals(
            binding.root.context.getString(R.string.editor_export_failed),
            statusSlot.displayedText.toString()
        )
        assertTrue(binding.btnExport.isEnabled)
        assertTrue(binding.btnRedo.isEnabled)
    }

    @Test
    fun shouldKeepNavigationScrollAndToolSwitchWorkingAndReapplyLockToNewControls() {
        prepare()
        panelHost.cloudAvailable = true
        controller.setDrawerExpanded(true)
        controller.selectCategory(EditorGroup.AI)
        controller.selectTool(EditorTool.AI_SUBJECT)
        layout(800f, 360f)
        controller.setExporting(true)

        val maxScroll = binding.drawerContent.height - binding.drawerScroll.height
        assertTrue("drawer content must remain scrollable", maxScroll > 20)
        binding.drawerScroll.scrollTo(0, 40)
        ShadowLooper.idleMainLooper()
        assertEquals(40, binding.drawerScroll.scrollY)
        assertTrue(binding.drawerScroll.isEnabled)

        controller.selectCategory(EditorGroup.AI)
        controller.selectTool(EditorTool.AI_RAW_DENOISE)
        layout(800f, 360f)

        assertEquals(EditorTool.AI_RAW_DENOISE, controller.selectedTool)
        assertFalse(
            "refreshed RAW control must stay disabled while locked",
            binding.rawDenoisePanel.rawDenoiseSwitch.isEnabled
        )
        assertFalse(binding.rawDenoisePanel.rawDenoiseIsoManualChip.isEnabled)

        controller.setExporting(false)
        assertTrue(binding.rawDenoisePanel.rawDenoiseSwitch.isEnabled)
    }

    @Test
    fun shouldLockRawDenoiseIsoInlineSelectorWhileExportingAndRestoreSelectionAfterUnlock() {
        prepare()
        panelHost.cloudAvailable = true
        controller.setDrawerExpanded(true)
        controller.selectCategory(EditorGroup.AI)
        controller.selectTool(EditorTool.AI_RAW_DENOISE)
        layout(800f, 360f)
        undo.onParameterDrag(
            undo.currentGraph.copy(
                rawDenoise = undo.currentGraph.rawDenoise.copy(enabled = true, isoOverride = 1600)
            ),
            EditParameterKey.AI_RAW_DENOISE
        )
        undo.onParameterRelease()
        panel.refresh()
        layout(800f, 360f)
        ShadowLooper.idleMainLooper()

        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.setContentView(binding.root)
        ShadowLooper.idleMainLooper()
        val rawPanel = binding.rawDenoisePanel
        val selector = rawPanel.rawDenoiseIsoSelectorRow
        val optionScroll = rawPanel.rawDenoiseIsoOptionScroll
        val optionRow = rawPanel.rawDenoiseIsoOptionRow
        assertEquals(View.VISIBLE, selector.visibility)
        assertEquals(View.VISIBLE, optionScroll.visibility)
        assertTrue(selector.isEnabled)
        val context = binding.root.context
        val graphBefore = undo.currentGraph
        val currentChip = findChipWithText(
            optionRow,
            context.getString(R.string.editor_raw_denoise_iso_value, 1600)
        )
        val targetChip = findChipWithText(
            optionRow,
            context.getString(R.string.editor_raw_denoise_iso_value, 3200)
        )
        val current = requireNotNull(currentChip) { "ISO 1600 option must exist" }
        val target = requireNotNull(targetChip) { "ISO 3200 option must exist" }
        assertTrue("current ISO must be highlighted", current.isSelected)
        assertTrue(current.isEnabled)
        assertTrue(target.isEnabled)
        assertTrue(selector.text.toString().contains("1600"))

        controller.setExporting(true)

        assertFalse("RAW ISO expandable row must be disabled while exporting", selector.isEnabled)
        for (index in 0 until optionRow.childCount) {
            assertFalse(
                "RAW ISO inline option must be disabled while exporting",
                optionRow.getChildAt(index).isEnabled
            )
        }
        assertFalse(current.isEnabled)
        assertFalse(target.isEnabled)
        dispatchTouchAt(
            target,
            MotionEvent.ACTION_DOWN,
            target.width / 2f,
            target.height / 2f
        )
        dispatchTouchAt(
            target,
            MotionEvent.ACTION_UP,
            target.width / 2f,
            target.height / 2f
        )
        ShadowLooper.idleMainLooper()
        assertNull(
            "inline RAW ISO row must not open a popup",
            ShadowListPopupWindow.getLatestListPopupWindow()
        )
        assertNull(
            "inline RAW ISO row must not open a dialog",
            ShadowDialog.getLatestDialog()
        )
        assertEquals(graphBefore, undo.currentGraph)
        assertTrue(current.isSelected)
        assertFalse(target.isSelected)
        assertTrue(selector.text.toString().contains("1600"))

        target.performClick()
        ShadowLooper.idleMainLooper()
        assertEquals(
            "locked inline ISO click must not mutate EditGraph",
            graphBefore,
            undo.currentGraph
        )
        assertTrue("locked click must resync to the unchanged graph value", current.isSelected)
        assertFalse(target.isSelected)
        assertTrue(selector.text.toString().contains("1600"))

        panel.refresh()
        layout(800f, 360f)
        assertFalse(
            "refresh while locked must keep the inline RAW ISO selector disabled",
            selector.isEnabled
        )
        assertFalse(target.isEnabled)
        assertTrue(current.isSelected)

        controller.setExporting(false)

        assertTrue("RAW ISO expandable row must recover after unlock", selector.isEnabled)
        assertTrue("RAW ISO inline option must recover after unlock", target.isEnabled)
        assertEquals(graphBefore, undo.currentGraph)
        target.performClick()
        ShadowLooper.idleMainLooper()
        assertEquals(
            "selection is committed to EditGraph again after unlock",
            3200,
            undo.currentGraph.rawDenoise.isoOverride
        )
    }

    @Test
    fun shouldBlockGraphMutationsButAllowToolSelectionAndReleaseAfterUnlock() {
        prepare()
        controller.setDrawerExpanded(true)
        layout(800f, 360f)
        undo.onParameterDrag(
            undo.currentGraph.copy(tone = undo.currentGraph.tone.copy(brightness = 35)),
            EditParameterKey.TONE_BRIGHTNESS
        )
        undo.onParameterRelease()
        panel.refresh()
        layout(800f, 360f)
        val beforeLock = undo.currentGraph

        controller.setExporting(true)
        val brightnessChip = findChipWithText(
            binding.subToolChipContainer,
            binding.root.context.getString(R.string.editor_tool_brightness)
        ) ?: findChipWithText(
            binding.subToolChipContainer,
            binding.root.context.getString(R.string.editor_tool_brightness_modified)
        )
        assertNotNull(brightnessChip)
        doubleTap(brightnessChip!!)
        ShadowLooper.idleMainLooper()
        assertEquals("locked reset must not change the graph", beforeLock, undo.currentGraph)

        controller.selectTool(EditorTool.ROTATE90)
        layout(800f, 360f)
        binding.rotateFlipPanel.btnRotateCw.performClick()
        assertEquals(beforeLock, undo.currentGraph)

        dispatchTouchAt(binding.dialSeekBar, MotionEvent.ACTION_DOWN, 200f, 20f)
        dispatchTouchAt(binding.dialSeekBar, MotionEvent.ACTION_MOVE, 260f, 20f)
        dispatchTouchAt(binding.dialSeekBar, MotionEvent.ACTION_UP, 260f, 20f)
        assertEquals(beforeLock, undo.currentGraph)

        controller.setExporting(false)
        val afterUnlock = undo.currentGraph
        controller.selectTool(EditorTool.EXPOSURE)
        controller.selectTool(EditorTool.BRIGHTNESS)
        layout(800f, 360f)
        dispatchTouchAt(binding.dialSeekBar, MotionEvent.ACTION_DOWN, 200f, 20f)
        dispatchTouchAt(binding.dialSeekBar, MotionEvent.ACTION_MOVE, 320f, 20f)
        dispatchTouchAt(binding.dialSeekBar, MotionEvent.ACTION_UP, 320f, 20f)
        assertTrue("editing must resume after export", undo.currentGraph != afterUnlock)
    }

    @Test
    fun shouldRejectUndoRedoAndWritesThroughEditGuard_whenLocked() {
        val undoController = EditorUndoController().apply { editGuard = { editLock.allowsEdits() } }
        undoController.onParameterDrag(
            EditGraph().copy(tone = EditGraph().tone.copy(exposure = 0.4f)),
            EditParameterKey.TONE_EXPOSURE
        )
        undoController.onParameterRelease()
        val edited = undoController.currentGraph
        assertTrue(undoController.canUndo)

        editLock.setLocked(true)
        assertEquals(
            edited,
            undoController.onParameterDrag(
                edited.copy(tone = edited.tone.copy(exposure = 1.0f)),
                EditParameterKey.TONE_EXPOSURE
            )
        )
        assertEquals(edited, undoController.undo())
        assertEquals(edited, undoController.currentGraph)
        assertTrue(undoController.canUndo)
        assertFalse(undoController.canRedo)

        editLock.setLocked(false)
        val undone = undoController.undo()
        assertTrue(undone != edited)
        assertTrue(undoController.canRedo)
        val redone = undoController.redo()
        assertEquals(edited, redone)
    }

    @Test
    fun shouldRunSingleExportShowProgressThenInlineSuccessAndReleaseLock() {
        prepare()
        val sink = FakeGallerySink()
        val originalSink = EditorHostRegistry.gallerySink
        val gate = CompletableDeferred<BakeResult>()
        var bakeCount = 0
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val finished = mutableListOf<Boolean>()
        val exportingChanges = mutableListOf<Boolean>()
        val coordinator = EditorExportCoordinator(
            context = binding.root.context,
            scope = scope,
            filesDir = File(RuntimeEnvironment.getApplication().filesDir, "export-success"),
            onExportingChanged = { exporting ->
                exportingChanges += exporting
                controller.setExporting(exporting)
            },
            onFinished = { finished += it },
            feedback = statusSlot,
            bake = { _, _ ->
                bakeCount++
                gate.await()
            }
        )
        try {
            ShadowToast.reset()
            EditorHostRegistry.gallerySink = sink
            workspaceHost.clear()

            coordinator.export("source.jpg", 1L, isRaw = false, graph = EditGraph())

            assertTrue(coordinator.isExporting)
            assertTrue(controller.isEditLocked)
            assertEquals(View.VISIBLE, binding.btnExportSpinner.visibility)
            assertEquals(EditorStatusSlotContent.PROGRESS, statusSlot.content)
            assertEquals(
                binding.root.context.getString(R.string.editor_exporting),
                statusSlot.displayedText.toString()
            )

            coordinator.export("source.jpg", 1L, isRaw = false, graph = EditGraph())
            binding.btnExport.performClick()
            assertEquals("duplicate export must be rejected", 1, bakeCount)
            assertEquals(0, workspaceHost.exportRequests)

            gate.complete(BakeResult.Success(null, 100, 100, "x.jpg"))

            assertFalse(coordinator.isExporting)
            assertFalse(controller.isEditLocked)
            assertFalse(controller.isExporting)
            assertEquals(listOf(true, false), exportingChanges)
            assertEquals(listOf(true), finished)
            assertEquals(View.GONE, binding.btnExportSpinner.visibility)
            assertTrue(binding.btnExport.isEnabled)
            assertEquals(EditorStatusSlotContent.FEEDBACK, statusSlot.content)
            assertEquals(
                binding.root.context.getString(R.string.editor_export_done),
                statusSlot.displayedText.toString()
            )
            assertEquals(0, ShadowToast.shownToastCount())
            assertEquals(EditorStatusSlot.FEEDBACK_DURATION_MS, scheduler.tasks.single().delayMs)
        } finally {
            EditorHostRegistry.gallerySink = originalSink
            scope.cancel()
        }
    }

    @Test
    fun shouldShowInlineFailureAndReleaseLock_whenExportFailsOrThrows() {
        prepare()
        val sink = FakeGallerySink()
        val originalSink = EditorHostRegistry.gallerySink
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var shouldThrow = false
        var call = 0
        val coordinator = EditorExportCoordinator(
            context = binding.root.context,
            scope = scope,
            filesDir = File(RuntimeEnvironment.getApplication().filesDir, "export-failure"),
            onExportingChanged = controller::setExporting,
            onFinished = {},
            feedback = statusSlot,
            bake = { _, _ ->
                call++
                if (shouldThrow) throw IllegalStateException("boom")
                BakeResult.Failure("storage")
            }
        )
        try {
            ShadowToast.reset()
            EditorHostRegistry.gallerySink = sink

            coordinator.export("source.jpg", 1L, isRaw = false, graph = EditGraph())
            assertFalse(coordinator.isExporting)
            assertFalse(controller.isEditLocked)
            assertEquals(EditorStatusSlotContent.FEEDBACK, statusSlot.content)
            assertEquals(
                binding.root.context.getString(R.string.editor_export_failed),
                statusSlot.displayedText.toString()
            )
            assertEquals(View.GONE, binding.btnExportSpinner.visibility)
            assertTrue(binding.btnExport.isEnabled)
            assertEquals(1, call)

            shouldThrow = true
            coordinator.export("source.jpg", 1L, isRaw = false, graph = EditGraph())
            assertEquals(2, call)
            assertFalse(coordinator.isExporting)
            assertFalse(controller.isEditLocked)
            assertEquals(EditorStatusSlotContent.FEEDBACK, statusSlot.content)
            assertEquals(
                binding.root.context.getString(R.string.editor_export_failed),
                statusSlot.displayedText.toString()
            )
            assertEquals(0, ShadowToast.shownToastCount())
        } finally {
            EditorHostRegistry.gallerySink = originalSink
            scope.cancel()
        }
    }

    @Test
    fun shouldReleaseLockWithoutFeedback_whenExportIsCancelled() {
        prepare()
        val sink = FakeGallerySink()
        val originalSink = EditorHostRegistry.gallerySink
        val gate = CompletableDeferred<BakeResult>()
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Unconfined)
        val coordinator = EditorExportCoordinator(
            context = binding.root.context,
            scope = scope,
            filesDir = File(RuntimeEnvironment.getApplication().filesDir, "export-cancel"),
            onExportingChanged = controller::setExporting,
            onFinished = {},
            feedback = statusSlot,
            bake = { _, _ -> gate.await() }
        )
        try {
            EditorHostRegistry.gallerySink = sink
            coordinator.export("source.jpg", 1L, isRaw = false, graph = EditGraph())
            assertTrue(coordinator.isExporting)
            assertTrue(controller.isEditLocked)

            scope.cancel()
            runBlocking { job.join() }

            assertFalse(coordinator.isExporting)
            assertFalse(controller.isEditLocked)
            assertEquals(View.GONE, binding.btnExportSpinner.visibility)
            assertTrue(binding.btnExport.isEnabled)
            assertEquals(EditorStatusSlotContent.NONE, statusSlot.content)
            assertNull(statusSlot.displayedText)
        } finally {
            EditorHostRegistry.gallerySink = originalSink
        }
    }

    @Test
    fun shouldBlockCanvasEditGesturesButKeepPanAndCompare_whenEditLocked() {
        val rect = CanvasRect(32f, 68f, 476f, 276f)
        val overlay = CropOverlayView(RuntimeEnvironment.getApplication()).apply {
            canvasRect = rect
            frameAspect = 1.5f
            group = EditorGroup.GEOMETRY
            tool = EditorTool.CROP
            cropRect = CropRect(0.2f, 0.2f, 0.8f, 0.8f)
            layout(0, 0, 476, 276)
        }
        val listener = RecordingGeometryListener()
        overlay.listener = listener
        val image = CanvasLetterbox.imageRect(rect, 1.5f, 1f, 0f, 0f)
        val handleX = image.x + 0.2f * image.width - rect.x
        val handleY = image.y + 0.2f * image.height - rect.y

        overlay.editLocked = true
        assertTrue(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, handleX, handleY)))
        assertTrue(
            overlay.dispatchTouchEvent(
                event(MotionEvent.ACTION_MOVE, handleX + 0.1f * image.width, handleY)
            )
        )
        assertTrue(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_UP, handleX + 0.1f * image.width, handleY)))
        assertTrue("crop drag must be rejected while locked", listener.cropChanges.isEmpty())

        val zoomed = CanvasTransform(scale = 2.0f, offsetX = 0.1f, offsetY = -0.05f)
        overlay.applyCanvasGeometry(rect, zoomed)
        val centreX = rect.width / 2f
        val centreY = rect.height / 2f
        assertTrue(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, centreX, centreY)))
        assertTrue(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, centreX + 30f, centreY + 10f)))
        assertTrue("single-finger pan must still work while locked", listener.transforms.isNotEmpty())
        assertTrue(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_UP, centreX + 30f, centreY + 10f)))
        assertTrue(listener.cropChanges.isEmpty())

        listener.compareHolds.clear()
        overlay.applyCanvasGeometry(rect, CanvasTransform())
        assertTrue(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, centreX, centreY)))
        ShadowLooper.idleMainLooper(600L, TimeUnit.MILLISECONDS)
        assertEquals(listOf(true), listener.compareHolds)
        assertTrue(overlay.dispatchTouchEvent(event(MotionEvent.ACTION_UP, centreX, centreY)))
        assertEquals(listOf(true, false), listener.compareHolds)
    }

    @Test
    fun shouldRollbackLiquifyAndDiscardInpaintAndBodyGestures_whenEditLocked() {
        val rect = CanvasRect(32f, 68f, 476f, 276f)
        val liquify = LiquifyBrushOverlayView(RuntimeEnvironment.getApplication()).apply {
            canvasRect = rect
            frameAspect = 1.5f
            layout(0, 0, 476, 276)
            editLocked = true
        }
        var liquifyBegins = 0
        liquify.listener = object : LiquifyBrushOverlayView.Listener {
            override fun onLiquifyStrokeBegin() {
                liquifyBegins++
            }
        }
        val image = CanvasLetterbox.imageRect(rect, 1.5f, 1f, 0f, 0f)
        val localX = image.x + image.width / 2f - rect.x
        val localY = image.y + image.height / 2f - rect.y
        assertFalse(liquify.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, localX, localY)))
        assertEquals(0, liquifyBegins)

        val inpaint = InpaintBrushOverlayView(RuntimeEnvironment.getApplication()).apply {
            canvasRect = rect
            frameAspect = 1.5f
            sourceWidth = 1000
            sourceHeight = 1000
            layout(0, 0, 476, 276)
            editLocked = true
        }
        var strokeChanges = 0
        inpaint.listener = object : InpaintBrushOverlayView.Listener {
            override fun onInpaintStrokesChanged(strokes: List<cn.devcxl.photosync.editor.domain.InpaintStroke>) {
                strokeChanges++
            }
        }
        assertFalse(inpaint.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, localX, localY)))
        assertEquals(0, strokeChanges)

        val guide = BodyGuideOverlayView(RuntimeEnvironment.getApplication()).apply {
            canvasRect = rect
            frameAspect = 1.5f
            waistY = 0.5f
            hipY = 0.8f
            layout(0, 0, 476, 276)
            editLocked = true
        }
        var guideChanges = 0
        guide.listener = object : BodyGuideOverlayView.Listener {
            override fun onGuidesChanged(waistY: Float, hipY: Float) {
                guideChanges++
            }

            override fun onGuidesChangeFinished() = Unit
        }
        val waistY = image.y + 0.5f * image.height - rect.y
        assertFalse(guide.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, localX, waistY)))
        assertEquals(0, guideChanges)

        // An in-flight inpaint stroke started before the lock is discarded when the lock engages.
        val liveInpaint = InpaintBrushOverlayView(RuntimeEnvironment.getApplication()).apply {
            canvasRect = rect
            frameAspect = 1.5f
            sourceWidth = 1000
            sourceHeight = 1000
            layout(0, 0, 476, 276)
        }
        assertTrue(liveInpaint.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, localX, localY)))
        assertTrue(liveInpaint.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, localX + 30f, localY)))
        liveInpaint.editLocked = true
        assertEquals(0, liveInpaint.strokeLayer.strokeCount)
        assertFalse(liveInpaint.dispatchTouchEvent(event(MotionEvent.ACTION_UP, localX + 30f, localY)))
        assertEquals(0, liveInpaint.strokeLayer.strokeCount)
    }

    private fun prepare() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)
        panel.selectGroup(EditorGroup.TONE)
        layout(800f, 360f)
    }

    private fun layout(windowWidthDp: Float, windowHeightDp: Float) {
        controller.updateWindowMetrics(windowWidthDp, windowHeightDp)
        ShadowLooper.idleMainLooper()
        val widthPx = Math.round(windowWidthDp * density)
        val heightPx = Math.round(windowHeightDp * density)
        binding.root.measure(
            MeasureSpec.makeMeasureSpec(widthPx, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(heightPx, MeasureSpec.EXACTLY)
        )
        binding.root.layout(0, 0, widthPx, heightPx)
        ShadowLooper.idleMainLooper()
        binding.root.measure(
            MeasureSpec.makeMeasureSpec(widthPx, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(heightPx, MeasureSpec.EXACTLY)
        )
        binding.root.layout(0, 0, widthPx, heightPx)
    }

    private fun findChipWithText(container: android.view.ViewGroup, text: String): TextView? {
        for (index in 0 until container.childCount) {
            val child = container.getChildAt(index)
            if (child is TextView && child.text.toString() == text) return child
        }
        return null
    }

    private fun doubleTap(view: View) {
        val now = SystemClock.uptimeMillis()
        dispatchTouchAt(view, MotionEvent.ACTION_DOWN, view.width / 2f, view.height / 2f, now)
        dispatchTouchAt(view, MotionEvent.ACTION_UP, view.width / 2f, view.height / 2f, now + 20)
        dispatchTouchAt(view, MotionEvent.ACTION_DOWN, view.width / 2f, view.height / 2f, now + 100)
        dispatchTouchAt(view, MotionEvent.ACTION_UP, view.width / 2f, view.height / 2f, now + 120)
    }

    private fun dispatchTouch(view: View, action: Int) {
        val now = SystemClock.uptimeMillis()
        dispatchTouchAt(view, action, view.width / 2f, view.height / 2f, now)
    }

    private fun dispatchTouchAt(
        view: View,
        action: Int,
        x: Float,
        y: Float,
        time: Long = SystemClock.uptimeMillis()
    ): Boolean {
        val event = MotionEvent.obtain(time, time, action, x, y, 0)
        return try {
            view.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun event(action: Int, x: Float, y: Float): MotionEvent {
        val now = SystemClock.uptimeMillis()
        return MotionEvent.obtain(now, now, action, x, y, 0)
    }

    private class FakeScheduler : EditorStatusScheduler {
        class Task(
            val delayMs: Long,
            val action: () -> Unit
        ) : EditorStatusScheduledTask {
            var cancelled: Boolean = false
                private set

            override fun cancel() {
                cancelled = true
            }
        }

        val tasks = mutableListOf<Task>()

        override fun schedule(delayMs: Long, action: () -> Unit): EditorStatusScheduledTask =
            Task(delayMs, action).also { tasks += it }
    }

    private class FakeGallerySink : GallerySink {
        override fun save(
            displayName: String,
            mime: String,
            write: (OutputStream) -> Unit,
            writeExif: ((ExifTagWriter) -> Unit)?
        ): Uri? = null
    }

    private class RecordingGeometryListener : CropOverlayView.Listener {
        val cropChanges = mutableListOf<CropRect>()
        val transforms = mutableListOf<CanvasTransform>()
        val compareHolds = mutableListOf<Boolean>()

        override fun onCropChanged(rect: CropRect) {
            cropChanges += rect
        }

        override fun onCanvasTransformChanged(transform: CanvasTransform) {
            transforms += transform
        }

        override fun onCompareHold(active: Boolean) {
            compareHolds += active
        }
    }

    private class TestLifecycleOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this).apply {
            currentState = Lifecycle.State.RESUMED
        }

        override val lifecycle: Lifecycle
            get() = registry
    }

    private class RecordingWorkspaceHost(
        private val panel: EditorPanelController
    ) : EditorWorkspaceHost {
        val undoRequests = mutableListOf<Int>()
        val redoRequests = mutableListOf<Int>()
        var saveRequests = 0
        var exportRequests = 0
        val baseLooks = mutableListOf<BaseLook>()
        val compareEvents = mutableListOf<Boolean>()
        val categorySelections = mutableListOf<Pair<EditorGroup, EditorTool>>()
        val toolSelections = mutableListOf<EditorTool>()

        override fun applyWorkspaceLayout(layout: EditorWorkspaceLayout) = Unit

        override fun onCategorySelected(group: EditorGroup, tool: EditorTool) {
            categorySelections += group to tool
            panel.selectGroup(group)
            if (tool != EditorTool.NONE && panel.currentTool != tool) panel.selectTool(tool)
        }

        override fun onToolSelected(tool: EditorTool) {
            toolSelections += tool
            panel.selectTool(tool)
        }

        override fun onDrawerExpandedChanged(expanded: Boolean) = Unit

        override fun onUndoRequested() {
            undoRequests += undoRequests.size + 1
        }

        override fun onRedoRequested() {
            redoRequests += redoRequests.size + 1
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

        override fun launchModelImport(importer: (InputStream) -> Unit) = Unit

        fun clear() {
            undoRequests.clear()
            redoRequests.clear()
            saveRequests = 0
            exportRequests = 0
            baseLooks.clear()
            compareEvents.clear()
            categorySelections.clear()
            toolSelections.clear()
        }
    }

    private class RecordingPanelHost(
        private val undo: EditorUndoController
    ) : EditorPanelController.Host {
        var cloudAvailable = false
        var onToolChanged: (EditorTool) -> Unit = {}
        var onModifiedStates: (Map<EditorGroup, Boolean>) -> Unit = {}
        val resetRequests = mutableListOf<Int>()
        val liquifyResetRequests = mutableListOf<Int>()
        val graphCommits = mutableListOf<EditParameterKey>()
        val skySelections = mutableListOf<SkyOps>()

        override fun onEditorToolChanged(tool: EditorTool) = onToolChanged(tool)

        override fun onGraphEdited(graph: EditGraph, parameterKey: EditParameterKey) = Unit

        override fun onGraphCommitted(graph: EditGraph, parameterKey: EditParameterKey) {
            graphCommits += parameterKey
        }

        override fun onResetAllRequested(): Boolean {
            resetRequests += resetRequests.size + 1
            undo.resetTo(EditGraph())
            return true
        }

        override fun previewAspect(): Float = 16f / 9f

        override fun onLiquifySettingsChanged(settings: LiquifyBrushSettings) = Unit

        override fun onLiquifyResetRequested() {
            liquifyResetRequests += liquifyResetRequests.size + 1
        }

        override fun onLutImportRequested() = Unit

        override fun onSubjectModeRequested(mode: SubjectBackgroundMode) = Unit

        override fun onSubjectColorRequested(argb: Int) = Unit

        override fun isCloudToolAvailable(): Boolean = cloudAvailable

        override fun onSkySelected(sky: SkyOps) {
            skySelections += sky
        }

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
