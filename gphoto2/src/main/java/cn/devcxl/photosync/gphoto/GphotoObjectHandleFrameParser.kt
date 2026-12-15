package cn.devcxl.photosync.gphoto

/**
 * Parses the versioned object-handle frame emitted by `gphoto2_session.c`.
 *
 * The native side percent-encodes folder/name bytes, so separators in camera text cannot
 * split a row. The 32-bit handle is parsed as an unsigned value and never hashed or derived
 * from a path.
 */
internal object GphotoObjectHandleFrameParser {

    fun parse(raw: String): GphotoObjectHandleListing {
        val lines = raw.lineSequence().map { it.trimEnd('\r') }.filter { it.isNotEmpty() }.toList()
        when (lines.firstOrNull()) {
            "UNSUPPORTED" -> throw GphotoObjectHandlesUnavailableException(
                lines.firstOrNull { it.startsWith("reason=") }
                    ?.removePrefix("reason=")
                    ?.takeIf { it.isNotEmpty() }
                    ?: "libgphoto2 object-handle extension is unavailable",
            )
            "OK" -> Unit
            "ERROR" -> throw errorFrom(lines)
            else -> throw malformed("object-handle frame has no OK, UNSUPPORTED or ERROR status")
        }

        val scalars = mutableMapOf<String, String>()
        val objects = mutableListOf<GphotoObjectHandle>()
        for (line in lines.drop(1)) {
            val separator = line.indexOf('=')
            if (separator <= 0) throw malformed("malformed object-handle field '$line'")
            val name = line.substring(0, separator)
            val value = line.substring(separator + 1)
            if (name == "object") {
                objects += parseObject(value)
            } else {
                if (scalars.put(name, value) != null) {
                    throw malformed("duplicate object-handle field '$name'")
                }
            }
        }

        val apiVersion = scalarInt(scalars, "api_version")
        if (apiVersion != 1) {
            throw malformed("unsupported object-handle API version '$apiVersion'")
        }
        val complete = when (val value = scalar(scalars, "complete")) {
            "0" -> false
            "1" -> true
            else -> throw malformed("invalid complete flag '$value'")
        }
        val count = scalarInt(scalars, "count")
        if (count != objects.size) {
            throw malformed("object-handle count=$count but ${objects.size} rows were present")
        }
        val failures = scalarInt(scalars, "failures")
        val firstError = scalar(scalars, "first_error").toIntOrNull()
            ?: throw malformed("invalid first_error value")
        if (complete && failures != 0) {
            throw malformed("complete listing reported $failures failures")
        }
        val duplicate = objects.groupingBy { it.handle }.eachCount().entries.firstOrNull { it.value > 1 }
        if (duplicate != null) {
            throw malformed("duplicate object handle '${duplicate.key}'")
        }

        return GphotoObjectHandleListing(
            apiVersion = apiVersion,
            objects = objects,
            complete = complete,
            failures = failures,
            firstError = firstError,
        )
    }

