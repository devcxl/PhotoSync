package cn.devcxl.photosync.data.sync

import cn.devcxl.photosync.data.SyncRecordDao
import cn.devcxl.photosync.data.entity.SyncPendingEntryEntity
import cn.devcxl.photosync.data.entity.SyncRecordEntryEntity
import cn.devcxl.photosync.data.entity.SyncRecordStateEntity

/**
 * [SyncRecordStore] over the app database.
 *
 * The tables live in the same Room database as `photos`, `sync_device` and the rest, so a
 * later ingestion path can commit a photo row, its success marker and the record it implies
 * in one transaction. Until that path exists, this store only writes migration decisions;
 * see the boundary note in `SyncLedger.kt`.
 *
 * Any row that does not map (unknown kind/reason, unknown row-semantics version) makes the
 * whole device unreadable rather than being skipped: a silently ignored row is a silently
 * forgotten decision.
 */
internal class RoomSyncRecordStore(
    private val dao: SyncRecordDao,
    private val clock: () -> Long = System::currentTimeMillis,
) : SyncRecordStore {

    override suspend fun load(deviceKey: String): SyncRecordsLoad {
        val state = dao.state(deviceKey)
        val entries = dao.entries(deviceKey)
        val pending = dao.pending(deviceKey)
        if (state == null) {
            // Rows without a header cannot be interpreted; they are not "no record".
            return if (entries.isEmpty() && pending.isEmpty()) {
                SyncRecordsLoad.Missing
            } else {
                SyncRecordsLoad.Unreadable(SyncRecordsUnreadableReason.CORRUPT_ROW)
            }
        }
        if (state.formatVersion != SYNC_RECORD_FORMAT_VERSION) {
            return SyncRecordsLoad.Unreadable(SyncRecordsUnreadableReason.UNSUPPORTED_FORMAT)
        }
        val baselineEstablished = entries.any { it.source == BASELINE_MARKER_SOURCE }
        val mappedEntries = entries
            .filterNot { it.source == BASELINE_MARKER_SOURCE }
            .map { row ->
                row.toModel() ?: return SyncRecordsLoad.Unreadable(SyncRecordsUnreadableReason.CORRUPT_ROW)
            }
        val mappedPending = pending.map { row ->
            row.toModel() ?: return SyncRecordsLoad.Unreadable(SyncRecordsUnreadableReason.CORRUPT_ROW)
        }
        return SyncRecordsLoad.Loaded(
            SyncLedger(
                deviceKey = deviceKey,
                formatVersion = state.formatVersion,
                baselineEstablished = baselineEstablished,
                entries = mappedEntries,
                pending = mappedPending,
            )
        )
    }

    override suspend fun save(ledger: SyncLedger) {
        require(ledger.formatVersion == SYNC_RECORD_FORMAT_VERSION) {
            "refusing to write a ledger of another format version"
        }
        val now = clock()
        val entries = ledger.entries.map { it.toEntity(ledger.deviceKey) } +
            if (ledger.baselineEstablished) listOf(baselineMarkerEntity(ledger.deviceKey, now)) else emptyList()
        dao.write(
            state = SyncRecordStateEntity(
                deviceUuid = ledger.deviceKey,
                formatVersion = ledger.formatVersion,
                reconciledAt = now,
            ),
            entries = entries,
            pending = ledger.pending.map { it.toEntity(ledger.deviceKey) },
        )
    }

    override suspend fun removeByHandle(deviceKey: String, handle: Int, storageKey: String): Int =
        if (PtpHandleIdentity.isReserved(handle) || storageKey.isBlank()) {
            0
        } else {
            dao.removeByStrongId(deviceKey, storageKey, PtpHandleIdentity.strongId(handle))
        }

    override suspend fun resolvePending(deviceKey: String, resolutions: List<SyncPendingResolution>) {
        if (resolutions.isEmpty()) return
        val now = clock()
        dao.resolve(
            state = SyncRecordStateEntity(
                deviceUuid = deviceKey,
                formatVersion = SYNC_RECORD_FORMAT_VERSION,
                reconciledAt = now,
            ),
            rowKeys = resolutions.map { SyncRecordKeys.rowKey(deviceKey, it.entry.key) },
            decisions = resolutions.map { resolution ->
                resolution.entry.key.toEntryEntity(
                    deviceKey = deviceKey,
                    kind = resolution.outcome,
                    recordedAt = now,
                    source = "pending_decision",
                    stale = false,
                    photoId = resolution.photoId,
                )
            },
        )
    }
}

