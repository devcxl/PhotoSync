package cn.devcxl.photosync.gphoto

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.concurrent.atomic.AtomicLong

/**
 * One libgphoto2 camera session.
 *
 * Upstream caches the external USB sys device in the port library for the life of the
 * process and has no invalidation API. The first open may therefore consume the authorized
 * fd; after that the session can only close, never reopen with a new fd. A second open is
 * rejected explicitly instead of silently reusing the stale descriptor.
 *
 * Native session state (`Camera*`, `GPContext*`, the cached sys device and the open frame)
 * is process-global, not per instance. Every JNI call is therefore serialized through one
 * shared monitor, so two [GphotoSession] objects cannot enter the native boundary at once.
 */
internal class GphotoSession(
    private val native: GphotoSessionNative = Gphoto2SessionNative,
) {
    private var opened = false
    private var everOpened = false
    private var info: GphotoSessionInfo? = null
    private var cachedEnumeration: GphotoEnumeration? = null
    private var transferActive = false
    private var openedGeneration: Long = 0

    fun open(fd: Int, camlibDirectory: String, homeDirectory: String): GphotoSessionInfo =
        synchronized(nativeMonitor) {
            if (opened) {
                throw GphotoSessionException(0, "a gphoto2 camera session is already open")
            }
            if (everOpened) {
                throw GphotoSessionException(
                    EXTERNAL_FD_CONSUMED,
                    "libgphoto2 external fd cannot be replaced in-process; restart the app",
                )
            }
            val raw = native.open(fd, camlibDirectory, homeDirectory)
            val lines = frameLines(raw)
            if (lines.firstOrNull() != "OK") {
                // Native owns cleanup of a failed open. Do not call close here: the frame may
                // describe another instance's live session ("already open"), and closing it
                // would tear down a camera this session does not own. Only an explicit
                // fd_consumed=0 permits a retry; any other value, including an absent field,
                // is treated as possibly consumed.
                if (reportsConsumedFd(lines)) everOpened = true
                throw errorFrom(lines)
            }
            val parsed = try {
                parseInfo(raw)
            } catch (error: GphotoSessionException) {
                // Native open succeeded but its frame was unusable; the fd may already be
                // owned, so release the camera and forbid a retry instead of leaking a live
                // session. A close failure is attached, not silently discarded.
                everOpened = true
                val closeOutcome = runCatching { native.close() }
                closeOutcome.exceptionOrNull()?.let(error::addSuppressed)
                closeOutcome.getOrNull()
                    ?.takeIf { it.trim().lineSequence().firstOrNull() != "OK" }
                    ?.let { error.addSuppressed(GphotoSessionException(0, it)) }
                throw error
            }
            everOpened = true
            info = parsed
            cachedEnumeration = null
            opened = true
            openedGeneration = GENERATION_COUNTER.incrementAndGet()
            parsed
        }

    fun describe(): GphotoSessionInfo? = synchronized(nativeMonitor) { info }

    /**
     * Walks every storage, or `/` when upstream reports no storage, and returns a fresh view.
     *
     * `refresh = false` returns the current snapshot (the first one after open is fresh, later
     * calls may be the frontend cache). `refresh = true` asks native for a trusted new walk;
     * fixed libgphoto2 2.5.34 has no side-effect-free way to invalidate ptp2's folder cache,
     * so that call throws [GphotoRefreshUnavailableException] and leaves the cache untouched.
     * Callers must not present a snapshot as new data after an unavailable refresh.
     */
    fun enumerate(refresh: Boolean = false): GphotoEnumeration = synchronized(nativeMonitor) {
        requireOpen()
        rejectNestedCall()
        if (!refresh) {
            cachedEnumeration?.let { return@synchronized it }
        }
        val parsed = GphotoFileFrameParser.parseEnumeration(native.enumerate(refresh))
        cachedEnumeration = parsed
        parsed
    }

    /**
     * Re-enumerates real card PTP object handles in the active session.
     *
     * Unlike [enumerate], this does not use or refresh the frontend folder cache and does
     * not exit/re-enter the camera. Each call asks native for a fresh `GetObjectHandles`
     * view; [storageFolder] may be null/`/` for all real storages or `/store_XXXXXXXX` for
     * one. Virtual/special folders are rejected by the native extension.
     *
     * A partial result keeps the rows that were read and sets `complete = false`; callers
     * must not treat missing handles as deleted. Duplicate folder/name pairs stay separate
     * rows and must be disambiguated by [GphotoObjectHandle.handle].
     */
    fun listObjectHandles(storageFolder: String? = null): GphotoObjectHandleListing =
        synchronized(nativeMonitor) {
            requireOpen()
            rejectNestedCall()
            GphotoObjectHandleFrameParser.parse(native.listObjectHandles(storageFolder))
        }

    /**
     * Re-enumerates only real (storage_id, handle) references from GetObjectHandles.
     *
     * This is the fast baseline/poll entry: native performs no GetObjectInfo or path lookup
     * per object. It keeps the same complete/failures/partial semantics as [listObjectHandles]
     * and still rejects virtual/special folders.
     */
    fun listObjectHandleRefs(storageFolder: String? = null): GphotoObjectHandleRefListing =
        synchronized(nativeMonitor) {
            requireOpen()
            rejectNestedCall()
            GphotoObjectHandleFrameParser.parseRefs(native.listObjectHandleRefs(storageFolder))
        }

    /**
     * Reads one object's full metadata by its exact (storageId, handle).
     *
     * The native driver refreshes ObjectInfo and resolves the real folder/name without
     * downloading or writing the camera. Frame parsing and the returned handle/storage
     * identity are validated strictly; any mismatch is rejected.
     */
    fun getObjectHandleDetail(storageId: Long, handle: Long): GphotoObjectHandle =
        synchronized(nativeMonitor) {
            requireOpen()
            rejectNestedCall()
            validateHandleIdentity(storageId, handle)
            val detail = GphotoObjectHandleFrameParser.parseDetail(
                native.getObjectHandleDetail(storageId, handle),
            )
            if (detail.handle != handle || detail.storageId != storageId) {
                throw GphotoSessionException(0, "native object handle detail did not match the request")
            }
            detail
        }

    /**
     * Streams one original into the caller's staging file.
     *
     * The native side opens the target with `O_CREAT|O_EXCL|O_NOFOLLOW`, writes through a file
     * descriptor and removes the partial file on failure or cancellation. The Kotlin side only
     * validates the request and maps the typed frame.
     */
    fun download(
        request: GphotoDownloadRequest,
        listener: GphotoTransferListener? = null,
    ): GphotoDownloadResult = synchronized(nativeMonitor) {
        requireOpen()
        rejectNestedCall()
        validate(request)
        transferActive = true
        try {
            GphotoFileFrameParser.parseDownload(
                native.download(
                    folder = request.entry.folder,
                    name = request.entry.name,
                    stagingPath = request.stagingFile.absolutePath,
                    listener = listener,
                ),
            )
        } finally {
            transferActive = false
        }
    }

    /**
     * Streams one original by the exact PTP handle returned from [listObjectHandles].
     *
     * The native driver refreshes ObjectInfo and compares the handle, storage, format,
     * size, mtime and name with [handle] before writing any bytes. A reused PTP handle or a
     * duplicated folder/name therefore cannot silently select a different object. The
     * staging file is streamed through a file descriptor; the original is never assembled
     * in memory.
     */
    fun downloadByHandle(
        handle: GphotoObjectHandle,
        stagingFile: File,
        listener: GphotoTransferListener? = null,
    ): GphotoDownloadResult = synchronized(nativeMonitor) {
        requireOpen()
        rejectNestedCall()
        validateHandleDownload(handle, stagingFile)
        transferActive = true
        try {
            val parsed = GphotoFileFrameParser.parseDownload(
                native.downloadByHandle(
                    handle = handle.handle,
                    storageId = handle.storageId,
                    objectFormat = handle.objectFormat,
                    sizeBytes = handle.sizeBytes,
                    modifiedEpochSeconds = handle.modifiedEpochSeconds,
                    nameHex = handle.nameHex,
                    stagingPath = stagingFile.absolutePath,
                    listener = listener,
                ),
            )
            when (parsed) {
                is GphotoDownloadResult.Success -> {
                    val expectedBytes = parsed.totalBytes ?: 0L
                    val mismatch = expectedBytes > 0L && parsed.bytesWritten != expectedBytes
                    if (parsed.bytesWritten <= 0L || mismatch) {
                        // Defense in depth: the native bridge already rejects zero-byte and
                        // short/long transfers, but a fake/older bridge must not leave a
                        // partial staging file behind or report it as complete.
                        val reason = if (parsed.bytesWritten <= 0L) {
                            "downloaded zero bytes"
                        } else {
                            "downloaded byte count does not match reported size"
                        }
                        val removed = !stagingFile.exists() ||
                            runCatching { stagingFile.delete() }.getOrDefault(false)
                        GphotoDownloadResult.Failure(
                            code = -1,
                            message = reason,
                            bytesWritten = parsed.bytesWritten,
                            stagingFileRemoved = removed,
                        )
                    } else {
                        parsed
                    }
                }
                else -> parsed
            }
        } finally {
            transferActive = false
        }
    }

    /**
     * Deletes one exact original by the validated handle row from the active session.
     *
     * The native driver refreshes ObjectInfo and compares handle/storage/format/size/mtime/
     * name before sending DeleteObject; it also rejects folders, protected objects, read-only
     * or non-card storages and unsupported cameras. The frame is strictly parsed and an
     * UNKNOWN outcome is returned as [GphotoObjectDeleteResult.UNKNOWN], never as success and
     * never retried here.
     */
    fun deleteObjectByHandle(handle: GphotoObjectHandle): GphotoObjectDeleteResult =
        synchronized(nativeMonitor) {
            requireOpen()
            rejectNestedCall()
            validateHandleDelete(handle)
            GphotoObjectHandleFrameParser.parseDeleteResult(
                native.deleteObjectByHandle(
                    handle = handle.handle,
                    storageId = handle.storageId,
                    objectFormat = handle.objectFormat,
                    sizeBytes = handle.sizeBytes,
                    modifiedEpochSeconds = handle.modifiedEpochSeconds,
                    nameHex = handle.nameHex,
                    folderHex = handle.folderHex,
                ),
            )
        }

    /**
     * Requests cancellation without taking the session monitor.
     *
     * The in-flight native download owns this monitor; waiting for it here would make cancel
     * unusable exactly when it is needed. The native layer only flips an atomic flag that its
     * `GPContext` cancel callback reads.
     */
    fun cancelDownload() {
        native.cancelDownload()
    }

    private fun requireOpen() {
        if (!opened) {
            throw GphotoSessionException(0, "no open camera session")
        }
    }

    private fun rejectNestedCall() {
        if (transferActive) {
            throw GphotoSessionException(
                0,
                "a transfer is already running; progress listeners must not call back into the session",
            )
        }
    }

    private fun validateHandleIdentity(storageId: Long, handle: Long) {
        if (handle !in 1..0xFFFFFFFEL || storageId !in 1..0xFFFFFFFEL) {
            throw GphotoSessionException(0, "invalid PTP object handle identity")
        }
    }

    private fun validateHandleDelete(handle: GphotoObjectHandle) {
        if (handle.handle !in 1..0xFFFFFFFEL ||
            handle.storageId !in 1..0xFFFFFFFEL ||
            handle.objectFormat !in 0..0xFFFF ||
            handle.sizeBytes <= 0L ||
            handle.modifiedEpochSeconds <= 0L
        ) {
            throw GphotoSessionException(0, "invalid PTP object handle")
        }
        val name = handle.name
        if (name.isBlank() || name == "." || name == ".." ||
            name.any { it == '/' || it == '\\' || it == '\u0000' }
        ) {
            throw GphotoSessionException(0, "camera file name is not a single path component")
        }
        if (!handle.folder.startsWith('/') || handle.folder.indexOf('\u0000') >= 0) {
            throw GphotoSessionException(0, "camera folder path is invalid")
        }
    }

    private fun validateHandleDownload(handle: GphotoObjectHandle, staging: File) {
        if (handle.handle !in 1..0xFFFFFFFEL ||
            handle.storageId !in 1..0xFFFFFFFEL ||
            handle.objectFormat !in 0..0xFFFF ||
            handle.sizeBytes < 0
        ) {
            throw GphotoSessionException(0, "invalid PTP object handle")
        }
        val name = handle.name
        if (name.isBlank() || name == "." || name == ".." ||
            name.any { it == '/' || it == '\\' || it == '\u0000' }
        ) {
            throw GphotoSessionException(0, "camera file name is not a single path component")
        }
        if (!staging.isAbsolute || staging.name.isBlank() || hasTraversal(staging.path)) {
            throw GphotoSessionException(
                0,
                "staging target must be an absolute path without '..'",
            )
        }
    }

    private fun validate(request: GphotoDownloadRequest) {
        val folder = request.entry.folder
        if (!folder.startsWith('/') || hasTraversal(folder)) {
            throw GphotoSessionException(0, "camera folder must be an absolute path without '..'")
        }
        val name = request.entry.name
        if (name.isBlank() || name == "." || name == ".." ||
            name.any { it == '/' || it == '\\' || it == '\u0000' }
        ) {
            throw GphotoSessionException(0, "camera file name is not a single path component")
        }
        val staging = request.stagingFile
        if (!staging.isAbsolute || staging.name.isBlank() || hasTraversal(staging.path)) {
            throw GphotoSessionException(
                0,
                "staging target must be an absolute path without '..'",
            )
        }
    }

    private fun hasTraversal(path: String): Boolean =
        path.split('/', '\\').any { it == ".." }

    /**
     * Whether this session currently owns the native camera.
     *
     * Callers that need a stable answer must ask inside [withNativeLock]; otherwise a close
     * may run between the check and the native call.
     */
    internal val isOpen: Boolean
        get() = synchronized(nativeMonitor) { opened }

    /**
     * Runs a blocking native operation on the same process-global monitor as open/close.
     *
     * The block must not suspend: libgphoto2 keeps one Camera/GPContext and one port for the
     * whole process, so the monitor may not be held across a coroutine suspension. The event
     * wait and the transient staging stream use this; the ingest notification runs after it.
     */
    internal fun <T> withNativeLock(block: () -> T): T = synchronized(nativeMonitor) { block() }

    /**
     * Allocates the generation for an event lease from the session, not from the caller.
     *
     * A lease is issued only after a successful open, so a generation always identifies one
     * concrete process-global session. Callers cannot choose or reuse it.
     */
    internal fun generationForLease(): Long = synchronized(nativeMonitor) {
        if (!opened) {
            throw GphotoSessionException(0, "no open camera session")
        }
        openedGeneration
    }

    /** True only while the exact session generation that owns [expected] is still open. */
    internal fun isActiveGeneration(expected: Long): Boolean =
        synchronized(nativeMonitor) { opened && openedGeneration == expected }

    /**
     * Closes the native session and returns a native close error, if any.
     *
     * The Android fd is released by the caller after this returns, even on error.
     */
    fun close(): String? = synchronized(nativeMonitor) {
        if (!opened) return@synchronized null
        opened = false
        info = null
        cachedEnumeration = null
        val lines = frameLines(native.close())
        if (lines.firstOrNull() == "OK") return@synchronized null
        errorFrom(lines).message
    }

    private fun parseInfo(raw: String): GphotoSessionInfo {
        val lines = frameLines(raw)
        if (lines.firstOrNull() != "OK") {
            throw errorFrom(lines)
        }
        val fields = lines.drop(1).map { line ->
            val separator = line.indexOf('=')
            if (separator <= 0) {
                throw GphotoSessionException(0, "native session returned a malformed row")
            }
            line.substring(0, separator) to line.substring(separator + 1)
        }
        val model = fields.singleValue("model")?.takeIf { it.isNotBlank() }
            ?: throw GphotoSessionException(0, "native session frame omitted the camera model")
        val serialNumber = parseSerialNumber(fields)
        val storageSupported = fields.singleValue("storage_supported")?.toIntOrNull() ?: 0
        val storages = fields.filter { it.first == "storage" }.map { parseStorage(it.second) }
        if (storageSupported == 0 && storages.isNotEmpty()) {
            throw GphotoSessionException(0, "native session reported storages while storage is unsupported")
        }
        return GphotoSessionInfo(model = model, storages = storages, serialNumber = serialNumber)
    }

    /**
     * Parses the lossless serial payload emitted by the native session frame.
     *
     * Native always reports a single status: `present` carries an explicit byte length and
     * hex-encoded raw bytes; `unavailable`, `too_long` and `invalid` mean no usable value.
     * Payload/decoding failures return null instead of ever falling back to a truncated or
     * sanitized string, so the app can only keep the identity session-only.
     */
    private fun parseSerialNumber(fields: List<Pair<String, String>>): String? {
        val statusFields = fields.filter { it.first == "serial_status" }
        val hexFields = fields.filter { it.first == "serial_hex" }
        val lengthFields = fields.filter { it.first == "serial_length" }
        if (statusFields.isEmpty() && hexFields.isEmpty() && lengthFields.isEmpty()) {
            // Older/synthetic frames without the serial extension carry no serial. Legacy
            // lossy `serial=` fields are intentionally never promoted to an identity.
            return null
        }
        if (statusFields.size > 1 || hexFields.size > 1 || lengthFields.size > 1) {
            throw GphotoSessionException(0, "native session frame reported duplicate serial fields")
        }
        val status = statusFields.singleOrNull()?.second
            ?: throw GphotoSessionException(0, "native session frame returned serial data without status")
        when (status) {
            "unavailable", "too_long", "invalid" -> return null
            "present" -> Unit
            else -> throw GphotoSessionException(0, "native session returned an unknown serial status")
        }
        val hex = hexFields.singleOrNull()?.second ?: return null
        val declaredLength = lengthFields.singleOrNull()?.second?.toIntOrNull() ?: return null
        if (declaredLength <= 0 || declaredLength > MAX_SERIAL_BYTES) return null
        val bytes = decodeSerialHex(hex, declaredLength) ?: return null
        if (bytes.any { it == 0.toByte() }) return null
        return decodeUtf8Strict(bytes)
    }

    private fun decodeSerialHex(hex: String, expectedLength: Int): ByteArray? {
        if (hex.isEmpty() || (hex.length and 1) != 0) return null
        if (hex.length / 2 != expectedLength || expectedLength > MAX_SERIAL_BYTES) return null
        val decoded = ByteArray(expectedLength)
        for (index in 0 until expectedLength) {
            val high = hexNibble(hex[index * 2]) ?: return null
            val low = hexNibble(hex[index * 2 + 1]) ?: return null
            decoded[index] = ((high shl 4) or low).toByte()
        }
        return decoded
    }

    private fun hexNibble(value: Char): Int? = when (value) {
        in '0'..'9' -> value - '0'
        in 'a'..'f' -> value - 'a' + 10
        in 'A'..'F' -> value - 'A' + 10
        else -> null
    }

    private fun decodeUtf8Strict(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
            .takeIf { it.isNotEmpty() }
    } catch (error: CharacterCodingException) {
        null
    }

    private fun parseStorage(value: String): GphotoStorageInfo {
        // Current native writer (gphoto2_session.c write_session_info):
        //   label|description|base_directory|read_only|capacity_kb|free_kb
        // The pre-base-directory frame is strict and shorter:
        //   label|description|read_only|capacity_kb|free_kb
        // Each size is accepted only with its own layout; an unknown size is not guessed.
        val parts = value.split('|')
        val baseDirectoryIndex: Int?
        val readOnlyIndex: Int
        val capacityIndex: Int
        val freeIndex: Int
        when (parts.size) {
            6 -> {
                baseDirectoryIndex = 2
                readOnlyIndex = 3
                capacityIndex = 4
                freeIndex = 5
            }
            5 -> {
                baseDirectoryIndex = null
                readOnlyIndex = 2
                capacityIndex = 3
                freeIndex = 4
            }
            else -> throw GphotoSessionException(0, "native session returned a malformed storage row")
        }
        val readOnly = when (parts[readOnlyIndex]) {
            "0" -> false
            "1" -> true
            else -> throw GphotoSessionException(0, "native session returned an invalid storage access flag")
        }
        val capacity = parts[capacityIndex].toLongOrNull()?.takeIf { it >= 0 }
            ?: throw GphotoSessionException(0, "native session returned an invalid storage capacity")
        val free = parts[freeIndex].toLongOrNull()?.takeIf { it >= 0 }
            ?: throw GphotoSessionException(0, "native session returned an invalid free-space value")
        return GphotoStorageInfo(
            label = parts[0],
            description = parts[1],
            readOnly = readOnly,
            capacityKb = capacity,
            freeKb = free,
            baseDirectory = baseDirectoryIndex?.let { parts[it] }.orEmpty(),
        )
    }

    private fun errorFrom(lines: List<String>): GphotoSessionException {
        val code = lines.firstOrNull { it.startsWith("code=") }
            ?.removePrefix("code=")
            ?.toIntOrNull()
            ?: 0
        val reason = lines.firstOrNull { it.startsWith("reason=") }
            ?.removePrefix("reason=")
            ?.takeIf { it.isNotEmpty() }
            ?: "native gphoto2 session failed"
        return GphotoSessionException(code, reason)
    }

    /**
     * Whether the native frame says the external fd may already be owned by libgphoto2.
     *
     * `fd_consumed=0` is the only value that permits a retry. Any other value, and a frame
     * without the field, is treated as possibly consumed because reusing a cached descriptor
     * is worse than asking the user to reconnect.
     */
    private fun reportsConsumedFd(lines: List<String>): Boolean =
        lines.firstOrNull { it.startsWith(FD_CONSUMED_FIELD) }
            ?.removePrefix(FD_CONSUMED_FIELD)
            ?.trim()
            ?.let { it != "0" }
            ?: true

    private fun frameLines(raw: String): List<String> =
        raw.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()

    private fun List<Pair<String, String>>.singleValue(name: String): String? {
        val matches = filter { it.first == name }
        return if (matches.size == 1) matches.single().second else null
    }

    private companion object {
        const val EXTERNAL_FD_CONSUMED = -1000
        const val FD_CONSUMED_FIELD = "fd_consumed="
        const val MAX_SERIAL_BYTES = 512

        /** libgphoto2 keeps one process-global session; every JNI call shares this monitor. */
        val nativeMonitor = Any()

        /** Session-assigned, monotonically increasing event generation. */
        val GENERATION_COUNTER = AtomicLong(0)
    }
}
