package cn.devcxl.photosync.editor.ui.workspace

import android.view.View.MeasureSpec
import android.widget.LinearLayout
import android.widget.TextView

import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

import cn.devcxl.photosync.editor.ui.panels.PanelChipFactory

/**
 * Self-tests for the acceptance helpers: the guard must fail on missing/off-screen selected chips
 * and on vertically clipped text so the matrix can never silently pass those cases.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi")
class EditorAcceptanceAssertionSelfTest {

    @Test
    fun shouldMaintainIsSelectedWhenApplyingChipSelection() {
        val context = RuntimeEnvironment.getApplication()
        val chip = PanelChipFactory.createWithText(
            context = context,
            label = "Presets",
            heightPx = 30,
            textSizeSp = 12f,
            paddingPx = 13
        )
        assertFalse(chip.isSelected)

        PanelChipFactory.applySelection(context, chip, selected = true)
        assertTrue(chip.isSelected)

        PanelChipFactory.applySelection(context, chip, selected = false)
        assertFalse(chip.isSelected)
    }

    @Test
    fun shouldDetectVerticalTextClippingWhenTextViewIsTooShort() {
        val context = RuntimeEnvironment.getApplication()
        val probe = TextView(context).apply {
            text = "Presets"
            textSize = 12f
        }
        probe.measure(
            MeasureSpec.makeMeasureSpec(200, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        )
        probe.layout(0, 0, probe.measuredWidth, probe.measuredHeight)
        assertTextViewNotTruncated(probe)
        val layoutHeight = checkNotNull(probe.layout).height
        assertTrue(layoutHeight > 4)

        val tooShort = (layoutHeight - 2).coerceAtLeast(1)
        probe.measure(
            MeasureSpec.makeMeasureSpec(200, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(tooShort, MeasureSpec.EXACTLY)
        )
        probe.layout(0, 0, 200, tooShort)
        val error = assertThrows(AssertionError::class.java) {
            assertTextViewNotTruncated(probe)
        }
        assertTrue(
            "failure must explain vertical clipping: ${error.message}",
            error.message.orEmpty().contains("vertically clipped")
        )
    }

    @Test
    fun shouldRequireExactlyOneSelectedChipInsideViewport() {
        val context = RuntimeEnvironment.getApplication()
        val wrapper = android.widget.FrameLayout(context)
        val container = cn.devcxl.photosync.editor.ui.widgets.SidebarFlowLayout(context)
        val first = chip(context, "Presets", width = 44)
        val second = chip(context, "Selected", width = 44)
        container.addView(first)
        container.addView(second)
        wrapper.addView(container)
        wrapper.measure(
            MeasureSpec.makeMeasureSpec(100, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(100, MeasureSpec.AT_MOST)
        )
        wrapper.layout(0, 0, 100, wrapper.measuredHeight)

        first.isSelected = true
        assertChipRowSelectedAndReachable(wrapper, container)

        first.isSelected = false
        assertThrows(AssertionError::class.java) {
            assertChipRowSelectedAndReachable(wrapper, container)
        }

        first.isSelected = true
        second.isSelected = true
        assertThrows(AssertionError::class.java) {
            assertChipRowSelectedAndReachable(wrapper, container)
        }

        first.isSelected = false
        second.isSelected = true
        assertChipRowSelectedAndReachable(wrapper, container)
    }

    private fun chip(context: android.content.Context, label: String, width: Int = 44): TextView =
        TextView(context).apply {
            text = label
            layoutParams = LinearLayout.LayoutParams(width, 32)
            isSelected = false
        }
}
