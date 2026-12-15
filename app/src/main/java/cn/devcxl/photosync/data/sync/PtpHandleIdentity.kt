package cn.devcxl.photosync.data.sync

import java.util.Locale

/**
 * A PTP object handle as the old stack persisted it in `SyncDevice.syncIdList`.
 *
 * The old stack stores handles as signed `Int` values joined with commas. A handle whose high
 * bit is set therefore appears as a negative number (`0xFFFFFFFF` is written as `-1`). This
 * representation is kept verbatim so an upgrade can read the old record instead of declaring
 * every high-bit handle corrupt.
 *
 * A handle is only meaningful inside the device/storage that produced it and the camera may
 * reuse it. It is therefore not a stable file identity and it is **never** an authorization to
 * delete a camera original; deletion must re-locate the object in the current session. It is
 * used here only because the user's upgrade path explicitly keeps the old stack's "already
 * handled" behaviour.
 *
 * [strongId] is the ledger-safe encoding. The explicit `ptp-handle:` namespace means a folder,
 * file name or path can never be read back as a handle.
 */
internal object PtpHandleIdentity {

    private const val PREFIX = "ptp-handle:"

    /** PTP's all-objects/reserved handle and the invalid zero handle are never objects. */
    fun isReserved(handle: Int): Boolean = handle == 0 || handle == -1

    /** True when the id is in the reserved handle namespace, valid or not. */
    fun isHandleNamespace(strongId: String?): Boolean =
        strongId?.startsWith(PREFIX) == true

    /** Encodes [handle] into the reserved [SyncObjectDescriptor.strongId] namespace. */
    fun strongId(handle: Int): String =
        PREFIX + java.lang.Integer.toUnsignedString(handle)

    /** Decodes only an explicitly encoded, non-reserved handle; anything else returns null. */
    fun fromStrongId(strongId: String?): Int? {
        val value = strongId?.takeIf { it.startsWith(PREFIX) } ?: return null
        val handle = value.substring(PREFIX.length).toUIntOrNull()?.toInt() ?: return null
        return handle.takeUnless(::isReserved)
    }

    /** A ledger row that carries only the handle; it deliberately has no path metadata. */
    fun descriptor(handle: Int): SyncObjectDescriptor =
        SyncObjectDescriptor(strongId = strongId(handle))

    /** Formats a signed handle for diagnostics without exposing camera paths. */
    fun diagnosticValue(handle: Int): String =
        String.format(Locale.US, "0x%08x", handle)
}

/** The real PTP handle carried by this descriptor, or null when it has none. */
internal val SyncObjectDescriptor.ptpHandle: Int?
    get() = PtpHandleIdentity.fromStrongId(strongId)

/**
 * Attaches a real handle reported by the current camera session.
 *
 * Only a stack adapter that actually read a handle may call this. A caller must never pass a
 * folder, file name or path here: those are not handles, and doing so would make an unrelated
 * object look already imported.
 */
internal fun SyncObjectDescriptor.withPtpHandle(handle: Int): SyncObjectDescriptor =
    copy(strongId = PtpHandleIdentity.strongId(handle))
