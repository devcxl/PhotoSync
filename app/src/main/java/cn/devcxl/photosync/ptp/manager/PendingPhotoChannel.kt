package cn.devcxl.photosync.ptp.manager

import java.io.File
import java.util.UUID

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.data.sync.SyncPendingEntry
import cn.devcxl.photosync.data.sync.SyncPendingResolution
import cn.devcxl.photosync.data.sync.SyncRecordEntryKind
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.data.sync.SyncRecordKeys
import cn.devcxl.photosync.ptp.camera.CameraEnumeration
import cn.devcxl.photosync.ptp.camera.SessionSyncRecords
import cn.devcxl.photosync.ptp.camera.occurrenceKeys
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink

/**
 * The batch-confirmation channel: the published suspected photo list and the two decisions a
 * screen can take on it.
 *
 * Import and mark are serialized, so a double tap or an import racing a mark can never act on
 * the same instance twice. Each operation re-reads the latest snapshot and only acts on
 * instances the current enumeration actually shows; a persisted row that is no longer visible
 * stays queued instead of being downloaded or cleared. Ids are regenerated on every publish,
 * so an old id can never address a newer object.
 *
 * All camera/database work runs on [ioDispatcher], never on the caller's thread. A successful
 * import is reflected immediately; if the record write fails after the file was downloaded,
 * the row is hidden for the rest of this session (it stays persisted) so the same session
 * cannot download it twice — real ingest atomicity belongs to a later issue.
 */