    fun parseRefs(raw: String): GphotoObjectHandleRefListing {
        val lines = raw.lineSequence().map { it.trimEnd('\r') }.filter { it.isNotEmpty() }.toList()
        when (lines.firstOrNull()) {
            "UNSUPPORTED" -> throw GphotoObjectHandlesUnavailableException(
                lines.firstOrNull { it.startsWith("reason=") }
                    ?.removePrefix("reason=")
                    ?.takeIf { it.isNotEmpty() }
                    ?: "libgphoto2 lightweight object-handle extension is unavailable",
            )
            "OK" -> Unit
            "ERROR" -> throw errorFrom(lines)
            else -> throw malformed("object-handle refs frame has no OK, UNSUPPORTED or ERROR status")
        }

        val scalars = mutableMapOf<String, String>()
        val refs = mutableListOf<GphotoObjectHandleRef>()
        for (line in lines.drop(1)) {
            val separator = line.indexOf('=')
            if (separator <= 0) throw malformed("malformed object-handle ref field '$line'")
            val name = line.substring(0, separator)
            val value = line.substring(separator + 1)
            if (name == "ref") {
                refs += parseRef(value)
            } else if (scalars.put(name, value) != null) {
                throw malformed("duplicate object-handle ref field '$name'")
            }
        }
        if (scalars.keys != REFS_FIELDS) {
            throw malformed("object-handle refs fields do not match the versioned frame")
        }
        val apiVersion = scalarInt(scalars, "api_version")
        if (apiVersion != 1) {
            throw malformed("unsupported object-handle refs API version '$apiVersion'")
        }
        val complete = when (val value = scalar(scalars, "complete")) {
            "0" -> false
            "1" -> true
            else -> throw malformed("invalid complete flag '$value'")
        }
        val count = scalarInt(scalars, "count")
        if (count != refs.size) {
            throw malformed("object-handle refs count=$count but ${refs.size} rows were present")
        }
        val failures = scalarInt(scalars, "failures")
        val firstError = scalar(scalars, "first_error").toIntOrNull()
            ?: throw malformed("invalid first_error value")
        if (complete && failures != 0) {
            throw malformed("complete refs listing reported $failures failures")
        }
        val duplicate = refs.groupingBy { it.handle }.eachCount().entries.firstOrNull { it.value > 1 }
        if (duplicate != null) {
            throw malformed("duplicate object handle '${duplicate.key}'")
        }
        return GphotoObjectHandleRefListing(
            apiVersion = apiVersion,
            objects = refs,
            complete = complete,
            failures = failures,
            firstError = firstError,
        )
    }

    fun parseDetail(raw: String): GphotoObjectHandle {
        val lines = raw.lineSequence().map { it.trimEnd('\r') }.filter { it.isNotEmpty() }.toList()
        when (lines.firstOrNull()) {
            "UNSUPPORTED" -> throw GphotoObjectHandlesUnavailableException(
                lines.firstOrNull { it.startsWith("reason=") }
                    ?.removePrefix("reason=")
                    ?.takeIf { it.isNotEmpty() }
                    ?: "libgphoto2 object-handle detail is unavailable",
            )
            "OK" -> Unit
            "ERROR" -> throw errorFrom(lines)
            else -> throw malformed("object-handle detail frame has no OK, UNSUPPORTED or ERROR status")
        }
        val fields = mutableMapOf<String, String>()
        for (line in lines.drop(1)) {
            val separator = line.indexOf('=')
            if (separator <= 0) throw malformed("malformed object-handle detail field '$line'")
            val name = line.substring(0, separator)
            if (fields.put(name, line.substring(separator + 1)) != null) {
                throw malformed("duplicate object-handle detail field '$name'")
            }
        }
        val keys = fields.keys
        if (!keys.containsAll(DETAIL_REQUIRED_FIELDS) ||
            !DETAIL_FIELDS.containsAll(keys) ||
            keys.any { it != "protection_status" && it !in DETAIL_REQUIRED_FIELDS }
        ) {
            throw malformed("object-handle detail fields do not match the versioned frame")
        }
        if (scalarInt(fields, "api_version") != 1) {
            throw malformed("unsupported object-handle detail API version '${fields["api_version"]}'")
        }
        val handle = scalar(fields, "handle").toUnsigned32("handle")
        val storageId = scalar(fields, "storage_id").toUnsigned32("storage_id")
        if (handle == 0L || handle == 0xFFFF_FFFFL ||
            storageId == 0L || storageId == 0xFFFF_FFFFL) {
            throw malformed("object-handle detail carries a reserved handle or storage id")
        }
        val objectFormat = scalar(fields, "object_format").toIntOrNull()
            ?.takeIf { it in 0..0xFFFF }
            ?: throw malformed("invalid object_format '${fields["object_format"]}'")
        val flags = scalar(fields, "flags").toUnsigned32("flags")
        val size = scalar(fields, "size").toLongOrNull()?.takeIf { it >= 0 }
            ?: throw malformed("invalid object size '${fields["size"]}'")
        val mtime = scalar(fields, "mtime").toLongOrNull()
            ?: throw malformed("invalid object mtime '${fields["mtime"]}'")
        val protectionStatus = fields["protection_status"]?.let { value ->
            value.toIntOrNull()?.takeIf { it in 0..0xFFFF }
                ?: throw malformed("invalid object protection status '$value'")
        } ?: 0
        val folderHex = scalar(fields, "folder_hex")
        val nameHex = scalar(fields, "name_hex")
        val folder = decodeText(folderHex.hexBytes("folder_hex"), "folder")
        val name = decodeText(nameHex.hexBytes("name_hex"), "name")
        if (!folder.startsWith('/') || folder.indexOf('\u0000') >= 0) {
            throw malformed("object-handle detail returned an invalid folder")
        }
        if (name.isBlank() || name == "." || name == ".." ||
            name.indexOf('\u0000') >= 0 || name.any { it == '/' || it == '\\' }) {
            throw malformed("object-handle detail returned an invalid name")
        }
        return GphotoObjectHandle(
            handle = handle,
            storageId = storageId,
            objectFormat = objectFormat,
            flags = flags,
            sizeBytes = size,
            modifiedEpochSeconds = mtime,
            folder = folder,
            name = name,
            folderHex = folderHex,
            nameHex = nameHex,
            protectionStatus = protectionStatus,
        )
    }

