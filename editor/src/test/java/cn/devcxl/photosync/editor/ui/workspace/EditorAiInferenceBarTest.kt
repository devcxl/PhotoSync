package cn.devcxl.photosync.editor.ui.workspace

import java.io.InputStream

import android.view.LayoutInflater
import android.view.View
import android.view.View.MeasureSpec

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
import org.robolectric.shadows.ShadowLooper

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.domain.BaseLook
import cn.devcxl.photosync.editor.ui.gesture.EditorGroup
import cn.devcxl.photosync.editor.ui.gesture.EditorTool
import cn.devcxl.photosync.editor.ui.panels.AiInferenceBarController

/**
 * Seam under test: [EditorWorkspaceController] and its shared [AiInferenceBarController] on the
 * real landscape layout with a fake host. Covers ticket 05 — fixed-header AI bar visibility,
 * single-shot cancel, failure dismiss, collapsed-drawer rail progress/failure and cleanup without
 * starting GL, MediaPipe or a database.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi")
class EditorAiInferenceBarTest {

    private lateinit var binding: ActivityEditorBinding
    private lateinit var host: FakeWorkspaceHost
    private lateinit var controller: EditorWorkspaceController
    private lateinit var bar: AiInferenceBarController
    private var cancelCount = 0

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
        host = FakeWorkspaceHost()
        controller = EditorWorkspaceController(binding, host)
        bar = controller.createAiInferenceBar { cancelCount++ }
        controller.bind()
        layoutAt(800f, 360f)
    }

    @Test
    fun shouldHideAiBarAndRailIndicators_whenIdleAndDefaultLayout() {
        assertEquals(View.GONE, binding.aiInferenceBar.visibility)
        assertEquals(View.GONE, binding.railAiProgress.visibility)
        assertEquals(View.GONE, binding.railAiFailure.visibility)
        assertFalse(bar.isVisible)
        assertFalse(bar.isFailed)
        assertEquals(EditorGroup.TONE, controller.selectedGroup)
        assertFalse(controller.isDrawerExpanded)

        controller.selectCategory(EditorGroup.AI)
        controller.setDrawerExpanded(true)
        relayoutDrawer()

        assertEquals(View.VISIBLE, binding.bottomPanel.visibility)
        assertEquals(View.GONE, binding.aiInferenceBar.visibility)
        assertEquals(View.GONE, binding.railAiProgress.visibility)
        assertEquals(View.GONE, binding.railAiFailure.visibility)
        assertTrue(binding.drawerHeader.bottom <= binding.drawerScroll.top + 1)
    }

    @Test
    fun shouldShowRunningBarAndCancelOnce_whenTaskRunsInExpandedDrawer() {
        openAiDrawer()
        val label = "正在生成主体蒙版（MODNet）…"

        val runId = bar.show(label, initialProgress = 35)
        relayoutDrawer()

        assertTrue(bar.isVisible)
        assertTrue(bar.isRunning)
        assertFalse(bar.isFailed)
        assertEquals(View.VISIBLE, binding.aiInferenceBar.visibility)
        assertEquals(label, binding.aiInferenceLabel.text.toString())
        assertEquals(35, binding.aiInferenceProgress.progress)
        assertEquals(View.VISIBLE, binding.aiInferenceProgress.visibility)
        assertEquals(
            binding.root.context.getString(R.string.editor_ai_inference_cancel),
            binding.aiInferenceCancel.text.toString()
        )
        assertEquals(View.VISIBLE, binding.railAiProgress.visibility)
        assertEquals(35, binding.railAiProgress.progress)
        assertEquals(View.GONE, binding.railAiFailure.visibility)

        binding.aiInferenceCancel.performClick()

        assertEquals(1, cancelCount)
        assertFalse(bar.isVisible)
        assertTrue(bar.isCancelRequested)
        assertEquals(0, bar.progress)
        assertEquals(View.GONE, binding.aiInferenceBar.visibility)
        assertEquals(0, binding.aiInferenceProgress.progress)
        assertEquals(View.GONE, binding.railAiProgress.visibility)
        assertEquals(View.GONE, binding.railAiFailure.visibility)

        binding.aiInferenceCancel.performClick()
        bar.dismiss()
        bar.fail(runId, "迟到的失败")
        assertEquals(1, cancelCount)
        assertFalse(bar.isVisible)
        assertFalse(bar.isFailed)
        assertEquals(View.GONE, binding.aiInferenceBar.visibility)
        assertEquals(View.GONE, binding.railAiProgress.visibility)
        assertEquals(View.GONE, binding.railAiFailure.visibility)
    }

    @Test
    fun shouldShowFailureWithoutProgressAndCloseIt_whenTaskFails() {
        openAiDrawer()
        val runId = bar.show("正在分析天空区域…", initialProgress = 60)
        relayoutDrawer()

        bar.fail(runId, "天空蒙版生成失败，请重试")
        relayoutDrawer()

        assertTrue(bar.isVisible)
        assertTrue(bar.isFailed)
        assertFalse(bar.isRunning)
        assertEquals(0, bar.progress)
        assertEquals(View.VISIBLE, binding.aiInferenceBar.visibility)
        assertEquals(
            "天空蒙版生成失败，请重试",
            binding.aiInferenceLabel.text.toString()
        )
        assertEquals(0, binding.aiInferenceProgress.progress)
        assertEquals(View.GONE, binding.aiInferenceProgress.visibility)
        assertEquals(
            binding.root.context.getString(R.string.editor_ai_inference_close),
            binding.aiInferenceCancel.text.toString()
        )
        assertEquals(View.VISIBLE, binding.railAiFailure.visibility)
        assertEquals(View.GONE, binding.railAiProgress.visibility)

        bar.updateProgress(runId, 80)
        assertEquals(0, bar.progress)
        assertEquals(0, binding.aiInferenceProgress.progress)
        assertEquals(View.GONE, binding.railAiProgress.visibility)

        binding.aiInferenceCancel.performClick()
        relayoutDrawer()

        assertFalse(bar.isVisible)
        assertFalse(bar.isFailed)
        assertEquals(0, cancelCount)
        assertEquals(View.GONE, binding.aiInferenceBar.visibility)
        assertEquals(View.GONE, binding.aiInferenceProgress.visibility)
        assertEquals(0, binding.aiInferenceProgress.progress)
        assertEquals(
            binding.root.context.getString(R.string.editor_ai_inference_cancel),
            binding.aiInferenceCancel.text.toString()
        )
        assertEquals(View.GONE, binding.railAiProgress.visibility)
        assertEquals(View.GONE, binding.railAiFailure.visibility)

        binding.aiInferenceCancel.performClick()
        assertFalse(bar.isVisible)
        assertEquals(0, cancelCount)
    }

    @Test
    fun shouldShowRailProgressAndOpenAiDrawerOnRailClick_whenDrawerCollapsed() {
        val runId = bar.show("正在生成主体蒙版（MODNet）…", initialProgress = 20)
        relayoutDrawer()

        assertEquals(View.GONE, binding.bottomPanel.visibility)
        assertEquals(View.GONE, binding.aiInferenceBar.visibility)
        assertEquals(View.VISIBLE, binding.railAiProgress.visibility)
        assertEquals(20, binding.railAiProgress.progress)
        assertEquals(View.GONE, binding.railAiFailure.visibility)
        assertEquals(752f, checkNotNull(controller.currentLayout).canvasWidth)

        binding.railAi.performClick()
        relayoutDrawer()

        assertEquals(EditorGroup.AI, controller.selectedGroup)
        assertTrue(controller.isDrawerExpanded)
        assertEquals(View.VISIBLE, binding.bottomPanel.visibility)
        assertEquals(View.VISIBLE, binding.aiInferenceBar.visibility)
        assertEquals("正在生成主体蒙版（MODNet）…", binding.aiInferenceLabel.text.toString())
        assertEquals(20, binding.aiInferenceProgress.progress)
        assertEquals(View.VISIBLE, binding.railAiProgress.visibility)
        assertEquals(View.GONE, binding.railAiFailure.visibility)

        binding.btnDrawerClose.performClick()
        relayoutDrawer()
        assertFalse(controller.isDrawerExpanded)
        assertEquals(View.GONE, binding.bottomPanel.visibility)
        assertEquals(View.GONE, binding.aiInferenceBar.visibility)
        assertEquals(View.VISIBLE, binding.railAiProgress.visibility)

        bar.fail(runId, "主体蒙版生成失败，请重试")
        relayoutDrawer()
        assertEquals(View.VISIBLE, binding.railAiFailure.visibility)
        assertEquals(View.GONE, binding.railAiProgress.visibility)
        assertEquals(View.GONE, binding.aiInferenceBar.visibility)

        binding.railAi.performClick()
        relayoutDrawer()
        assertTrue(controller.isDrawerExpanded)
        assertEquals(View.VISIBLE, binding.aiInferenceBar.visibility)
        assertEquals(View.VISIBLE, binding.railAiFailure.visibility)
        assertEquals(View.GONE, binding.railAiProgress.visibility)
        assertEquals(0, binding.aiInferenceProgress.progress)
        assertEquals(View.GONE, binding.aiInferenceProgress.visibility)

        controller.closeDrawer()
        controller.selectCategory(EditorGroup.COLOR)
        relayoutDrawer()
        assertEquals(View.VISIBLE, binding.railAiFailure.visibility)
        assertTrue(binding.railColor.isSelected)
        assertFalse(binding.railAi.isSelected)

        binding.railAi.performClick()
        relayoutDrawer()
        assertEquals(EditorGroup.AI, controller.selectedGroup)
        assertTrue(controller.isDrawerExpanded)
        assertEquals(View.VISIBLE, binding.aiInferenceBar.visibility)
    }

    @Test
    fun shouldClearRailStateAndPreserveSelectionAndModifiedDots_afterCompletionOrClose() {
        controller.updateCategoryModifiedStates(
            mapOf(EditorGroup.AI to true, EditorGroup.COLOR to true)
        )
        controller.selectCategory(EditorGroup.COLOR)
        relayoutDrawer()

        assertEquals(View.VISIBLE, binding.railColorDot.visibility)
        assertEquals(View.VISIBLE, binding.railAiDot.visibility)
        assertTrue(binding.railColor.isSelected)

        val runningRun = bar.show("MODNet", initialProgress = 10)
        relayoutDrawer()

        assertEquals(View.VISIBLE, binding.railAiProgress.visibility)
        assertTrue(binding.railColor.isSelected)
        assertEquals(View.VISIBLE, binding.railColorDot.visibility)
        assertEquals(View.VISIBLE, binding.railAiDot.visibility)
        assertTrue(binding.railColor.isSelected)
        assertFalse(binding.railAi.isSelected)

        bar.dismiss(runningRun)
        relayoutDrawer()

        assertFalse(bar.isVisible)
        assertEquals(View.GONE, binding.railAiProgress.visibility)
        assertEquals(View.GONE, binding.railAiFailure.visibility)
        assertEquals(View.GONE, binding.aiInferenceBar.visibility)
        assertEquals(EditorGroup.COLOR, controller.selectedGroup)
        assertTrue(binding.railColor.isSelected)
        assertEquals(View.VISIBLE, binding.railColorDot.visibility)
        assertEquals(View.VISIBLE, binding.railAiDot.visibility)

        val failedRun = bar.show("MI-GAN", initialProgress = 30)
        bar.fail(failedRun, "消除失败，请重试")
        relayoutDrawer()
        assertEquals(View.VISIBLE, binding.railAiFailure.visibility)
        assertEquals(View.GONE, binding.railAiProgress.visibility)
        assertEquals(View.VISIBLE, binding.railColorDot.visibility)
        assertTrue(binding.railColor.isSelected)

        binding.aiInferenceCancel.performClick()
        relayoutDrawer()
        assertEquals(View.GONE, binding.railAiFailure.visibility)
        assertEquals(View.GONE, binding.railAiProgress.visibility)
        assertEquals(EditorGroup.COLOR, controller.selectedGroup)
        assertTrue(binding.railColor.isSelected)
        assertEquals(View.VISIBLE, binding.railColorDot.visibility)
        assertEquals(View.VISIBLE, binding.railAiDot.visibility)
    }

    @Test
    fun shouldKeepFixedHeaderAndScrollRegionValid_whenAiBarTogglesAtCompactHeight() {
        controller.selectCategory(EditorGroup.AI)
        controller.setDrawerExpanded(true)
        layoutAt(800f, 360f)

        val headerIdleHeight = binding.drawerHeader.height
        assertTrue(headerIdleHeight > 0)
        assertTrue(binding.drawerHeader.bottom <= binding.drawerScroll.top + 1)
        assertTrue(binding.drawerScroll.bottom <= binding.drawerRootColumn.height)
        val layoutWhileIdle = checkNotNull(controller.currentLayout)

        val runId = bar.show("正在生成主体蒙版（MODNet）…", initialProgress = 50)
        relayoutDrawer()

        assertTrue(binding.aiInferenceBar.height > 0)
        assertTrue(binding.drawerHeader.height > headerIdleHeight)
        assertTrue(binding.drawerHeader.bottom <= binding.drawerScroll.top + 1)
        assertTrue(binding.drawerScroll.bottom <= binding.drawerRootColumn.height)
        assertTrue(binding.drawerScroll.height > 0)
        assertEquals(layoutWhileIdle, controller.currentLayout)

        bar.dismiss(runId)
        relayoutDrawer()

        assertEquals(headerIdleHeight, binding.drawerHeader.height)
        assertTrue(binding.drawerHeader.bottom <= binding.drawerScroll.top + 1)
        assertTrue(binding.drawerScroll.bottom <= binding.drawerRootColumn.height)
        assertTrue(binding.drawerScroll.height > 0)
        assertEquals(layoutWhileIdle, controller.currentLayout)
    }

    @Test
    @Config(fontScale = 1.3f)
    fun shouldWrapAiLabelWithoutClippingAtCompactLargeFont() {
        controller.selectCategory(EditorGroup.AI)
        controller.setDrawerExpanded(true)
        layoutAt(640f, 320f)

        val label = "正在分析人像发丝（MODNet 高精度）…"
        bar.show(label, initialProgress = 35)
        relayoutDrawer()
        ShadowLooper.idleMainLooper()

        assertEquals(View.VISIBLE, binding.aiInferenceBar.visibility)
        assertEquals(label, binding.aiInferenceLabel.text.toString())
        assertDrawerTextViewsAllowWrap(binding.bottomPanel)
        assertNoUnexpectedTextClipping(binding.bottomPanel)
        assertTextViewNotTruncated(binding.aiInferenceLabel)
        assertTrue(binding.drawerHeader.bottom <= binding.drawerScroll.top + 1)
        assertTrue(binding.drawerScroll.height > 0)
        assertTrue(binding.aiInferenceLabel.height > 0)
    }

    @Test
    fun shouldSupportAiRailIndicatorInDegradedAndSingleWindowModes() {
        layoutAt(600f, 300f)
        assertEquals(EditorLayoutMode.DEGRADED, checkNotNull(controller.currentLayout).mode)
        val degradedRun = bar.show("MODNet", initialProgress = 30)
        relayoutDrawer()

        assertEquals(View.GONE, binding.aiInferenceBar.visibility)
        assertEquals(View.VISIBLE, binding.railAiProgress.visibility)
        binding.railAi.performClick()
        relayoutDrawer()
        assertTrue(controller.isDrawerExpanded)
        assertEquals(View.VISIBLE, binding.bottomPanel.visibility)
        assertEquals(View.VISIBLE, binding.aiInferenceBar.visibility)
        assertEquals(30, binding.aiInferenceProgress.progress)
        assertEquals(View.VISIBLE, binding.railAiProgress.visibility)

        bar.dismiss(degradedRun)
        controller.setDrawerExpanded(false)
        layoutAt(500f, 260f)
        assertEquals(EditorLayoutMode.SINGLE_WINDOW, checkNotNull(controller.currentLayout).mode)
        assertTrue(checkNotNull(controller.currentLayout).canvasVisible)

        val singleRun = bar.show("MODNet", initialProgress = 40)
        relayoutDrawer()
        assertEquals(View.VISIBLE, binding.canvasContainer.visibility)
        assertEquals(View.GONE, binding.bottomPanel.visibility)
        assertEquals(View.VISIBLE, binding.categoryRail.visibility)
        assertEquals(View.GONE, binding.aiInferenceBar.visibility)
        assertEquals(View.VISIBLE, binding.railAiProgress.visibility)
        assertEquals(40, binding.railAiProgress.progress)
        assertFalse(
            checkNotNull(controller.currentLayout).canvasVisible &&
                checkNotNull(controller.currentLayout).drawerVisible
        )

        binding.railAi.performClick()
        relayoutDrawer()
        val drawerLayout = checkNotNull(controller.currentLayout)
        assertTrue(controller.isDrawerExpanded)
        assertTrue(drawerLayout.mode == EditorLayoutMode.SINGLE_WINDOW)
        assertTrue(drawerLayout.drawerVisible)
        assertFalse(drawerLayout.canvasVisible)
        assertEquals(View.GONE, binding.categoryRail.visibility)
        assertEquals(View.VISIBLE, binding.bottomPanel.visibility)
        assertEquals(View.VISIBLE, binding.aiInferenceBar.visibility)
        assertEquals(40, binding.aiInferenceProgress.progress)

        bar.fail(singleRun, "RAW 降噪未完成，已保留原图")
        relayoutDrawer()
        assertEquals(View.VISIBLE, binding.aiInferenceBar.visibility)
        assertEquals("RAW 降噪未完成，已保留原图", binding.aiInferenceLabel.text.toString())
        assertEquals(View.GONE, binding.aiInferenceProgress.visibility)
        assertEquals(0, binding.aiInferenceProgress.progress)

        binding.btnDrawerClose.performClick()
        relayoutDrawer()
        assertFalse(controller.isDrawerExpanded)
        assertEquals(View.VISIBLE, binding.canvasContainer.visibility)
        assertEquals(View.GONE, binding.bottomPanel.visibility)
        assertEquals(View.VISIBLE, binding.categoryRail.visibility)
        assertEquals(View.GONE, binding.aiInferenceBar.visibility)
        assertEquals(View.VISIBLE, binding.railAiFailure.visibility)
        assertEquals(View.GONE, binding.railAiProgress.visibility)

        binding.aiInferenceCancel.performClick()
        relayoutDrawer()
        assertEquals(View.GONE, binding.railAiFailure.visibility)
        assertEquals(View.GONE, binding.railAiProgress.visibility)
    }

    @Test
    fun shouldIsolateRunsWhenCancelThenNewRunStartsImmediately() {
        openAiDrawer()
        val runA = bar.show("run A", initialProgress = 10)
        relayoutDrawer()
        binding.aiInferenceCancel.performClick()
        assertEquals(1, cancelCount)
        assertEquals(View.GONE, binding.aiInferenceBar.visibility)

        val runB = bar.show("run B", initialProgress = 20)
        relayoutDrawer()
        bar.updateProgress(runA, 90)
        bar.updateLabel(runA, "stale A label")
        bar.fail(runA, "stale A failure")
        bar.fail("stale blend OOM")
        bar.dismiss(runA)
        relayoutDrawer()

        assertEquals(1, cancelCount)
        assertTrue(bar.isVisible)
        assertTrue(bar.isRunning)
        assertFalse(bar.isFailed)
        assertEquals(runB, bar.activeRunId)
        assertEquals("run B", binding.aiInferenceLabel.text.toString())
        assertEquals(20, bar.progress)
        assertEquals(20, binding.aiInferenceProgress.progress)
        assertEquals(20, binding.railAiProgress.progress)
        assertEquals(View.VISIBLE, binding.aiInferenceBar.visibility)
        assertEquals(View.VISIBLE, binding.railAiProgress.visibility)
        assertEquals(View.GONE, binding.railAiFailure.visibility)

        bar.dismiss(runB)
        relayoutDrawer()
        assertFalse(bar.isVisible)
        assertEquals(View.GONE, binding.aiInferenceBar.visibility)
        assertEquals(View.GONE, binding.railAiProgress.visibility)

        bar.fail(runA, "late A failure after B completed")
        assertFalse(bar.isVisible)
        assertEquals(View.GONE, binding.aiInferenceBar.visibility)
        assertEquals(View.GONE, binding.railAiFailure.visibility)
    }

    @Test
    fun shouldShowFreshFailureAfterCancelWithoutNewShowAndIgnoreCancelledRunLateCallbacks() {
        openAiDrawer()
        val cancelledRun = bar.show("run A", initialProgress = 30)
        relayoutDrawer()
        binding.aiInferenceCancel.performClick()
        relayoutDrawer()
        assertFalse(bar.isVisible)
        assertEquals(1, cancelCount)

        bar.fail("源尺寸未就绪")
        relayoutDrawer()

        assertTrue(bar.isVisible)
        assertTrue(bar.isFailed)
        assertEquals("源尺寸未就绪", binding.aiInferenceLabel.text.toString())
        assertEquals(0, bar.progress)
        assertEquals(0, binding.aiInferenceProgress.progress)
        assertEquals(View.GONE, binding.aiInferenceProgress.visibility)
        assertEquals(View.VISIBLE, binding.aiInferenceBar.visibility)
        assertEquals(View.VISIBLE, binding.railAiFailure.visibility)
        assertEquals(View.GONE, binding.railAiProgress.visibility)
        assertEquals(1, cancelCount)

        bar.fail(cancelledRun, "late failure from cancelled run")
        bar.dismiss(cancelledRun)
        bar.updateProgress(cancelledRun, 80)
        relayoutDrawer()

        assertTrue(bar.isVisible)
        assertTrue(bar.isFailed)
        assertEquals("源尺寸未就绪", binding.aiInferenceLabel.text.toString())
        assertEquals(View.VISIBLE, binding.aiInferenceBar.visibility)
        assertEquals(View.VISIBLE, binding.railAiFailure.visibility)

        binding.aiInferenceCancel.performClick()
        relayoutDrawer()
        assertFalse(bar.isVisible)
        assertEquals(View.GONE, binding.aiInferenceBar.visibility)
        assertEquals(View.GONE, binding.railAiFailure.visibility)
        assertEquals(1, cancelCount)
    }

    private fun openAiDrawer() {
        controller.selectCategory(EditorGroup.AI)
        controller.setDrawerExpanded(true)
        relayoutDrawer()
    }

    private fun layoutAt(windowWidthDp: Float, windowHeightDp: Float) {
        controller.updateWindowMetrics(windowWidthDp, windowHeightDp)
        ShadowLooper.idleMainLooper()
        relayoutDrawer()
        ShadowLooper.idleMainLooper()
    }

    private fun relayoutDrawer() {
        val layout = controller.currentLayout ?: return
        val widthDp = layout.drawerWidth
        val heightDp = layout.drawerRect.height
        if (widthDp <= 0f || heightDp <= 0f) return
        val widthPx = Math.round(widthDp * density)
        val heightPx = Math.round(heightDp * density)
        binding.bottomPanel.measure(
            MeasureSpec.makeMeasureSpec(widthPx, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(heightPx, MeasureSpec.EXACTLY)
        )
        binding.bottomPanel.layout(0, 0, widthPx, heightPx)
    }

    private class FakeWorkspaceHost : EditorWorkspaceHost {
        override fun applyWorkspaceLayout(layout: EditorWorkspaceLayout) = Unit

        override fun onCategorySelected(group: EditorGroup, tool: EditorTool) = Unit

        override fun onToolSelected(tool: EditorTool) = Unit

        override fun onDrawerExpandedChanged(expanded: Boolean) = Unit

        override fun onUndoRequested() = Unit

        override fun onRedoRequested() = Unit

        override fun onCompareChanged(comparing: Boolean) = Unit

        override fun onBaseLookSelected(baseLook: BaseLook) = Unit

        override fun onSaveAndFinishRequested() = Unit

        override fun onExportRequested() = Unit

        override fun launchModelImport(importer: (InputStream) -> Unit) = Unit
    }
}
