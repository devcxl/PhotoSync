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
import cn.devcxl.photosync.ptp.camera.CameraEnumeration
import cn.devcxl.photosync.ptp.camera.CameraManualMode
import cn.devcxl.photosync.ptp.camera.SessionSyncRecords
import cn.devcxl.photosync.ptp.camera.SyncReconcilePlan
import cn.devcxl.photosync.ptp.camera.occurrenceKeys
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink

/**
 * The batch-confirmation channel: the published suspected photo list and the two decisions a
 * screen can take on it.
 *
 * The list is exactly what this connect's reconciliation queued for the objects the camera
 * currently shows. Persisted rows that are no longer visible stay in the database but are
 * not displayed or counted here. When the records cannot be read or the device identity is
 * not stable, the same visible objects are still shown, but read-only: [PendingPhoto.actionable]
 * is false and neither decision is allowed to download or write anything.
 *
 * Import and mark are serialized, so a double tap or an import racing a mark can never act on
 * the same instance twice. Each operation re-reads the latest snapshot and only acts on
 * instances the current enumeration actually shows. A file downloaded before its record write
 * failed stays listed with [PendingPhoto.downloadedWaitingForRecord]; retrying it only records
 * the file. Ids are assigned once per publish and stay stable for the items that remain, so a
 * success does not rehash or resort the whole card; an id that left the snapshot is rejected.
 *
 * All camera/database work runs on [ioDispatcher], never on the caller's thread.
 */
