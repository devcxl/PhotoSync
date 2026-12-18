package cn.devcxl.photosync.editor.ui.widgets

import kotlin.math.max
import kotlin.math.roundToInt

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup

import cn.devcxl.photosync.editor.R

/**
 * Lightweight wrapping chip/grid container tailored for narrow landscape editor drawers.
 *
 * When [columnCount] is `0`, children flow left-to-right at their intrinsic width and wrap to a
 * new row whenever they would overflow the available width. When [columnCount] is greater than `0`,
 * children are placed into equal-width columns (e.g., 2-column preset cards or a 4x2 HSL swatch
 * grid) so every option remains visible without horizontal scrolling inside a vertical sidebar.
 */
class SidebarFlowLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : ViewGroup(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density

    /** Number of equal-width columns, or `0` for natural-width wrapping flow. */
    var columnCount: Int = 0
        set(value) {
            val clamped = value.coerceAtLeast(0)
            if (field != clamped) {
                field = clamped
                requestLayout()
            }
        }

    /** Horizontal gap between sibling items in pixels. */
    var horizontalSpacingPx: Int = (DEFAULT_SPACING_DP * density).roundToInt()
        set(value) {
            val clamped = value.coerceAtLeast(0)
            if (field != clamped) {
                field = clamped
                requestLayout()
            }
        }

    /** Vertical gap between rows in pixels. */
    var verticalSpacingPx: Int = (DEFAULT_SPACING_DP * density).roundToInt()
        set(value) {
            val clamped = value.coerceAtLeast(0)
            if (field != clamped) {
                field = clamped
                requestLayout()
            }
        }

    init {
        if (attrs != null) {
            val typed = context.obtainStyledAttributes(attrs, R.styleable.SidebarFlowLayout)
            try {
                columnCount = typed.getInt(R.styleable.SidebarFlowLayout_flowColumnCount, 0)
                horizontalSpacingPx = typed.getDimensionPixelSize(
                    R.styleable.SidebarFlowLayout_flowHorizontalSpacing,
                    horizontalSpacingPx
                )
                verticalSpacingPx = typed.getDimensionPixelSize(
                    R.styleable.SidebarFlowLayout_flowVerticalSpacing,
                    verticalSpacingPx
                )
            } finally {
                typed.recycle()
            }
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val specWidth = MeasureSpec.getSize(widthMeasureSpec)
        val availableWidth = if (widthMode == MeasureSpec.UNSPECIFIED) {
            Int.MAX_VALUE
        } else {
            (specWidth - paddingLeft - paddingRight).coerceAtLeast(0)
        }

        if (columnCount > 0 && availableWidth != Int.MAX_VALUE) {
            measureGrid(widthMeasureSpec, heightMeasureSpec, availableWidth)
        } else {
            measureFlow(widthMeasureSpec, heightMeasureSpec, availableWidth)
        }
    }

    private fun measureGrid(widthMeasureSpec: Int, heightMeasureSpec: Int, availableWidth: Int) {
        val cols = columnCount
        val cellWidth = ((availableWidth - horizontalSpacingPx * (cols - 1)) / cols).coerceAtLeast(0)
        val childWidthSpec = MeasureSpec.makeMeasureSpec(cellWidth, MeasureSpec.EXACTLY)
        val childHeightSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)

        var totalHeight = paddingTop + paddingBottom
        var rowHeight = 0
        var col = 0
        var visibleCount = 0

        for (index in 0 until childCount) {
            val child = getChildAt(index)
            if (child.visibility == View.GONE) continue
            child.measure(childWidthSpec, childHeightSpec)
            rowHeight = max(rowHeight, child.measuredHeight)
            col++
            visibleCount++
            if (col == cols) {
                totalHeight += rowHeight
                if (visibleCount > cols) totalHeight += verticalSpacingPx
                rowHeight = 0
                col = 0
            }
        }
        if (col > 0) {
            totalHeight += rowHeight
            if (visibleCount > col) totalHeight += verticalSpacingPx
        }
        val measuredW = resolveSize(availableWidth + paddingLeft + paddingRight, widthMeasureSpec)
        val measuredH = resolveSize(totalHeight, heightMeasureSpec)
        setMeasuredDimension(measuredW, measuredH)
    }

    private fun measureFlow(widthMeasureSpec: Int, heightMeasureSpec: Int, availableWidth: Int) {
        var lineWidth = 0
        var lineHeight = 0
        var maxLineWidth = 0
        var totalHeight = paddingTop + paddingBottom
        var rowCount = 0

        for (index in 0 until childCount) {
            val child = getChildAt(index)
            if (child.visibility == View.GONE) continue
            val lp = child.layoutParams
            val childWidthSpec = when {
                lp != null && lp.width >= 0 -> MeasureSpec.makeMeasureSpec(
                    lp.width.coerceAtMost(availableWidth),
                    MeasureSpec.EXACTLY
                )
                availableWidth == Int.MAX_VALUE -> MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                else -> MeasureSpec.makeMeasureSpec(availableWidth, MeasureSpec.AT_MOST)
            }
            val childHeightSpec = if (lp != null && lp.height >= 0) {
                MeasureSpec.makeMeasureSpec(lp.height, MeasureSpec.EXACTLY)
            } else {
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            }
            child.measure(childWidthSpec, childHeightSpec)
            val cw = child.measuredWidth
            val ch = child.measuredHeight

            if (lineWidth > 0 && lineWidth + horizontalSpacingPx + cw > availableWidth) {
                maxLineWidth = max(maxLineWidth, lineWidth)
                totalHeight += lineHeight
                if (rowCount > 0) totalHeight += verticalSpacingPx
                rowCount++
                lineWidth = cw
                lineHeight = ch
            } else {
                lineWidth = if (lineWidth == 0) cw else lineWidth + horizontalSpacingPx + cw
                lineHeight = max(lineHeight, ch)
            }
        }
        if (lineWidth > 0 || lineHeight > 0) {
            maxLineWidth = max(maxLineWidth, lineWidth)
            totalHeight += lineHeight
            if (rowCount > 0) totalHeight += verticalSpacingPx
        }

        val desiredW = maxLineWidth + paddingLeft + paddingRight
        setMeasuredDimension(
            resolveSize(desiredW, widthMeasureSpec),
            resolveSize(totalHeight, heightMeasureSpec)
        )
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val availableWidth = (right - left - paddingLeft - paddingRight).coerceAtLeast(0)
        if (columnCount > 0 && availableWidth > 0) {
            layoutGrid(availableWidth)
        } else {
            layoutFlow(availableWidth)
        }
    }

    private fun layoutGrid(availableWidth: Int) {
        val cols = columnCount
        val cellWidth = ((availableWidth - horizontalSpacingPx * (cols - 1)) / cols).coerceAtLeast(0)
        val visible = mutableListOf<View>()
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            if (child.visibility != View.GONE) visible += child
        }

        var y = paddingTop
        var rowStart = 0
        while (rowStart < visible.size) {
            val rowEnd = minOf(rowStart + cols, visible.size)
            var rowHeight = 0
            for (i in rowStart until rowEnd) {
                rowHeight = max(rowHeight, visible[i].measuredHeight)
            }
            for (i in rowStart until rowEnd) {
                val col = i - rowStart
                val x = paddingLeft + col * (cellWidth + horizontalSpacingPx)
                visible[i].layout(x, y, x + cellWidth, y + rowHeight)
            }
            y += rowHeight + verticalSpacingPx
            rowStart = rowEnd
        }
    }

    private fun layoutFlow(availableWidth: Int) {
        var x = paddingLeft
        var y = paddingTop
        var rowHeight = 0
        val maxRight = paddingLeft + availableWidth

        for (index in 0 until childCount) {
            val child = getChildAt(index)
            if (child.visibility == View.GONE) continue
            val cw = child.measuredWidth
            val ch = child.measuredHeight
            if (x > paddingLeft && x + cw > maxRight) {
                x = paddingLeft
                y += rowHeight + verticalSpacingPx
                rowHeight = 0
            }
            child.layout(x, y, x + cw, y + ch)
            x += cw + horizontalSpacingPx
            rowHeight = max(rowHeight, ch)
        }
    }

    private companion object {
        const val DEFAULT_SPACING_DP = 6.0f
    }
}
