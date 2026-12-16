package cn.devcxl.photosync.editor.vision

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

import android.annotation.SuppressLint
import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants

/**
 * Strict result of inspecting one model-side path using lstat/NOFOLLOW_LINKS semantics.
 *
 * Only an explicit ENOENT/NoSuchFileException becomes [Missing]; permission, I/O and unknown
 * file-system errors stay [Failed]. Symbolic links are reported as [Present] with
 * `regularFile = false` and `symlink = true` so callers never follow them.
 */
internal sealed interface AiModelPathState {
    data object Missing : AiModelPathState

    data class Present(
        val regularFile: Boolean,
        val size: Long,
        val symlink: Boolean = false
    ) : AiModelPathState

    data class Failed(val error: Throwable) : AiModelPathState
}

/** Strict result of deleting one path; only [Missing]/[Deleted] count as success. */
internal sealed interface AiModelDeleteOutcome {
    data object Missing : AiModelDeleteOutcome

    data object Deleted : AiModelDeleteOutcome

    data class Failed(val error: Throwable?) : AiModelDeleteOutcome

    val succeeded: Boolean
        get() = this is Missing || this is Deleted
}

internal enum class AiModelInspectionBackend {
    NIO,
    ANDROID_OS
}

internal fun inspectionBackendFor(androidRuntime: Boolean, sdkInt: Int): AiModelInspectionBackend =
    if (androidRuntime && sdkInt < Build.VERSION_CODES.O) {
        AiModelInspectionBackend.ANDROID_OS
    } else {
        AiModelInspectionBackend.NIO
    }

internal data class AiModelAndroidStat(val mode: Int, val size: Long)

/**
 * Strict durability primitives for journals/probe files and atomic renames.
 *
 * Every file fsync and parent-directory fsync failure propagates as a failure; non-atomic copy
 * fallbacks for renames are intentionally absent.
 */
internal object AiModelFileDurability {

    /** Test seam invoked right before syncing one temporary file. */
    internal var syncFileHook: ((File) -> Unit)? = null

    /** Test seam invoked right before syncing one directory. */
    internal var syncDirectoryHook: ((File) -> Unit)? = null

    /** Test seam replacing the atomic rename primitive. */
    internal var atomicReplaceHook: ((File, File) -> Boolean)? = null

    fun syncFile(file: File, stream: FileOutputStream) {
        syncFileHook?.invoke(file)
        stream.fd.sync()
    }

    fun syncDirectory(directory: File) {
        syncDirectoryHook?.invoke(directory)
        if (isAndroidRuntime()) {
            syncDirectoryAndroidOs(directory)
        } else {
            AiModelNioFileOps.syncDirectory(directory)
        }
    }

    fun atomicReplace(source: File, target: File): Boolean {
        atomicReplaceHook?.let { return it(source, target) }
        if (isAndroidRuntime() && Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return androidOsReplace(source, target)
        }
        return AiModelNioFileOps.atomicReplace(source, target)
    }

    private fun androidOsReplace(source: File, target: File): Boolean {
        return try {
            Os.rename(source.absolutePath, target.absolutePath)
            true
        } catch (e: ErrnoException) {
            false
        } catch (e: SecurityException) {
            false
        }
    }

    private fun syncDirectoryAndroidOs(directory: File) {
        val fd = try {
            Os.open(directory.absolutePath, OsConstants.O_RDONLY, 0)
        } catch (e: ErrnoException) {
            throw IOException("Could not open directory for fsync", e)
        }
        try {
            Os.fsync(fd)
        } catch (e: ErrnoException) {
            throw IOException("Directory fsync failed", e)
        } finally {
            try {
                Os.close(fd)
            } catch (e: ErrnoException) {
                TimberShim.warn("Could not close directory fd after fsync", e)
            }
        }
    }

    private fun isAndroidRuntime(): Boolean {
        val vm = System.getProperty("java.vm.name") ?: return false
        return vm.contains("Dalvik", ignoreCase = true) || vm.contains("ART", ignoreCase = true)
    }
}

internal object AiModelPathInspector {

    /** Test seam to inject a non-ENOENT delete failure deterministically. */
    internal var deleteOverride: ((File) -> AiModelDeleteOutcome?)? = null

    fun inspect(file: File): AiModelPathState {
        val androidRuntime = isAndroidRuntime()
        val sdkInt = if (androidRuntime) Build.VERSION.SDK_INT else Int.MAX_VALUE
        if (inspectionBackendFor(androidRuntime, sdkInt) == AiModelInspectionBackend.ANDROID_OS) {
            return inspectAndroidOs(file)
        }
        return try {
            AiModelNioFileOps.inspect(file)
        } catch (e: LinkageError) {
            if (androidRuntime) inspectAndroidOs(file) else AiModelPathState.Failed(e)
        }
    }

