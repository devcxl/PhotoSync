package cn.devcxl.photosync.editor.ui.panels

import cn.devcxl.photosync.editor.ui.gesture.EditorGroup
import cn.devcxl.photosync.editor.ui.gesture.EditorTool

/**
 * Navigation key for one drawer page: a category plus one of its sub-tools.
 */
internal data class EditorPanelKey(
    val group: EditorGroup,
    val tool: EditorTool
)

/**
 * Session-scoped panel sub-selection snapshot for one [EditorPanelKey].
 *
 * Values are nullable so a first visit can preserve the widget's defaults. Fields whose current
 * widgets have no separate interaction state yet (preset confirmation, sky confirmation) are kept
 * here as the accessible holder for later tickets.
 */
internal data class EditorPanelSubSelection(
    val hslBandIndex: Int? = null,
    val curveChannel: String? = null,
    val splitToneZone: Int? = null,
    val liquifyMode: String? = null,
    val inpaintBrushMode: String? = null,
    val inpaintQualityMode: String? = null,
    val rawIsoManual: Boolean? = null,
    val rawIsoExpanded: Boolean? = null,
    val presetActionRow: String? = null,
    val presetConfirmState: String? = null,
    val skySelection: String? = null,
    val skyConfirmState: String? = null,
    val cloudMode: String? = null
)

/**
 * In-memory store of per-tool panel sub-selections used by [EditorPanelController].
 *
 * The store is intentionally separate from the widgets so navigation can capture and restore
 * sub-selections when switching categories or sub-tools without reloading the edit graph.
 */
internal class EditorPanelSubSelectionStore {

    private val states = mutableMapOf<EditorPanelKey, EditorPanelSubSelection>()

    /** Returns the snapshot of [key], or all-null defaults when never visited. */
    fun get(key: EditorPanelKey): EditorPanelSubSelection = states[key] ?: EditorPanelSubSelection()

    /** Replaces the snapshot of [key]. */
    fun put(key: EditorPanelKey, state: EditorPanelSubSelection) {
        states[key] = state
    }

    /** Keys captured in this session. */
    fun keys(): Set<EditorPanelKey> = states.keys.toSet()

    /** Immutable copy of every captured snapshot, for process-death saved state. */
    fun snapshot(): Map<EditorPanelKey, EditorPanelSubSelection> = states.toMap()

    /**
     * Replaces the store with [restored] snapshots.
     *
     * Used once after process recreation, before the first restored selection is applied, so the
     * fresh panel starts with the saved per-tool sub-selections instead of widget defaults.
     */
    fun replaceAll(restored: Map<EditorPanelKey, EditorPanelSubSelection>) {
        states.clear()
        states.putAll(restored)
    }
}
