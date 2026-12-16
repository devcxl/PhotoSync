package cn.devcxl.photosync.editor.vision

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.DirectoryStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes

import android.annotation.SuppressLint
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat

/** Linux O_CLOEXEC flag; OsConstants.O_CLOEXEC is only exposed from API 27. */
private const val AI_MODEL_O_CLOEXEC = 0x80000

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

    /** Fsyncs an existing regular file without creating or truncating it. */
    fun syncExistingFile(file: File) {
        syncFileHook?.invoke(file)
        if (isAndroidRuntime() && Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            syncExistingFileAndroidOs(file)
        } else {
            AiModelNioFileOps.syncFile(file)
        }
    }

    private fun syncExistingFileAndroidOs(file: File) {
        val flags = OsConstants.O_WRONLY or OsConstants.O_NOFOLLOW or AI_MODEL_O_CLOEXEC or
            OsConstants.O_NONBLOCK
        val fd = try {
            Os.open(file.absolutePath, flags, 0)
        } catch (e: ErrnoException) {
            throw IOException("Could not open existing file for fsync", e)
        }
        try {
            Os.fsync(fd)
        } catch (e: ErrnoException) {
            throw IOException("File fsync failed", e)
        } finally {
            try {
                Os.close(fd)
            } catch (e: ErrnoException) {
                TimberShim.warn("Could not close file fd after fsync", e)
            }
        }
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

    /** Test seam invoked after a directory was inspected and before it is opened by descriptor. */
    internal var beforeRecursiveDirectoryOpenHook: (() -> Unit)? = null

    /** Test seam invoked immediately before one fd-relative component is opened. */
    internal var beforeRelativeOpenHook: ((String) -> Unit)? = null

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

    /** Deletes a regular file or symlink itself; the target's parent is the trusted anchor. */
    fun deleteIfExists(file: File): AiModelDeleteOutcome {
        val anchor = file.absoluteFile.parentFile
            ?: return AiModelDeleteOutcome.Failed(IOException("Refusing to delete the filesystem root"))
        return deleteIfExists(file, anchor)
    }

    /** Deletes a regular file or symlink itself without following symlinks below [trustedRoot]. */
    fun deleteIfExists(file: File, trustedRoot: File): AiModelDeleteOutcome {
        deleteOverride?.invoke(file)?.let { return it }
        val androidRuntime = isAndroidRuntime()
        val sdkInt = if (androidRuntime) Build.VERSION.SDK_INT else Int.MAX_VALUE
        if (inspectionBackendFor(androidRuntime, sdkInt) == AiModelInspectionBackend.ANDROID_OS) {
            return AiModelOsSecureDelete.deleteIfExists(file, trustedRoot)
        }
        return try {
            AiModelNioFileOps.deleteIfExists(file, trustedRoot)
        } catch (e: LinkageError) {
            if (androidRuntime) AiModelOsSecureDelete.deleteIfExists(file, trustedRoot)
            else AiModelDeleteOutcome.Failed(e)
        } catch (e: UnsupportedOperationException) {
            if (androidRuntime) AiModelOsSecureDelete.deleteIfExists(file, trustedRoot)
            else AiModelDeleteOutcome.Failed(e)
        }
    }

    /**
     * Deletes a file, symlink or directory tree without leaving the trusted [trustedRoot] anchor.
     *
     * The anchor directory is opened once (its path prefixes are lstat-validated with NOFOLLOW so
     * unreadable ancestors that still grant search permission work), then every step below it uses
     * directory-descriptor-relative NOFOLLOW opens and unlinks. Symlink swaps at any level cannot
     * escape into a directory outside the requested tree.
     */
    fun deleteRecursivelyIfExists(file: File): AiModelDeleteOutcome {
        val anchor = file.absoluteFile.parentFile
            ?: return AiModelDeleteOutcome.Failed(IOException("Refusing to delete the filesystem root"))
        return deleteRecursivelyIfExists(file, anchor)
    }

    /** Deletes a file, symlink or directory tree strictly below [trustedRoot]. */
    fun deleteRecursivelyIfExists(file: File, trustedRoot: File): AiModelDeleteOutcome {
        deleteOverride?.invoke(file)?.let { return it }
        val androidRuntime = isAndroidRuntime()
        val sdkInt = if (androidRuntime) Build.VERSION.SDK_INT else Int.MAX_VALUE
        if (inspectionBackendFor(androidRuntime, sdkInt) == AiModelInspectionBackend.ANDROID_OS) {
            return AiModelOsSecureDelete.deleteRecursivelyIfExists(file, trustedRoot)
        }
        return try {
            AiModelNioFileOps.deleteRecursivelyIfExists(file, trustedRoot)
        } catch (e: LinkageError) {
            if (androidRuntime) AiModelOsSecureDelete.deleteRecursivelyIfExists(file, trustedRoot)
            else AiModelDeleteOutcome.Failed(e)
        } catch (e: UnsupportedOperationException) {
            if (androidRuntime) AiModelOsSecureDelete.deleteRecursivelyIfExists(file, trustedRoot)
            else AiModelDeleteOutcome.Failed(e)
        }
    }

    /** Compares real file identity without string-path aliasing; null means unverifiable/outside. */
    internal fun sameFileIdentity(fileA: File, fileB: File, trustedRoot: File): Boolean? {
        val androidRuntime = isAndroidRuntime()
        val sdkInt = if (androidRuntime) Build.VERSION.SDK_INT else Int.MAX_VALUE
        if (inspectionBackendFor(androidRuntime, sdkInt) == AiModelInspectionBackend.ANDROID_OS) {
            return AiModelOsSecureDelete.sameIdentity(fileA, fileB, trustedRoot)
        }
        return try {
            AiModelNioFileOps.sameIdentity(fileA, fileB, trustedRoot)
        } catch (e: LinkageError) {
            if (androidRuntime) AiModelOsSecureDelete.sameIdentity(fileA, fileB, trustedRoot)
            else null
        } catch (e: UnsupportedOperationException) {
            if (androidRuntime) AiModelOsSecureDelete.sameIdentity(fileA, fileB, trustedRoot)
            else null
        }
    }

    private fun isAndroidRuntime(): Boolean {
        val vm = System.getProperty("java.vm.name") ?: return false
        return vm.contains("Dalvik", ignoreCase = true) || vm.contains("ART", ignoreCase = true)
    }
}

