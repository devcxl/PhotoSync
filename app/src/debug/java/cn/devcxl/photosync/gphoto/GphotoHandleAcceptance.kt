package cn.devcxl.photosync.gphoto

import cn.devcxl.photosync.data.sync.LegacySyncRecord
import cn.devcxl.photosync.ptp.camera.CameraImportJournal
import cn.devcxl.photosync.ptp.camera.CameraMediaKind
import cn.devcxl.photosync.ptp.camera.SessionSyncRecords
import cn.devcxl.photosync.ptp.camera.SyncReconcilePlan
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink

/**
 * One-shot acceptance guard around the lightweight real-handle reference listing.
 *
 * This is selected only by the explicit `handlesAcceptance` build switch. It receives the
 * same fresh `GetObjectHandles` reference listing as the normal source and can only turn a
 * listing into an incomplete one, which the normal import loop already refuses to import
 * from. JPEG-ness is proven later by the single detail lookup, not by listing metadata.
 *
 * Rules:
 * - a brand-new session must start with a complete, non-empty baseline;
 * - a partial or empty baseline can never download;
 * - after the baseline, every baseline handle must still be present;
 * - exactly one new handle is allowed, and only that handle may be retried;
 * - its detail must be a real JPEG;
 * - multiple new objects, a changed new handle or an unproven storage reject the session.
 *
 * Diagnostics contain counts only: no camera path, file name, serial number or handle value.
 */
