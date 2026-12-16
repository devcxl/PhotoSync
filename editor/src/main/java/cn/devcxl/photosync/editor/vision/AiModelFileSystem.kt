package cn.devcxl.photosync.editor.vision

import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

import android.annotation.SuppressLint
import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants

/**
 * Strict result of inspecting one model-side path.
 *
 * Only an explicit ENOENT/NoSuchFileException becomes [Missing]; permission, I/O and unknown
 * file-system errors stay [Failed] so no cleanup path mistakes an unknown state for absence.
 */
internal sealed interface AiModelPathState {
    data object Missing : AiModelPathState

    data class Present(val regularFile: Boolean, val size: Long) : AiModelPathState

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

/**
 * Platform-aware strict path inspection and deletion for model transactions.
 *
 * On API 26+ (and JVM tests) NIO provides exact ENOENT classification. On API 24/25 the direct
 * `android.system.Os.stat(String): StructStat` API is used instead, including S_ISREG and
 * ErrnoException ENOENT checks.
 */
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

    /** Direct API 24/25 implementation using `Os.stat(String): StructStat`. */
    internal fun inspectAndroidOs(
        file: File,
        stat: (String) -> AiModelAndroidStat = { path ->
            val value = Os.stat(path)
            AiModelAndroidStat(value.st_mode, value.st_size)
        }
    ): AiModelPathState {
        return try {
            val value = stat(file.absolutePath)
            AiModelPathState.Present(
                regularFile = (value.mode and OsConstants.S_IFMT) == OsConstants.S_IFREG,
                size = value.size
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

    /** Deletes a regular file only when inspection and deletion produce a strict success. */
    fun deleteIfExists(file: File): AiModelDeleteOutcome {
        deleteOverride?.invoke(file)?.let { return it }
        return when (val state = inspect(file)) {
            AiModelPathState.Missing -> AiModelDeleteOutcome.Missing
            is AiModelPathState.Failed -> AiModelDeleteOutcome.Failed(state.error)
            is AiModelPathState.Present -> {
                if (!state.regularFile) {
                    AiModelDeleteOutcome.Failed(
                        IOException("Refusing to delete non-regular path ${file.name}")
                    )
                } else {
                    deletePresentRegular(file)
                }
            }
        }
    }

    /** Deletes a file or directory tree; any failed child keeps the overall outcome failed. */
    fun deleteRecursivelyIfExists(file: File): AiModelDeleteOutcome {
        deleteOverride?.invoke(file)?.let { return it }
        return when (val state = inspect(file)) {
            AiModelPathState.Missing -> AiModelDeleteOutcome.Missing
            is AiModelPathState.Failed -> AiModelDeleteOutcome.Failed(state.error)
            is AiModelPathState.Present -> {
                if (state.regularFile) {
                    deletePresentRegular(file)
                } else {
                    val children = file.listFiles()
                        ?: return AiModelDeleteOutcome.Failed(
                            IOException("Could not list directory ${file.name}")
                        )
                    for (child in children) {
                        val childResult = deleteRecursivelyIfExists(child)
                        if (!childResult.succeeded) return childResult
                    }
                    try {
                        if (file.delete()) {
                            AiModelDeleteOutcome.Deleted
                        } else {
                            afterFailedDelete(file)
                        }
                    } catch (e: SecurityException) {
                        AiModelDeleteOutcome.Failed(e)
                    }
                }
            }
        }
    }

    /** Best-effort directory fsync after an atomic rename; unsupported file systems ignore it. */
    fun syncDirectory(directory: File) {
        if (!directory.isDirectory) return
        runCatching {
            if (isAndroidRuntime()) {
                syncDirectoryAndroidOs(directory)
            } else {
                AiModelNioFileOps.syncDirectory(directory)
            }
        }
    }

    private fun deletePresentRegular(file: File): AiModelDeleteOutcome {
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

    private fun syncDirectoryAndroidOs(directory: File) {
        val fd = Os.open(directory.absolutePath, OsConstants.O_RDONLY, 0)
        try {
            Os.fsync(fd)
        } finally {
            runCatching { Os.close(fd) }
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
                BasicFileAttributes::class.java
            )
            AiModelPathState.Present(
                regularFile = attributes.isRegularFile,
                size = attributes.size()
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
        FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { channel ->
            channel.force(true)
        }
    }
}