internal class PendingPhotoChannel(
    private val ioDispatcher: CoroutineDispatcher,
    private val isCurrentOwner: suspend (CameraSession, Long) -> Boolean,
    private val downloadDirectory: () -> File?,
    private val diagnosticSink: PtpDiagnosticSink = PtpDiagnosticSink.NoOp,
    /** The single-photo acceptance build: one JPEG at a time, no batch and no non-JPEG. */
    private val manualSingleJpeg: Boolean = CameraManualMode.enabled,
) {
    private val stateLock = Mutex()
    private val operationLock = Mutex()

    private val _pendingPhotos = MutableStateFlow<List<PendingPhoto>>(emptyList())
    val pendingPhotos: StateFlow<List<PendingPhoto>> = _pendingPhotos.asStateFlow()

    private var snapshot: PendingSnapshot? = null

    /** Downloaded this session but not recorded yet; a retry must not download again. */
    private var unrecorded: Set<SyncRecordKey> = emptySet()

    /**
     * Publishes the visible pending instances of one reconciled session.
     *
     * @param plan the reconciliation result; its [SyncReconcilePlan.pending] is the visible
     *   queue this connect produced, and its unreadable flag selects read-only mode
     */
    suspend fun publish(
        session: CameraSession,
        epoch: Long,
        records: SessionSyncRecords,
        catalogue: CameraEnumeration,
        plan: SyncReconcilePlan,
    ) = withContext(ioDispatcher) {
        val writable = !plan.ledgerUnreadable && records.identityStable
        val token = UUID.randomUUID().toString()
        val visible = occurrenceKeys(catalogue.objects).toSet()
        val items = plan.pending
            .asSequence()
            .filter { it.key in visible }
            .filter { !manualSingleJpeg || CameraManualMode.isJpeg(it.key.descriptor.fileName) }
            .distinctBy { it.key }
            .map { entry -> VisiblePending(idOf(token, records.deviceKey, entry), entry, writable) }
            .sortedWith(compareBy({ it.photo.folder }, { it.photo.name }, { it.photo.sizeBytes ?: 0L }))
            .toList()
        stateLock.withLock {
            if (!isCurrentOwner(session, epoch)) return@withLock
            unrecorded = emptySet()
            applyLocked(
                PendingSnapshot(
                    token = token,
                    session = session,
                    epoch = epoch,
                    records = records,
                    catalogue = catalogue,
                    writable = writable,
                    items = items,
                )
            )
        }
    }

    /**
     * Adds one weak event candidate to the live snapshot.
     *
     * The candidate was already persisted by the session's records; this only makes it
     * visible/selectable now instead of waiting for the next reconnect. Path/name is still
     * weak evidence: the user decides, and no camera object is downloaded or deleted here.
     */
    suspend fun publishAdditional(
        session: CameraSession,
        epoch: Long,
        entry: SyncPendingEntry,
    ) = withContext(ioDispatcher) {
        if (manualSingleJpeg && !CameraManualMode.isJpeg(entry.key.descriptor.fileName)) {
            return@withContext
        }
        stateLock.withLock {
            val current = snapshot ?: return@withLock
            if (current.session !== session || current.epoch != epoch) return@withLock
            if (!current.writable) return@withLock
            if (current.items.any { it.entry.key == entry.key }) return@withLock
            if (current.catalogue.objects.any { it == entry.key.descriptor }) return@withLock
            val catalogue = CameraEnumeration(
                objects = current.catalogue.objects + entry.key.descriptor,
                complete = current.catalogue.complete,
            )
            val item = VisiblePending(
                id = idOf(current.token, current.records.deviceKey, entry),
                entry = entry,
                writable = current.writable,
            )
            applyLocked(
                current.copy(
                    catalogue = catalogue,
                    items = (current.items + item).sortedWith(
                        compareBy({ it.photo.folder }, { it.photo.name }, { it.photo.sizeBytes ?: 0L }),
                    ),
                ),
            )
        }
    }

    /** Drops one session's published list; leaves a newer session's list untouched. */
    suspend fun clear(session: CameraSession) {
        stateLock.withLock {
            if (snapshot?.session !== session) return@withLock
            snapshot = null
            unrecorded = emptySet()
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
        // The acceptance build allows exactly one JPEG per user decision; a batch is refused
        // before any import starts, not partially applied.
        if (manualSingleJpeg && ids.size != 1) return@withContext false
        operationLock.withLock {
            val current = stateLock.withLock { snapshot } ?: return@withLock false
            if (!current.writable || !isCurrentOwner(current.session, current.epoch)) return@withLock false
            val byId = current.items.associateBy { it.id }
            val requested = ids.map { id -> byId[id] }
            if (requested.all { it == null }) return@withLock false
            if (manualSingleJpeg) {
                val only = requested.singleOrNull() ?: return@withLock false
                if (!CameraManualMode.isJpeg(only.entry.key.descriptor.fileName)) return@withLock false
            }

            var allSucceeded = requested.all { it != null }
            val removed = mutableSetOf<SyncRecordKey>()
            try {
                for (item in requested) {
                    if (item == null) continue
                    if (item.entry.key !in current.visibleKeys) {
                        // The snapshot no longer shows it: leave the row queued, do nothing.
                        allSucceeded = false
                        continue
                    }
                    if (!isCurrentOwner(current.session, current.epoch)) {
                        reconcileQuietly(current)
                        return@withLock false
                    }
                    val alreadyDownloaded = stateLock.withLock { item.entry.key in unrecorded }
                    if (!alreadyDownloaded) {
                        val imported = try {
                            current.session.importObject(item.entry.key, downloadDirectory())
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
                        // From here on the file exists: a retry must only record it. The
                        // bookkeeping is not cancellable so a cancel cannot make a retry
                        // download the file again.
                        withContext(NonCancellable) {
                            stateLock.withLock { unrecorded = unrecorded + item.entry.key }
                        }
                    }
                    if (!isCurrentOwner(current.session, current.epoch)) {
                        reconcileQuietly(current)
                        return@withLock false
                    }
                    val recorded = try {
                        current.records.resolvePending(
                            listOf(SyncPendingResolution(item.entry, SyncRecordEntryKind.IMPORTED)),
                            current.catalogue,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.w(e, "Recording an imported suspected photo failed")
                        emptyList()
                    }
                    if (recorded.isEmpty()) {
                        allSucceeded = false
                        publishState(current, removed)
                        continue
                    }
                    stateLock.withLock { unrecorded = unrecorded - item.entry.key }
                    removed += item.entry.key
                    publishState(current, removed)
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
     * Instances downloaded but not recorded are refused here: they are already on disk and the
     * user should retry the record, not hide them. Invisible instances and stale ids are
     * refused too.
     *
     * @return true only when every requested id was visible, not awaiting its record, and resolved
     */
    suspend fun markHandled(ids: Set<String>): Boolean = withContext(ioDispatcher) {
        if (ids.isEmpty()) return@withContext false
        if (manualSingleJpeg && ids.size != 1) return@withContext false
        operationLock.withLock {
            val current = stateLock.withLock { snapshot } ?: return@withLock false
            if (!current.writable || !isCurrentOwner(current.session, current.epoch)) return@withLock false
            val byId = current.items.associateBy { it.id }
            val selected = ids.mapNotNull { id -> byId[id] }
            if (selected.isEmpty()) return@withLock false
            val eligible = selected.filter {
                it.entry.key in current.visibleKeys && it.entry.key !in unrecorded
            }
            if (eligible.isEmpty()) return@withLock false

            val resolved = try {
                current.records.resolvePending(
                    eligible.map { SyncPendingResolution(it.entry, SyncRecordEntryKind.MARKED_HANDLED) },
                    current.catalogue,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Marking suspected photos handled failed")
                return@withLock false
            }
            publishState(current, resolved.toSet())
            resolved.size == ids.size
        }
    }

    /** Applies removals and download-only flags with a fresh token for new entries only. */
    private suspend fun publishState(base: PendingSnapshot, removed: Set<SyncRecordKey>) {
        stateLock.withLock {
            val current = snapshot ?: return@withLock
            if (current.session !== base.session) return@withLock
            if (!isCurrentOwner(current.session, current.epoch)) return@withLock
            applyLocked(current.copy(items = current.items.filterNot { it.entry.key in removed }))
        }
    }

    /**
     * Re-reads the store after a cancelled operation and republishes the visible queue.
     *
     * Ids of instances that stayed are reused, so a cancelled batch does not churn every id.
     */
    private suspend fun reconcileQuietly(base: PendingSnapshot) {
        if (!base.writable || !isCurrentOwner(base.session, base.epoch)) return
        val entries = try {
            base.records.pendingEntries()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return
        }
        val visible = base.visibleKeys
        stateLock.withLock {
            val current = snapshot ?: return@withLock
            if (current.session !== base.session) return@withLock
            if (!isCurrentOwner(current.session, current.epoch)) return@withLock
            val knownIds = current.items.associate { it.entry.key to it.id }
            val items = entries
                .asSequence()
                .filter { it.key in visible }
                .distinctBy { it.key }
                .map { entry ->
                    VisiblePending(
                        knownIds[entry.key] ?: idOf(current.token, current.records.deviceKey, entry),
                        entry,
                        current.writable,
                    )
                }
                .sortedWith(compareBy({ it.photo.folder }, { it.photo.name }, { it.photo.sizeBytes ?: 0L }))
                .toList()
            applyLocked(current.copy(items = items))
        }
    }

    private fun applyLocked(next: PendingSnapshot) {
        snapshot = next
        _pendingPhotos.value = next.items.map { item ->
            if (item.entry.key in unrecorded) {
                item.photo.copy(downloadedWaitingForRecord = true)
            } else {
                item.photo
            }
        }
    }

}
