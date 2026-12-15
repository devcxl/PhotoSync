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

    /**
     * The device synced with a well-formed handle list.
     *
     * [handles] are the old stack's signed PTP handles exactly as they were persisted. The
     * list is read-only; migrating it into the new ledger never writes the legacy row.
     */
    data class Present(val handles: List<Int>) : LegacySyncRecord {
        val handleCount: Int get() = handles.size
    }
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
        // Old rows store signed Int values, so a high-bit handle is a negative token. Parse
        // with Int semantics and keep the sign; an unsigned spelling such as 4294967295 is
        // not something the old writer ever produced and stays out of range.
        val value = token.toIntOrNull()
            ?: return if (token.toLongOrNull() != null) {
                LegacySyncRecord.Corrupt("out_of_range")
            } else {
                LegacySyncRecord.Corrupt("invalid_token")
            }
        if (PtpHandleIdentity.isReserved(value)) {
            return LegacySyncRecord.Corrupt("reserved_handle")
        }
        value
    }
    if (handles.toSet().size != handles.size) {
        return LegacySyncRecord.Corrupt("duplicate_handle")
    }
    return LegacySyncRecord.Present(handles = handles)
}