internal class PendingPhotoChannel(
    private val ioDispatcher: CoroutineDispatcher,
    private val isCurrentOwner: suspend (CameraSession, Long) -> Boolean,
    private val downloadDirectory: () -> File?,
    private val diagnosticSink: PtpDiagnosticSink = PtpDiagnosticSink.NoOp,
) {
    private val stateLock = Mutex()
    private val operationLock = Mutex()

    private val _pendingPhotos = MutableStateFlow<List<PendingPhoto>>(emptyList())
    val pendingPhotos: StateFlow<List<PendingPhoto>> = _pendingPhotos.asStateFlow()

    private var snapshot: PendingSnapshot? = null

    /** Keys downloaded in this session whose record write failed; hidden but still persisted. */
    private var suppressed: Set<SyncRecordKey> = emptySet()

    /** Reads the persisted queue and publishes it for a freshly prepared session. */
    suspend fun publish(
        session: CameraSession,
        epoch: Long,
        records: SessionSyncRecords,
        catalogue: CameraEnumeration,
    ) = withContext(ioDispatcher) {
        val entries = records.pendingEntries()
        stateLock.withLock {
            if (!isCurrentOwner(session, epoch)) return@withLock
            suppressed = emptySet()
            applyLocked(PendingSnapshot(UUID.randomUUID().toString(), session, epoch, records, catalogue, entries))
        }
    }

    /** Drops one session's published list; leaves a newer session's list untouched. */
    suspend fun clear(session: CameraSession) {
        stateLock.withLock {
            if (snapshot?.session !== session) return@withLock
            snapshot = null
            suppressed = emptySet()
            _pendingPhotos.value = emptyList()
        }
    }

    /**
     * Imports the selected instances.
     *
     * @return true only when every requested id was imported and recorded
     */
    suspend fun importSelected(ids: Set<String>): Boolean = withContext(ioDispatcher) {
        if (ids.isEmpty()) return@withContext false
        operationLock.withLock {
            val current = stateLock.withLock { snapshot } ?: return@withLock false
            if (!isCurrentOwner(current.session, current.epoch)) return@withLock false
            val byId = current.entriesById()
            val requested = ids.map { id -> byId[id] }
            if (requested.all { it == null }) return@withLock false

            var allSucceeded = requested.all { it != null }
            val removed = mutableSetOf<SyncRecordKey>()
            try {
                for (entry in requested) {
                    if (entry == null) continue
                    if (entry.key !in current.visibleKeys) {
                        // The snapshot no longer shows it: leave the row queued, do nothing.
                        allSucceeded = false
                        continue
                    }
                    if (!isCurrentOwner(current.session, current.epoch)) {
                        reconcileQuietly(current)
                        return@withLock false
                    }
                    val imported = try {
                        current.session.importObject(entry.key, downloadDirectory())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.w(e, "Importing a suspected photo failed")
                        null
                    }
                    if (imported != true) {
                        allSucceeded = false
                        continue
                    }
                    if (!isCurrentOwner(current.session, current.epoch)) {
                        reconcileQuietly(current)
                        return@withLock false
                    }
                    val recorded = try {
                        current.records.resolvePending(
                            listOf(SyncPendingResolution(entry, SyncRecordEntryKind.IMPORTED)),
                            current.catalogue,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.w(e, "Recording an imported suspected photo failed")
                        emptyList()
                    }
                    if (recorded.isEmpty()) {
                        // Downloaded but not recorded: hide it for this session so the same
                        // file is not fetched again, while the row stays persisted.
                        stateLock.withLock { suppressed = suppressed + entry.key }
                        allSucceeded = false
                    } else {
                        removed += recorded
                    }
                    updatePublished(current, removed)
                }
            } catch (e: CancellationException) {
                // A cancelled batch must still reflect what already happened.
                withContext(NonCancellable) { reconcileQuietly(current) }
                throw e
            }
            allSucceeded
        }
    }

    /**
     * Marks the selected instances handled in this snapshot.
     *
     * @return true only when every requested id was visible and resolved
     */
    suspend fun markHandled(ids: Set<String>): Boolean = withContext(ioDispatcher) {
        if (ids.isEmpty()) return@withContext false
        operationLock.withLock {
            val current = stateLock.withLock { snapshot } ?: return@withLock false
            if (!isCurrentOwner(current.session, current.epoch)) return@withLock false
            val byId = current.entriesById()
            val selected = ids.mapNotNull { id -> byId[id] }
            if (selected.isEmpty()) return@withLock false
            val visible = selected.filter { it.key in current.visibleKeys }
            if (visible.isEmpty()) return@withLock false

            val resolved = try {
                current.records.resolvePending(
                    visible.map { SyncPendingResolution(it, SyncRecordEntryKind.MARKED_HANDLED) },
                    current.catalogue,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Marking suspected photos handled failed")
                return@withLock false
            }
            updatePublished(current, resolved.toSet())
            resolved.size == ids.size
        }
    }

    /** Applies a completed item list with a fresh token, so removed ids are never reused. */
    private suspend fun updatePublished(base: PendingSnapshot, removed: Set<SyncRecordKey>) {
        stateLock.withLock {
            val current = snapshot ?: return@withLock
            if (current.session !== base.session) return@withLock
            if (!isCurrentOwner(current.session, current.epoch)) return@withLock
            val entries = base.entries.filterNot { it.key in removed || it.key in suppressed }
            applyLocked(base.copy(token = UUID.randomUUID().toString(), entries = entries))
        }
    }

    /** Re-reads the store after a cancelled operation so the list matches what was decided. */
    private suspend fun reconcileQuietly(base: PendingSnapshot) {
        if (!isCurrentOwner(base.session, base.epoch)) return
        val entries = try {
            base.records.pendingEntries()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return
        }
        stateLock.withLock {
            val current = snapshot ?: return@withLock
            if (current.session !== base.session) return@withLock
            if (!isCurrentOwner(current.session, current.epoch)) return@withLock
            applyLocked(base.copy(token = UUID.randomUUID().toString(), entries = entries))
        }
    }

    private fun applyLocked(next: PendingSnapshot) {
        snapshot = next
        _pendingPhotos.value = next.photos(suppressed)
    }

    private data class PendingSnapshot(
        val token: String,
        val session: CameraSession,
        val epoch: Long,
        val records: SessionSyncRecords,
        val catalogue: CameraEnumeration,
        val entries: List<SyncPendingEntry>,
    ) {
        /** Instance keys the current enumeration actually shows. */
        val visibleKeys: Set<SyncRecordKey> = occurrenceKeys(catalogue.objects).toSet()

        fun entriesById(): Map<String, SyncPendingEntry> =
            entries.associateBy { pendingPhotoId(token, records.deviceKey, it) }

        fun photos(suppressed: Set<SyncRecordKey>): List<PendingPhoto> = entries
            .asSequence()
            .filterNot { it.key in suppressed }
            .map { entry ->
                val descriptor = entry.key.descriptor
                PendingPhoto(
                    id = pendingPhotoId(token, records.deviceKey, entry),
                    name = descriptor.fileName.orEmpty(),
                    folder = descriptor.folder.orEmpty(),
                    sizeBytes = descriptor.sizeBytes,
                )
            }
            .sortedWith(compareBy({ it.folder }, { it.name }, { it.sizeBytes ?: 0L }))
            .toList()
    }

}

/** Opaque id for one queue instance inside one published snapshot. */
private fun pendingPhotoId(token: String, deviceKey: String, entry: SyncPendingEntry): String =
    "$token:${SyncRecordKeys.rowKey(deviceKey, entry.key)}"
