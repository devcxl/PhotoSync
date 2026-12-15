package cn.devcxl.photosync.gphoto

import java.io.File

/**
 * Blocking staging handoff for transient capture objects on top of the 0ed478f streaming
 * surface.
 *
 * [stagingTarget] resolves the exact file before [stage] starts, so the consumer can retain a
 * file clue even when the stream throws. [stage] runs inside [GphotoEventLease.withNativeLock]
 * and never suspends: it streams the event path directly into the supplied target, never
 * enumerates, resets or re-lists a folder. Ingest is a separate suspend step owned by the
 * consumer, so the native monitor is released before the notification.
 *
 * Raw folder/name bytes are passed to [GphotoTransientObjectStream] unchanged. This class never
 * deletes a file; it reports whether a complete or partial file was retained so the caller can
 * recover it instead of losing a complete capture.
 */
class GphotoTransientStagingHandoff(
    private val stream: GphotoTransientObjectStream,
    private val stagingDirectory: File,
    private val sessionReady: () -> Boolean = { true },
    private val nameFor: GphotoTransientStagingName = GphotoTransientStagingName { item ->
        "transient-${item.generation}-${item.sequence}-${item.attempt}.staging"
    },
) : GphotoTransientHandoff {

    override fun isReady(): Boolean =
        runCatching { sessionReady() }.getOrDefault(false) &&
            stagingDirectory.isAbsolute &&
            stagingDirectory.isDirectory &&
            stagingDirectory.canWrite()

    override fun stagingTarget(item: GphotoTransientItem): File? {
        if (!stagingDirectory.isAbsolute) {
            return null
        }
        val stagingName = try {
            nameFor.nameFor(item)
        } catch (_: Exception) {
            return null
        }
        if (!isSafeComponent(stagingName)) {
            return null
        }
        return File(stagingDirectory, stagingName)
    }

    override fun stage(item: GphotoTransientItem, stagingFile: File): GphotoTransientStageResult {
        if (!isReady()) {
            return GphotoTransientStageResult.NotReady
        }
        if (stagingFile.parentFile != stagingDirectory || !isSafeComponent(stagingFile.name)) {
            return GphotoTransientStageResult.Failed(
                stagingFile = null,
                completeFileRetained = false,
                reason = "staging target is outside the configured staging directory",
            )
        }

        val streamed = try {
            stream.download(item.event.folderBytes, item.event.nameBytes, stagingFile)
        } catch (error: Exception) {
            return GphotoTransientStageResult.Failed(
                stagingFile = stagingFile.takeIf { it.exists() },
                completeFileRetained = false,
                reason = error.message ?: "transient stream failed",
            )
        }

        return when (streamed) {
            is GphotoTransientStreamResult.Success ->
                GphotoTransientStageResult.Staged(stagingFile)
            is GphotoTransientStreamResult.Cancelled -> GphotoTransientStageResult.Failed(
                stagingFile = stagingFile.takeIf { !streamed.stagingFileRemoved && it.exists() },
                completeFileRetained = false,
                reason = "transient stream was cancelled",
            )
            is GphotoTransientStreamResult.Failure -> GphotoTransientStageResult.Failed(
                stagingFile = stagingFile.takeIf { !streamed.stagingFileRemoved && it.exists() },
                completeFileRetained = false,
                reason = streamed.message,
            )
        }
    }

    private fun isSafeComponent(value: String): Boolean =
        value.isNotBlank() &&
            value != "." &&
            value != ".." &&
            value.none { it == '/' || it == '\\' || it == '\u0000' }
}