internal class GphotoHandleAcceptance(
    private val records: SessionSyncRecords?,
    private val journal: CameraImportJournal?,
    private val initialPlan: SyncReconcilePlan?,
    private val diagnosticSink: PtpDiagnosticSink,
) {
    private val stateLock = Any()
    private var preconditionsChecked = false
    @Volatile
    private var rejected = false
    private var notReadyReported = false
    private var baseline: Set<Long>? = null
    private var acceptedHandle: Long? = null
    private var baselineCount = 0
    @Volatile
    private var downloadAttempts = 0
    @Volatile
    private var armedRef: GphotoObjectHandleRef? = null
    @Volatile
    private var armedDetail: GphotoObjectHandle? = null
    @Volatile
    private var budgetConsumed = false

    suspend fun evaluate(listing: GphotoObjectHandleRefListing): GphotoObjectHandleRefListing {
        if (rejected) return listing.copy(complete = false)
        if (!preconditionsChecked) {
            preconditionsChecked = true
            if (!hasCleanStart()) {
                return reject(listing, "existing_history_or_task")
            }
        }

        val valid = listing.objects.filter { it.toAutomaticDescriptor() != null }
        val currentBaseline = baseline
        if (currentBaseline == null) {
            if (!listing.complete) {
                reportNotReady("baseline_listing_partial")
                return listing.copy(complete = false)
            }
            if (valid.isEmpty()) {
                return reject(listing, "baseline_empty")
            }
            val handles = valid.mapTo(mutableSetOf()) { it.handle }
            baseline = handles
            baselineCount = handles.size
            diagnostic(
                "handle_acceptance_baseline_ready",
                linkedMapOf(
                    "count" to handles.size,
                    "handles" to handles.size,
                ),
            )
            return listing
        }

        if (!listing.complete) {
            disarm()
            reportNotReady("post_baseline_listing_partial")
            return listing.copy(complete = false)
        }
        val current = valid.mapTo(mutableSetOf()) { it.handle }
        val missing = currentBaseline.count { it !in current }
        if (missing != 0) {
            return reject(listing, "baseline_missing")
        }

        if (budgetConsumed) {
            disarm()
            return listing.copy(complete = false)
        }

        val newRows = valid.filter { it.handle !in currentBaseline }
        if (newRows.isEmpty()) {
            disarm()
            return listing
        }
        if (newRows.size != 1) {
            return reject(listing, "multiple_new_objects")
        }
        val newRow = newRows.single()
        val previous = acceptedHandle
        if (previous != null && previous != newRow.handle) {
            return reject(listing, "new_handle_changed")
        }
        if (previous == null) {
            acceptedHandle = newRow.handle
            diagnostic(
                "handle_acceptance_single_new_ready",
                linkedMapOf(
                    "baseline" to baselineCount,
                    "new" to 1,
                ),
            )
        }
        val armed = synchronized(stateLock) {
            if (budgetConsumed) {
                false
            } else {
                if (armedRef?.handle != newRow.handle) {
                    armedDetail = null
                }
                armedRef = newRow
                true
            }
        }
        return if (armed) listing else listing.copy(complete = false)
    }

    /**
     * Validates the single detail lookup for the armed new handle.
     *
     * Non-JPEG details reject this acceptance session; an unexpected handle/storage or a
     * detail that does not match the listed storage is also refused without downloading.
     */
    fun permitDetail(detail: GphotoObjectHandle): Boolean {
        var result = false
        var nonJpeg = false
        synchronized(stateLock) {
            val ref = armedRef
            if (rejected || budgetConsumed || ref == null || armedDetail != null) {
                return@synchronized
            }
            if (ref.handle != detail.handle || ref.storageId != detail.storageId) {
                return@synchronized
            }
            if (detail.toCameraMediaKind() != CameraMediaKind.JPEG) {
                nonJpeg = true
                result = false
            } else {
                armedDetail = detail
                result = true
            }
        }
        if (nonJpeg) {
            markRejected("new_object_is_not_jpeg")
        }
        return result
    }

    /**
     * Atomically spends the single download budget for the exact armed new JPEG detail.
     *
     * A baseline row, a partial/rejected listing, a mismatched storage/handle/metadata or a
     * second call after any attempt returns false without touching the native session.
     */
    fun authorizeDownload(row: GphotoObjectHandle): Boolean {
        val authorized = synchronized(stateLock) {
            if (budgetConsumed || rejected) {
                false
            } else {
                val expected = armedDetail
                if (expected == null || expected != row) {
                    false
                } else {
                    armedDetail = null
                    budgetConsumed = true
                    downloadAttempts += 1
                    true
                }
            }
        }
        if (authorized) {
            diagnostic("handle_acceptance_download_attempt", mapOf("attempt" to downloadAttempts))
        } else {
            diagnostic("handle_acceptance_download_blocked", emptyMap())
        }
        return authorized
    }

    fun onDownloadComplete() {
        diagnostic(
            "handle_acceptance_download_complete",
            linkedMapOf(
                "baseline" to baselineCount,
                "attempts" to downloadAttempts,
                "new" to 1,
            ),
        )
    }

    private suspend fun hasCleanStart(): Boolean {
        val records = this.records ?: return false
        val journal = this.journal ?: return false
        val prepared = try {
            records.prepare()
        } catch (_: Exception) {
            return false
        }
        if (prepared.legacy != LegacySyncRecord.NoRecord || prepared.queued != 0) {
            return false
        }
        val plan = initialPlan ?: return false
        if (plan.legacy != LegacySyncRecord.NoRecord ||
            plan.ledgerUnreadable ||
            plan.alreadyKnown.isNotEmpty() ||
            plan.pending.isNotEmpty() ||
            plan.newObjects.isNotEmpty()
        ) {
            return false
        }
        val jobs = try {
            journal.jobs(records.deviceKey)
        } catch (_: Exception) {
            return false
        }
        return jobs.isEmpty()
    }

    private fun reportNotReady(reason: String) {
        if (notReadyReported) return
        notReadyReported = true
        diagnostic("handle_acceptance_not_ready", mapOf("reason" to reason))
    }

    private fun markRejected(reason: String) {
        disarmLocked()
        if (!rejected) {
            rejected = true
            diagnostic("handle_acceptance_rejected", mapOf("reason" to reason))
        }
    }

    private fun reject(
        listing: GphotoObjectHandleRefListing,
        reason: String,
    ): GphotoObjectHandleRefListing {
        synchronized(stateLock) { markRejected(reason) }
        return listing.copy(complete = false)
    }

    private fun disarm() {
        synchronized(stateLock) { disarmLocked() }
    }

    private fun disarmLocked() {
        armedRef = null
        armedDetail = null
    }

    private fun diagnostic(event: String, fields: Map<String, Any>) {
        runCatching {
            diagnosticSink.record("sync", event, fields)
        }
    }
}
