package cn.devcxl.photosync.data.sync

import java.security.MessageDigest
import java.util.Locale

/**
 * Stable row key for one object instance.
 *
 * Length-prefixed fields hash into [SYNC_RECORD_FORMAT_VERSION]-independent text, so a file
 * name containing a separator cannot collide with another row. The key includes the
 * occurrence index: two visible objects that share a weak tuple are two rows, not one.
 */
internal object SyncRecordKeys {

    fun rowKey(deviceKey: String, key: SyncRecordKey): String {
        val descriptor = key.descriptor
        val canonical = buildString {
            appendField(deviceKey)
            appendField(descriptor.storageKey)
            appendField(descriptor.strongId)
            appendField(descriptor.folder)
            appendField(descriptor.fileName)
            appendField(descriptor.sizeBytes?.toString())
            appendField(descriptor.modifiedAtEpochSeconds?.toString())
            appendField(key.occurrenceIndex.toString())
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { String.format(Locale.US, "%02x", it) }
    }

    private fun StringBuilder.appendField(value: String?) {
        if (value == null) {
            append("~")
        } else {
            append(value.length).append(':').append(value)
        }
        append('|')
    }
}
