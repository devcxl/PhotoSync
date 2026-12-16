package cn.devcxl.photosync.editor.ui.workspace

import android.view.View

import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding

/**
 * Resolves the real, currently visible control that receives focus again after an approved modal
 * closes.
 *
 * Explicit trigger views are trusted only while they and every ancestor are visible and focusable.
 * When the calling control is hidden, missing or non-focusable (for example a canvas gesture or a
 * touch-only swatch), the anchor falls back to the current focus, the selected category rail item,
 * the drawer close control or a visible top-bar control instead of a stale hidden button.
 */
internal object EditorModalFocusAnchors {

    /** True when [view] is attached to a visible window and every ancestor is visible. */
    fun isEffectivelyVisible(view: View?): Boolean {
        val start = view ?: return false
        if (!start.isAttachedToWindow) return false
        var current = start
        while (true) {
            if (current.visibility != View.VISIBLE) return false
            val parent = current.parent
            current = parent as? View ?: return true
        }
    }

    /** True when [view] can actually receive focus now: attached, visible, enabled, sized, focusable. */
    fun isUsableFocusAnchor(view: View?): Boolean {
        if (view == null) return false
        if (!view.isAttachedToWindow) return false
        if (view.visibility != View.VISIBLE) return false
        if (view.width <= 0 || view.height <= 0) return false
        if (!view.isEnabled) return false
        if (!view.isFocusable && !view.isFocusableInTouchMode) return false
        return isEffectivelyVisible(view)
    }

    /** Returns the first visible focusable candidate, or `null`. */
    fun firstUsable(vararg candidates: View?): View? =
        candidates.firstOrNull(::isUsableFocusAnchor)

    /**
     * Resolves an explicit trigger/fallback first, then falls back to a visible editor anchor.
     *
     * @param binding Inflated editor layout.
     * @param candidates Explicit trigger candidates in priority order.
     */
    fun resolve(binding: ActivityEditorBinding, vararg candidates: View?): View? {
        firstUsable(*candidates)?.let { return it }
        return preferred(binding)
    }

    /** Picks the current visible focus/category/tool anchor that is safe to focus again. */
    fun preferred(binding: ActivityEditorBinding): View? {
        selectedRailAnchor(binding)?.let { return it }
        firstUsable(binding.root.findFocus())?.let { return it }
        firstUsable(binding.btnDrawerClose)?.let { return it }
        return firstUsable(binding.btnDone, binding.btnCompare, binding.btnExport)
    }

    /**
     * Requests focus on a usable anchor, allowing it to hold focus while the window is in touch
     * mode (as it is after a user tap) and returning whether focus was taken.
     */
    fun focusAnchor(view: View?): Boolean {
        val anchor = view?.takeIf(::isUsableFocusAnchor) ?: return false
        return tryFocusAnchor(anchor)
    }

    /**
     * Resolves [view] with the same visibility/attachment rules as [resolve], then requests focus.
     *
     * If the first resolved anchor cannot take focus (for example a stale detached view), falls back
     * to [preferred] once so a visible editor control regains focus consistently.
     */
    fun focusAnchor(binding: ActivityEditorBinding, view: View?): Boolean {
        val anchor = resolve(binding, view) ?: return false
        if (tryFocusAnchor(anchor)) return true
        val fallback = preferred(binding)
        if (fallback == null || fallback === anchor) return false
        return tryFocusAnchor(fallback)
    }

    private fun tryFocusAnchor(anchor: View): Boolean {
        if (!isUsableFocusAnchor(anchor)) return false
        if (!anchor.isFocusableInTouchMode) anchor.isFocusableInTouchMode = true
        return anchor.requestFocus()
    }

    private fun selectedRailAnchor(binding: ActivityEditorBinding): View? {
        val railItems = binding.categoryRailItems
        var firstVisible: View? = null
        for (index in 0 until railItems.childCount) {
            val item = railItems.getChildAt(index)
            if (!isUsableFocusAnchor(item)) continue
            if (item.isSelected) return item
            if (firstVisible == null) firstVisible = item
        }
        return firstVisible
    }
}
