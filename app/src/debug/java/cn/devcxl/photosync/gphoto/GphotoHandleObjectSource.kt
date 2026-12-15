package cn.devcxl.photosync.gphoto

import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.data.sync.PtpHandleIdentity
import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.ptp.camera.CameraDirectoryEntry
import cn.devcxl.photosync.ptp.camera.CameraDownloadResult
import cn.devcxl.photosync.ptp.camera.CameraEnumeration
import cn.devcxl.photosync.ptp.camera.CameraHandlePolicy
import cn.devcxl.photosync.ptp.camera.CameraLinkLostException
import cn.devcxl.photosync.ptp.camera.CameraMediaKind
import cn.devcxl.photosync.ptp.camera.CameraObjectListing
import cn.devcxl.photosync.ptp.camera.CameraObjectSource
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink
import cn.devcxl.photosync.ptp.interfaces.FileTransferFinishedListener
import cn.devcxl.photosync.ptp.interfaces.FileTransferListener

/**
 * Narrow seam over the active-session handle API.
 *
 * Listing is a lightweight fresh `GetObjectHandles` read on every poll: only real
 * (handle, storage_id) references are returned, with no per-object ObjectInfo request.
 * Detail is fetched by exact (storage_id, handle) only when a new handle is prepared for
 * download, and the transfer itself is addressed by the exact 32-bit handle.
 */
internal interface GphotoHandleAccess {
    fun listObjectHandleRefs(): GphotoObjectHandleRefListing

    fun getObjectHandleDetail(storageId: Long, handle: Long): GphotoObjectHandle

    fun downloadByHandle(
        handle: GphotoObjectHandle,
        stagingFile: File,
        listener: GphotoTransferListener? = null,
    ): GphotoDownloadResult

    fun cancelDownload()
}

internal class GphotoRuntimeHandleAccess(
    private val runtime: GphotoSessionRuntime,
) : GphotoHandleAccess {
    override fun listObjectHandleRefs(): GphotoObjectHandleRefListing =
        runtime.listObjectHandleRefs()

    override fun getObjectHandleDetail(storageId: Long, handle: Long): GphotoObjectHandle =
        runtime.getObjectHandleDetail(storageId, handle)

    override fun downloadByHandle(
        handle: GphotoObjectHandle,
        stagingFile: File,
        listener: GphotoTransferListener?,
    ): GphotoDownloadResult = runtime.downloadByHandle(handle, stagingFile, listener)

    override fun cancelDownload() = runtime.cancelDownload()
}

/** The canonical handle identity carried by a lightweight card reference. */
internal fun GphotoObjectHandleRef.toAutomaticDescriptor(): SyncObjectDescriptor? {
    if (handle !in 1..0xFFFFFFFEL || storageId !in 1..0xFFFFFFFEL) return null
    if (PtpHandleIdentity.isReserved(handle.toInt())) return null
    if (!CameraHandlePolicy.isUsable(handle.toInt())) return null
    return SyncObjectDescriptor(
        storageKey = storageKeyFor(storageId),
        strongId = PtpHandleIdentity.strongId(handle.toInt()),
    )
}

/**
 * Legacy full-row mapping kept for callers/tests that still hold a described row.
 *
 * The reconcile/ledger identity is deliberately the canonical handle-only descriptor: the
 * full metadata must not make the row key change between listing and later description.
 */
internal fun GphotoObjectHandle.toAutomaticDescriptor(): SyncObjectDescriptor? {
    if (!isCardObject || isFolder || sizeBytes <= 0L) return null
    if (storageId <= 0L || storageId == 0xFFFF_FFFFL) return null
    val storageRoot = storageKeyFor(storageId)
    if (folder != storageRoot && !folder.startsWith("$storageRoot/")) return null
    if (PtpHandleIdentity.isReserved(handle.toInt())) return null
    if (!CameraHandlePolicy.isUsable(handle.toInt())) return null
    val safeName = name.takeIf {
        it.isNotBlank() && it != "." && it != ".." &&
            it.none { character -> character == '/' || character == '\\' || character == '\u0000' }
    } ?: return null
    if (safeName.isBlank()) return null
    return SyncObjectDescriptor(
        storageKey = storageKeyFor(storageId),
        strongId = PtpHandleIdentity.strongId(handle.toInt()),
    )
}

/** Stable descriptor scope for one real PTP storage. */
internal fun storageKeyFor(storageId: Long): String =
    String.format(Locale.US, "/store_%08x", storageId)

/** First-connect catalogue: real handle references only, no per-object detail requests. */
internal fun GphotoObjectHandleRefListing.toCameraEnumeration(): CameraEnumeration =
    CameraEnumeration(
        objects = objects.mapNotNull { it.toAutomaticDescriptor() },
        complete = complete,
    )

/** PTP ObjectFormatCode for EXIF/JPEG. */
private const val PTP_FORMAT_EXIF_JPEG = 0x3801