    /** Direct API 24/25 implementation using lstat(String): StructStat (never follows symlinks). */
    internal fun inspectAndroidOs(
        file: File,
        lstat: (String) -> AiModelAndroidStat = { path ->
            val value = Os.lstat(path)
            AiModelAndroidStat(value.st_mode, value.st_size)
        }
    ): AiModelPathState {
        return try {
            val value = lstat(file.absolutePath)
            val format = value.mode and OsConstants.S_IFMT
            AiModelPathState.Present(
                regularFile = format == OsConstants.S_IFREG,
                size = value.size,
                symlink = format == OsConstants.S_IFLNK
            )
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.ENOENT) {
                AiModelPathState.Missing
            } else {
                AiModelPathState.Failed(e)
            }
        } catch (e: IOException) {
            AiModelPathState.Failed(e)
        } catch (e: SecurityException) {
            AiModelPathState.Failed(e)
        }
    }

    /** Deletes a regular file or symlink itself (never its target); directories are refused. */
    fun deleteIfExists(file: File): AiModelDeleteOutcome {
        deleteOverride?.invoke(file)?.let { return it }
        return when (val state = inspect(file)) {
            AiModelPathState.Missing -> AiModelDeleteOutcome.Missing
            is AiModelPathState.Failed -> AiModelDeleteOutcome.Failed(state.error)
            is AiModelPathState.Present -> when {
                state.regularFile || state.symlink -> deletePresentEntry(file)
                else -> AiModelDeleteOutcome.Failed(
                    IOException("Refusing to delete directory path ${file.name}")
                )
            }
        }
    }

    /**
     * Deletes a file, symlink or directory tree without ever following symlinks.
     *
     * A symlink child is removed as a link only; its target is never inspected or traversed.
     */
    fun deleteRecursivelyIfExists(file: File): AiModelDeleteOutcome {
        deleteOverride?.invoke(file)?.let { return it }
        return when (val state = inspect(file)) {
            AiModelPathState.Missing -> AiModelDeleteOutcome.Missing
            is AiModelPathState.Failed -> AiModelDeleteOutcome.Failed(state.error)
            is AiModelPathState.Present -> when {
                state.regularFile || state.symlink -> deletePresentEntry(file)
                else -> {
                    val children = file.listFiles()
                        ?: return AiModelDeleteOutcome.Failed(
                            IOException("Could not list directory ${file.name}")
                        )
                    for (child in children) {
                        val childResult = deleteRecursivelyIfExists(child)
                        if (!childResult.succeeded) return childResult
                    }
                    deletePresentEntry(file)
                }
            }
        }
    }

    private fun deletePresentEntry(file: File): AiModelDeleteOutcome {
        return try {
            if (file.delete()) {
                AiModelDeleteOutcome.Deleted
            } else {
                afterFailedDelete(file)
            }
        } catch (e: SecurityException) {
            AiModelDeleteOutcome.Failed(e)
        }
    }

    private fun afterFailedDelete(file: File): AiModelDeleteOutcome {
        return when (val after = inspect(file)) {
            AiModelPathState.Missing -> AiModelDeleteOutcome.Missing
            is AiModelPathState.Failed -> AiModelDeleteOutcome.Failed(after.error)
            is AiModelPathState.Present -> AiModelDeleteOutcome.Failed(
                IOException("Could not delete ${file.name}")
            )
        }
    }

    private fun isAndroidRuntime(): Boolean {
        val vm = System.getProperty("java.vm.name") ?: return false
        return vm.contains("Dalvik", ignoreCase = true) || vm.contains("ART", ignoreCase = true)
    }
}

/** NIO-backed implementation kept in its own class so API 24/25 never loads it. */
@SuppressLint("NewApi")
internal object AiModelNioFileOps {

    fun inspect(file: File): AiModelPathState {
        return try {
            val attributes = Files.readAttributes(
                file.toPath(),
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS
            )
            AiModelPathState.Present(
                regularFile = attributes.isRegularFile,
                size = attributes.size(),
                symlink = attributes.isSymbolicLink
            )
        } catch (e: NoSuchFileException) {
            AiModelPathState.Missing
        } catch (e: IOException) {
            AiModelPathState.Failed(e)
        } catch (e: SecurityException) {
            AiModelPathState.Failed(e)
        }
    }

    fun syncDirectory(directory: File) {
        FileChannel.open(
            directory.toPath(),
            StandardOpenOption.READ,
            LinkOption.NOFOLLOW_LINKS
        ).use { channel ->
            channel.force(true)
        }
    }

    fun atomicReplace(source: File, target: File): Boolean {
        return try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
            true
        } catch (e: AtomicMoveNotSupportedException) {
            false
        } catch (e: IOException) {
            false
        } catch (e: SecurityException) {
            false
        }
    }
}

/** Small logging bridge to avoid importing Timber into low-level inspection code. */
private object TimberShim {
    fun warn(message: String, error: Throwable) {
        timber.log.Timber.w(error, message)
    }
}
