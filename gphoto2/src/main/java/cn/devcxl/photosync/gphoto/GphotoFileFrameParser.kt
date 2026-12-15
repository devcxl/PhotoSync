package cn.devcxl.photosync.gphoto

import java.io.ByteArrayOutputStream

/**
 * Parses the line protocol emitted by `gphoto2_session.c`.
 *
 * The native side percent-encodes every free-form field, so a `|` or newline in a camera
 * file name can never split a row. Unknown rows and truncated rows fail loudly instead of
 * being skipped: an enumeration that silently drops a storage is indistinguishable from an
 * empty storage.
 */
internal object GphotoFileFrameParser {

    fun parseEnumeration(raw: String): GphotoEnumeration {
        val lines = frameLines(raw)
        requireOk(lines, "enumeration")
        var declaredComplete = false
        var usedRootFallback = false
        val storages = mutableMapOf<Int, StorageRow>()
        val fileRows = mutableListOf<FileRow>()
        val failures = mutableListOf<GphotoEnumerationFailure>()

        for (line in lines.drop(1)) {
            when {
                line.startsWith("complete=") -> {
                    declaredComplete = parseFlag(line.removePrefix("complete="), "complete")
                }
                line.startsWith("root_fallback=") -> {
                    usedRootFallback = parseFlag(line.removePrefix("root_fallback="), "root_fallback")
                }
                line.startsWith("storage=") -> {
                    val storage = parseStorage(line.removePrefix("storage="))
                    storages[storage.index] = storage
                }
                line.startsWith("file=") -> fileRows += parseFile(line.removePrefix("file="))
                line.startsWith("failure=") -> failures += parseFailure(line.removePrefix("failure="))
                else -> throw malformed("unknown enumeration row '$line'")
            }
        }

        val entries = fileRows.map { row ->
            GphotoFileEntry(
                storageIndex = row.storageIndex,
                storageLabel = row.storageIndex?.let { storages[it]?.label },
                storageBaseDirectory = row.storageIndex?.let { storages[it]?.baseDirectory },
                folder = row.folder,
                name = row.name,
                sizeBytes = row.sizeBytes,
                modifiedEpochSeconds = row.modifiedEpochSeconds,
                mimeType = row.mimeType,
                identity = GphotoObjectIdentity.Unknown(
                    GphotoIdentityUnknownReason.NO_STABLE_OBJECT_IDENTIFIER,
                ),
            )
        }

        return GphotoEnumeration(
            entries = entries,
            failures = failures,
            // A frame that claims success while carrying failures would hide a partial walk.
            complete = declaredComplete && failures.isEmpty(),
            usedRootFallback = usedRootFallback,
        )
    }

    fun parseDownload(raw: String): GphotoDownloadResult {
        val lines = frameLines(raw)
        return when (lines.firstOrNull()) {
            "OK" -> {
                val fields = keyValues(lines.drop(1), "download")
                GphotoDownloadResult.Success(
                    bytesWritten = requireLong(fields, "bytes", "download"),
                    totalBytes = optionalLong(fields, "total")?.takeIf { it > 0 },
                )
            }
            "CANCELLED" -> {
                val fields = keyValues(lines.drop(1), "cancelled download")
                GphotoDownloadResult.Cancelled(
                    bytesWritten = requireLong(fields, "bytes", "cancelled download"),
                    stagingFileRemoved = fields["cleanup"] != "failed",
                )
            }
            "ERROR" -> {
                val fields = keyValues(lines.drop(1), "download error")
                GphotoDownloadResult.Failure(
                    code = fields["code"]?.toIntOrNull() ?: 0,
                    message = fields["reason"]?.takeIf { it.isNotEmpty() } ?: "native download failed",
                    bytesWritten = optionalLong(fields, "bytes") ?: 0,
                    stagingFileRemoved = fields["cleanup"] != "failed",
                    kind = parseFailureKind(fields["kind"]),
                )
            }
            else -> throw malformed("download frame has no OK, CANCELLED or ERROR status")
        }
    }

    private fun parseFailureKind(value: String?): GphotoDownloadFailureKind = when (value) {
        null, "" -> GphotoDownloadFailureKind.OTHER
        "busy" -> GphotoDownloadFailureKind.BUSY
        "missing" -> GphotoDownloadFailureKind.MISSING
        "link_lost" -> GphotoDownloadFailureKind.LINK_LOST
        "local_io" -> GphotoDownloadFailureKind.LOCAL_IO
        "cancelled" -> GphotoDownloadFailureKind.CANCELLED
        "other" -> GphotoDownloadFailureKind.OTHER
        else -> throw malformed("unknown download failure kind '$value'")
    }

    private fun parseStorage(payload: String): StorageRow {
        val parts = payload.split('|')
        if (parts.size != 3) {
            throw malformed("malformed storage row '$payload'")
        }
        val index = parts[0].toIntOrNull()?.takeIf { it >= 0 }
            ?: throw malformed("invalid storage index '${parts[0]}'")
        return StorageRow(
            index = index,
            label = decodeField(parts[1]),
            baseDirectory = decodeField(parts[2]),
        )
    }

    private fun parseFile(payload: String): FileRow {
        val parts = payload.split('|')
        if (parts.size != 6) {
            throw malformed("malformed file row '$payload'")
        }
        return FileRow(
            storageIndex = parseIndex(parts[0], "file"),
            folder = decodeField(parts[1]),
            name = decodeField(parts[2]),
            sizeBytes = optionalLong(parts[3], "file size"),
            modifiedEpochSeconds = optionalLong(parts[4], "file mtime"),
            mimeType = decodeField(parts[5]).takeIf { it.isNotEmpty() },
        )
    }

