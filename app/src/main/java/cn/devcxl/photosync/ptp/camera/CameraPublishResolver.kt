package cn.devcxl.photosync.ptp.camera

import java.io.File
import java.util.Random

/**
 * Resolves an interrupted publish (`PUBLISHING`) into a verified complete file.
 *
 * The target is accepted only when its size and digest match the recorded intent; otherwise a
 * staged file that still matches is republished under a newly reserved name. A target that does
 * not match is never registered or deleted (it may be a different file with the same name); only
 * the staged partial owned by the journal is removed when nothing can be recovered.
 */
internal class CameraPublishResolver(
    private val journal: CameraImportJournal,
    private val publisher: CameraFilePublisher,
    private val random: Random = Random(),
) {
    /** Marks and returns the verified file, or null when the job cannot be recovered. */
    suspend fun resolve(job: CameraImportJob, directory: File?): File? {
        val target = job.photoPath?.let(::File)
        if (job.publishBytes == null || job.publishDigest == null) {
            // No evidence to verify against: keep the task and any file rather than
            // registering or deleting something we cannot prove is ours.
            val staged = job.partialPath?.let(::File)
            if (target?.exists() == true || staged?.exists() == true) return null
            journal.remove(job.jobKey)
            return null
        }
        if (target != null && publisher.matches(target, job.publishBytes, job.publishDigest)) {
            journal.markFileReady(job.jobKey, target.absolutePath)
            return target
        }
        val staged = job.partialPath?.let(::File)
        val bytes = job.publishBytes
        val digest = job.publishDigest
        val publishDirectory = directory
            ?: target?.parentFile
            ?: staged?.parentFile?.parentFile
        if (staged != null && staged.exists() && bytes != null && digest != null &&
            publisher.matches(staged, bytes, digest) && publishDirectory != null
        ) {
            val name = DownloadNaming.sanitize(job.key.descriptor.fileName)
                ?: DownloadNaming.generatedName(random)
            val fresh = publisher.reserve(publishDirectory, name)
            if (fresh != null) {
                journal.markPublishing(job.jobKey, fresh.absolutePath, staged.absolutePath, bytes, digest)
                if (publisher.publish(staged, fresh)) {
                    journal.markFileReady(job.jobKey, fresh.absolutePath)
                    return fresh
                }
            }
        }
        // Nothing verifiable: never touch the (possibly foreign) target; remove only the staged
        // partial this journal owned.
        staged?.takeIf { it.exists() }?.delete()
        journal.remove(job.jobKey)
        return null
    }
}
