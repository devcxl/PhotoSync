package cn.devcxl.photosync.ptp.camera

import cn.devcxl.photosync.data.sync.SyncIdentityEvidence
import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.data.sync.ptpHandle

/**
 * Matching rules for [SyncObjectDescriptor]s.
 *
 * Only a verified stable, unique, non-reused identifier inside one storage may decide an
 * object automatically. The weak tuple (`folder + name + size + modification time`) is used
 * to notice a possible predecessor, to detect that a card was replaced, and to keep a
 * queue row stable across scans — never to skip a download or to claim two objects are the
 * same. A content hash would not change that: the same bytes can come from two objects.
 */

/** True when both carry the same verified identifier inside the same storage. */
internal fun strongMatches(first: SyncObjectDescriptor, second: SyncObjectDescriptor): Boolean =
    first.evidence == SyncIdentityEvidence.STRONG &&
        second.evidence == SyncIdentityEvidence.STRONG &&
        first.strongId == second.strongId &&
        first.storageKey == second.storageKey

/**
 * True when both carry the same real PTP handle.
 *
 * The old record stores a flat handle list without storage metadata, so the device scope is
 * the only scope both sides share. A handle is not a stable file identity; see
 * [cn.devcxl.photosync.data.sync.PtpHandleIdentity].
 */
internal fun handleMatches(first: SyncObjectDescriptor, second: SyncObjectDescriptor): Boolean {
    val handle = first.ptpHandle ?: return false
    return handle == second.ptpHandle
}

/** True when the complete weak tuple is identical in the same storage. */
internal fun weakTupleEquals(first: SyncObjectDescriptor, second: SyncObjectDescriptor): Boolean =
    first.evidence == SyncIdentityEvidence.WEAK &&
        second.evidence == SyncIdentityEvidence.WEAK &&
        first.storageKey == second.storageKey &&
        first.folder == second.folder &&
        first.fileName == second.fileName &&
        first.sizeBytes == second.sizeBytes &&
        first.modifiedAtEpochSeconds == second.modifiedAtEpochSeconds

/** True when the weak tuple agrees, ignoring whether either side now exposes an identifier. */
internal fun weakTupleMatchesIgnoringStrongId(
    first: SyncObjectDescriptor,
    second: SyncObjectDescriptor,
): Boolean = first.storageKey == second.storageKey &&
    first.folder == second.folder &&
    !first.fileName.isNullOrBlank() &&
    first.fileName == second.fileName &&
    first.sizeBytes != null &&
    first.sizeBytes == second.sizeBytes &&
    first.modifiedAtEpochSeconds != null &&
    first.modifiedAtEpochSeconds == second.modifiedAtEpochSeconds

/** Whether the two descriptors give any reason to believe they describe the same object. */
internal fun couldBeTheSameObject(
    first: SyncObjectDescriptor,
    second: SyncObjectDescriptor,
): Boolean = first == second ||
    strongMatches(first, second) ||
    handleMatches(first, second) ||
    weakTupleEquals(first, second) ||
    weakTupleMatchesIgnoringStrongId(first, second)

/**
 * One key per visible object, in camera order.
 *
 * Objects with the exact same descriptor get consecutive occurrence indices, so two of them
 * stay two instances: they queue separately, resolve separately, and a re-scan maps each
 * back onto the same row instead of appending a copy.
 */
internal fun occurrenceKeys(objects: List<SyncObjectDescriptor>): List<SyncRecordKey> {
    val seen = mutableMapOf<SyncObjectDescriptor, Int>()
    return objects.map { descriptor ->
        val occurrence = seen.getOrDefault(descriptor, 0)
        seen[descriptor] = occurrence + 1
        SyncRecordKey(descriptor = descriptor, occurrenceIndex = occurrence)
    }
}