/** Lexically normalizes an absolute path into components without resolving symlinks. */
internal fun aiModelAbsolutePathComponents(file: File): List<String> {
    val absolute = file.absolutePath
    val separator = File.separatorChar
    val parts = absolute.split(separator)
    val stack = ArrayList<String>()
    for (part in parts) {
        when {
            part.isEmpty() || part == "." -> Unit
            part == ".." -> if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
            else -> stack.add(part)
        }
    }
    return stack
}

/** Returns the components of [file] relative to [trustedRoot], or null when it would escape. */
internal fun aiModelRelativePathComponents(
    trustedRoot: File,
    file: File
): List<String>? {
    val rootComponents = aiModelAbsolutePathComponents(trustedRoot)
    val fileComponents = aiModelAbsolutePathComponents(file)
    if (rootComponents.isEmpty() || fileComponents.size <= rootComponents.size) return null
    if (fileComponents.subList(0, rootComponents.size) != rootComponents) return null
    return fileComponents.subList(rootComponents.size, fileComponents.size)
}

/** Lexically normalized absolute path string built from validated components. */
internal fun aiModelNormalizedPath(file: File): String {
    val components = aiModelAbsolutePathComponents(file)
    if (components.isEmpty()) return File.separator
    return components.joinToString(File.separator, prefix = File.separator)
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

    fun syncFile(file: File) {
        FileChannel.open(
            file.toPath(),
            StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS
        ).use { channel ->
            channel.force(true)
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

    fun deleteIfExists(file: File, trustedRoot: File): AiModelDeleteOutcome =
        withAnchoredParent(
            trustedRoot = trustedRoot,
            file = file,
            missing = { AiModelDeleteOutcome.Missing },
            failed = { AiModelDeleteOutcome.Failed(it) }
        ) { parent, name ->
            when (val state = inspectEntry(parent, name)) {
                AiModelPathState.Missing -> AiModelDeleteOutcome.Missing
                is AiModelPathState.Failed -> AiModelDeleteOutcome.Failed(state.error)
                is AiModelPathState.Present -> when {
                    state.regularFile || state.symlink -> deleteFileEntry(parent, name)
                    else -> AiModelDeleteOutcome.Failed(
                        IOException("Refusing to delete directory path ${name.fileName}")
                    )
                }
            }
        }

    fun deleteRecursivelyIfExists(file: File, trustedRoot: File): AiModelDeleteOutcome =
        withAnchoredParent(
            trustedRoot = trustedRoot,
            file = file,
            missing = { AiModelDeleteOutcome.Missing },
            failed = { AiModelDeleteOutcome.Failed(it) }
        ) { parent, name ->
            deleteEntryRecursively(parent, name)
        }

    fun sameIdentity(fileA: File, fileB: File, trustedRoot: File): Boolean? {
        if (aiModelRelativePathComponents(trustedRoot, fileA) == null) return null
        if (aiModelRelativePathComponents(trustedRoot, fileB) == null) return null
        return try {
            val attrsA = Files.readAttributes(
                fileA.toPath(),
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS
            )
            val attrsB = Files.readAttributes(
                fileB.toPath(),
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS
            )
            val keyA = attrsA.fileKey() ?: return null
            val keyB = attrsB.fileKey() ?: return null
            keyA == keyB
        } catch (e: NoSuchFileException) {
            false
        } catch (e: IOException) {
            null
        } catch (e: SecurityException) {
            null
        }
    }

    private fun <T> withAnchoredParent(
        trustedRoot: File,
        file: File,
        missing: () -> T,
        failed: (Throwable) -> T,
        block: (SecureDirectoryStream<Path>, Path) -> T
    ): T {
        val relative = aiModelRelativePathComponents(trustedRoot, file)
            ?: return failed(IOException("Target is outside the trusted deletion root"))
        val rootComponents = aiModelAbsolutePathComponents(trustedRoot)
        if (rootComponents.isEmpty()) {
            return failed(IOException("Refusing to delete the filesystem root"))
        }
        val rootPath = Paths.get(aiModelNormalizedPath(trustedRoot))
        var base: SecureDirectoryStream<Path>? = null
        var components: List<String>? = null
        val parentPath = rootPath.parent
        if (parentPath != null) {
            var parentStream: SecureDirectoryStream<Path>? = null
            try {
                val stream = Files.newDirectoryStream(parentPath)
                val secure = stream as? SecureDirectoryStream<Path>
                if (secure != null) parentStream = secure else closeQuietly(stream)
            } catch (_: NoSuchFileException) {
            } catch (_: IOException) {
            } catch (_: SecurityException) {
            }
            if (parentStream != null) {
                if (!verifyDirectoryStream(parentStream)) {
                    closeQuietly(parentStream)
                    return failed(IOException("Trusted base is not a real directory"))
                }
                val rootName = rootPath.fileName?.toString()
                if (rootName == null) {
                    closeQuietly(parentStream)
                    return failed(IOException("Trusted root has no entry name"))
                }
                base = parentStream
                components = listOf(rootName) + relative
            }
        }
        if (base == null) {
            val stream = try {
                Files.newDirectoryStream(rootPath)
            } catch (e: NoSuchFileException) {
                return missing()
            } catch (e: IOException) {
                return failed(e)
            } catch (e: SecurityException) {
                return failed(e)
            }
            val secure = stream as? SecureDirectoryStream<Path>
            if (secure == null) {
                closeQuietly(stream)
                return failed(UnsupportedOperationException("SecureDirectoryStream is unavailable"))
            }
            if (!verifyDirectoryStream(secure)) {
                closeQuietly(secure)
                return failed(IOException("Trusted deletion root is not a real directory"))
            }
            base = secure
            components = relative
        }
        var current = base!!
        return try {
            val parts = components!!
            for (index in 0 until parts.size - 1) {
                val componentName = parts[index]
                AiModelPathInspector.beforeRelativeOpenHook?.invoke(componentName)
                val next = try {
                    current.newDirectoryStream(Paths.get(componentName), LinkOption.NOFOLLOW_LINKS)
                } catch (e: NoSuchFileException) {
                    return missing()
                } catch (e: IOException) {
                    return failed(e)
                } catch (e: SecurityException) {
                    return failed(e)
                }
                if (!verifyDirectoryStream(next)) {
                    closeQuietly(next)
                    return failed(IOException("Traversal component is not a real directory"))
                }
                closeQuietly(current)
                current = next
            }
            block(current, Paths.get(parts.last()))
        } catch (e: UnsupportedOperationException) {
            throw e
        } catch (e: IOException) {
            failed(e)
        } catch (e: SecurityException) {
            failed(e)
        } finally {
            closeQuietly(current)
        }
    }

    private fun verifyDirectoryStream(stream: SecureDirectoryStream<Path>): Boolean {
        return try {
            val attributes = stream
                .getFileAttributeView(BasicFileAttributeView::class.java)
                ?.readAttributes()
                ?: return false
            attributes.isDirectory && !attributes.isSymbolicLink
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private fun inspectEntry(
        parent: SecureDirectoryStream<Path>,
        name: Path
    ): AiModelPathState {
        return try {
            val view = parent.getFileAttributeView(
                name,
                BasicFileAttributeView::class.java,
                LinkOption.NOFOLLOW_LINKS
            ) ?: return AiModelPathState.Failed(IOException("No attribute view for ${name.fileName}"))
            val attributes = view.readAttributes()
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

    private fun deleteEntryRecursively(
        parent: SecureDirectoryStream<Path>,
        name: Path
    ): AiModelDeleteOutcome {
        return when (val state = inspectEntry(parent, name)) {
            AiModelPathState.Missing -> AiModelDeleteOutcome.Missing
            is AiModelPathState.Failed -> AiModelDeleteOutcome.Failed(state.error)
            is AiModelPathState.Present -> when {
                state.regularFile || state.symlink -> deleteFileEntry(parent, name)
                else -> deleteDirectoryTree(parent, name)
            }
        }
    }

    private fun deleteDirectoryTree(
        parent: SecureDirectoryStream<Path>,
        name: Path
    ): AiModelDeleteOutcome {
        AiModelPathInspector.beforeRecursiveDirectoryOpenHook?.invoke()
        val child = try {
            parent.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS)
        } catch (e: NoSuchFileException) {
            return AiModelDeleteOutcome.Missing
        } catch (e: IOException) {
            return AiModelDeleteOutcome.Failed(e)
        } catch (e: SecurityException) {
            return AiModelDeleteOutcome.Failed(e)
        }
        try {
            val names = ArrayList<Path>()
            val iterator = child.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                val entryName = entry.fileName
                    ?: return AiModelDeleteOutcome.Failed(IOException("Missing child name"))
                names.add(entryName)
            }
            for (childName in names) {
                val result = deleteEntryRecursively(child, childName)
                if (!result.succeeded) return result
            }
        } catch (e: IOException) {
            return AiModelDeleteOutcome.Failed(e)
        } catch (e: SecurityException) {
            return AiModelDeleteOutcome.Failed(e)
        } finally {
            closeQuietly(child)
        }
        return deleteDirectoryEntry(parent, name)
    }

    private fun deleteFileEntry(
        parent: SecureDirectoryStream<Path>,
        name: Path
    ): AiModelDeleteOutcome {
        return try {
            parent.deleteFile(name)
            AiModelDeleteOutcome.Deleted
        } catch (e: NoSuchFileException) {
            AiModelDeleteOutcome.Missing
        } catch (e: IOException) {
            afterFailedEntryDelete(parent, name, e)
        } catch (e: SecurityException) {
            AiModelDeleteOutcome.Failed(e)
        }
    }

    private fun deleteDirectoryEntry(
        parent: SecureDirectoryStream<Path>,
        name: Path
    ): AiModelDeleteOutcome {
        return try {
            parent.deleteDirectory(name)
            AiModelDeleteOutcome.Deleted
        } catch (e: NoSuchFileException) {
            AiModelDeleteOutcome.Missing
        } catch (e: IOException) {
            afterFailedEntryDelete(parent, name, e)
        } catch (e: SecurityException) {
            AiModelDeleteOutcome.Failed(e)
        }
    }

    private fun afterFailedEntryDelete(
        parent: SecureDirectoryStream<Path>,
        name: Path,
        error: IOException
    ): AiModelDeleteOutcome {
        return when (val after = inspectEntry(parent, name)) {
            AiModelPathState.Missing -> AiModelDeleteOutcome.Missing
            is AiModelPathState.Failed -> AiModelDeleteOutcome.Failed(after.error)
            is AiModelPathState.Present -> AiModelDeleteOutcome.Failed(
                IOException("Could not delete ${name.fileName}", error)
            )
        }
    }

    private fun closeQuietly(stream: DirectoryStream<Path>) {
        try {
            stream.close()
        } catch (_: IOException) {
        } catch (_: SecurityException) {
        }
    }
}

/** API 24/25 fd-anchored secure deletion using android.system.Os and /proc/self/fd. */
internal object AiModelOsSecureDelete {
    private const val PROC_SELF_FD = "/proc/self/fd"

    fun deleteIfExists(file: File, trustedRoot: File): AiModelDeleteOutcome =
        withAnchoredParent(
            trustedRoot = trustedRoot,
            file = file,
            missing = { AiModelDeleteOutcome.Missing },
            failed = { AiModelDeleteOutcome.Failed(it) }
        ) { parentFd, name ->
            when (val state = inspectAt(parentFd, name)) {
                AiModelPathState.Missing -> AiModelDeleteOutcome.Missing
                is AiModelPathState.Failed -> AiModelDeleteOutcome.Failed(state.error)
                is AiModelPathState.Present -> when {
                    state.regularFile || state.symlink -> removeAt(parentFd, name)
                    else -> AiModelDeleteOutcome.Failed(
                        IOException("Refusing to delete directory path $name")
                    )
                }
            }
        }

    fun deleteRecursivelyIfExists(file: File, trustedRoot: File): AiModelDeleteOutcome =
        withAnchoredParent(
            trustedRoot = trustedRoot,
            file = file,
            missing = { AiModelDeleteOutcome.Missing },
            failed = { AiModelDeleteOutcome.Failed(it) }
        ) { parentFd, name ->
            deleteRecursivelyAt(parentFd, name)
        }

    fun sameIdentity(fileA: File, fileB: File, trustedRoot: File): Boolean? {
        if (aiModelRelativePathComponents(trustedRoot, fileA) == null) return null
        if (aiModelRelativePathComponents(trustedRoot, fileB) == null) return null
        return try {
            val statA = Os.lstat(aiModelNormalizedPath(fileA))
            val statB = Os.lstat(aiModelNormalizedPath(fileB))
            statA.st_dev == statB.st_dev && statA.st_ino == statB.st_ino
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.ENOENT) false else null
        } catch (e: IOException) {
            null
        } catch (e: SecurityException) {
            null
        }
    }

    private fun <T> withAnchoredParent(
        trustedRoot: File,
        file: File,
        missing: () -> T,
        failed: (Throwable) -> T,
        block: (Int, String) -> T
    ): T {
        val relative = aiModelRelativePathComponents(trustedRoot, file)
            ?: return failed(IOException("Target is outside the trusted deletion root"))
        val rootComponents = aiModelAbsolutePathComponents(trustedRoot)
        if (rootComponents.isEmpty()) {
            return failed(IOException("Refusing to delete the filesystem root"))
        }
        val rootPath = aiModelNormalizedPath(trustedRoot)
        var baseFd: Int? = null
        var components: List<String>? = null
        val parentPath = if (rootComponents.size > 1) {
            "/" + rootComponents.dropLast(1).joinToString("/")
        } else {
            null
        }
        if (parentPath != null) {
            try {
                baseFd = openDirectory(parentPath)
                components = listOf(rootComponents.last()) + relative
            } catch (_: ErrnoException) {
            } catch (_: IOException) {
            } catch (_: SecurityException) {
            }
        }
        if (baseFd == null) {
            val fd = try {
                openDirectory(rootPath)
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.ENOENT) return missing()
                return failed(IOException("Could not open trusted deletion root", e))
            } catch (e: IOException) {
                return failed(e)
            } catch (e: SecurityException) {
                return failed(e)
            }
            baseFd = fd
            components = relative
        }
        var current = baseFd!!
        try {
            val parts = components!!
            for (index in 0 until parts.size - 1) {
                val component = parts[index]
                AiModelPathInspector.beforeRelativeOpenHook?.invoke(component)
                val next = try {
                    openDirectory(anchoredPath(current, component))
                } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.ENOENT) return missing()
                    return failed(e)
                } catch (e: IOException) {
                    return failed(e)
                } catch (e: SecurityException) {
                    return failed(e)
                }
                closeFd(current)
                current = next
            }
            return block(current, parts.last())
        } finally {
            closeFd(current)
        }
    }

    private fun openDirectory(path: String, expected: StructStat? = null): Int {
        val flags = OsConstants.O_RDONLY or AI_MODEL_O_CLOEXEC or OsConstants.O_NOFOLLOW or
            OsConstants.O_NONBLOCK
        val raw = Os.open(path, flags, 0)
        val descriptor = try {
            ParcelFileDescriptor.dup(raw)
        } catch (e: Exception) {
            try {
                Os.close(raw)
            } catch (_: ErrnoException) {
            }
            throw IOException("Could not duplicate directory descriptor", e)
        }
        try {
            Os.close(raw)
        } catch (_: ErrnoException) {
        }
        try {
            val stat = Os.fstat(descriptor.fileDescriptor)
            val format = stat.st_mode and OsConstants.S_IFMT
            if (format != OsConstants.S_IFDIR) {
                throw IOException("Not a real directory: $path")
            }
            if (expected != null &&
                (stat.st_dev != expected.st_dev || stat.st_ino != expected.st_ino)
            ) {
                throw IOException("Trusted deletion root changed during open")
            }
        } catch (e: Exception) {
            descriptor.close()
            throw e
        }
        return descriptor.detachFd()
    }

    private fun inspectAt(parentFd: Int, name: String): AiModelPathState {
        return try {
            val stat = Os.lstat(anchoredPath(parentFd, name))
            val format = stat.st_mode and OsConstants.S_IFMT
            AiModelPathState.Present(
                regularFile = format == OsConstants.S_IFREG,
                size = stat.st_size,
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

    private fun deleteRecursivelyAt(parentFd: Int, name: String): AiModelDeleteOutcome {
        return when (val state = inspectAt(parentFd, name)) {
            AiModelPathState.Missing -> AiModelDeleteOutcome.Missing
            is AiModelPathState.Failed -> AiModelDeleteOutcome.Failed(state.error)
            is AiModelPathState.Present -> when {
                state.regularFile || state.symlink -> removeAt(parentFd, name)
                else -> deleteDirectoryTreeAt(parentFd, name)
            }
        }
    }

    private fun deleteDirectoryTreeAt(parentFd: Int, name: String): AiModelDeleteOutcome {
        AiModelPathInspector.beforeRecursiveDirectoryOpenHook?.invoke()
        val childFd = try {
            openDirectory(anchoredPath(parentFd, name))
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.ENOENT) return AiModelDeleteOutcome.Missing
            return AiModelDeleteOutcome.Failed(e)
        } catch (e: IOException) {
            return AiModelDeleteOutcome.Failed(e)
        }
        try {
            val children = File("$PROC_SELF_FD/$childFd").list()
                ?: return AiModelDeleteOutcome.Failed(
                    IOException("Could not list directory $name")
                )
            for (childName in children) {
                val result = deleteRecursivelyAt(childFd, childName)
                if (!result.succeeded) return result
            }
        } finally {
            closeFd(childFd)
        }
        return removeAt(parentFd, name)
    }

    private fun removeAt(parentFd: Int, name: String): AiModelDeleteOutcome {
        return try {
            Os.remove(anchoredPath(parentFd, name))
            AiModelDeleteOutcome.Deleted
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.ENOENT) {
                AiModelDeleteOutcome.Missing
            } else {
                when (val after = inspectAt(parentFd, name)) {
                    AiModelPathState.Missing -> AiModelDeleteOutcome.Missing
                    is AiModelPathState.Failed -> AiModelDeleteOutcome.Failed(after.error)
                    is AiModelPathState.Present -> AiModelDeleteOutcome.Failed(
                        IOException("Could not delete $name", e)
                    )
                }
            }
        } catch (e: IOException) {
            AiModelDeleteOutcome.Failed(e)
        } catch (e: SecurityException) {
            AiModelDeleteOutcome.Failed(e)
        }
    }

    private fun anchoredPath(parentFd: Int, name: String): String =
        "$PROC_SELF_FD/$parentFd/$name"

    private fun closeFd(fd: Int) {
        try {
            val descriptor = ParcelFileDescriptor.adoptFd(fd)
            descriptor.close()
        } catch (_: IOException) {
        } catch (_: RuntimeException) {
        }
    }
}

/** Small logging bridge to avoid importing Timber into low-level inspection code. */
private object TimberShim {
    fun warn(message: String, error: Throwable) {
        timber.log.Timber.w(error, message)
    }
}
