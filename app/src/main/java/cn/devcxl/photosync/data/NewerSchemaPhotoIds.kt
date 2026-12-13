package cn.devcxl.photosync.data

import cn.devcxl.photosync.data.entity.PhotoEditEntity
import cn.devcxl.photosync.editor.domain.EditGraphVersionGate

/**
 * The photos whose persisted edit was written by a newer app version than this build.
 *
 * The cold-start AI asset sweep needs this set *before* it decodes anything: decoding a newer document
 * with the current model drops the fields this build does not know, so their asset paths would be
 * invisible and the sweep would delete payloads the newer edit still uses. The sweep skips these
 * photos whole instead — the same semantics it already applies to the photos it is actively editing.
 *
 * Kept as a pure function over the rows so the decision is unit-testable without a live `App` or a
 * Room database.
 *
 * @param rows Every persisted `photo_edits` row; rows are unique by `photoId`.
 * @return The `photoId`s of the rows whose `schema_version` or JSON `schema` is above
 *   [cn.devcxl.photosync.editor.domain.EditGraph.CURRENT_SCHEMA_VERSION].
 */
internal fun newerSchemaPhotoIds(rows: List<PhotoEditEntity>): Set<Long> =
    rows.asSequence()
        .filter { row -> EditGraphVersionGate.isUnsupported(row.schemaVersion, row.graphJson) }
        .mapTo(HashSet()) { row -> row.photoId }
