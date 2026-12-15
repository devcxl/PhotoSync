package cn.devcxl.photosync.ptp.camera

import java.io.File
import java.util.Random

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import timber.log.Timber

import cn.devcxl.photosync.data.sync.SyncIdentityEvidence
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink

/** What one polling pass did, for diagnostics and tests. */
internal data class IncrementalPollResult(
    val imported: List<SyncRecordKey> = emptyList(),
    val failed: List<SyncRecordKey> = emptyList(),
    val skipped: Int = 0,
    /** The listing is a known snapshot, not a trusted new walk; stop polling but stay connected. */
    val refreshUnavailable: Boolean = false,
)

/**
 * The generic poll-first JPEG import for a camera that only exposes an object list.
 *
 * One pass lists the camera in its own order, reconciles the listing against the records
 * (which queues anything the evidence cannot confirm), then imports:
 * - objects the reconciliation marked as new under a verified identifier, and
 * - JPEGs that appeared *within this session* after a complete scan, which is the only
 *   creation evidence a weak-only camera can offer.
 *
 * Weak objects already present when the session started are never imported here; they stay in
 * the confirmation queue. Absence from a partial listing is never evidence.
 *
 * Each object is a durable journal job: `PENDING` while streaming, `FILE_READY` once the
 * complete file exists, `COMMITTED` only when the photo row and success marker commit
 * together. Recovery can register a `FILE_READY` file without downloading it, and a
 * `COMMITTED` job whose ledger entry is missing is completed without touching the file.
 * Partial files are removed on failure/cancel; a committed file is never deleted.
 *
 * If the source reports [CameraObjectListing.refreshUnavailable], the pass is still processed
 * (baseline/pending/import decisions for the snapshot that exists), then [run] stops instead of
 * polling again. That is a capability stop, not a session failure: the caller keeps the
 * connection, the pending queue and manual import. It never presents the cached snapshot as a
 * new walk.
 *
 * Busy results get a bounded backoff; a lost link throws [CameraLinkLostException] so the
 * controller ends the session and waits for a manual reconnect. Media, vendor events and
 * deletion stay separate seams (see [CameraMediaKind], [CameraEventSource] and
 * `CameraSession.deleteObject`); this loop never deletes a camera object.
 */
