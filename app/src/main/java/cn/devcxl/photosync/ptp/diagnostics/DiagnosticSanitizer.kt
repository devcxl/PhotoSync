package cn.devcxl.photosync.ptp.diagnostics

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

/**
 * Provides and rotates the installation-scoped random salt used for irreversible serial-number
 * fingerprinting in diagnostic reports.
 */
interface DiagnosticSaltStore {

    /** Returns the active hex salt, creating one lazily if absent. */
    fun getSalt(): String

    /** Generates, persists and returns a fresh hex salt to unlink future reports from past ones. */
    fun rotateSalt(): String
}

/** Pure-JVM salt store backed by memory, intended for unit tests. */
class InMemoryDiagnosticSaltStore(
    initialSalt: String = generateDiagnosticSalt()
) : DiagnosticSaltStore {

    @Volatile
    private var currentSalt: String = initialSalt

    override fun getSalt(): String = currentSalt

    override fun rotateSalt(): String {
        val next = generateDiagnosticSalt()
        currentSalt = next
        return next
    }
}

/** Generates a 128-bit random lowercase hex salt. */
internal fun generateDiagnosticSalt(random: SecureRandom = SecureRandom()): String {
    val bytes = ByteArray(SALT_BYTES)
    random.nextBytes(bytes)
    return bytes.joinToString(separator = "") { "%02x".format(Locale.US, it.toInt() and 0xFF) }
}

private const val SALT_BYTES = 16

/**
 * Mandatory sanitize-on-write gate for USB/PTP diagnostic output.
 *
 * Strips local filesystem paths, collapses control characters, reduces camera object names to safe
 * lowercase extensions, and replaces raw hardware serial numbers with salted 8-hex-char SHA-256
 * fingerprints. Pure hexadecimal code lists (such as `DeviceInfo` operation/property tables) bypass
 * the free-text 240-char cap so real cameras with 100+ opcodes are never truncated.
 */
class DiagnosticSanitizer(
    private val saltStore: DiagnosticSaltStore
) {

    /**
     * Converts a hardware serial number into an irreversible installation-scoped short fingerprint
     * (`sn#<8hex>`), or `"absent"` when blank/null.
     */
    fun fingerprintSerial(serial: String?): String {
        val trimmed = serial?.trim().orEmpty()
        if (trimmed.isEmpty()) return SERIAL_ABSENT
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("${saltStore.getSalt()}:$trimmed".toByteArray(Charsets.UTF_8))
        val prefix = buildString(FINGERPRINT_HEX_LENGTH) {
            for (index in 0 until FINGERPRINT_BYTES) {
                append("%02x".format(Locale.US, digest[index].toInt() and 0xFF))
            }
        }
        return "sn#$prefix"
    }

    /** Formats the serial token for a USB device according to whether permission is held. */
    fun formatSerialToken(hasPermission: Boolean, serial: String?): String =
        if (!hasPermission) SERIAL_UNPRIVILEGED else fingerprintSerial(serial)

    /**
     * Normalizes Linux USB bus paths (`/dev/bus/usb/001/002` -> `usb/001/002`) while redacting any
     * non-USB filesystem path.
     */
    fun sanitizeUsbBusName(deviceName: String?): String {
        val trimmed = deviceName?.trim().orEmpty()
        if (trimmed.isEmpty()) return VALUE_UNKNOWN
        val match = USB_BUS_PATH_REGEX.matchEntire(trimmed)
        if (match != null) {
            return "usb/${match.groupValues[1]}/${match.groupValues[2]}"
        }
        return sanitizePathText(trimmed)
    }

    /**
     * Extracts only the safe lowercase file extension (e.g. `.arw`, `.jpg`) from a camera object
     * filename so the stem is never logged. Returns `"none"` when no valid extension exists.
     */
    fun sanitizeExtension(filename: String?): String {
        val trimmed = filename?.trim().orEmpty()
        val dot = trimmed.lastIndexOf('.')
        if (dot <= 0 || dot >= trimmed.lastIndex) return EXTENSION_NONE
        val ext = trimmed.substring(dot + 1).lowercase(Locale.US)
        if (ext.length > MAX_EXTENSION_LENGTH || !ext.all { it in 'a'..'z' || it in '0'..'9' }) {
            return EXTENSION_NONE
        }
        return ".$ext"
    }

    /**
     * Replaces local filesystem paths with `<path>` while preserving normalized USB bus references
     * and collapsing newlines/tabs into single spaces.
     */
    fun sanitizePathText(raw: String?): String {
        val input = raw?.trim().orEmpty()
        if (input.isEmpty()) return ""
        val withUsb = USB_BUS_PATH_REGEX.replace(input) { match ->
            "usb/${match.groupValues[1]}/${match.groupValues[2]}"
        }
        val redacted = LOCAL_PATH_REGEX.replace(withUsb, PATH_PLACEHOLDER)
        val collapsed = collapseControlChars(redacted)
        val cap = if (HEX_CODE_LIST_REGEX.matches(collapsed)) MAX_TABLE_VALUE_LENGTH else MAX_TEXT_VALUE_LENGTH
        return collapsed.take(cap)
    }

    /** Sanitizes a single diagnostic field value and quotes it when whitespace is present. */
    fun sanitizeValue(raw: String?): String {
        val cleaned = sanitizePathText(raw)
        if (cleaned.isEmpty()) return VALUE_NONE
        return if (cleaned.any { it.isWhitespace() || it == '=' }) {
            "\"${cleaned.replace("\"", "'")}\""
        } else {
            cleaned
        }
    }

    /** Formats a single structured `event key=value ...` payload after sanitizing every value. */
    fun formatKv(event: String, fields: Map<String, Any?>): String = buildString {
        append(collapseControlChars(event))
        fields.forEach { (key, value) ->
            if (value != null) {
                append(' ')
                append(key)
                append('=')
                append(sanitizeValue(value.toString()))
            }
        }
    }

    private fun collapseControlChars(text: String): String =
        CONTROL_WHITESPACE_REGEX.replace(text, " ").trim()

    companion object {
        const val SERIAL_ABSENT = "absent"
        const val SERIAL_UNPRIVILEGED = "unprivileged"
        const val PATH_PLACEHOLDER = "<path>"
        private const val VALUE_UNKNOWN = "unknown"
        private const val VALUE_NONE = "-"
        private const val EXTENSION_NONE = "none"
        private const val FINGERPRINT_BYTES = 4
        private const val FINGERPRINT_HEX_LENGTH = 8
        private const val MAX_EXTENSION_LENGTH = 8
        private const val MAX_TEXT_VALUE_LENGTH = 240
        private const val MAX_TABLE_VALUE_LENGTH = 4096

        private val USB_BUS_PATH_REGEX = Regex("/dev/bus/usb/(\\d+)/(\\d+)")
        private val HEX_CODE_LIST_REGEX = Regex("^0x[0-9a-fA-F]{4,8}(?:,0x[0-9a-fA-F]{4,8})*$")
        private val LOCAL_PATH_REGEX = Regex(
            "(?:(?:/data|/storage|/sdcard|/mnt|/emulated|/proc|/sys|/vendor|/system|/tmp)" +
                "|file://)[^\\s,;\"'()\\]]*"
        )
        private val CONTROL_WHITESPACE_REGEX = Regex("[\\r\\n\\t]+")
    }
}
