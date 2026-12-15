package cn.devcxl.photosync.gphoto

import java.io.File

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Pins the blocking transient stage phase: raw path bytes go straight to the streaming port,
 * staging happens inside the caller's serial turn, and a failed or cancelled stream never
 * deletes a complete file.
 */
class GphotoTransientStagingHandoffTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun shouldBeReadyOnlyForAnAbsoluteWritableDirectory() {
        val directory = tempFolder.newFolder("staging")

        assertTrue(handoff(directory = directory).isReady())
        assertFalse(handoff(directory = File(directory, "missing")).isReady())
        assertFalse(handoff(directory = File("relative-staging")).isReady())
        assertFalse(handoff(directory = directory, sessionReady = { false }).isReady())
    }

    @Test
    fun shouldPassRawPathBytes_andReportTheCompleteStagingFile() {
        val directory = tempFolder.newFolder("staging")
        val folder = byteArrayOf(
            '/'.code.toByte(),
            's'.code.toByte(),
            0xFF.toByte(),
            '|'.code.toByte(),
            '\n'.code.toByte(),
        )
        val name = byteArrayOf(
            'c'.code.toByte(),
            'a'.code.toByte(),
            'p'.code.toByte(),
            't'.code.toByte(),
            0x80.toByte(),
        )
        val stream = FakeStream { file ->
            file.writeBytes(byteArrayOf(1, 2, 3))
            GphotoTransientStreamResult.Success(bytesWritten = 3, totalBytes = 3)
        }
        val handoff = GphotoTransientStagingHandoff(stream, directory)

        val result = handoff.stageItem(item(folder = folder, name = name))

        val staged = result as GphotoTransientStageResult.Staged
        assertArrayEquals(folder, stream.calls.single().folder)
        assertArrayEquals(name, stream.calls.single().name)
        assertEquals(directory, staged.stagingFile.parentFile)
        assertTrue(staged.stagingFile.exists())
    }

    @Test
    fun shouldNotCreateAFile_whenTheStreamFails() {
        val directory = tempFolder.newFolder("staging")
        val stream = FakeStream { GphotoTransientStreamResult.Failure(-7, "I/O problem", 0, true) }
        val handoff = GphotoTransientStagingHandoff(stream, directory)

        val result = handoff.stageItem(item())

        val failed = result as GphotoTransientStageResult.Failed
        assertNull(failed.stagingFile)
        assertFalse(failed.completeFileRetained)
        assertEquals("I/O problem", failed.reason)
    }

    @Test
    fun shouldRetainPartialFile_whenCancellationCleanupFails() {
        val directory = tempFolder.newFolder("staging")
        val stream = FakeStream { file ->
            file.writeBytes(byteArrayOf(1))
            GphotoTransientStreamResult.Cancelled(bytesWritten = 1, stagingFileRemoved = false)
        }
        val handoff = GphotoTransientStagingHandoff(stream, directory)

        val result = handoff.stageItem(item())

        val failed = result as GphotoTransientStageResult.Failed
        assertFalse(failed.completeFileRetained)
        assertNotNull(failed.stagingFile)
        assertTrue(failed.stagingFile!!.exists())
    }

    @Test
    fun shouldNotStream_whenTheStagingNameIsUnsafe() {
        val directory = tempFolder.newFolder("staging")
        val stream = FakeStream { GphotoTransientStreamResult.Success(0, 0) }
        val handoff = GphotoTransientStagingHandoff(
            stream = stream,
            stagingDirectory = directory,
            nameFor = GphotoTransientStagingName { "../escape" },
        )

        val target = handoff.stagingTarget(item())

        assertNull(target)
        assertTrue(stream.calls.isEmpty())
    }

    @Test
    fun shouldUseSessionOrderInTheDefaultStagingName() {
        val directory = tempFolder.newFolder("staging")
        val stream = FakeStream { file ->
            file.writeBytes(byteArrayOf(1))
            GphotoTransientStreamResult.Success(1, 1)
        }
        val handoff = GphotoTransientStagingHandoff(stream, directory)

        handoff.stageItem(item(sequence = 1, name = "same.jpg".toByteArray()))
        handoff.stageItem(item(sequence = 2, name = "same.jpg".toByteArray()))

        assertEquals(2, stream.calls.size)
        assertNotEquals(stream.calls[0].stagingFile.name, stream.calls[1].stagingFile.name)
        assertTrue(stream.calls[0].stagingFile.name.contains("7-1"))
        assertTrue(stream.calls[1].stagingFile.name.contains("7-2"))
    }

    @Test
    fun shouldNotStream_whenTheSessionIsNotReady() {
        val directory = tempFolder.newFolder("staging")
        val stream = FakeStream { GphotoTransientStreamResult.Success(0, 0) }
        val handoff = GphotoTransientStagingHandoff(
            stream = stream,
            stagingDirectory = directory,
            sessionReady = { false },
        )

        assertNotNull(handoff.stagingTarget(item()))
        assertEquals(
            GphotoTransientStageResult.NotReady,
            handoff.stage(item(), File(directory, "unused.staging")),
        )
        assertTrue(stream.calls.isEmpty())
    }

    @Test
    fun shouldRetainFile_whenTheStreamThrowsAfterWriting() {
        val directory = tempFolder.newFolder("staging")
        val stream = FakeStream { file ->
            file.writeBytes(byteArrayOf(1, 2))
            throw IllegalStateException("transport reset")
        }
        val handoff = GphotoTransientStagingHandoff(stream, directory)

        val result = handoff.stageItem(item())

        val failed = result as GphotoTransientStageResult.Failed
        assertFalse(failed.completeFileRetained)
        assertNotNull(failed.stagingFile)
        assertTrue(failed.stagingFile!!.exists())
        assertTrue(failed.reason.contains("transport reset"))
    }

    private fun GphotoTransientStagingHandoff.stageItem(
        item: GphotoTransientItem,
    ): GphotoTransientStageResult {
        val target = stagingTarget(item) ?: return GphotoTransientStageResult.NotReady
        return stage(item, target)
    }

    private fun handoff(
        directory: File,
        sessionReady: () -> Boolean = { true },
    ): GphotoTransientStagingHandoff = GphotoTransientStagingHandoff(
        stream = FakeStream { GphotoTransientStreamResult.Success(0, 0) },
        stagingDirectory = directory,
        sessionReady = sessionReady,
    )

    private fun item(
        sequence: Long = 1,
        folder: ByteArray = "/".toByteArray(),
        name: ByteArray = "capt_IMG.JPG".toByteArray(),
    ): GphotoTransientItem = GphotoTransientItem(
        generation = 7,
        sequence = sequence,
        event = GphotoCameraEvent(
            type = GphotoEventType.FILE_ADDED,
            objectScope = GphotoObjectScope.TRANSIENT,
            folderBytes = folder,
            nameBytes = name,
            detailBytes = null,
        ),
        identityToken = "token-$sequence",
    )

    private class FakeStream(
        private val behavior: (File) -> GphotoTransientStreamResult,
    ) : GphotoTransientObjectStream {
        data class Call(
            val folder: ByteArray,
            val name: ByteArray,
            val stagingFile: File,
        )

        val calls = mutableListOf<Call>()

        override fun download(
            folder: ByteArray,
            name: ByteArray,
            stagingFile: File,
        ): GphotoTransientStreamResult {
            calls += Call(folder.copyOf(), name.copyOf(), stagingFile)
            return behavior(stagingFile)
        }
    }
}
