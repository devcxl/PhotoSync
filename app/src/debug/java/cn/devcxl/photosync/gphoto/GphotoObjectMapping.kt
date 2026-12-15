package cn.devcxl.photosync.gphoto

import java.io.File
import java.util.Locale
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.ptp.camera.CameraDirectoryEntry
import cn.devcxl.photosync.ptp.camera.CameraDownloadResult
import cn.devcxl.photosync.ptp.camera.CameraEnumeration
import cn.devcxl.photosync.ptp.camera.CameraFilePublisher
import cn.devcxl.photosync.ptp.camera.CameraImportJournal
import cn.devcxl.photosync.ptp.camera.CameraImportRecovery
import cn.devcxl.photosync.ptp.camera.CameraLinkLostException
import cn.devcxl.photosync.ptp.camera.CameraMediaKind
import cn.devcxl.photosync.ptp.camera.CameraObjectListing
import cn.devcxl.photosync.ptp.camera.CameraObjectSource
import cn.devcxl.photosync.ptp.camera.CameraPhotoIngest
import cn.devcxl.photosync.ptp.camera.IncrementalObjectImporter
import cn.devcxl.photosync.ptp.camera.SessionSyncRecords
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink
import cn.devcxl.photosync.ptp.interfaces.FileTransferFinishedListener
import cn.devcxl.photosync.ptp.interfaces.FileTransferListener

/** The import path is enabled only when both the new stack and its explicit import switch are on. */
internal object GphotoImportPolicy {
    fun enabled(importFlag: Boolean, newStack: Boolean): Boolean = importFlag && newStack
}

/**
 * Resolves the initial directory snapshot for the explicit event-test path.
 *
 * A partial enumeration is preserved as incomplete; the sync layer must never read absence
 * from it as evidence. Automatic import does not use this weak path.
 */
internal suspend fun GphotoFileAccess.catalogue(): CameraEnumeration =
    // The session was just opened, so this is the initial walk; no refresh is implied.
    enumerate(refresh = false).let { enumeration ->
        CameraEnumeration(
            objects = enumeration.entries.map { it.toSyncDescriptor() },
            complete = enumeration.complete,
        )
    }

/** Maps the native download vocabulary onto the import loop's retry/link policy. */
internal fun GphotoDownloadResult.toCameraDownloadResult(): CameraDownloadResult = when (this) {
    is GphotoDownloadResult.Success -> CameraDownloadResult.Complete
    is GphotoDownloadResult.Cancelled -> CameraDownloadResult.Failed(null)
    is GphotoDownloadResult.Failure -> when (kind) {
        GphotoDownloadFailureKind.BUSY -> CameraDownloadResult.Busy()
        GphotoDownloadFailureKind.MISSING -> CameraDownloadResult.Missing
        GphotoDownloadFailureKind.LINK_LOST -> CameraDownloadResult.LinkLost
        GphotoDownloadFailureKind.LOCAL_IO,
        GphotoDownloadFailureKind.CANCELLED,
        GphotoDownloadFailureKind.OTHER,
        -> CameraDownloadResult.Failed(null)
    }
}

/** One-object source for the explicit strong event import; it never lists or re-enters the VFS. */
private class GphotoSingleObjectSource(
    private val entry: GphotoFileEntry,
    private val expectedKey: SyncRecordKey,
    private val runner: GphotoDownloadRunner,
) : CameraObjectSource {
    override suspend fun listObjects(): CameraObjectListing =
        CameraObjectListing(
            entries = listOf(CameraDirectoryEntry(expectedKey.descriptor, entry.toCameraMediaKind())),
            complete = true,
            refreshUnavailable = true,
        )

    override suspend fun downloadObject(
        key: SyncRecordKey,
        destination: File,
    ): CameraDownloadResult =
        if (key == expectedKey) {
            runner.download(entry, key, destination).toCameraDownloadResult()
        } else {
            CameraDownloadResult.Missing
        }
}

/**
 * Strong event import through the same journal, publish and ingest transaction as polling.
 *
 * This deliberately does not use [DownloadNaming] or a private move: the journal owns the
 * reserved target, digest, FILE_READY state and COMMITTED marker, so a crash here is recovered
 * by [CameraImportRecoveryRunner] without downloading again.
 */