/**
 * A reserved entry that only records "a complete baseline exists".
 *
 * Mapping filters it out before returning the ledger, so it never participates in object
 * matching or pending decisions. It is written only when [SyncLedger.baselineEstablished] is
 * true, which makes the distinction between "empty baseline" and "no baseline yet" durable
 * without a schema change.
 */
private fun baselineMarkerEntity(deviceKey: String, now: Long): SyncRecordEntryEntity =
    SyncRecordKey(SyncObjectDescriptor(strongId = "baseline-marker"))
        .toEntryEntity(
            deviceKey = deviceKey,
            kind = SyncRecordEntryKind.BASELINE,
            recordedAt = now,
            source = BASELINE_MARKER_SOURCE,
            stale = false,
        )

private fun SyncRecordEntryEntity.toModel(): SyncLedgerEntry? {
    val kind = SyncRecordEntryKind.entries.firstOrNull { it.name == this.kind } ?: return null
    if (formatVersion != SYNC_RECORD_FORMAT_VERSION) return null
    return SyncLedgerEntry(
        key = keyOf(
            storageKey, strongId, folder, fileName, sizeBytes, modifiedAt, objectFormat, occurrenceIndex,
        ),
        kind = kind,
        recordedAt = recordedAt,
        source = source,
        stale = stale,
        photoId = photoId,
    )
}

private fun SyncPendingEntryEntity.toModel(): SyncPendingEntry? {
    val reason = SyncPendingReason.entries.firstOrNull { it.name == this.reason } ?: return null
    if (formatVersion != SYNC_RECORD_FORMAT_VERSION) return null
    return SyncPendingEntry(
        key = keyOf(
            storageKey, strongId, folder, fileName, sizeBytes, modifiedAt, objectFormat, occurrenceIndex,
        ),
        reason = reason,
        queuedAt = queuedAt,
    )
}

private fun keyOf(
    storageKey: String?,
    strongId: String?,
    folder: String?,
    fileName: String?,
    sizeBytes: Long?,
    modifiedAt: Long?,
    objectFormat: Int?,
    occurrenceIndex: Int,
): SyncRecordKey = SyncRecordKey(
    descriptor = SyncObjectDescriptor(
        storageKey = storageKey,
        strongId = strongId,
        folder = folder,
        fileName = fileName,
        sizeBytes = sizeBytes,
        modifiedAtEpochSeconds = modifiedAt,
        objectFormat = objectFormat,
    ),
    occurrenceIndex = occurrenceIndex,
)

private fun SyncLedgerEntry.toEntity(deviceKey: String): SyncRecordEntryEntity =
    key.toEntryEntity(deviceKey, kind, recordedAt, source, stale, photoId)

private fun SyncPendingEntry.toEntity(deviceKey: String): SyncPendingEntryEntity {
    val descriptor = key.descriptor
    return SyncPendingEntryEntity(
        rowKey = SyncRecordKeys.rowKey(deviceKey, key),
        deviceUuid = deviceKey,
        formatVersion = SYNC_RECORD_FORMAT_VERSION,
        storageKey = descriptor.storageKey,
        strongId = descriptor.strongId,
        folder = descriptor.folder,
        fileName = descriptor.fileName,
        sizeBytes = descriptor.sizeBytes,
        modifiedAt = descriptor.modifiedAtEpochSeconds,
        objectFormat = descriptor.objectFormat,
        occurrenceIndex = key.occurrenceIndex,
        reason = reason.name,
        queuedAt = queuedAt,
    )
}

private fun SyncRecordKey.toEntryEntity(
    deviceKey: String,
    kind: SyncRecordEntryKind,
    recordedAt: Long,
    source: String,
    stale: Boolean,
    photoId: Long? = null,
): SyncRecordEntryEntity {
    val descriptor = descriptor
    return SyncRecordEntryEntity(
        rowKey = SyncRecordKeys.rowKey(deviceKey, this),
        deviceUuid = deviceKey,
        formatVersion = SYNC_RECORD_FORMAT_VERSION,
        storageKey = descriptor.storageKey,
        strongId = descriptor.strongId,
        folder = descriptor.folder,
        fileName = descriptor.fileName,
        sizeBytes = descriptor.sizeBytes,
        modifiedAt = descriptor.modifiedAtEpochSeconds,
        objectFormat = descriptor.objectFormat,
        occurrenceIndex = occurrenceIndex,
        kind = kind.name,
        recordedAt = recordedAt,
        source = source,
        stale = stale,
        photoId = photoId,
    )
}
