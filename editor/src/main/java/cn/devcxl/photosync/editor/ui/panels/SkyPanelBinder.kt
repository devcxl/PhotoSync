package cn.devcxl.photosync.editor.ui.panels

import android.view.View

import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.storage.SkyCustomAsset
import cn.devcxl.photosync.editor.domain.SkyOps
import cn.devcxl.photosync.editor.ui.widgets.SkyPanelView

/**
 * Binds the `SkyPanelView` include to the sky controller.
 *
 * The binder owns no policy: it forwards asset choices and slider values, and asks the host for the
 * imported library and the `< 3 %` state on every refresh. Deletion is confirmed inline in the
 * drawer; this binder only forwards the confirmed request when editing is not locked.
 */
internal class SkyPanelBinder(
    private val binding: ActivityEditorBinding,
    private val host: Host,
    private val isEditLocked: () -> Boolean = { false }
) {

    /** Callbacks the activity implements for the sky tool. */
    interface Host {
        /** The user chose a replacement sky (or the original). */
        fun onSkySelected(sky: SkyOps)

        /** A slider moved; the graph is updated as a transient edit. */
        fun onSkyAdjusted(sky: SkyOps)

        /** The slider was released; the undo transaction can be sealed. */
        fun onSkyAdjustmentStopped()

        /** Opens the SAF picker for a sky photograph. */
        fun onSkyImportRequested()

        /** The user confirmed deleting the imported sky [sha256]. */
        fun onSkyDeleteRequested(sha256: String)

        /** Imported skies shown by the picker row. */
        fun skyCustomAssets(): List<SkyCustomAsset>

        /** True when the current segmentation found a usable sky area. */
        fun skyHasSky(): Boolean
    }

    private val panel: SkyPanelView = binding.skyPanel.root

    init {
        panel.listener = object : SkyPanelView.Listener {
            override fun onSkySelected(sky: SkyOps) = host.onSkySelected(sky)
            override fun onSkyAdjusted(sky: SkyOps) = host.onSkyAdjusted(sky)
            override fun onSkyAdjustmentStopped() = host.onSkyAdjustmentStopped()
            override fun onImportRequested() = host.onSkyImportRequested()
            override fun onCustomDeleteConfirmed(sha256: String): Boolean {
                if (isEditLocked()) return false
                host.onSkyDeleteRequested(sha256)
                return true
            }
        }
    }

    /** Shows or hides the tier-1 sky panel. */
    fun setVisible(visible: Boolean) {
        panel.visibility = if (visible) View.VISIBLE else View.GONE
    }

    /** Repaints the chips and sliders from the current graph and imported library. */
    fun refresh(sky: SkyOps) {
        panel.bind(sky, host.skyCustomAssets(), host.skyHasSky())
    }

    /** Current selected sky signature for session memory. */
    fun currentSelectionSignature(): String = panel.selectionSignature()

    /** SHA-256 awaiting inline delete confirmation for session memory. */
    fun currentDeleteConfirmation(): String? = panel.currentDeleteConfirmation()

    /** Restores an open inline delete confirmation only for the same saved selection identity. */
    fun restoreDeleteConfirmation(sha256: String?, selectionSignature: String?) {
        panel.restoreDeleteConfirmation(sha256, selectionSignature)
    }

    /** Stable selection signature of [sky] shared with session memory and confirmation restore. */
    fun selectionSignatureOf(sky: SkyOps): String = SkyPanelView.signatureOf(sky)
}
