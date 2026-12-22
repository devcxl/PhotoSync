package cn.devcxl.photosync.editor.ui.panels

import android.content.Context
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.TextView

import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding

/**
 * The tier-2b row of crop aspect-ratio lock chips (`自由 / 原比例 / 1:1 / 4:3 / 16:9`).
 *
 * Owns only the chip views and their highlight state; the crop rectangle itself is written by
 * [EditorPanelController] so all undo work keeps flowing through one place.
 */
internal class CropAspectChipRow(
    private val context: Context,
    private val binding: ActivityEditorBinding,
    private val onPresetSelected: (CropAspectPreset, View) -> Unit
) {

    private val density = context.resources.displayMetrics.density
    private val chipViews = mutableMapOf<String, TextView>()
    private var lastActiveKey: String? = null
    private var pendingActiveKey: String? = null

    /** True while the selected chip still waits for its layout pass before being scrolled. */
    internal val hasPendingSelectedScroll: Boolean
        get() = pendingActiveKey != null

    init {
        val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            applyPendingSelectedVisible(fromLayout = true)
        }
        binding.aspectChipScroll.addOnLayoutChangeListener(layoutListener)
        binding.aspectChipContainer.addOnLayoutChangeListener(layoutListener)
        binding.aspectChipContainer.removeAllViews()
        EditorReadoutFormatter.presets.forEach { preset ->
            val chip = PanelChipFactory.create(
                context = context,
                labelRes = preset.labelRes,
                heightPx = (CHIP_HEIGHT_DP * density).toInt(),
                textSizeSp = 11.0f,
                paddingPx = (CHIP_PADDING_DP * density).toInt()
            )
            chip.setOnClickListener { anchor -> onPresetSelected(preset, anchor) }
            chipViews[preset.key] = chip
            binding.aspectChipContainer.addView(chip)
        }
    }

    /** Shows or hides the whole chip row. */
    fun setVisible(visible: Boolean) {
        val wasVisible = binding.aspectChipScroll.visibility == View.VISIBLE
        binding.aspectChipScroll.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) {
            pendingActiveKey = null
        } else if (!wasVisible) {
            // Re-entering crop must re-scroll whichever aspect chip is currently active.
            lastActiveKey = null
        }
    }

    /** Highlights the chip matching the current lock. */
    fun refresh(lockedAspect: Float?, frameAspect: Float) {
        val activeKey = EditorReadoutFormatter.aspectKey(lockedAspect, frameAspect)
        chipViews.forEach { (key, view) ->
            PanelChipFactory.applySelection(context, view, key == activeKey)
        }
        if (activeKey != lastActiveKey && chipViews.containsKey(activeKey)) {
            lastActiveKey = activeKey
            pendingActiveKey = activeKey
            scheduleEnsureSelectedVisible()
        }
    }

    private fun scheduleEnsureSelectedVisible() {
        val key = pendingActiveKey ?: return
        applyPendingSelectedVisible(fromLayout = false)
        if (pendingActiveKey == key) {
            binding.aspectChipScroll.post {
                if (pendingActiveKey == key) applyPendingSelectedVisible(fromLayout = false)
            }
        }
    }

    private fun applyPendingSelectedVisible(fromLayout: Boolean) {
        val key = pendingActiveKey ?: return
        val chip = chipViews[key] ?: run {
            pendingActiveKey = null
            return
        }
        val scroll: HorizontalScrollView = binding.aspectChipScroll
        if (scroll.width <= 0 || scroll.height <= 0 || chip.width <= 0 || chip.height <= 0) return
        if (!fromLayout && (scroll.isLayoutRequested || chip.isLayoutRequested)) return
        val viewport = scroll.width - scroll.paddingLeft - scroll.paddingRight
        if (viewport <= 0 || chip.width <= 0) return
        val target = when {
            chip.left < scroll.scrollX -> chip.left
            chip.right > scroll.scrollX + viewport -> chip.right - viewport
            else -> scroll.scrollX
        }
        pendingActiveKey = null
        if (target != scroll.scrollX) scroll.scrollTo(target.coerceAtLeast(0), 0)
    }

    private companion object {
        private const val CHIP_HEIGHT_DP = 26.0f
        private const val CHIP_PADDING_DP = 13.0f
    }
}