    fun parseDeleteResult(raw: String): GphotoObjectDeleteResult {
        val lines = raw.lineSequence().map { it.trimEnd('\r') }.filter { it.isNotEmpty() }.toList()
        when (lines.firstOrNull()) {
            "UNSUPPORTED" -> throw GphotoObjectHandlesUnavailableException(
                lines.firstOrNull { it.startsWith("reason=") }
                    ?.removePrefix("reason=")
                    ?.takeIf { it.isNotEmpty() }
                    ?: "libgphoto2 exact-handle delete is unavailable",
            )
            "OK" -> Unit
            "ERROR" -> throw errorFrom(lines)
            else -> throw malformed("object-handle delete frame has no OK, UNSUPPORTED or ERROR status")
        }
        val fields = mutableMapOf<String, String>()
        for (line in lines.drop(1)) {
            val separator = line.indexOf('=')
            if (separator <= 0) throw malformed("malformed object-handle delete field '$line'")
            val name = line.substring(0, separator)
            if (fields.put(name, line.substring(separator + 1)) != null) {
                throw malformed("duplicate object-handle delete field '$name'")
            }
        }
        val resultName = scalar(fields, "result")
        val expectedKeys = if (resultName == "unknown" && "code" in fields) {
            setOf("result", "code")
        } else {
            setOf("result")
        }
        if (fields.keys != expectedKeys) {
            throw malformed("object-handle delete fields do not match the versioned frame")
        }
        if ("code" in fields && fields["code"]?.toIntOrNull() == null) {
            throw malformed("invalid object-handle delete code '${fields["code"]}'")
        }
        return when (resultName) {
            "deleted" -> GphotoObjectDeleteResult.DELETED
            "not_found" -> GphotoObjectDeleteResult.NOT_FOUND
            "protected" -> GphotoObjectDeleteResult.PROTECTED
            "read_only" -> GphotoObjectDeleteResult.READ_ONLY
            "not_supported" -> GphotoObjectDeleteResult.NOT_SUPPORTED
            "unknown" -> GphotoObjectDeleteResult.UNKNOWN
            "identity_mismatch" -> GphotoObjectDeleteResult.IDENTITY_MISMATCH
            "folder" -> GphotoObjectDeleteResult.FOLDER
            else -> throw malformed("unknown object-handle delete result '$resultName'")
        }
    }

