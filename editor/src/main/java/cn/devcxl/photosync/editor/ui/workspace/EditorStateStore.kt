package cn.devcxl.photosync.editor.ui.workspace

import android.os.Bundle

import cn.devcxl.photosync.editor.cloud.CloudEditMode
import cn.devcxl.photosync.editor.domain.LiquifyBrushMode
import cn.devcxl.photosync.editor.settings.InpaintQualityMode
import cn.devcxl.photosync.editor.ui.InpaintBrushMode
import cn.devcxl.photosync.editor.ui.gesture.EditorGroup
import cn.devcxl.photosync.editor.ui.gesture.EditorTool
import cn.devcxl.photosync.editor.ui.panels.EditorPanelKey
import cn.devcxl.photosync.editor.ui.panels.EditorPanelSubSelection
import cn.devcxl.photosync.editor.ui.panels.EditorToolCatalog
import cn.devcxl.photosync.editor.ui.widgets.CurveChannel

/**
 * Lightweight navigation and panel sub-selection state restored after process recreation.
 *
 * Only whitelisted navigation fields are carried here: transient canvas gestures, compare, status
 * slot feedback, modals, input drafts, the unsaved [cn.devcxl.photosync.editor.domain.EditGraph]
 * and the undo stack are deliberately not part of this snapshot.
 *
 * @property photoId Photo the state belongs to, or `null` when the caller has no photo id.
 * @property group Selected category.
 * @property tool Selected sub-tool inside [group].
 * @property drawerExpanded Whether the parameter drawer was open.
 * @property scrollPositions Vertical drawer scroll offsets keyed by `(category, tool)`.
 * @property panelSubSelections Per-tool inline panel selections.
 */
internal data class EditorSavedNavigationState(
    val photoId: Long?,
    val group: EditorGroup,
    val tool: EditorTool,
    val drawerExpanded: Boolean,
    val scrollPositions: Map<EditorPanelKey, Int>,
    val panelSubSelections: Map<EditorPanelKey, EditorPanelSubSelection>
)

/**
 * Bundle codec for [EditorSavedNavigationState].
 *
 * The top-level key set is fixed and versioned so old, missing or malformed state safely falls
 * back to the editor defaults. Invalid scroll keys or individual sub-selection values are dropped
 * without failing the rest of the restore.
 */
internal object EditorStateStore {

    /** Current schema version written under [KEY_VERSION]. */
    const val STATE_VERSION: Int = 1

    /** Version marker key. */
    const val KEY_VERSION: String = "editor.state.version"

    /** Photo identifier key. */
    const val KEY_PHOTO_ID: String = "editor.state.photo_id"

    /** Selected category enum name key. */
    const val KEY_GROUP: String = "editor.state.group"

    /** Selected sub-tool enum name key. */
    const val KEY_TOOL: String = "editor.state.tool"

    /** Drawer expansion boolean key. */
    const val KEY_DRAWER_OPEN: String = "editor.state.drawer_open"

    /** `(group:tool)` keys parallel to [KEY_SCROLL_VALUES]. */
    const val KEY_SCROLL_KEYS: String = "editor.state.scroll_keys"

    /** Non-negative vertical scroll offsets parallel to [KEY_SCROLL_KEYS]. */
    const val KEY_SCROLL_VALUES: String = "editor.state.scroll_values"

    /** Nested bundle mapping `group:tool` to a panel sub-selection bundle. */
    const val KEY_SUB_SELECTIONS: String = "editor.state.sub_selections"

    private const val FIELD_HSL_BAND_INDEX = "hsl_band_index"
    private const val FIELD_CURVE_CHANNEL = "curve_channel"
    private const val FIELD_SPLIT_TONE_ZONE = "split_tone_zone"
    private const val FIELD_LIQUIFY_MODE = "liquify_mode"
    private const val FIELD_INPAINT_BRUSH_MODE = "inpaint_brush_mode"
    private const val FIELD_INPAINT_QUALITY_MODE = "inpaint_quality_mode"
    private const val FIELD_RAW_ISO_MANUAL = "raw_iso_manual"
    private const val FIELD_RAW_ISO_EXPANDED = "raw_iso_expanded"
    private const val FIELD_PRESET_ACTION_ROW = "preset_action_row"
    private const val FIELD_PRESET_CONFIRM_STATE = "preset_confirm_state"
    private const val FIELD_SKY_SELECTION = "sky_selection"
    private const val FIELD_SKY_CONFIRM_STATE = "sky_confirm_state"
    private const val FIELD_CLOUD_MODE = "cloud_mode"

