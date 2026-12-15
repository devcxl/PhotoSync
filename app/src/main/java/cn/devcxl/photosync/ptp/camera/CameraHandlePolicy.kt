package cn.devcxl.photosync.ptp.camera

import cn.devcxl.photosync.data.sync.PtpHandleIdentity
import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.data.sync.ptpHandle
import cn.devcxl.photosync.ptp.camera.vendor.NikonEventReader
import cn.devcxl.photosync.ptp.camera.vendor.SONY_PC_TRANSFER_HANDLE

/**
 * Which camera-reported handles may select a real card object.
 *
 * A handle is a camera-session address, not a file identity. Some values are never card
 * objects: PTP's zero/all-objects reserved values and vendor event placeholders. They must
 * not become a baseline, a download candidate, or a reason to skip a photo.
 */
internal object CameraHandlePolicy {

    fun isUsable(handle: Int?): Boolean {
        if (handle == null) return false
        if (PtpHandleIdentity.isReserved(handle)) return false
        if (handle == NikonEventReader.SDRAM_PLACEHOLDER_HANDLE) return false
        if (handle == SONY_PC_TRANSFER_HANDLE) return false
        return true
    }

    /** A real handle inside its storage scope; overlapping handle numbers on two cards differ. */
    fun scopeOf(descriptor: SyncObjectDescriptor): HandleScope? {
        val handle = descriptor.ptpHandle?.takeIf(::isUsable) ?: return null
        return HandleScope(storageKey = descriptor.storageKey, handle = handle)
    }

    fun scopeOf(key: SyncRecordKey): HandleScope? = scopeOf(key.descriptor)

    /** Scoped handles that appear on more than one visible object cannot identify either one. */
    fun conflictingScopes(keys: List<SyncRecordKey>): Set<HandleScope> =
        keys.mapNotNull { scopeOf(it) }
            .groupingBy { it }
            .eachCount()
            .filterValues { count -> count > 1 }
            .keys

    /** Handles that appear more than once inside the same storage scope. */
    fun conflictingHandles(keys: List<SyncRecordKey>): Set<Int> =
        conflictingScopes(keys).mapTo(mutableSetOf()) { it.handle }
}

/** Identity of one real handle inside one storage scope (null storage is legacy-wide). */
internal data class HandleScope(
    val storageKey: String?,
    val handle: Int,
)
