package cn.devcxl.photosync.editor.ui.panels

import android.content.Context
import android.graphics.Typeface
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat

import cn.devcxl.photosync.editor.R

/**
 * Builds the rounded darkroom chips shared by the tier-2 sub-tool grid, aspect-ratio grid,
 * liquify mode toggles and inline panel option grids so every chip keeps consistent typography,
 * padding, corners and selected/unselected treatment.
 */
internal object PanelChipFactory {

    /** Creates an unselected chip labelled with [labelRes]. */
    fun create(
        context: Context,
        labelRes: Int,
        heightPx: Int,
        textSizeSp: Float,
        paddingPx: Int
    ): TextView = createWithText(
        context = context,
        label = context.getString(labelRes),
        heightPx = heightPx,
        textSizeSp = textSizeSp,
        paddingPx = paddingPx
    )

    /** Creates an unselected chip labelled with a dynamic [label], such as an imported LUT name. */
    fun createWithText(
        context: Context,
        label: CharSequence,
        heightPx: Int,
        textSizeSp: Float,
        paddingPx: Int
    ): TextView {
        val chip = TextView(context).apply {
            text = label
            textSize = textSizeSp
            gravity = Gravity.CENTER
            val padV = (4.0f * context.resources.displayMetrics.density).toInt()
            setPadding(paddingPx, padV, paddingPx, padV)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = paddingPx / 3 }
            minimumHeight = heightPx
            setTextColor(ContextCompat.getColor(context, R.color.editor_text_primary))
            isClickable = true
            isFocusable = true
        }
        applySelection(context, chip, selected = false)
        return chip
    }

    /** Repaints [view] as selected (rounded accent pill) or unselected (rounded darkroom chip). */
    fun applySelection(context: Context, view: TextView, selected: Boolean) {
        view.isSelected = selected
        view.setBackgroundResource(
            if (selected) R.drawable.bg_editor_chip_selected else R.drawable.bg_editor_chip_idle
        )
        view.setTextColor(
            ContextCompat.getColor(
                context,
                if (selected) R.color.editor_text_primary else R.color.editor_text_secondary
            )
        )
        view.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
    }
}