internal class IncrementalJpegImportLoop(
    private val source: CameraObjectSource,
    private val records: SessionSyncRecords,
    private val ingest: CameraPhotoIngest,
    private val journal: CameraImportJournal,
    private val publisher: CameraFilePublisher = CameraFilePublisher(),
    private val downloadDirectory: () -> File?,
    private val diagnosticSink: PtpDiagnosticSink = PtpDiagnosticSink.NoOp,
    private val pollIntervalMs: Long = POLL_INTERVAL_MS,
    private val random: Random = Random(),
    private val recovery: CameraImportRecovery = CameraImportRecovery.None,
    private val busyMaxAttempts: Int = DEFAULT_BUSY_MAX_ATTEMPTS,
    private val busyDelay: suspend (Long) -> Unit = { delay(it) },
) {
    /** False when the records cannot be written safely: the loop must not import at all. */
    var writable: Boolean = true
        private set

    /** The last complete listing; null until a complete scan is known. */
    private var previousCompleteKeys: Set<SyncRecordKey>? = null

    /** Pending rows that existed before this session started; never treated as new. */
    private var initialPendingKeys: Set<SyncRecordKey> = emptySet()

    /** Imported in this session, including files whose record write has not landed yet. */
    private val imported = mutableSetOf<SyncRecordKey>()

    /** Same-session new JPEGs still owed an import (a failed transfer retries on the next pass). */
    private val awaitingImport = mutableSetOf<SyncRecordKey>()

    private val importer = IncrementalObjectImporter(
        source = source,
        records = records,
        ingest = ingest,
        journal = journal,
        publisher = publisher,
        random = random,
        recovery = recovery,
        diagnosticSink = diagnosticSink,
        busyMaxAttempts = busyMaxAttempts,
        busyDelay = busyDelay,
    )

    /**
     * Seeds session state from the first-connect reconcile.
     *
     * @param initialEnumeration the enumeration the controller reconciled before the loop
     * @param initialPlan that reconciliation's plan; its unreadable flag changes this loop to
     *   read-only, because importing without the ability to record would repeat downloads
     */
    /** Marks objects the recovery pass completed, so the first poll cannot download them again. */
    fun markRecovered(keys: Set<SyncRecordKey>) {
        imported += keys
        awaitingImport -= keys
    }

    suspend fun seed(
        initialEnumeration: CameraEnumeration?,
        initialPlan: SyncReconcilePlan?,
    ) {
        writable = records.importAllowed && initialPlan?.ledgerUnreadable != true
        previousCompleteKeys = initialEnumeration
            ?.takeIf { it.complete }
            ?.let { occurrenceKeys(it.objects).toSet() }
        initialPendingKeys = if (writable) {
            records.pendingEntries().mapTo(mutableSetOf()) { it.key }
        } else {
            emptySet()
        }
    }

    /**
     * Polls until cancelled, or stops after the first pass when no trusted refresh exists.
     *
     * Stopping is not a session failure: the controller keeps the connection, the published
     * pending queue and manual import. The old snapshot is never presented as a new walk.
     */
    suspend fun run() {
        while (currentCoroutineContext().isActive) {
            val result = pollOnce()
            if (result.refreshUnavailable) {
                diagnosticSink.record(
                    "sync",
                    "incremental_poll_stopped",
                    mapOf("reason" to "refresh_unavailable"),
                )
                break
            }
            delay(pollIntervalMs)
        }
    }

    /** Runs a single pass; exposed so tests and future triggers can drive it deterministically. */
    suspend fun pollOnce(): IncrementalPollResult {
        if (!writable) {
            diagnosticSink.record("sync", "incremental_skipped", mapOf("reason" to "records_unavailable"))
            return IncrementalPollResult()
        }
        val directory = downloadDirectory()
        if (directory == null) {
            diagnosticSink.record("sync", "incremental_skipped", mapOf("reason" to "no_destination"))
            return IncrementalPollResult()
        }
        val listing = try {
            source.listObjects()
        } catch (e: CancellationException) {
            throw e
        } catch (e: CameraRefreshUnavailableException) {
            diagnosticSink.record("sync", "incremental_refresh_unavailable", emptyMap())
            return IncrementalPollResult(refreshUnavailable = true)
        } catch (e: CameraLinkLostException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Listing camera objects failed")
            diagnosticSink.record(
                "sync",
                "incremental_list_failed",
                mapOf("type" to e.javaClass.simpleName),
            )
            return IncrementalPollResult()
        }
        val keys = occurrenceKeys(listing.entries.map { it.descriptor })
        val byKey = keys.zip(listing.entries).toMap()
        val enumeration = CameraEnumeration(listing.entries.map { it.descriptor }, listing.complete)
        val plan = try {
            records.reconcile(enumeration)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Reconciling the camera listing failed")
            diagnosticSink.record(
                "sync",
                "incremental_reconcile_failed",
                mapOf("type" to e.javaClass.simpleName),
            )
            return IncrementalPollResult()
        }
        val pendingByKey = plan.pending.associateBy { it.key }
        val protected = plan.alreadyKnown.toSet() +
            plan.baseline.toSet() +
            initialPendingKeys +
            imported
        val previous = previousCompleteKeys
        // A handle-automatic session must never fall back to weak metadata: its new objects
        // come only from the handle decision plan.
        val sessionNewWeak = if (!records.handleAutomatic && listing.complete && previous != null) {
            byKey.keys.filterTo(mutableSetOf()) { key ->
                key !in previous &&
                    key !in protected &&
                    (key.descriptor.evidence == SyncIdentityEvidence.WEAK ||
                        key.descriptor.evidence == SyncIdentityEvidence.PARTIAL)
            }
        } else {
            emptySet()
        }
        awaitingImport += sessionNewWeak
        if (listing.complete) {
            awaitingImport.retainAll(byKey.keys)
        }
        val strongNew = plan.newObjects.filterTo(mutableSetOf()) { it !in protected }
        val candidates = strongNew + sessionNewWeak + awaitingImport.filterTo(mutableSetOf()) { it in byKey }

        val importedNow = mutableListOf<SyncRecordKey>()
        val failedNow = mutableListOf<SyncRecordKey>()
        var skipped = 0
        for (key in byKey.keys) {
            if (key !in candidates) continue
            val listedEntry = byKey.getValue(key)
            val entry = try {
                source.prepareEntry(key, listedEntry)
            } catch (e: CancellationException) {
                throw e
            } catch (e: CameraLinkLostException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Preparing a camera object entry failed")
                diagnosticSink.record(
                    "sync",
                    "incremental_prepare_failed",
                    mapOf("type" to e.javaClass.simpleName),
                )
                null
            }
            if (entry == null) {
                skipped++
                continue
            }
            val supported = entry.mediaKind == CameraMediaKind.JPEG ||
                (records.handleAutomatic && entry.mediaKind == CameraMediaKind.RAW)
            if (!supported) {
                // The handle-automatic path imports RAW too; the old/event path stays JPEG-only.
                skipped++
                continue
            }
            if (importer.isExhausted(key)) {
                // The busy budget is per session; a new session starts a new budget.
                skipped++
                continue
            }
            val importedOk = try {
                importer.import(key, entry, directory, pendingByKey[key], enumeration)
            } catch (e: CancellationException) {
                throw e
            } catch (e: CameraLinkLostException) {
                throw e
            } catch (e: Exception) {
                // Never let a raw journal/store message reach the diagnostics or the UI.
                diagnosticSink.record(
                    "sync",
                    "incremental_import_failed",
                    mapOf("type" to e.javaClass.simpleName),
                )
                throw CameraImportStoppedException()
            }
            if (importedOk) {
                imported += key
                importedNow += key
                awaitingImport -= key
            } else {
                failedNow += key
            }
        }
        if (listing.complete) {
            previousCompleteKeys = byKey.keys
        }
        diagnosticSink.record(
            tag = "sync",
            event = "incremental_poll",
            fields = linkedMapOf(
                "visible" to byKey.size,
                "complete" to listing.complete,
                "imported" to importedNow.size,
                "failed" to failedNow.size,
                "skipped" to skipped,
            ),
        )
        if (listing.refreshUnavailable) {
            diagnosticSink.record(
                "sync",
                "incremental_refresh_unavailable",
                mapOf("reason" to "no_trusted_refresh"),
            )
        }
        return IncrementalPollResult(
            imported = importedNow,
            failed = failedNow,
            skipped = skipped,
            refreshUnavailable = listing.refreshUnavailable,
        )
    }
}

/** Conservative default; recovery owns the real busy policy. */
private const val DEFAULT_BUSY_MAX_ATTEMPTS = 3
