package cn.devcxl.photosync.editor.ui.workspace

import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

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
    if (allowEllipsis) return
    for (line in 0 until layout.lineCount) {
        assertEquals(
            "${textView.id} '$text' must not ellipsize line $line",
            0,
            layout.getEllipsisCount(line)
        )
    }
    val lastLine = layout.lineCount - 1
    assertTrue(
        "${textView.id} '$text' was hard-truncated: line ends at " +
            "${layout.getLineEnd(lastLine)} of ${text.length}",
        layout.getLineEnd(lastLine) >= text.length
    )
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
