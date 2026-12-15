package cn.devcxl.photosync.gphoto

import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

import timber.log.Timber

import cn.devcxl.photosync.ptp.camera.CameraHandlePolicy
import cn.devcxl.photosync.ptp.manager.CameraObjectSnapshot
import cn.devcxl.photosync.ptp.protocol.PtpStatus

/** Narrow active-session seam used by the safe delete path. */
internal interface GphotoDeleteAccess {
    fun describe(): GphotoSessionInfo?
    fun listObjectHandleRefs(): GphotoObjectHandleRefListing
    fun getObjectHandleDetail(storageId: Long, handle: Long): GphotoObjectHandle
    fun deleteObjectByHandle(handle: GphotoObjectHandle): GphotoObjectDeleteResult
    fun currentSessionGeneration(): Long
    fun isActiveGeneration(generation: Long): Boolean
}

/**
 * Immutable deletion credential bound to one session owner + native generation and one
 * exact object detail. [consume] is atomic so replay and concurrent second use are refused.
 */
internal class GphotoDeletionProof(
    val detail: GphotoObjectHandle,
    val sessionOwner: Any,
    val sessionGeneration: Long,
) {
    private val consumed = AtomicBoolean(false)

    fun consume(): Boolean = consumed.compareAndSet(false, true)
}

/**
 * Safe exact-handle deletion over one active session.
 *
 * Snapshot detail is returned as an immutable proof inside [CameraObjectSnapshot] and passed
 * directly back to native delete; there is no mutable cache and no re-resolution of an
 * unverified detail. Concurrent snapshots cannot overwrite the proof another caller verified.
 */
internal class GphotoHandleDeletion(
    private val access: GphotoDeleteAccess,
    private val enabled: () -> Boolean,
) {
    /** Unique owner token for this one gateway session wrapper. */
    private val sessionOwner = Any()

    fun objectSnapshot(handle: Int): CameraObjectSnapshot? {
        if (!enabled() || !CameraHandlePolicy.isUsable(handle)) return null
        val generation = try {
            access.currentSessionGeneration()
        } catch (error: Exception) {
            return null
        }
        if (generation <= 0L) return null
        val detail = try {
            resolveObjectHandle(handle)
        } catch (error: Exception) {
            Timber.w(error, "gphoto2 object snapshot failed")
            null
        } ?: return null
        val stillActive = try {
            access.currentSessionGeneration() == generation &&
                access.isActiveGeneration(generation)
        } catch (error: Exception) {
            false
        }
        if (!stillActive) return null
        return CameraObjectSnapshot(
            storageId = detail.storageId.toInt(),
            isFolder = detail.isFolder,
            isProtected = detail.isProtected,
            name = detail.name,
            folder = detail.folder,
            sizeBytes = detail.sizeBytes,
            modifiedEpochSeconds = detail.modifiedEpochSeconds,
            objectFormat = detail.objectFormat,
            proof = GphotoDeletionProof(
                detail = detail,
                sessionOwner = sessionOwner,
                sessionGeneration = generation,
            ),
        )
    }

    fun storageAcceptsWrites(storageId: Int): Boolean {
        if (!enabled()) return false
        val unsigned = Integer.toUnsignedLong(storageId)
        if (unsigned == 0L || unsigned == 0xFFFFFFFFL) return false
        val info = try {
            access.describe()
        } catch (error: Exception) {
            null
        } ?: return false
        val baseDirectory = String.format(Locale.US, "/store_%08x", unsigned)
        return info.storages.singleOrNull { it.baseDirectory == baseDirectory }?.let { !it.readOnly }
            ?: false
    }

    /** Without a verified immutable snapshot this path fails closed and never re-resolves. */
    fun deleteObject(handle: Int): Int {
        if (!enabled() || !CameraHandlePolicy.isUsable(handle)) {
            return PtpStatus.OPERATION_NOT_SUPPORTED
        }
        return PtpStatus.GENERAL_ERROR
    }

    fun deleteObject(handle: Int, snapshot: CameraObjectSnapshot): Int {
        if (!enabled() || !CameraHandlePolicy.isUsable(handle)) {
            return PtpStatus.OPERATION_NOT_SUPPORTED
        }
        val proof = snapshot.proof as? GphotoDeletionProof ?: return PtpStatus.GENERAL_ERROR
        val detail = proof.detail
        val unsigned = Integer.toUnsignedLong(handle)
        val unsignedStorage = Integer.toUnsignedLong(snapshot.storageId)
        if (proof.sessionOwner !== sessionOwner ||
            proof.sessionGeneration <= 0L ||
            !sessionStillActive(proof.sessionGeneration) ||
            detail.handle != unsigned ||
            detail.storageId != unsignedStorage ||
            snapshot.isFolder != detail.isFolder ||
            snapshot.isProtected != detail.isProtected ||
            snapshot.name != detail.name ||
            snapshot.folder != detail.folder ||
            snapshot.sizeBytes != detail.sizeBytes ||
            snapshot.modifiedEpochSeconds != detail.modifiedEpochSeconds ||
            snapshot.objectFormat != detail.objectFormat
        ) {
            return PtpStatus.GENERAL_ERROR
        }
        if (!proof.consume()) return PtpStatus.GENERAL_ERROR
        val result = try {
            access.deleteObjectByHandle(detail)
        } catch (error: GphotoObjectHandlesUnavailableException) {
            return PtpStatus.OPERATION_NOT_SUPPORTED
        } catch (error: Exception) {
            Timber.w(error, "gphoto2 delete failed; outcome is unknown and not retried")
            return PtpStatus.GENERAL_ERROR
        }
        return when (result) {
            GphotoObjectDeleteResult.DELETED -> PtpStatus.OK
            GphotoObjectDeleteResult.NOT_FOUND -> PtpStatus.INVALID_OBJECT_HANDLE
            GphotoObjectDeleteResult.PROTECTED -> PtpStatus.OBJECT_WRITE_PROTECTED
            GphotoObjectDeleteResult.READ_ONLY -> PtpStatus.STORE_READ_ONLY
            GphotoObjectDeleteResult.NOT_SUPPORTED -> PtpStatus.OPERATION_NOT_SUPPORTED
            GphotoObjectDeleteResult.UNKNOWN,
            GphotoObjectDeleteResult.IDENTITY_MISMATCH,
            GphotoObjectDeleteResult.FOLDER,
            -> PtpStatus.GENERAL_ERROR
        }
    }

    private fun sessionStillActive(generation: Long): Boolean = try {
        access.currentSessionGeneration() == generation &&
            access.isActiveGeneration(generation)
    } catch (error: Exception) {
        false
    }

    private fun resolveObjectHandle(handle: Int): GphotoObjectHandle? {
        val unsigned = Integer.toUnsignedLong(handle)
        val refs = access.listObjectHandleRefs()
        if (!refs.complete) return null
        val ref = refs.objects.filter { it.handle == unsigned }.singleOrNull() ?: return null
        val detail = access.getObjectHandleDetail(ref.storageId, unsigned)
        if (detail.handle != unsigned || detail.storageId != ref.storageId) return null
        return detail
    }
}