/** Media kind from one strictly validated single-handle detail row. */
internal fun GphotoObjectHandle.toCameraMediaKind(): CameraMediaKind {
    if (!isCardObject || isFolder) return CameraMediaKind.OTHER
    val byName = mediaKindForFileName(name)
    return when {
        byName == CameraMediaKind.RAW -> CameraMediaKind.RAW
        objectFormat == PTP_FORMAT_EXIF_JPEG && byName == CameraMediaKind.JPEG ->
            CameraMediaKind.JPEG
        else -> CameraMediaKind.OTHER
    }
}

/** Full metadata descriptor used only for local naming/size checks during one import. */
private fun GphotoObjectHandle.toImportDescriptor(): SyncObjectDescriptor =
    SyncObjectDescriptor(
        storageKey = storageKeyFor(storageId),
        strongId = PtpHandleIdentity.strongId(handle.toInt()),
        folder = folder,
        fileName = name,
        sizeBytes = sizeBytes,
        modifiedAtEpochSeconds = modifiedEpochSeconds,
        objectFormat = objectFormat,
    )

/**
 * Automatic polling source over real PTP handle references.
 *
 * A listing stores only the canonical handle descriptor for every real card reference, so
 * first-connect baseline/polling never asks for object metadata. When the loop prepares a
 * candidate for download, this source describes that one (storage_id, handle) once, skips
 * folder/unsupported/other details without downloading, and streams the exact handle. The
 * normal handle path imports JPEG and RAW; the acceptance build keeps its JPEG-only gate.
 */
