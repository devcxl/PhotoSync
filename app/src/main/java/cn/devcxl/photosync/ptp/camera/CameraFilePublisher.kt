package cn.devcxl.photosync.ptp.camera

import java.io.File
import java.security.MessageDigest
import java.util.Locale

/**
 * Publishes a complete staged file under a name that is reserved atomically, and records a
 * digest so a later recovery can prove the file it finds is this download, not a same-named
 * stranger.
 *
 * [reserve] creates the target with `createNewFile`, which is the atomic "claim this name"
 * operation available on minSdk 24; a file that appeared after the camera name was sanitized
 * can therefore never be overwritten. The reserved empty file is then replaced by [publish]
 * (rename first, copy as a fallback). A failed publish removes only the target it reserved.
 */
internal class CameraFilePublisher(
    private val rename: (File, File) -> Boolean = { from, to -> from.renameTo(to) },
    /**
     * True when [path] is already owned by a photo row (even if the file is gone). The
     * production host backs this with the Room `photos.path` unique index, so a deleted file
     * whose row survives can never be reused for a different photo.
     */
    private val isPathRegistered: suspend (File) -> Boolean = { false },
    private val copy: (File, File) -> Boolean = { from, to ->
        try {
            from.copyTo(to, overwrite = true)
            from.delete()
            true
        } catch (e: Exception) {
            false
        }
    },
) {
    /** Reserves a new file name by creating it; returns null when no name could be reserved. */
    suspend fun reserve(directory: File, fileName: String): File? {
        val dot = fileName.lastIndexOf('.')
        val base = if (dot > 0) fileName.substring(0, dot) else fileName
        val extension = if (dot > 0) fileName.substring(dot) else ""
        var candidate = File(directory, fileName)
        var suffix = 1
        while (suffix <= MAX_NAME_ATTEMPTS) {
            val registered = try {
                isPathRegistered(candidate)
            } catch (e: Exception) {
                // A host that cannot answer must not let us reuse a path; abort the reserve.
                return null
            }
            if (!registered) {
                try {
                    if (candidate.createNewFile()) {
                        return candidate
                    }
                } catch (e: Exception) {
                    return null
                }
            }
            candidate = File(directory, "${base}_$suffix$extension")
            suffix++
        }
        return null
    }

    /**
     * Publishes [staged] onto a reserved [target].
     *
     * On failure the reserved target is removed (it is ours, no other file is touched) and the
     * staged file is left for the caller's cleanup. Returns true only when the target holds the
     * complete staged bytes.
     */
    fun publish(staged: File, target: File): Boolean {
        val published = try {
            if (rename(staged, target)) true else copy(staged, target)
        } catch (e: Exception) {
            false
        }
        if (!published) {
            target.delete()
            return false
        }
        if (staged.exists()) {
            staged.delete()
        }
        return true
    }

    /** SHA-256 of the file, or null when it cannot be read. */
    fun digest(file: File): String? = try {
        val messageDigest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DIGEST_BUFFER)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                messageDigest.update(buffer, 0, read)
            }
        }
        messageDigest.digest().joinToString("") { String.format(Locale.US, "%02x", it) }
    } catch (e: Exception) {
        null
    }

    /** True only when the file still has the recorded size and digest. */
    fun matches(file: File, bytes: Long?, digest: String?): Boolean {
        if (!file.isFile || bytes == null || digest == null) return false
        if (file.length() != bytes) return false
        return digest(file) == digest
    }

    private companion object {
        const val MAX_NAME_ATTEMPTS = 1_000
        const val DIGEST_BUFFER = 64 * 1024
    }
}
