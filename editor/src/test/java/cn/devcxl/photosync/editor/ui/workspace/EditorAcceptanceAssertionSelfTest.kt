package cn.devcxl.photosync.editor.ui.workspace

import android.view.View.MeasureSpec
import android.widget.HorizontalScrollView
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
        val scroll = HorizontalScrollView(context)
        val container = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val first = chip(context, "Presets")
        val second = chip(context, "Selected")
        container.addView(first)
        container.addView(second)
        scroll.addView(container)
        scroll.measure(
            MeasureSpec.makeMeasureSpec(100, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(44, MeasureSpec.EXACTLY)
        )
        scroll.layout(0, 0, 100, 44)

        first.isSelected = true
        assertChipRowSelectedAndReachable(scroll, container)

        first.isSelected = false
        assertThrows(AssertionError::class.java) {
            assertChipRowSelectedAndReachable(scroll, container)
        }

        first.isSelected = true
        second.isSelected = true
        assertThrows(AssertionError::class.java) {
            assertChipRowSelectedAndReachable(scroll, container)
        }

        first.isSelected = false
        second.isSelected = true
        scroll.scrollTo(0, 0)
        assertThrows(AssertionError::class.java) {
            assertChipRowSelectedAndReachable(scroll, container)
        }
        scroll.scrollTo(100, 0)
        assertChipRowSelectedAndReachable(scroll, container)
    }

    private fun chip(context: android.content.Context, label: String): TextView =
        TextView(context).apply {
            text = label
            layoutParams = LinearLayout.LayoutParams(100, 44)
            isSelected = false
        }
}