internal class GphotoHandleObjectSource(
    private val handles: GphotoHandleAccess,
    private val ioDispatcher: CoroutineDispatcher,
    private val transferListener: FileTransferListener,
    private val acceptance: GphotoHandleAcceptance? = null,
    private val transferFinishedListener: FileTransferFinishedListener =
        FileTransferFinishedListener { _ -> },
    private val diagnosticSink: PtpDiagnosticSink = PtpDiagnosticSink.NoOp,
) : CameraObjectSource {
    private sealed interface Prepared {
        data class Ready(
            val entry: CameraDirectoryEntry,
            val detail: GphotoObjectHandle,
        ) : Prepared

        data object Ignored : Prepared
    }

    private val lock = Any()
    private val rows = mutableMapOf<SyncRecordKey, GphotoObjectHandleRef>()
    private val prepared = mutableMapOf<SyncRecordKey, Prepared>()
    private val runner = GphotoHandleDownloadRunner(
        handles,
        ioDispatcher,
        transferListener,
        transferFinishedListener,
    )

    override suspend fun listObjects(): CameraObjectListing = withContext(ioDispatcher) {
        val rawListing = handles.listObjectHandleRefs()
        val listing = acceptance?.evaluate(rawListing) ?: rawListing
        val newRows = linkedMapOf<SyncRecordKey, GphotoObjectHandleRef>()
        val entries = listing.objects.mapNotNull { ref ->
            val descriptor = ref.toAutomaticDescriptor() ?: return@mapNotNull null
            val key = SyncRecordKey(descriptor)
            newRows[key] = ref
            CameraDirectoryEntry(descriptor, CameraMediaKind.OTHER)
        }
        synchronized(lock) {
            rows.clear()
            rows.putAll(newRows)
            prepared.keys.retainAll(newRows.keys)
        }
        CameraObjectListing(entries = entries, complete = listing.complete)
    }

    override suspend fun prepareEntry(
        key: SyncRecordKey,
        listed: CameraDirectoryEntry,
    ): CameraDirectoryEntry? = withContext(ioDispatcher) {
        when (val outcome = prepare(key)) {
            is Prepared.Ready -> outcome.entry
            Prepared.Ignored -> null
            null -> null
        }
    }

    override suspend fun downloadObject(
        key: SyncRecordKey,
        destination: File,
    ): CameraDownloadResult {
        val outcome = withContext(ioDispatcher) { prepare(key) }
        if (outcome !is Prepared.Ready) {
            return if (synchronized(lock) { key !in rows }) {
                CameraDownloadResult.Missing
            } else {
                CameraDownloadResult.Failed(null)
            }
        }
        if (acceptance != null && !acceptance.authorizeDownload(outcome.detail)) {
            return CameraDownloadResult.Failed(null)
        }
        return try {
            val result = runner.download(outcome.detail, key, destination)
            if (result is CameraDownloadResult.Complete) {
                acceptance?.onDownloadComplete()
            }
            if (result is CameraDownloadResult.Missing) {
                synchronized(lock) { prepared.remove(key) }
            }
            result
        } catch (error: CancellationException) {
            throw error
        } catch (error: CameraLinkLostException) {
            throw error
        } catch (error: Exception) {
            Timber.w(error, "gphoto2 handle download failed")
            CameraDownloadResult.Failed(null)
        }
    }

    private fun prepare(key: SyncRecordKey): Prepared? {
        synchronized(lock) {
            prepared[key]?.let { return it }
        }
        val ref = synchronized(lock) { rows[key] } ?: return null
        val detail = try {
            handles.getObjectHandleDetail(ref.storageId, ref.handle)
        } catch (error: GphotoObjectHandlesUnavailableException) {
            recordDetailDiagnostic("handle_detail_skipped", reason = "unavailable")
            Timber.w(error, "gphoto2 object detail is unavailable; skipping handle")
            return remember(key, Prepared.Ignored)
        } catch (error: GphotoSessionException) {
            if (isPermanentDetailFailure(error)) {
                recordDetailDiagnostic("handle_detail_skipped", reason = "permanent_error")
                Timber.w(error, "gphoto2 object detail is not usable; skipping handle")
                return remember(key, Prepared.Ignored)
            }
            recordDetailDiagnostic("handle_detail_skipped", reason = "permanent_error")
            return null
        } catch (error: Exception) {
            recordDetailDiagnostic("handle_detail_skipped", reason = "permanent_error")
            Timber.w(error, "gphoto2 object detail failed")
            return null
        }
        if (detail.handle != ref.handle || detail.storageId != ref.storageId) {
            recordDetailDiagnostic(
                "handle_detail_skipped",
                reason = "identity_mismatch",
                detail = detail,
            )
            Timber.w("gphoto2 object detail identity did not match the listed handle")
            return null
        }
        val kind = detail.toCameraMediaKind()
        val supported = kind == CameraMediaKind.JPEG ||
            (kind == CameraMediaKind.RAW && acceptance == null)
        if (!supported) {
            if (acceptance != null && !acceptance.permitDetail(detail)) {
                recordDetailDiagnostic(
                    "handle_detail_skipped",
                    reason = "permit_denied",
                    detail = detail,
                )
                return remember(key, Prepared.Ignored)
            }
            recordDetailDiagnostic("handle_detail_skipped", reason = "other_kind", detail = detail)
            return remember(key, Prepared.Ignored)
        }
        if (detail.sizeBytes <= 0L) {
            recordDetailDiagnostic("handle_detail_skipped", reason = "zero_size", detail = detail)
            // A capture can be announced before its body is complete. Do not cache this as
            // ignored: refresh detail again on the next pass and only download once size > 0.
            return null
        }
        if (detail.toAutomaticDescriptor() == null) {
            recordDetailDiagnostic("handle_detail_skipped", reason = "other_kind", detail = detail)
            Timber.w("gphoto2 object detail is not a usable card file")
            return remember(key, Prepared.Ignored)
        }
        if (acceptance != null && !acceptance.permitDetail(detail)) {
            recordDetailDiagnostic(
                "handle_detail_skipped",
                reason = "permit_denied",
                detail = detail,
            )
            return remember(key, Prepared.Ignored)
        }
        recordDetailDiagnostic("detail_ok", detail = detail)
        val descriptor = detail.toImportDescriptor()
        val ready = Prepared.Ready(
            entry = CameraDirectoryEntry(descriptor, kind),
            detail = detail,
        )
        return remember(key, ready)
    }

    /**
     * Records only sanitized detail classification: no path, file stem, serial or handle value.
     */
    private fun recordDetailDiagnostic(
        event: String,
        reason: String? = null,
        detail: GphotoObjectHandle? = null,
    ) {
        val fields = linkedMapOf<String, Any?>()
        if (reason != null) fields["reason"] = reason
        if (detail != null) {
            fields["objectFormat"] = String.format(Locale.US, "0x%04x", detail.objectFormat)
            fields["ext"] = diagnosticSink.sanitizer.sanitizeExtension(detail.name)
            fields["sizeZero"] = detail.sizeBytes <= 0L
        }
        runCatching {
            diagnosticSink.record("gphoto2", event, fields)
        }
    }

    private fun remember(key: SyncRecordKey, outcome: Prepared): Prepared = synchronized(lock) {
        prepared[key] = outcome
        outcome
    }

    private fun isPermanentDetailFailure(error: GphotoSessionException): Boolean =
        error.code == 0 || error.code == -6

}

private class GphotoHandleDownloadRunner(
    private val handles: GphotoHandleAccess,
    private val ioDispatcher: CoroutineDispatcher,
    private val transferListener: FileTransferListener,
    private val transferFinishedListener: FileTransferFinishedListener,
) {
    suspend fun download(
        handle: GphotoObjectHandle,
        key: SyncRecordKey,
        destination: File,
    ): CameraDownloadResult {
        val finished = AtomicBoolean(false)
        return coroutineScope {
            val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    if (!finished.get()) {
                        handles.cancelDownload()
                    }
                }
            }
            var success = false
            try {
                val result = withContext(ioDispatcher) {
                    handles.downloadByHandle(handle, destination) { bytes, total ->
                        val totalBytes = (if (total > 0) total else handle.sizeBytes)
                            .coerceIn(0L, Int.MAX_VALUE.toLong())
                            .toInt()
                        val transferred = bytes.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                        transferListener.onFileTransfer(key.hashCode(), totalBytes, transferred)
                    }
                }.also { finished.set(true) }
                success = result is GphotoDownloadResult.Success
                result
            } finally {
                try {
                    withContext(NonCancellable) { watcher.cancelAndJoin() }
                } finally {
                    transferFinishedListener.onFileTransferFinished(success)
                }
            }
        }.toCameraDownloadResult()
    }
}
