package cn.devcxl.photosync.editor.ui.workspace

import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.robolectric.shadows.ShadowLooper

import cn.devcxl.photosync.editor.R

/**
 * Shared assertions for the acceptance matrix.
 *
 * Only the top bar status slot is allowed to intentionally ellipsize to one line. Any other visible
 * text in the editor must fit or wrap; it may not be hard-truncated by an ellipsis or a max-line
 * cap. Robolectric's legacy font metrics do not model real glyph widths, so the structural check
 * below additionally rejects forced single-line/ellipsis attributes in the drawer.
 */
internal fun assertNoUnexpectedTextClipping(
    root: View,
    allowedEllipsisIds: Set<Int> = setOf(R.id.editorStatusSlotText)
) {
    val textViews = mutableListOf<TextView>()
    collectVisibleTextViews(root, textViews)
    textViews.forEach { textView ->
        assertTextViewNotTruncated(textView, allowEllipsis = textView.id in allowedEllipsisIds)
    }
}

internal fun assertTextViewNotTruncated(textView: TextView, allowEllipsis: Boolean = false) {
    val text = textView.text?.toString().orEmpty()
    if (text.isEmpty()) return
    val layout = textView.layout
    assertNotNull("${textView.id} must be laid out before checking '$text'", layout)
    layout!!
    assertTrue("${textView.id} must have at least one line", layout.lineCount > 0)
    val lastLine = layout.lineCount - 1
    if (!allowEllipsis) {
        for (line in 0 until layout.lineCount) {
            assertEquals(
                "${textView.id} '$text' must not ellipsize line $line",
                0,
                layout.getEllipsisCount(line)
            )
        }
        assertTrue(
            "${textView.id} '$text' was hard-truncated: line ends at " +
                "${layout.getLineEnd(lastLine)} of ${text.length}",
            layout.getLineEnd(lastLine) >= text.length
        )
    }
    val availableHeight = textView.height - textView.paddingTop - textView.paddingBottom
    val lastLineBottom = layout.getLineBottom(lastLine)
    assertTrue(
        "${textView.id} '$text' vertically clipped: layout height ${layout.height} " +
            "(last line bottom $lastLineBottom) exceeds available height $availableHeight " +
            "(view ${textView.width}x${textView.height}, padding " +
            "${textView.paddingTop}/${textView.paddingBottom})",
        layout.height <= availableHeight + 1 && lastLineBottom <= availableHeight + 1
    )
}

/**
 * Verifies a horizontally scrollable chip row has exactly one selected chip, the selected chip is
 * visible with a positive size and lies inside the current viewport, and both ends of the row can
 * be scrolled into view.
 */
internal fun assertChipRowSelectedAndReachable(
    scroll: HorizontalScrollView,
    container: LinearLayout
) {
    val viewport = scroll.width - scroll.paddingLeft - scroll.paddingRight
    assertTrue("${scroll.id} viewport must be positive", viewport > 0)
    assertTrue("${container.id} must expose chips", container.childCount > 0)
    val chips = (0 until container.childCount)
        .map { container.getChildAt(it) }
        .filterIsInstance<TextView>()
    val selectedChips = chips.filter { it.isSelected }
    assertEquals(
        "${container.id} must have exactly one selected chip: " +
            selectedChips.map { it.text.toString() },
        1,
        selectedChips.size
    )
    val selected = selectedChips.single()
    assertTrue(
        "selected chip '${selected.text}' must be effectively visible",
        isEffectivelyVisibleFromRoot(selected)
    )
    assertTrue(
        "selected chip '${selected.text}' must have a positive size",
        selected.width > 0 && selected.height > 0
    )
    assertTrue(
        "selected chip '${selected.text}' left ${selected.left} < scrollX ${scroll.scrollX}",
        selected.left >= scroll.scrollX
    )
    assertTrue(
        "selected chip '${selected.text}' right ${selected.right} > " +
            "scrollX+viewport ${scroll.scrollX + viewport}",
        selected.right <= scroll.scrollX + viewport + 1
    )
    scroll.scrollTo(0, 0)
    ShadowLooper.idleMainLooper()
    assertEquals(0, scroll.scrollX)
    val first = container.getChildAt(0)
    assertTrue("first chip must stay inside the start viewport", first.left >= 0)
    if (container.width > viewport) {
        scroll.scrollTo(container.width, 0)
        ShadowLooper.idleMainLooper()
        val lastChip = container.getChildAt(container.childCount - 1)
        assertTrue(
            "last chip ${lastChip.id} must be reachable at the end of the horizontal row",
            lastChip.right <= scroll.scrollX + viewport + 1
        )
    }
    scroll.scrollTo(0, 0)
    ShadowLooper.idleMainLooper()
}

/**
 * Drawer text (excluding single-line [EditText] inputs) must wrap and grow instead of declaring a
 * one-line ellipsis or max-line cap.
 */
internal fun assertDrawerTextViewsAllowWrap(root: View) {
    val offenders = mutableListOf<String>()
    walkAll(root) { view ->
        if (view is TextView && view !is EditText) {
            if (view.ellipsize != null) {
                offenders += "${view.id}:ellipsize=${view.ellipsize}"
            }
            val maxLines = view.maxLines
            if (maxLines != Int.MAX_VALUE && maxLines != -1) {
                offenders += "${view.id}:maxLines=$maxLines"
            }
        }
    }
    assertTrue(
        "Drawer TextViews must allow wrapping without forced ellipsis/maxLines: $offenders",
        offenders.isEmpty()
    )
}

private fun collectVisibleTextViews(view: View, result: MutableList<TextView>) {
    if (!isEffectivelyVisibleFromRoot(view)) return
    if (view is TextView) result += view
    if (view is ViewGroup) {
        for (index in 0 until view.childCount) {
            collectVisibleTextViews(view.getChildAt(index), result)
        }
    }
}

private fun walkAll(view: View, action: (View) -> Unit) {
    action(view)
    if (view is ViewGroup) {
        for (index in 0 until view.childCount) {
            walkAll(view.getChildAt(index), action)
        }
    }
}

private fun isEffectivelyVisibleFromRoot(view: View): Boolean {
    var current: View? = view
    while (current != null) {
        if (current.visibility != View.VISIBLE) return false
        val parent = current.parent
        current = parent as? View
    }
    return true
}
