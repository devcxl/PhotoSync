package cn.devcxl.photosync.editor.domain

/**
 * Decides whether a persisted edit was written by a newer app version than the running one
 * (spec §7: 读到高于当前 `CURRENT_SCHEMA_VERSION` 的图，提示「该照片含新版本编辑」，不静默回写覆盖).
 *
 * A current version cannot interpret the fields a future schema adds, and it re-serializes the whole
 * graph on save, so decoding such a row and writing it back would permanently drop the newer data.
 * Both the load path (`EditorSessionLoader`) and the write path (`RoomEditStore`) therefore ask this
 * gate instead of comparing versions inline.
 *
 * The predicate takes the two persisted columns separately rather than a record object, so
 * `:editor`'s domain layer stays free of the host storage contract and `:app` can reuse the exact
 * same rule for its own Room entity.
 */
object EditGraphVersionGate {

    /**
     * True when either persisted schema signal is newer than [EditGraph.CURRENT_SCHEMA_VERSION].
     *
     * Both signals are checked because they can disagree: `photo_edits.schema_version` is a column,
     * while the JSON's own `schema` is what the encoder wrote. A row whose column was written by a
     * future app but whose JSON lost the field still has to be treated as newer.
     *
     * @param schemaVersion The persisted `schema_version` column, or `null` when there is no row.
     * @param graphJson The persisted `graph_json` document, or `null` when there is no row.
     * @return False when both signals are missing (no row) or both are at or below the current
     *   schema.
     */
    fun isUnsupported(schemaVersion: Int?, graphJson: String?): Boolean {
        val current = EditGraph.CURRENT_SCHEMA_VERSION
        if ((schemaVersion ?: 0) > current) return true
        return (EditGraphJsonCodec.schemaOf(graphJson.orEmpty()) ?: 0) > current
    }
}
