package cn.devcxl.photosync.editor.vision

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

import android.app.Application
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Seam under test: strict path classification used before every journal/backup/probe decision.
 *
 * Covers the NIO path used on JVM/API 26+ and the direct Os.stat(String): StructStat path used on
 * API 24/25, including ordinary file, directory/non-regular, ENOENT and non-ENOENT errors.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AiModelPathInspectorTest {

    private val tempDir: File = Files.createTempDirectory("path-inspector").toFile()

    @After
    fun tearDown() {
        AiModelPathInspector.deleteOverride = null
        AiModelPathInspector.beforeRecursiveDirectoryOpenHook = null
        AiModelPathInspector.beforeRelativeOpenHook = null
        AiModelPathInspector.deleteRecursivelyIfExists(tempDir)
    }

    @Test
    fun shouldSelectAndroidOsBackendOnlyForApi24And25() {
        assertEquals(AiModelInspectionBackend.ANDROID_OS, inspectionBackendFor(true, 24))
        assertEquals(AiModelInspectionBackend.ANDROID_OS, inspectionBackendFor(true, 25))
        assertEquals(AiModelInspectionBackend.NIO, inspectionBackendFor(true, 26))
        assertEquals(AiModelInspectionBackend.NIO, inspectionBackendFor(false, 24))
    }

    @Test
    fun shouldUseTheRealOsLstatStringSignature() {
        val method = Os::class.java.getMethod("lstat", String::class.java)
        assertEquals("android.system.StructStat", method.returnType.name)
    }

    @Test
    fun shouldClassifyNioPathsStrictly() {
        val file = File(tempDir, "model.onnx").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val directory = File(tempDir, "dir").apply { mkdirs() }
        val missing = File(tempDir, "missing.onnx")
        val blockingParent = File(tempDir, "parent-file").apply { writeBytes(byteArrayOf(1)) }
        val notDirectoryChild = File(blockingParent, "child")

        assertEquals(
            AiModelPathState.Present(regularFile = true, size = 3L),
            AiModelPathInspector.inspect(file)
        )
        val directoryState = AiModelPathInspector.inspect(directory)
        assertTrue(directoryState is AiModelPathState.Present && !directoryState.regularFile)
        assertEquals(AiModelPathState.Missing, AiModelPathInspector.inspect(missing))
        assertTrue(AiModelPathInspector.inspect(notDirectoryChild) is AiModelPathState.Failed)
    }

    @Test
    fun shouldClassifyAndroidOsStatEntriesAndErrorsStrictly() {
        val file = File(tempDir, "probe.bin")
        val regular = AiModelPathInspector.inspectAndroidOs(file) {
            AiModelAndroidStat(OsConstants.S_IFREG or 0x1A4, 42L)
        }
        assertEquals(AiModelPathState.Present(regularFile = true, size = 42L), regular)

        val directory = AiModelPathInspector.inspectAndroidOs(file) {
            AiModelAndroidStat(OsConstants.S_IFDIR or 0x1ED, 0L)
        }
        assertEquals(AiModelPathState.Present(regularFile = false, size = 0L), directory)

        val symlink = AiModelPathInspector.inspectAndroidOs(file) {
            AiModelAndroidStat(OsConstants.S_IFLNK or 0x1FF, 12L)
        }
        assertEquals(
            AiModelPathState.Present(regularFile = false, size = 12L, symlink = true),
            symlink
        )

        val missing = AiModelPathInspector.inspectAndroidOs(file) {
            throw ErrnoException("missing", OsConstants.ENOENT)
        }
        assertEquals(AiModelPathState.Missing, missing)

        val denied = AiModelPathInspector.inspectAndroidOs(file) {
            throw ErrnoException("denied", OsConstants.EACCES)
        }
        assertTrue(denied is AiModelPathState.Failed)

        val ioError = AiModelPathInspector.inspectAndroidOs(file) {
            throw IOException("io failure")
        }
        assertTrue(ioError is AiModelPathState.Failed)
    }

    @Test
    fun shouldNotFollowSymlinksWhenInspectingDeletingOrCleaningRecursively() {
        val outsideDir = File(tempDir, "outside").apply { mkdirs() }
        val outsideFile = File(outsideDir, "keep.bin").apply {
            writeBytes(byteArrayOf(9, 8, 7))
        }
        val linkedFile = File(tempDir, "linked.bin").also {
            Files.createSymbolicLink(it.toPath(), outsideFile.toPath())
        }
        val linkedDir = File(tempDir, "linked-dir").also {
            Files.createSymbolicLink(it.toPath(), outsideDir.toPath())
        }
        val container = File(tempDir, "container").apply { mkdirs() }
        val childLink = File(container, "child-link").also {
            Files.createSymbolicLink(it.toPath(), outsideDir.toPath())
        }

        val fileState = AiModelPathInspector.inspect(linkedFile)
        assertTrue(fileState is AiModelPathState.Present && fileState.symlink && !fileState.regularFile)
        val dirState = AiModelPathInspector.inspect(linkedDir)
        assertTrue(dirState is AiModelPathState.Present && dirState.symlink && !dirState.regularFile)

        assertEquals(AiModelDeleteOutcome.Deleted, AiModelPathInspector.deleteIfExists(linkedFile))
        assertEquals(AiModelPathState.Missing, AiModelPathInspector.inspect(linkedFile))
        assertTrue(outsideFile.isFile)
        assertTrue(outsideFile.readBytes().contentEquals(byteArrayOf(9, 8, 7)))

        assertEquals(AiModelDeleteOutcome.Deleted, AiModelPathInspector.deleteRecursivelyIfExists(container))
        assertEquals(AiModelPathState.Missing, AiModelPathInspector.inspect(childLink))
        assertTrue(outsideDir.isDirectory)
        assertTrue(outsideFile.isFile)
        assertTrue(outsideFile.readBytes().contentEquals(byteArrayOf(9, 8, 7)))

        assertEquals(AiModelDeleteOutcome.Deleted, AiModelPathInspector.deleteRecursivelyIfExists(linkedDir))
        assertTrue(outsideDir.isDirectory)
        assertTrue(outsideFile.isFile)
        assertTrue(outsideFile.readBytes().contentEquals(byteArrayOf(9, 8, 7)))
    }

    @Test
    fun shouldRefuseDeletionThroughParentPathSymlink() {
        val outsideDir = File(tempDir, "outside-parent").apply { mkdirs() }
        val outsideFile = File(outsideDir, "keep.bin").apply {
            writeBytes(byteArrayOf(4, 5, 6))
        }
        val parentLink = File(tempDir, "parent-link").also {
            Files.createSymbolicLink(it.toPath(), outsideDir.toPath())
        }
        val throughLink = File(parentLink, "keep.bin")

        val single = AiModelPathInspector.deleteIfExists(throughLink)
        assertTrue(single is AiModelDeleteOutcome.Failed)
        val recursive = AiModelPathInspector.deleteRecursivelyIfExists(throughLink)
        assertTrue(recursive is AiModelDeleteOutcome.Failed)
        assertTrue(outsideFile.isFile)
        assertTrue(outsideFile.readBytes().contentEquals(byteArrayOf(4, 5, 6)))
    }

    @Test
    fun shouldNotEscape_whenDirectoryIsReplacedBySymlinkAfterInspection() {
        val outsideDir = File(tempDir, "outside-race").apply { mkdirs() }
        val outsideFile = File(outsideDir, "keep.bin").apply {
            writeBytes(byteArrayOf(7, 8, 9))
        }
        val victim = File(tempDir, "victim-dir").apply { mkdirs() }
        val moved = File(tempDir, "victim-dir-moved")
        File(victim, "inside.bin").writeBytes(byteArrayOf(1, 2, 3))
        var swapped = false
        AiModelPathInspector.beforeRecursiveDirectoryOpenHook = {
            if (!swapped) {
                swapped = true
                Files.move(victim.toPath(), moved.toPath())
                Files.createSymbolicLink(victim.toPath(), outsideDir.toPath())
            }
        }

        val outcome = AiModelPathInspector.deleteRecursivelyIfExists(victim)

        assertTrue(swapped)
        assertTrue(outcome is AiModelDeleteOutcome.Failed)
        assertTrue(outsideFile.isFile)
        assertTrue(outsideFile.readBytes().contentEquals(byteArrayOf(7, 8, 9)))
        assertTrue(File(moved, "inside.bin").isFile)
        AiModelPathInspector.beforeRecursiveDirectoryOpenHook = null
        assertEquals(AiModelDeleteOutcome.Deleted, AiModelPathInspector.deleteRecursivelyIfExists(moved))
        assertEquals(AiModelDeleteOutcome.Deleted, AiModelPathInspector.deleteRecursivelyIfExists(victim))
        assertTrue(outsideFile.isFile)
        assertTrue(outsideFile.readBytes().contentEquals(byteArrayOf(7, 8, 9)))
    }

    @Test
    fun shouldDeleteInsideTrustedRoot_whenAncestorIsSearchOnly() {
        val privateParent = File(tempDir, "private-parent").apply { mkdirs() }
        val trustedRoot = File(privateParent, "files").apply { mkdirs() }
        val container = File(trustedRoot, "models/model-a").apply { mkdirs() }
        val nested = File(container, "nested").apply { mkdirs() }
        File(nested, "keep.bin").writeBytes(byteArrayOf(1, 2, 3))
        val single = File(trustedRoot, "single.bin").apply { writeBytes(byteArrayOf(4, 5)) }
        Files.setPosixFilePermissions(
            privateParent.toPath(),
            PosixFilePermissions.fromString("--x------")
        )
        try {
            assertEquals(
                AiModelDeleteOutcome.Deleted,
                AiModelPathInspector.deleteRecursivelyIfExists(container, trustedRoot)
            )
            assertFalse(container.exists())
            assertEquals(
                AiModelDeleteOutcome.Deleted,
                AiModelPathInspector.deleteIfExists(single, trustedRoot)
            )
            assertFalse(single.exists())
        } finally {
            Files.setPosixFilePermissions(
                privateParent.toPath(),
                PosixFilePermissions.fromString("rwx------")
            )
        }
    }

    @Test
    fun shouldRefuseSymlinkedTrustedRootAndDeleteOnlyTheLinkWhenRequestedDirectly() {
        val outsideDir = File(tempDir, "outside-root").apply { mkdirs() }
        val outsideFile = File(outsideDir, "keep.bin").apply {
            writeBytes(byteArrayOf(6, 7, 8))
        }
        val rootLink = File(tempDir, "root-link").also {
            Files.createSymbolicLink(it.toPath(), outsideDir.toPath())
        }
        val throughRoot = File(rootLink, "keep.bin")

        assertTrue(AiModelPathInspector.deleteIfExists(throughRoot, rootLink) is AiModelDeleteOutcome.Failed)
        assertTrue(
            AiModelPathInspector.deleteRecursivelyIfExists(throughRoot, rootLink)
                is AiModelDeleteOutcome.Failed
        )
        assertTrue(AiModelPathInspector.deleteIfExists(throughRoot, tempDir) is AiModelDeleteOutcome.Failed)
        assertTrue(outsideFile.isFile)
        assertTrue(outsideFile.readBytes().contentEquals(byteArrayOf(6, 7, 8)))

        assertEquals(AiModelDeleteOutcome.Deleted, AiModelPathInspector.deleteRecursivelyIfExists(rootLink))
        assertFalse(rootLink.exists())
        assertTrue(outsideDir.isDirectory)
        assertTrue(outsideFile.isFile)
        assertTrue(outsideFile.readBytes().contentEquals(byteArrayOf(6, 7, 8)))
    }

    @Test
    fun shouldRejectRootSwapAfterTrustedBaseOpened() {
        val trusted = File(tempDir, "trusted-root").apply { mkdirs() }
        val container = File(trusted, "container").apply { mkdirs() }
        val victim = File(container, "inside.bin").apply { writeBytes(byteArrayOf(2, 3)) }
        val moved = File(tempDir, "trusted-root-moved")
        val outside = File(tempDir, "outside-root-race").apply { mkdirs() }
        val outsideFile = File(outside, "keep.bin").apply { writeBytes(byteArrayOf(9, 9)) }
        var swapped = false
        AiModelPathInspector.beforeRelativeOpenHook = { name ->
            if (!swapped && name == trusted.name) {
                swapped = true
                Files.move(trusted.toPath(), moved.toPath())
                Files.createSymbolicLink(trusted.toPath(), outside.toPath())
            }
        }

        val outcome = AiModelPathInspector.deleteIfExists(victim, trusted)

        assertTrue(swapped)
        assertTrue(outcome is AiModelDeleteOutcome.Failed)
        assertTrue(outsideFile.isFile)
        assertTrue(outsideFile.readBytes().contentEquals(byteArrayOf(9, 9)))
        assertTrue(File(moved, "container/inside.bin").isFile)
        AiModelPathInspector.beforeRelativeOpenHook = null
        assertEquals(AiModelDeleteOutcome.Deleted, AiModelPathInspector.deleteRecursivelyIfExists(moved))
        assertEquals(AiModelDeleteOutcome.Deleted, AiModelPathInspector.deleteRecursivelyIfExists(trusted))
        assertTrue(outsideFile.isFile)
    }

    @Test
    fun shouldRejectParentSwapBelowTrustedRootAfterBaseOpened() {
        val trusted = File(tempDir, "trusted-parent").apply { mkdirs() }
        val container = File(trusted, "container").apply { mkdirs() }
        val victim = File(container, "inside.bin").apply { writeBytes(byteArrayOf(4, 4)) }
        val moved = File(trusted, "container-moved")
        val outside = File(tempDir, "outside-parent-race").apply { mkdirs() }
        val outsideFile = File(outside, "keep.bin").apply { writeBytes(byteArrayOf(8, 8)) }
        var locked = false
        AiModelPathInspector.beforeRelativeOpenHook = { name ->
            if (!locked && name == container.name) {
                locked = true
                Files.move(container.toPath(), moved.toPath())
                Files.createSymbolicLink(container.toPath(), outside.toPath())
            }
        }

        val outcome = AiModelPathInspector.deleteIfExists(victim, trusted)

        assertTrue(locked)
        assertTrue(outcome is AiModelDeleteOutcome.Failed)
        assertTrue(outsideFile.isFile)
        assertTrue(outsideFile.readBytes().contentEquals(byteArrayOf(8, 8)))
        assertTrue(File(moved, "inside.bin").isFile)
        AiModelPathInspector.beforeRelativeOpenHook = null
        assertEquals(AiModelDeleteOutcome.Deleted, AiModelPathInspector.deleteRecursivelyIfExists(moved))
        assertEquals(AiModelDeleteOutcome.Deleted, AiModelPathInspector.deleteRecursivelyIfExists(container))
        assertTrue(outsideFile.isFile)
    }

    @Test
    fun shouldOnlyTreatExplicitMissingOrDeletedAsDeleteSuccess() {
        val file = File(tempDir, "delete.bin").apply { writeBytes(byteArrayOf(1)) }
        val missing = File(tempDir, "absent.bin")
        val directory = File(tempDir, "delete-dir").apply { mkdirs() }

        assertEquals(AiModelDeleteOutcome.Deleted, AiModelPathInspector.deleteIfExists(file))
        assertEquals(AiModelDeleteOutcome.Missing, AiModelPathInspector.deleteIfExists(missing))
        assertEquals(AiModelDeleteOutcome.Missing, AiModelPathInspector.deleteIfExists(file))
        assertTrue(AiModelPathInspector.deleteIfExists(directory) is AiModelDeleteOutcome.Failed)

        val second = File(tempDir, "blocked.bin").apply { writeBytes(byteArrayOf(2)) }
        AiModelPathInspector.deleteOverride = { target ->
            if (target == second) AiModelDeleteOutcome.Failed(IOException("permission denied"))
            else null
        }
        assertTrue(AiModelPathInspector.deleteIfExists(second) is AiModelDeleteOutcome.Failed)
        assertTrue(second.isFile)
    }
}
