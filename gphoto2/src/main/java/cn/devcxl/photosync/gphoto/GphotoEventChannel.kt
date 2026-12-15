package cn.devcxl.photosync.gphoto

/**
 * Internal frame reader for the session-scoped event lease.
 *
 * There is no public channel and no public factory: the only production path is
 * [GphotoSessionRuntime.startEventSession], which binds the lease to a consumer that enforces
 * policy, capability and staging before calling [awaitEvent].
 *
 * [awaitEvent] passes its timeout to `gp_camera_wait_for_event`. That value bounds only the
 * wait: upstream may transfer a capture object into its virtual filesystem and, on Canon EOS,
 * may change the camera mode before returning. It is not an upper bound on the whole call.
 */
internal class GphotoEventChannel private constructor(
    private val lease: GphotoEventLease,
) {
    /**
     * Reads one native event frame while holding the session's native monitor.
     *
     * @throws GphotoEventException when the lease is no longer active, the driver reports a
     *   failure, or a frame is malformed.
     */
    fun awaitEvent(timeoutMs: Int = DEFAULT_TIMEOUT_MS): GphotoCameraEvent {
        require(timeoutMs in 0..MAX_TIMEOUT_MS) {
            "event wait timeout must be between 0 and $MAX_TIMEOUT_MS ms"
        }
        return lease.withNativeLock {
            if (!lease.isActive()) {
                throw GphotoEventException(SESSION_INACTIVE, "camera session is no longer active")
            }
            parse(lease.waitForEvent(timeoutMs))
        }
    }

    private fun parse(raw: String): GphotoCameraEvent {
        val lines = raw.split('\n')
            .map { it.trimEnd('\r') }
            .filter { it.isNotEmpty() }
        val status = lines.firstOrNull()
            ?: throw GphotoEventException(0, "native event frame has no status line")
        if (status == "ERROR") {
            throw errorFrom(lines)
        }
        if (status != "OK") {
            throw GphotoEventException(0, "native event frame has an invalid status line")
        }

        val fields = fieldsFrom(lines.drop(1))
        val type = fields.singleValue("type")?.takeIf { it.isNotEmpty() }
            ?: throw GphotoEventException(0, "native event frame omitted a usable type")
        return when (type) {
            "timeout" -> pathlessEvent(GphotoEventType.TIMEOUT, fields)
            "capture_complete" -> pathlessEvent(GphotoEventType.CAPTURE_COMPLETE, fields)
            "unknown" -> unknownEvent(fields)
            "file_added" -> filePathEvent(GphotoEventType.FILE_ADDED, fields)
            "folder_added" -> folderEvent(fields)
            "file_changed" -> filePathEvent(GphotoEventType.FILE_CHANGED, fields)
            else -> throw GphotoEventException(0, "native event frame returned an unknown type '$type'")
        }
    }

    private fun pathlessEvent(
        type: GphotoEventType,
        fields: List<Pair<String, String>>,
    ): GphotoCameraEvent {
        val unexpected = PATH_FIELDS.firstOrNull { name -> fields.any { it.first == name } }
        if (unexpected != null) {
            throw GphotoEventException(
                0,
                "native ${type.name.lowercase()} event must not carry '$unexpected'",
            )
        }
        return GphotoCameraEvent(
            type = type,
            objectScope = GphotoObjectScope.NONE,
            folderBytes = EMPTY_BYTES,
            nameBytes = EMPTY_BYTES,
            detailBytes = null,
        )
    }

    private fun unknownEvent(fields: List<Pair<String, String>>): GphotoCameraEvent {
        val unexpected = PATH_FIELDS.firstOrNull { name ->
            name != "detail_hex" && fields.any { it.first == name }
        }
        if (unexpected != null) {
            throw GphotoEventException(0, "native unknown event must not carry '$unexpected'")
        }
        val detail = fields.singleValue("detail_hex")?.let { decodeHex(it, "detail_hex") }
        return GphotoCameraEvent(
            type = GphotoEventType.UNKNOWN,
            objectScope = GphotoObjectScope.NONE,
            folderBytes = EMPTY_BYTES,
            nameBytes = EMPTY_BYTES,
            detailBytes = detail,
        )
    }

    /**
     * Folder events carry a path but never a transient capture photo.
     *
     * A root folder is still a folder; treating it as a transient photo would let a camera
     * folder announcement reach the transient staging/ingest path.
     */
    private fun folderEvent(fields: List<Pair<String, String>>): GphotoCameraEvent {
        if (fields.any { it.first == "detail_hex" }) {
            throw GphotoEventException(0, "native folder event must not carry 'detail_hex'")
        }
        val folder = decodeHex(
            fields.singleValue("folder_hex")
                ?: throw GphotoEventException(0, "native event frame omitted 'folder_hex'"),
            "folder_hex",
        )
        val name = decodeHex(
            fields.singleValue("name_hex")
                ?: throw GphotoEventException(0, "native event frame omitted 'name_hex'"),
            "name_hex",
        )
        requireNonEmptyPath(folder, name)
        return GphotoCameraEvent(
            type = GphotoEventType.FOLDER_ADDED,
            objectScope = GphotoObjectScope.NONE,
            folderBytes = folder,
            nameBytes = name,
            detailBytes = null,
        )
    }

    private fun filePathEvent(
        type: GphotoEventType,
        fields: List<Pair<String, String>>,
    ): GphotoCameraEvent {
        val kind = fields.singleValue("kind")
            ?: throw GphotoEventException(0, "native event frame omitted 'kind'")
        val scope = when (kind) {
            "storage" -> GphotoObjectScope.STORAGE
            "transient" -> GphotoObjectScope.TRANSIENT
            else -> throw GphotoEventException(0, "native event frame returned an unknown kind '$kind'")
        }
        if (fields.any { it.first == "detail_hex" }) {
            throw GphotoEventException(0, "native path event must not carry 'detail_hex'")
        }
        val folder = decodeHex(
            fields.singleValue("folder_hex")
                ?: throw GphotoEventException(0, "native event frame omitted 'folder_hex'"),
            "folder_hex",
        )
        val name = decodeHex(
            fields.singleValue("name_hex")
                ?: throw GphotoEventException(0, "native event frame omitted 'name_hex'"),
            "name_hex",
        )
        requireNonEmptyPath(folder, name)

        val isRootFolder = folder.size == 1 && folder[0] == '/'.code.toByte()
        if (scope == GphotoObjectScope.STORAGE && isRootFolder) {
            throw GphotoEventException(
                0,
                "native event marked a root-folder transient object as 'storage'",
            )
        }
        if (scope == GphotoObjectScope.TRANSIENT && !isRootFolder) {
            throw GphotoEventException(
                0,
                "native event marked a non-root object as 'transient'; only the '/' root is transient",
            )
        }
        return GphotoCameraEvent(
            type = type,
            objectScope = scope,
            folderBytes = folder,
            nameBytes = name,
            detailBytes = null,
        )
    }

    /**
     * Upstream builds path events through `add_object_to_fs_and_path` or explicitly sets
     * folder `/` plus a non-empty camera name. An empty component is not a root/transient
     * signal, so reject it instead of guessing.
     */
    private fun requireNonEmptyPath(folder: ByteArray, name: ByteArray) {
        if (folder.isEmpty()) {
            throw GphotoEventException(0, "native event frame returned an empty 'folder_hex'")
        }
        if (name.isEmpty()) {
            throw GphotoEventException(0, "native event frame returned an empty 'name_hex'")
        }
    }

    private fun fieldsFrom(lines: List<String>): List<Pair<String, String>> =
        lines.mapNotNull { line ->
            val separator = line.indexOf('=')
            if (separator <= 0) null else line.substring(0, separator) to line.substring(separator + 1)
        }

    private fun List<Pair<String, String>>.singleValue(name: String): String? {
        val matches = filter { it.first == name }
        if (matches.size > 1) {
            throw GphotoEventException(0, "native event frame repeated '$name'")
        }
        return matches.firstOrNull()?.second
    }

    private fun decodeHex(value: String, field: String): ByteArray {
        if (value.length % 2 != 0) {
            throw GphotoEventException(0, "native event field '$field' is not valid hex")
        }
        val bytes = ByteArray(value.length / 2)
        for (index in bytes.indices) {
            val high = hexDigit(value[index * 2])
            val low = hexDigit(value[index * 2 + 1])
            if (high < 0 || low < 0) {
                throw GphotoEventException(0, "native event field '$field' is not valid hex")
            }
            bytes[index] = ((high shl 4) or low).toByte()
        }
        return bytes
    }

    private fun hexDigit(value: Char): Int = when (value) {
        in '0'..'9' -> value - '0'
        in 'a'..'f' -> value - 'a' + 10
        in 'A'..'F' -> value - 'A' + 10
        else -> -1
    }

    private fun errorFrom(lines: List<String>): GphotoEventException {
        val code = lines.firstOrNull { it.startsWith("code=") }
            ?.removePrefix("code=")
            ?.toIntOrNull()
            ?: 0
        val reason = lines.firstOrNull { it.startsWith("reason=") }
            ?.removePrefix("reason=")
            ?.takeIf { it.isNotEmpty() }
            ?: "native gphoto2 event read failed"
        return GphotoEventException(code, reason)
    }

    companion object {
        /** Default event poll: short enough to keep a serial queue responsive. */
        const val DEFAULT_TIMEOUT_MS: Int = 1_000

        /** Upper bound for the wait parameter; it does not bound implicit transfer or mode change. */
        const val MAX_TIMEOUT_MS: Int = 30_000

        /** Native/session result: the active session no longer owns the camera. */
        const val SESSION_INACTIVE: Int = -1001

        /** Internal-only construction; there is no public channel or bare-wait entry. */
        internal fun create(lease: GphotoEventLease): GphotoEventChannel =
            GphotoEventChannel(lease)

        private val EMPTY_BYTES = ByteArray(0)
        private val PATH_FIELDS = listOf("kind", "folder_hex", "name_hex", "detail_hex")
    }
}
