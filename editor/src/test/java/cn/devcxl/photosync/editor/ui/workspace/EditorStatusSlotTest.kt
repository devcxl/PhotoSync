package cn.devcxl.photosync.editor.ui.workspace

import java.io.InputStream

import android.os.SystemClock
import android.text.TextUtils
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.widget.TextView

import androidx.appcompat.view.ContextThemeWrapper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.domain.BaseLook
import cn.devcxl.photosync.editor.ui.gesture.EditorGroup
import cn.devcxl.photosync.editor.ui.gesture.EditorTool

/**
 * Seam under test: [EditorStatusSlot] driven through [EditorWorkspaceController] and the real
 * landscape layout with an injectable scheduler. Covers ticket 07 priorities (compare > feedback >
 * new-photo chip), hold/release compare, deferred feedback during compare, the fixed 2400ms
 * timeout with replacement/reset, chip reset behavior and removal of the floating canvas pills.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi")
class EditorStatusSlotTest {

    private lateinit var binding: ActivityEditorBinding
    private lateinit var host: RecordingHost
    private lateinit var scheduler: FakeScheduler
    private lateinit var statusSlot: EditorStatusSlot
    private lateinit var controller: EditorWorkspaceController

    @Before
    fun setUp() {
        val application = RuntimeEnvironment.getApplication()
        val context = ContextThemeWrapper(
            application,
            androidx.appcompat.R.style.Theme_AppCompat_NoActionBar
        )
        binding = ActivityEditorBinding.inflate(LayoutInflater.from(context))
        host = RecordingHost()
        scheduler = FakeScheduler()
        statusSlot = EditorStatusSlot(binding, scheduler)
        controller = EditorWorkspaceController(binding, host, statusSlot = statusSlot)
    }

    @Test
    fun shouldKeepStatusSlotFlexibleSingleLineNonFocusableAndInsideTopBar() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)

        assertNotNull(binding.editorStatusSlot)
        assertNotNull(binding.editorStatusSlotText)
        assertEquals(binding.editorTopBar, binding.editorStatusSlot.parent)
        val params = binding.editorStatusSlot.layoutParams as android.widget.LinearLayout.LayoutParams
        assertEquals(0, params.width)
        assertEquals(1f, params.weight, TOLERANCE)

        val text = binding.editorStatusSlotText
        assertEquals(TextUtils.TruncateAt.END, text.ellipsize)
        assertEquals(1, text.maxLines)
        assertFalse(binding.editorStatusSlot.isFocusable)
        assertFalse(binding.editorStatusSlot.isClickable)
        assertFalse(text.isFocusable)
        assertFalse(text.isFocusableInTouchMode)
        assertFalse(text.isClickable)
        assertEquals(View.GONE, text.visibility)
        assertEquals(EditorStatusSlotContent.NONE, statusSlot.content)
        assertNull(statusSlot.displayedText)

        // Canvas starts below the 44dp top bar, so the slot can never overlap or intercept it.
        controller.updateWindowMetrics(800f, 360f)
        val layout = checkNotNull(controller.currentLayout)
        assertEquals(44f, layout.topBarRect.height, TOLERANCE)
        assertTrue(layout.canvasRect.y >= layout.topBarRect.bottom)
    }

    @Test
    fun shouldShowCompareTextWhilePressedAndHideItOnRelease() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)
        val compareText = binding.root.context.getString(R.string.editor_comparing_original)

        dispatchCompareTouch(MotionEvent.ACTION_DOWN)
        assertTrue(statusSlot.isComparing)
        assertEquals(EditorStatusSlotContent.COMPARE, statusSlot.content)
        assertEquals(compareText, statusSlot.displayedText.toString())
        assertEquals(View.VISIBLE, binding.editorStatusSlotText.visibility)
        assertEquals(listOf(true), host.compareEvents)

        dispatchCompareTouch(MotionEvent.ACTION_UP)
        assertFalse(statusSlot.isComparing)
        assertEquals(EditorStatusSlotContent.NONE, statusSlot.content)
        assertEquals(View.GONE, binding.editorStatusSlotText.visibility)
        assertEquals(listOf(true, false), host.compareEvents)
    }

    @Test
    fun shouldShowCompareOverFeedbackAndChipThenRestoreThemAfterRelease() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)

        controller.recordSyncedPhoto()
        controller.recordSyncedPhoto()
        assertEquals(EditorStatusSlotContent.NEW_PHOTOS, statusSlot.content)
        assertEquals(
            binding.root.context.getString(R.string.editor_new_photos_pill, 2),
            statusSlot.displayedText.toString()
        )

        controller.showFeedback("Saved")
        assertEquals(EditorStatusSlotContent.FEEDBACK, statusSlot.content)
        assertEquals("Saved", statusSlot.displayedText.toString())

        controller.setComparing(true)
        assertEquals(EditorStatusSlotContent.COMPARE, statusSlot.content)
        assertEquals(
            binding.root.context.getString(R.string.editor_comparing_original),
            statusSlot.displayedText.toString()
        )

        controller.setComparing(false)
        assertEquals(EditorStatusSlotContent.FEEDBACK, statusSlot.content)
        assertEquals("Saved", statusSlot.displayedText.toString())

        scheduler.runActive()
        assertEquals(EditorStatusSlotContent.NEW_PHOTOS, statusSlot.content)
        assertEquals(
            binding.root.context.getString(R.string.editor_new_photos_pill, 2),
            statusSlot.displayedText.toString()
        )
    }

    @Test
    fun shouldDeferFeedbackProducedDuringCompareAndShowLatestWithFreshTimeout() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)

        controller.setComparing(true)
        controller.showFeedback("first")
        controller.showFeedback("second")

        assertEquals(EditorStatusSlotContent.COMPARE, statusSlot.content)
        assertEquals("second", statusSlot.pendingFeedbackText.toString())
        assertNull(statusSlot.feedbackText)
        assertTrue(scheduler.tasks.isEmpty())

        controller.setComparing(false)

        assertEquals(EditorStatusSlotContent.FEEDBACK, statusSlot.content)
        assertEquals("second", statusSlot.displayedText.toString())
        assertNull(statusSlot.pendingFeedbackText)
        assertEquals(1, scheduler.tasks.size)
        assertEquals(EditorStatusSlot.FEEDBACK_DURATION_MS, scheduler.tasks.single().delayMs)
        assertFalse(scheduler.tasks.single().cancelled)

        scheduler.runActive()
        assertEquals(EditorStatusSlotContent.NONE, statusSlot.content)
    }

    @Test
    fun shouldAutoDismissAfter2400msAndResetTimerWhenNewFeedbackOverridesPrevious() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)

        controller.showFeedback("first")
        assertEquals(EditorStatusSlotContent.FEEDBACK, statusSlot.content)
        assertEquals(1, scheduler.tasks.size)
        val first = scheduler.tasks.single()
        assertEquals(2400L, first.delayMs)
        assertEquals(2400L, EditorStatusSlot.FEEDBACK_DURATION_MS)

        controller.showFeedback("second")
        assertEquals("second", statusSlot.displayedText.toString())
        assertTrue(first.cancelled)
        assertEquals(2, scheduler.tasks.size)
        val second = scheduler.tasks.last()
        assertEquals(2400L, second.delayMs)
        assertFalse(second.cancelled)

        // The cancelled first timeout must not dismiss the replacement message.
        first.action()
        assertEquals(EditorStatusSlotContent.FEEDBACK, statusSlot.content)
        assertEquals("second", statusSlot.displayedText.toString())

        second.action()
        assertEquals(EditorStatusSlotContent.NONE, statusSlot.content)
        assertEquals(View.GONE, binding.editorStatusSlotText.visibility)
    }

    @Test
    fun shouldShowFeedbackOnlyInStatusSlotWithoutSystemToast() {
        ShadowToast.reset()
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)

        controller.showFeedback(R.string.editor_export_done)

        assertEquals(
            binding.root.context.getString(R.string.editor_export_done),
            statusSlot.displayedText.toString()
        )
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test
    fun shouldShowClickableNewPhotoChipAndResetToZeroOnTap() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)

        controller.recordSyncedPhoto()
        controller.recordSyncedPhoto()
        controller.recordSyncedPhoto()

        assertEquals(EditorStatusSlotContent.NEW_PHOTOS, statusSlot.content)
        assertEquals(3, statusSlot.syncedPhotoCount)
        assertEquals(
            binding.root.context.getString(R.string.editor_new_photos_pill, 3),
            statusSlot.displayedText.toString()
        )
        assertTrue(binding.editorStatusSlotText.isClickable)
        assertEquals(View.VISIBLE, binding.editorStatusSlotText.visibility)

        assertTrue(binding.editorStatusSlotText.performClick())

        assertEquals(0, statusSlot.syncedPhotoCount)
        assertEquals(EditorStatusSlotContent.NONE, statusSlot.content)
        assertEquals(View.GONE, binding.editorStatusSlotText.visibility)
        assertFalse(binding.editorStatusSlotText.isClickable)
    }

    @Test
    fun shouldKeepNewPhotoChipHiddenWhileFeedbackIsShown_andShowAfterDismiss() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)

        controller.recordSyncedPhoto()
        controller.showFeedback("message")
        assertEquals(EditorStatusSlotContent.FEEDBACK, statusSlot.content)
        assertFalse(binding.editorStatusSlotText.isClickable)

        scheduler.runActive()
        assertEquals(EditorStatusSlotContent.NEW_PHOTOS, statusSlot.content)
        assertEquals(
            binding.root.context.getString(R.string.editor_new_photos_pill, 1),
            statusSlot.displayedText.toString()
        )
        assertTrue(binding.editorStatusSlotText.isClickable)
    }

    @Test
    fun shouldRemoveFloatingCompareAndNewPhotoPillsFromCanvas() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)

        val canvasChildren = (0 until binding.canvasContainer.childCount)
            .map { binding.canvasContainer.getChildAt(it) }
        assertEquals(
            listOf(
                R.id.glSurfaceView,
                R.id.cropOverlayView,
                R.id.liquifyBrushOverlayView,
                R.id.bodyGuideOverlayView,
                R.id.inpaintBrushOverlayView
            ),
            canvasChildren.map { it.id }
        )
        assertTrue(
            "canvas must not carry floating text pills anymore",
            canvasChildren.none { it is TextView }
        )
    }

    @Test
    fun shouldUseFixedSharedFeedbackDurationConstant() {
        assertEquals(2400L, EditorStatusSlot.FEEDBACK_DURATION_MS)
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

        fun runActive() {
            val active = tasks.lastOrNull { !it.cancelled } ?: return
            active.action()
        }
    }

    private class RecordingHost : EditorWorkspaceHost {
        val compareEvents = mutableListOf<Boolean>()

        override fun applyWorkspaceLayout(layout: EditorWorkspaceLayout) = Unit

        override fun onCategorySelected(group: EditorGroup, tool: EditorTool) = Unit

        override fun onToolSelected(tool: EditorTool) = Unit

        override fun onDrawerExpandedChanged(expanded: Boolean) = Unit

        override fun onUndoRequested() = Unit

        override fun onRedoRequested() = Unit

        override fun onCompareChanged(comparing: Boolean) {
            compareEvents += comparing
        }

        override fun onBaseLookSelected(baseLook: BaseLook) = Unit

        override fun onSaveAndFinishRequested() = Unit

        override fun onExportRequested() = Unit

        override fun launchModelImport(importer: (InputStream) -> Unit) = Unit
    }

    private companion object {
        const val TOLERANCE = 0.001f
    }
}
