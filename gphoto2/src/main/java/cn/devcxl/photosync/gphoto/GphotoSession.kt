package cn.devcxl.photosync.gphoto

/**
 * One libgphoto2 camera session.
 *
 * Upstream caches the external USB sys device in the port library for the life of the
 * process and has no invalidation API. The first open may therefore consume the authorized
 * fd; after that the session can only close, never reopen with a new fd. A second open is
 * rejected explicitly instead of silently reusing the stale descriptor.
 */
internal class GphotoSession(
    private val native: GphotoSessionNative = Gphoto2SessionNative,
) {
    private var opened = false
    private var everOpened = false
    private var info: GphotoSessionInfo? = null
    private var cachedEnumeration: GphotoEnumeration? = null
    private var transferActive = false

    @Synchronized
    fun open(fd: Int, camlibDirectory: String, homeDirectory: String): GphotoSessionInfo {
        if (opened) {
            throw GphotoSessionException(0, "a gphoto2 camera session is already open")
        }
        if (everOpened) {
            throw GphotoSessionException(
                EXTERNAL_FD_CONSUMED,
                "libgphoto2 external fd cannot be replaced in-process; restart the app",
            )
        }
        everOpened = true
        val raw = native.open(fd, camlibDirectory, homeDirectory)
        val parsed = try {
            parseInfo(raw)
        } catch (error: GphotoSessionException) {
            // Native open succeeded but its frame was unusable; release the camera before
            // surfacing the typed failure so a malformed frame cannot leak a live session.
            runCatching { native.close() }
            throw error
        }
        info = parsed
        cachedEnumeration = null
        opened = true
        return parsed
    }

    @Synchronized
    fun describe(): GphotoSessionInfo? = info

    /**
     * Walks every storage, or `/` when upstream reports no storage, and returns a fresh view.
     *
     * `refresh = false` only reuses this session's last snapshot; `true` always asks the native
     * library again. The native side invalidates libgphoto2's frontend folder cache before it
     * walks, because that cache otherwise hides photos taken after the session opened.
     */
    @Synchronized
    fun enumerate(refresh: Boolean = true): GphotoEnumeration {
        requireOpen()
        rejectNestedCall()
        if (!refresh) {
            cachedEnumeration?.let { return it }
        }
        val parsed = GphotoFileFrameParser.parseEnumeration(native.enumerate(refresh))
        cachedEnumeration = parsed
        return parsed
    }

    /**
     * Streams one original into the caller's staging file.
     *
     * The native side opens the target with `O_CREAT|O_EXCL|O_NOFOLLOW`, writes through a file
     * descriptor and removes the partial file on failure or cancellation. The Kotlin side only
     * validates the request and maps the typed frame.
     */
    @Synchronized
    fun download(
        request: GphotoDownloadRequest,
        listener: GphotoTransferListener? = null,
    ): GphotoDownloadResult {
        requireOpen()
        rejectNestedCall()
        validate(request)
        transferActive = true
        return try {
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
     * Closes the native session and returns a native close error, if any.
     *
     * The Android fd is released by the caller after this returns, even on error.
     */
    @Synchronized
    fun close(): String? {
        if (!opened) return null
        opened = false
        info = null
        cachedEnumeration = null
        val lines = frameLines(native.close())
        if (lines.firstOrNull() == "OK") return null
        return errorFrom(lines).message
    }

    private fun parseInfo(raw: String): GphotoSessionInfo {
        val lines = frameLines(raw)
        if (lines.firstOrNull() != "OK") {
            throw errorFrom(lines)
        }
        val fields = lines.drop(1).mapNotNull { line ->
            val separator = line.indexOf('=')
            if (separator <= 0) null else line.substring(0, separator) to line.substring(separator + 1)
        }
        val model = fields.singleValue("model")?.takeIf { it.isNotBlank() }
            ?: throw GphotoSessionException(0, "native session frame omitted the camera model")
        val storageSupported = fields.singleValue("storage_supported")?.toIntOrNull() ?: 0
        val storages = fields.filter { it.first == "storage" }.map { parseStorage(it.second) }
        if (storageSupported == 0 && storages.isNotEmpty()) {
            throw GphotoSessionException(0, "native session reported storages while storage is unsupported")
        }
        return GphotoSessionInfo(model = model, storages = storages)
    }

    private fun parseStorage(value: String): GphotoStorageInfo {
        // v1 frames had five fields; the base directory is appended so parsers stay tolerant.
        val parts = value.split('|')
        if (parts.size != 5 && parts.size != 6) {
            throw GphotoSessionException(0, "native session returned a malformed storage row")
        }
        val readOnly = when (parts[2]) {
            "0" -> false
            "1" -> true
            else -> throw GphotoSessionException(0, "native session returned an invalid storage access flag")
        }
        val capacity = parts[3].toLongOrNull()?.takeIf { it >= 0 }
            ?: throw GphotoSessionException(0, "native session returned an invalid storage capacity")
        val free = parts[4].toLongOrNull()?.takeIf { it >= 0 }
            ?: throw GphotoSessionException(0, "native session returned an invalid free-space value")
        return GphotoStorageInfo(
            label = parts[0],
            description = parts[1],
            readOnly = readOnly,
            capacityKb = capacity,
            freeKb = free,
            baseDirectory = parts.getOrNull(5).orEmpty(),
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

    private fun frameLines(raw: String): List<String> =
        raw.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()

    private fun List<Pair<String, String>>.singleValue(name: String): String? {
        val matches = filter { it.first == name }
        return if (matches.size == 1) matches.single().second else null
    }

    private companion object {
        const val EXTERNAL_FD_CONSUMED = -1000
    }
}