internal suspend fun importGphotoObject(
    key: SyncRecordKey,
    directory: File,
    runner: GphotoDownloadRunner,
    records: SessionSyncRecords,
    ingest: CameraPhotoIngest,
    journal: CameraImportJournal,
    publisher: CameraFilePublisher,
    diagnosticSink: PtpDiagnosticSink,
): Boolean {
    val descriptor = key.descriptor
    val folder = descriptor.folder ?: return false
    val fileName = descriptor.fileName ?: return false
    val entry = descriptor.toFileEntry(folder, fileName)
    val source = GphotoSingleObjectSource(entry, key, runner)
    val importer = IncrementalObjectImporter(
        source = source,
        records = records,
        ingest = ingest,
        journal = journal,
        publisher = publisher,
        random = Random(),
        recovery = CameraImportRecovery.None,
        diagnosticSink = diagnosticSink,
        busyMaxAttempts = 0,
        busyDelay = { delay(it) },
    )
    return importer.import(
        key = key,
        entry = CameraDirectoryEntry(descriptor, entry.toCameraMediaKind()),
        directory = directory,
        pending = null,
        enumeration = CameraEnumeration(listOf(descriptor), complete = true),
    )
}

/**
 * Serializes one native download behind the shared session monitor and maps cancellation.
 *
 * The session monitor is owned by the blocking native call. A sibling watcher observes
 * coroutine cancellation and flips the native cancel flag instead of trying to acquire the
 * monitor, so teardown can then close the session only after the in-flight call has drained.
 */
internal class GphotoDownloadRunner(
    private val files: GphotoFileAccess,
    private val ioDispatcher: CoroutineDispatcher,
    private val transferListener: FileTransferListener,
    private val transferFinishedListener: FileTransferFinishedListener =
        FileTransferFinishedListener { _ -> },
) {
    suspend fun download(
        entry: GphotoFileEntry,
        key: SyncRecordKey,
        destination: File,
    ): GphotoDownloadResult {
        val finished = AtomicBoolean(false)
        return coroutineScope {
            val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    if (!finished.get()) {
                        files.cancelDownload()
                    }
                }
            }
            var success = false
            try {
                val result = withContext(ioDispatcher) {
                    files.download(
                        GphotoDownloadRequest(entry, destination),
                    ) { bytes, total ->
                        notifyProgress(key, entry, bytes, total)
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
        }
    }

    private fun notifyProgress(
        key: SyncRecordKey,
        entry: GphotoFileEntry,
        bytes: Long,
        total: Long,
    ) {
        val totalBytes = (if (total > 0) total else entry.sizeBytes ?: 0L)
            .coerceIn(0L, Int.MAX_VALUE.toLong())
            .toInt()
        val transferred = bytes.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        // The sync listener is the same one the controller proxies to the UI. A progress
        // callback must never abort the transfer, so it runs synchronously but is kept small.
        transferListener.onFileTransfer(key.hashCode(), totalBytes, transferred)
    }
}

internal fun GphotoFileEntry.toSyncDescriptor(): SyncObjectDescriptor = SyncObjectDescriptor(
    // The camera-reported storage base is the scope; never a fabricated fingerprint.
    storageKey = storageBaseDirectory?.takeIf { it.isNotBlank() }
        ?: storageLabel?.takeIf { it.isNotBlank() },
    // Only a native strong identity may pass through. Enumeration currently returns Unknown,
    // so path/name/size/mtime can never be promoted to STRONG here.
    strongId = (identity as? GphotoObjectIdentity.Stable)?.identifier,
    folder = folder,
    fileName = name,
    sizeBytes = sizeBytes,
    modifiedAtEpochSeconds = modifiedEpochSeconds,
)

internal fun GphotoFileEntry.toCameraMediaKind(): CameraMediaKind =
    mediaKindForFileName(name)

internal fun mediaKindForFileName(fileName: String): CameraMediaKind {
    val lower = fileName.lowercase(Locale.US)
    return when {
        lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> CameraMediaKind.JPEG
        RAW_EXTENSIONS.any { lower.endsWith(it) } -> CameraMediaKind.RAW
        else -> CameraMediaKind.OTHER
    }
}

private fun SyncObjectDescriptor.toFileEntry(folder: String, fileName: String): GphotoFileEntry =
    GphotoFileEntry(
        storageIndex = null,
        storageLabel = storageKey,
        storageBaseDirectory = storageKey,
        folder = folder,
        name = fileName,
        sizeBytes = sizeBytes,
        modifiedEpochSeconds = modifiedAtEpochSeconds,
        mimeType = null,
        identity = GphotoObjectIdentity.fromStrongIdentifier(strongId),
    )

private val RAW_EXTENSIONS = listOf(
    ".3fr", ".ari", ".arw", ".bay", ".cr2", ".cr3", ".crw", ".dcr", ".dng", ".erf",
    ".fff", ".iiq", ".k25", ".kdc", ".mef", ".mos", ".mrw", ".nef", ".nrw", ".orf",
    ".pef", ".raf", ".raw", ".rw2", ".rwl", ".srf", ".srw", ".x3f",
)