    private const val KEY_SEPARATOR = ":"
    private const val NO_PHOTO_ID = -1L
    private const val MAX_HSL_BANDS = 8
    private const val MAX_SPLIT_TONE_ZONES = 2

    private val topLevelKeys: Set<String> = setOf(
        KEY_VERSION,
        KEY_PHOTO_ID,
        KEY_GROUP,
        KEY_TOOL,
        KEY_DRAWER_OPEN,
        KEY_SCROLL_KEYS,
        KEY_SCROLL_VALUES,
        KEY_SUB_SELECTIONS
    )

    /**
     * Writes [state] into [outState] using only the fixed schema keys.
     *
     * Previous editor state keys are cleared first so stale fields from an older save never leak
     * into the new snapshot, while unrelated saved-state entries are preserved.
     */
    fun save(outState: Bundle, state: EditorSavedNavigationState) {
        clear(outState)
        outState.putInt(KEY_VERSION, STATE_VERSION)
        outState.putLong(KEY_PHOTO_ID, state.photoId ?: NO_PHOTO_ID)
        outState.putString(KEY_GROUP, state.group.name)
        outState.putString(KEY_TOOL, state.tool.name)
        outState.putBoolean(KEY_DRAWER_OPEN, state.drawerExpanded)

        val scrollEntries = state.scrollPositions.entries
            .filter { isValidKey(it.key) && it.value >= 0 }
            .sortedWith(compareBy({ it.key.group.ordinal }, { it.key.tool.ordinal }))
        outState.putStringArray(
            KEY_SCROLL_KEYS,
            scrollEntries.map { encodeKey(it.key) }.toTypedArray()
        )
        outState.putIntArray(
            KEY_SCROLL_VALUES,
            scrollEntries.map { it.value }.toIntArray()
        )

        val subSelections = Bundle()
        state.panelSubSelections.entries
            .filter { isValidKey(it.key) }
            .sortedWith(compareBy({ it.key.group.ordinal }, { it.key.tool.ordinal }))
            .forEach { (key, selection) ->
                subSelections.putBundle(encodeKey(key), encodeSubSelection(selection))
            }
        outState.putBundle(KEY_SUB_SELECTIONS, subSelections)
    }

    /**
     * Restores a previously saved snapshot, or `null` when the state is missing, has an unknown
     * version, belongs to another photo or carries an invalid category/tool pair that must fall
     * back to defaults.
     *
     * When [expectedPhotoId] is provided the snapshot must carry a valid, matching photo id:
     * a missing id, the `-1` sentinel, a negative id or another photo's id all reject the snapshot
     * so navigation state can never leak across photos.
     *
     * @param savedState Saved instance-state bundle.
     * @param expectedPhotoId When non-null, the snapshot must contain this exact valid photo id.
     */
    fun restore(savedState: Bundle?, expectedPhotoId: Long? = null): EditorSavedNavigationState? {
        if (savedState == null) return null
        return runCatching { parse(savedState) }.getOrNull()?.let { state ->
            if (expectedPhotoId != null) {
                val savedPhotoId = state.photoId
                if (savedPhotoId == null || savedPhotoId != expectedPhotoId) null else state
            } else {
                state
            }
        }
    }

    /** Removes every editor state key from [outState], leaving unrelated keys untouched. */
    fun clear(outState: Bundle) {
        topLevelKeys.forEach(outState::remove)
    }

