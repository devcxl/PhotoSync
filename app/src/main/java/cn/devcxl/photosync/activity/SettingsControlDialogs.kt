package cn.devcxl.photosync.activity

import kotlin.math.roundToInt

import android.app.Activity
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat

import cn.devcxl.photosync.R

/** Darkroom-styled pickers used by the unified settings page for enums and bounded integers. */
internal object SettingsControlDialogs {

    /** Shows a single-choice list; the dialog closes before [onSelect] writes the new value. */
    fun showChoice(
        activity: Activity,
        titleRes: Int,
        labels: List<CharSequence>,
        selectedIndex: Int,
        onSelect: (Int) -> Unit
    ) {
        AlertDialog.Builder(activity)
            .setTitle(titleRes)
            .setSingleChoiceItems(labels.toTypedArray(), selectedIndex) { dialog, which ->
                dialog.dismiss()
                onSelect(which)
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    /** Shows a slider over [range] in [step] increments, labelling the live value via [formatter]. */
    fun showRange(
        activity: Activity,
        titleRes: Int,
        range: IntRange,
        current: Int,
        step: Int = 1,
        formatter: (Int) -> CharSequence,
        onValue: (Int) -> Unit
    ) {
        require(step > 0) { "Slider step must be positive" }
        val density = activity.resources.displayMetrics.density
        val horizontalPadding = (24 * density).roundToInt()
        val topPadding = (8 * density).roundToInt()
        var selected = snapToStep(current, range, step)
        val valueText = TextView(activity).apply {
            text = formatter(selected)
            textSize = 18f
            setTextColor(ContextCompat.getColor(activity, R.color.darkroom_text_primary))
        }
        val seekBar = SeekBar(activity).apply {
            max = stepsIn(range, step)
            progress = stepsFrom(range, selected, step)
        }
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                selected = valueAtStep(progress, range, step)
                valueText.text = formatter(selected)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit

            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(horizontalPadding, topPadding, horizontalPadding, 0)
            addView(valueText)
            addView(seekBar)
        }
        AlertDialog.Builder(activity)
            .setTitle(titleRes)
            .setView(container)
            .setPositiveButton(R.string.settings_dialog_confirm) { _, _ -> onValue(selected) }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    /** Number of selectable steps of [range], e.g. `0..100` by `5` is 20. */
    private fun stepsIn(range: IntRange, step: Int): Int =
        ((range.last - range.first) / step).coerceAtLeast(0)

    /** Step index of [value], clamped into [range] first. */
    private fun stepsFrom(range: IntRange, value: Int, step: Int): Int =
        ((value.coerceIn(range.first, range.last) - range.first) / step)
            .coerceIn(0, stepsIn(range, step))

    /** Selectable value of step index [progress], anchored at [range]'s first value. */
    private fun valueAtStep(progress: Int, range: IntRange, step: Int): Int =
        range.first + progress.coerceIn(0, stepsIn(range, step)) * step

    /** Snaps [value] down to the nearest selectable value of [range] and [step]. */
    private fun snapToStep(value: Int, range: IntRange, step: Int): Int =
        valueAtStep(stepsFrom(range, value, step), range, step)
}