    private fun parseFailure(payload: String): GphotoEnumerationFailure {
        val parts = payload.split('|')
        if (parts.size != 6) {
            throw malformed("malformed failure row '$payload'")
        }
        return GphotoEnumerationFailure(
            stage = when (parts[0]) {
                "storage_root" -> GphotoEnumerationStage.STORAGE_ROOT
                "folder_files" -> GphotoEnumerationStage.FOLDER_FILES
                "folder_folders" -> GphotoEnumerationStage.FOLDER_FOLDERS
                "file_info" -> GphotoEnumerationStage.FILE_INFO
                "refresh" -> GphotoEnumerationStage.REFRESH
                else -> throw malformed("unknown failure stage '${parts[0]}'")
            },
            storageIndex = parseIndex(parts[1], "failure"),
            folder = decodeField(parts[2]),
            fileName = decodeField(parts[3]).takeIf { it.isNotEmpty() },
            code = parts[4].toIntOrNull() ?: throw malformed("invalid failure code '${parts[4]}'"),
            message = decodeField(parts[5]).takeIf { it.isNotEmpty() } ?: "native enumeration failed",
        )
    }

    private fun frameLines(raw: String): List<String> =
        // Only strip the CR of CRLF: camera file names may legitimately end in a space.
        raw.lineSequence().map { it.trimEnd('\r') }.filter { it.isNotEmpty() }.toList()

    private fun requireOk(lines: List<String>, operation: String) {
        when (lines.firstOrNull()) {
            "OK" -> Unit
            "ERROR" -> throw errorFrom(lines)
            "REFRESH_UNAVAILABLE" -> throw refreshUnavailableFrom(lines)
            else -> throw malformed("$operation frame has no OK or ERROR status")
        }
    }

    private fun refreshUnavailableFrom(lines: List<String>): GphotoRefreshUnavailableException {
        val reason = lines.firstOrNull { it.startsWith("reason=") }
            ?.removePrefix("reason=")
            ?.takeIf { it.isNotEmpty() }
            ?: "native refresh is unavailable"
        return GphotoRefreshUnavailableException(reason)
    }

    private fun errorFrom(lines: List<String>): GphotoSessionException {
        val fields = keyValues(lines.drop(1), "error")
        return GphotoSessionException(
            code = fields["code"]?.toIntOrNull() ?: 0,
            message = fields["reason"]?.takeIf { it.isNotEmpty() } ?: "native gphoto2 call failed",
        )
    }

    private fun keyValues(lines: List<String>, scope: String): Map<String, String> {
        val values = mutableMapOf<String, String>()
        for (line in lines) {
            val separator = line.indexOf('=')
            if (separator <= 0) {
                throw malformed("malformed $scope field '$line'")
            }
            val name = line.substring(0, separator)
            if (values.put(name, line.substring(separator + 1)) != null) {
                throw malformed("duplicate $scope field '$name'")
            }
        }
        return values
    }

    private fun parseFlag(value: String, name: String): Boolean = when (value) {
        "0" -> false
        "1" -> true
        else -> throw malformed("invalid $name flag '$value'")
    }

    private fun parseIndex(value: String, scope: String): Int? {
        val parsed = value.toIntOrNull() ?: throw malformed("invalid $scope storage index '$value'")
        return parsed.takeIf { it >= 0 }
    }

    private fun requireLong(fields: Map<String, String>, name: String, scope: String): Long =
        optionalLong(fields[name], name) ?: throw malformed("$scope frame omitted '$name'")

    private fun optionalLong(fields: Map<String, String>, name: String): Long? =
        optionalLong(fields[name], name)

    private fun optionalLong(value: String?, name: String): Long? {
        if (value.isNullOrEmpty()) return null
        return value.toLongOrNull()?.takeIf { it >= 0 }
            ?: throw malformed("invalid $name '$value'")
    }

    private fun decodeField(value: String): String {
        if ('%' !in value) return value
        val source = value.toByteArray(Charsets.UTF_8)
        val decoded = ByteArrayOutputStream(source.size)
        var index = 0
        while (index < source.size) {
            val current = source[index]
            if (current == '%'.code.toByte()) {
                if (index + 2 >= source.size) {
                    throw malformed("truncated percent escape in '$value'")
                }
                decoded.write((hex(source[index + 1]) shl 4) or hex(source[index + 2]))
                index += 3
            } else {
                decoded.write(current.toInt())
                index += 1
            }
        }
        return decoded.toString(Charsets.UTF_8.name())
    }

    private fun hex(value: Byte): Int = when (value.toInt().toChar()) {
        in '0'..'9' -> value.toInt() - '0'.code
        in 'a'..'f' -> value.toInt() - 'a'.code + 10
        in 'A'..'F' -> value.toInt() - 'A'.code + 10
        else -> throw malformed("invalid percent escape in field")
    }

    private fun malformed(message: String) = GphotoSessionException(0, message)

    private data class StorageRow(
        val index: Int,
        val label: String,
        val baseDirectory: String,
    )

    private data class FileRow(
        val storageIndex: Int?,
        val folder: String,
        val name: String,
        val sizeBytes: Long?,
        val modifiedEpochSeconds: Long?,
        val mimeType: String?,
    )
}