    private fun parse(savedState: Bundle): EditorSavedNavigationState? {
        if (!savedState.containsKey(KEY_VERSION)) return null
        if (savedState.getInt(KEY_VERSION) != STATE_VERSION) return null
        val groupName = savedState.getString(KEY_GROUP) ?: return null
        val toolName = savedState.getString(KEY_TOOL) ?: return null
        val group = EditorGroup.entries.firstOrNull { it.name == groupName } ?: return null
        val tool = EditorTool.entries.firstOrNull { it.name == toolName } ?: return null
        if (!isValidSelection(group, tool)) return null

        val photoId = if (savedState.containsKey(KEY_PHOTO_ID)) {
            savedState.getLong(KEY_PHOTO_ID).let { raw ->
                if (raw < 0L) null else raw
            }
        } else {
            null
        }
        val drawerExpanded = if (savedState.containsKey(KEY_DRAWER_OPEN)) {
            savedState.getBoolean(KEY_DRAWER_OPEN)
        } else {
            false
        }

        val scrollPositions = parseScrollPositions(savedState)
        val panelSubSelections = parseSubSelections(savedState)
        return EditorSavedNavigationState(
            photoId = photoId,
            group = group,
            tool = tool,
            drawerExpanded = drawerExpanded,
            scrollPositions = scrollPositions,
            panelSubSelections = panelSubSelections
        )
    }

    private fun parseScrollPositions(savedState: Bundle): Map<EditorPanelKey, Int> {
        val keys = savedState.getStringArray(KEY_SCROLL_KEYS) ?: return emptyMap()
        val values = savedState.getIntArray(KEY_SCROLL_VALUES) ?: return emptyMap()
        val count = minOf(keys.size, values.size)
        val result = linkedMapOf<EditorPanelKey, Int>()
        for (index in 0 until count) {
            val key = decodeKey(keys[index]) ?: continue
            val scrollY = values[index]
            if (scrollY < 0) continue
            result[key] = scrollY
        }
        return result
    }

    private fun parseSubSelections(savedState: Bundle): Map<EditorPanelKey, EditorPanelSubSelection> {
        val container = savedState.getBundle(KEY_SUB_SELECTIONS) ?: return emptyMap()
        val result = linkedMapOf<EditorPanelKey, EditorPanelSubSelection>()
        container.keySet().forEach { encodedKey ->
            val key = decodeKey(encodedKey) ?: return@forEach
            val entry = container.getBundle(encodedKey) ?: return@forEach
            result[key] = decodeSubSelection(entry)
        }
        return result
    }

    private fun encodeSubSelection(selection: EditorPanelSubSelection): Bundle {
        val bundle = Bundle()
        sanitizeInt(selection.hslBandIndex, 0 until MAX_HSL_BANDS)?.let {
            bundle.putInt(FIELD_HSL_BAND_INDEX, it)
        }
        sanitizeEnum(selection.curveChannel, CurveChannel.entries.map { it.name })?.let {
            bundle.putString(FIELD_CURVE_CHANNEL, it)
        }
        sanitizeInt(selection.splitToneZone, 0 until MAX_SPLIT_TONE_ZONES)?.let {
            bundle.putInt(FIELD_SPLIT_TONE_ZONE, it)
        }
        sanitizeEnum(selection.liquifyMode, LiquifyBrushMode.entries.map { it.name })?.let {
            bundle.putString(FIELD_LIQUIFY_MODE, it)
        }
        sanitizeEnum(selection.inpaintBrushMode, InpaintBrushMode.entries.map { it.name })?.let {
            bundle.putString(FIELD_INPAINT_BRUSH_MODE, it)
        }
        sanitizeEnum(selection.inpaintQualityMode, InpaintQualityMode.entries.map { it.name })?.let {
            bundle.putString(FIELD_INPAINT_QUALITY_MODE, it)
        }
        selection.rawIsoManual?.let { bundle.putBoolean(FIELD_RAW_ISO_MANUAL, it) }
        selection.rawIsoExpanded?.let { bundle.putBoolean(FIELD_RAW_ISO_EXPANDED, it) }
        sanitizeText(selection.presetActionRow)?.let {
            bundle.putString(FIELD_PRESET_ACTION_ROW, it)
        }
        sanitizeText(selection.presetConfirmState)?.let {
            bundle.putString(FIELD_PRESET_CONFIRM_STATE, it)
        }
        sanitizeText(selection.skySelection)?.let {
            bundle.putString(FIELD_SKY_SELECTION, it)
        }
        sanitizeText(selection.skyConfirmState)?.let {
            bundle.putString(FIELD_SKY_CONFIRM_STATE, it)
        }
        sanitizeEnum(selection.cloudMode, CloudEditMode.entries.map { it.name })?.let {
            bundle.putString(FIELD_CLOUD_MODE, it)
        }
        return bundle
    }

