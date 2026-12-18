package cn.devcxl.photosync.editor.ui.widgets

import android.view.View
import android.view.View.MeasureSpec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Unit tests for [SidebarFlowLayout] covering both natural-width wrapping flow mode and
 * equal-width multi-column grid mode inside a narrow landscape sidebar drawer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SidebarFlowLayoutTest {

    @Test
    fun shouldWrapChildrenToMultipleRows_whenFlowWidthIsExceeded() {
        val context = RuntimeEnvironment.getApplication()
        val flow = SidebarFlowLayout(context).apply {
            columnCount = 0
            horizontalSpacingPx = 10
            verticalSpacingPx = 8
        }
        val first = fixedChild(context, 90, 30)
        val second = fixedChild(context, 90, 30)
        val third = fixedChild(context, 90, 30)
        flow.addView(first)
        flow.addView(second)
        flow.addView(third)

        flow.measure(
            MeasureSpec.makeMeasureSpec(200, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        )
        flow.layout(0, 0, flow.measuredWidth, flow.measuredHeight)

        assertEquals(0, first.left)
        assertEquals(0, first.top)
        assertEquals(100, second.left)
        assertEquals(0, second.top)
        assertEquals(0, third.left)
        assertEquals(38, third.top)
        assertEquals(68, flow.measuredHeight)
    }

    @Test
    fun shouldPlaceChildrenIntoEqualWidthColumns_whenColumnCountIsSet() {
        val context = RuntimeEnvironment.getApplication()
        val grid = SidebarFlowLayout(context).apply {
            columnCount = 4
            horizontalSpacingPx = 4
            verticalSpacingPx = 6
        }
        val children = (0 until 8).map {
            fixedChild(context, 30, 28).also { grid.addView(it) }
        }

        // Available width 212px with 3 gaps of 4px => 200 / 4 = 50px per cell.
        grid.measure(
            MeasureSpec.makeMeasureSpec(212, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        )
        grid.layout(0, 0, grid.measuredWidth, grid.measuredHeight)

        assertEquals(50, children[0].width)
        assertEquals(50, children[3].width)
        assertEquals(0, children[0].top)
        assertEquals(0, children[3].top)
        assertEquals(34, children[4].top)
        assertEquals(0, children[4].left)
        assertEquals(162, children[7].left)
        assertTrue(children[7].right <= 212)
        assertEquals(62, grid.measuredHeight)
    }

    private fun fixedChild(context: android.content.Context, width: Int, height: Int): View =
        View(context).apply {
            minimumWidth = width
            minimumHeight = height
            layoutParams = android.view.ViewGroup.LayoutParams(width, height)
        }
}
