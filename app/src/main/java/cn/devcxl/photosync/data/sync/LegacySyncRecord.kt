package cn.devcxl.photosync.data.sync

import cn.devcxl.photosync.data.entity.SyncDevice

/**
 * What the legacy sync record can tell the new stack after an upgrade.
 *
 * The old record stores PTP object handles. A handle is only meaningful inside the session
 * that produced it, and libgphoto2's public surface does not expose handles at all, so the
 * list cannot be translated into new-stack objects. Reading it therefore answers one
 * question only — "did this device sync before, and is that record intact?" — never "which
 * camera objects are already imported". [Present] deliberately exposes no handles: there is
 * nothing safe to do with them.
 *
 * This classifier is read-only. Nothing here writes, clears or rewrites the legacy row.
 */
internal sealed interface LegacySyncRecord {
    /** No record at all: a first connect, so the card becomes the baseline. */
    data object NoRecord : LegacySyncRecord

    /** The device synced, but the handle list is empty: uncertain, so ask. */
    data object Empty : LegacySyncRecord

    /** The device synced, but the handle list cannot be parsed: uncertain, so ask. */
    data class Corrupt(val reason: String) : LegacySyncRecord

    /** The device synced with a well-formed handle list this stack still cannot map. */
    data class Present(val handleCount: Int) : LegacySyncRecord
}

/**
 * Classifies [record] without touching it.
 *
 * `syncAt == null` is the only reliable "never synced" signal: the app creates the row when
 * the camera is first seen, before any photo exists.
 */
internal fun classifyLegacySyncRecord(record: SyncDevice?): LegacySyncRecord {
    if (record == null || record.syncAt == null) {
        return LegacySyncRecord.NoRecord
    }
    val raw = record.syncIdList ?: return LegacySyncRecord.Corrupt("missing_list")
    if (raw.isBlank()) {
        return LegacySyncRecord.Empty
    }
    val tokens = raw.split(',').map { it.trim() }
    if (tokens.any { it.isEmpty() }) {
        return LegacySyncRecord.Corrupt("empty_slot")
    }
    val handles = tokens.map { token ->
        val value = token.toLongOrNull() ?: return LegacySyncRecord.Corrupt("invalid_token")
        if (value <= 0 || value > Int.MAX_VALUE.toLong()) {
            return LegacySyncRecord.Corrupt("out_of_range")
        }
        value
    }
    if (handles.toSet().size != handles.size) {
        return LegacySyncRecord.Corrupt("duplicate_handle")
    }
    return LegacySyncRecord.Present(handleCount = handles.size)
}