    private fun decodeSubSelection(bundle: Bundle): EditorPanelSubSelection {
        val hslBand = bundle.optInt(FIELD_HSL_BAND_INDEX)
            ?.takeIf { it in 0 until MAX_HSL_BANDS }
        val splitZone = bundle.optInt(FIELD_SPLIT_TONE_ZONE)
            ?.takeIf { it in 0 until MAX_SPLIT_TONE_ZONES }
        return EditorPanelSubSelection(
            hslBandIndex = hslBand,
            curveChannel = bundle.optString(FIELD_CURVE_CHANNEL)
                ?.takeIf { name -> CurveChannel.entries.any { it.name == name } },
            splitToneZone = splitZone,
            liquifyMode = bundle.optString(FIELD_LIQUIFY_MODE)
                ?.takeIf { name -> LiquifyBrushMode.entries.any { it.name == name } },
            inpaintBrushMode = bundle.optString(FIELD_INPAINT_BRUSH_MODE)
                ?.takeIf { name -> InpaintBrushMode.entries.any { it.name == name } },
            inpaintQualityMode = bundle.optString(FIELD_INPAINT_QUALITY_MODE)
                ?.takeIf { name -> InpaintQualityMode.entries.any { it.name == name } },
            rawIsoManual = bundle.optBoolean(FIELD_RAW_ISO_MANUAL),
            rawIsoExpanded = bundle.optBoolean(FIELD_RAW_ISO_EXPANDED),
            presetActionRow = sanitizeText(bundle.optString(FIELD_PRESET_ACTION_ROW)),
            presetConfirmState = sanitizeText(bundle.optString(FIELD_PRESET_CONFIRM_STATE)),
            skySelection = sanitizeText(bundle.optString(FIELD_SKY_SELECTION)),
            skyConfirmState = sanitizeText(bundle.optString(FIELD_SKY_CONFIRM_STATE)),
            cloudMode = bundle.optString(FIELD_CLOUD_MODE)
                ?.takeIf { name -> CloudEditMode.entries.any { it.name == name } }
        )
    }

    private fun isValidSelection(group: EditorGroup, tool: EditorTool): Boolean {
        if (tool == EditorTool.NONE) return false
        val spec = EditorToolCatalog.specFor(tool) ?: return false
        return spec.group == group
    }

    private fun isValidKey(key: EditorPanelKey): Boolean = isValidSelection(key.group, key.tool)

    private fun encodeKey(key: EditorPanelKey): String =
        key.group.name + KEY_SEPARATOR + key.tool.name

    private fun decodeKey(raw: String?): EditorPanelKey? {
        val parts = raw?.split(KEY_SEPARATOR) ?: return null
        if (parts.size != 2) return null
        val group = EditorGroup.entries.firstOrNull { it.name == parts[0] } ?: return null
        val tool = EditorTool.entries.firstOrNull { it.name == parts[1] } ?: return null
        if (!isValidSelection(group, tool)) return null
        return EditorPanelKey(group, tool)
    }

    private fun sanitizeInt(value: Int?, range: IntRange): Int? =
        value?.takeIf { it in range }

    private fun sanitizeEnum(value: String?, allowed: List<String>): String? =
        value?.takeIf { it in allowed }

    private fun sanitizeText(value: String?): String? =
        value?.takeIf { it.isNotEmpty() }

    private fun Bundle.optInt(key: String): Int? =
        if (containsKey(key)) runCatching { getInt(key) }.getOrNull() else null

    private fun Bundle.optBoolean(key: String): Boolean? =
        if (containsKey(key)) runCatching { getBoolean(key) }.getOrNull() else null

    private fun Bundle.optString(key: String): String? =
        if (containsKey(key)) runCatching { getString(key) }.getOrNull() else null
}