    private fun parseRef(value: String): GphotoObjectHandleRef {
        val parts = value.split('|')
        if (parts.size != 2) throw malformed("malformed object-handle ref row '$value'")
        return GphotoObjectHandleRef(
            handle = parts[0].toUnsigned32("handle"),
            storageId = parts[1].toUnsigned32("storage_id"),
        )
    }

    private fun parseObject(value: String): GphotoObjectHandle {
        val parts = value.split('|')
        if (parts.size != 8) throw malformed("malformed object-handle row '$value'")
        return GphotoObjectHandle(
            handle = parts[0].toUnsigned32("handle"),
            storageId = parts[1].toUnsigned32("storage_id"),
            objectFormat = parts[2].toIntOrNull()?.takeIf { it in 0..0xFFFF }
                ?: throw malformed("invalid object_format '${parts[2]}'"),
            flags = parts[3].toUnsigned32("flags"),
            sizeBytes = parts[4].toLongOrNull()?.takeIf { it >= 0 }
                ?: throw malformed("invalid object size '${parts[4]}'"),
            modifiedEpochSeconds = parts[5].toLongOrNull()
                ?: throw malformed("invalid object mtime '${parts[5]}'"),
            folder = decodeText(parts[6].hexBytes("folder"), "folder"),
            name = decodeText(parts[7].hexBytes("name"), "name"),
            folderHex = parts[6],
            nameHex = parts[7],
        )
    }

    private fun String.toUnsigned32(name: String): Long =
        toLongOrNull()?.takeIf { it in 0..0xFFFF_FFFFL }
            ?: throw malformed("invalid $name '$this'")

    private fun scalar(fields: Map<String, String>, name: String): String =
        fields[name] ?: throw malformed("object-handle frame omitted '$name'")

    private fun scalarInt(fields: Map<String, String>, name: String): Int =
        scalar(fields, name).toIntOrNull()?.takeIf { it >= 0 }
            ?: throw malformed("invalid $name '${fields[name]}'")

    private fun errorFrom(lines: List<String>): GphotoSessionException {
        val code = lines.firstOrNull { it.startsWith("code=") }
            ?.removePrefix("code=")
            ?.toIntOrNull()
            ?: 0
        val reason = lines.firstOrNull { it.startsWith("reason=") }
            ?.removePrefix("reason=")
            ?.takeIf { it.isNotEmpty() }
            ?: "native object-handle listing failed"
        return GphotoSessionException(code, reason)
    }

    private fun String.hexBytes(field: String): ByteArray {
        if (length % 2 != 0) throw malformed("odd-length hex $field")
        return ByteArray(length / 2) { index ->
            ((nibble(this[index * 2]) shl 4) or nibble(this[index * 2 + 1])).toByte()
        }
    }

    private fun nibble(value: Char): Int = when (value) {
        in '0'..'9' -> value - '0'
        in 'a'..'f' -> value - 'a' + 10
        in 'A'..'F' -> value - 'A' + 10
        else -> throw malformed("invalid hex digit '$value'")
    }

    private fun decodeText(bytes: ByteArray, field: String): String {
        val text = bytes.toString(Charsets.UTF_8)
        if (!text.toByteArray(Charsets.UTF_8).contentEquals(bytes)) {
            throw malformed("object $field is not valid UTF-8")
        }
        return text
    }

    private fun malformed(message: String) = GphotoSessionException(0, message)

    private val REFS_FIELDS = setOf(
        "api_version",
        "complete",
        "count",
        "failures",
        "first_error",
    )

    private val DETAIL_REQUIRED_FIELDS = setOf(
        "api_version",
        "handle",
        "storage_id",
        "object_format",
        "flags",
        "size",
        "mtime",
        "folder_hex",
        "name_hex",
    )

    private val DETAIL_FIELDS = DETAIL_REQUIRED_FIELDS + "protection_status"
}
