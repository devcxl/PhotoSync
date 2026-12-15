package cn.devcxl.photosync.gphoto

import java.io.File

import kotlinx.coroutines.runBlocking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

import cn.devcxl.photosync.ptp.camera.CameraImportJobState
import cn.devcxl.photosync.ptp.camera.InMemoryCameraImportJournal
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink

/**
 * A no-token retry copies the item with a new attempt, but stays the same durable task. The
 * retry must get a fresh attempt-scoped file (exclusive create), keep exactly one journal row,
 * and never delete the previous partial just because the item is retried. A later same-name
 * event is a different task.
 */
class GphotoTransientHandoffRetryTest {

    @Test
    fun shouldKeepOneTaskAcrossRetries_withANewAttemptFile_andStartANewTaskForANewEvent() =
        runBlocking {
            val directory = File.createTempFile("transient-handoff", "").let { probe ->
                probe.delete()
                probe.mkdirs()
                probe
            }
            try {
                val journal = InMemoryCameraImportJournal()
                val handoff = JournalingTransientHandoff(
                    stream = FakeStream(),
                    stagingDirectory = directory,
                    deviceKey = "event-camera",
                    journal = journal,
                    diagnosticSink = PtpDiagnosticSink.NoOp,
                )
                val first = fixture(sequence = 1)

                val firstTarget = handoff.stagingTarget(first)!!
                val firstResult = handoff.stage(first, firstTarget)
                assertTrue(firstResult is GphotoTransientStageResult.Failed)
                val pending = journal.jobs("event-camera").single()
                assertEquals(CameraImportJobState.PENDING, pending.state)
                val oldPartial = File(pending.partialPath!!)
                assertTrue(oldPartial.exists())

                val retry = first.copy(attempt = 1)
                val retryTarget = handoff.stagingTarget(retry)!!
                assertNotEquals("retry must get a new attempt-scoped path", firstTarget, retryTarget)

                assertTrue(handoff.stage(retry, retryTarget) is GphotoTransientStageResult.Staged)
                val retried = journal.jobs("event-camera")
                assertEquals("retry keeps exactly one task row", 1, retried.size)
                assertEquals(pending.jobKey, retried.single().jobKey)
                assertEquals(CameraImportJobState.FILE_READY, retried.single().state)
                assertTrue("the previous partial is not deleted by a retry", oldPartial.exists())
                assertTrue(File(retried.single().photoPath!!).exists())

                val second = fixture(sequence = 2)
                val secondTarget = handoff.stagingTarget(second)!!
                assertNotEquals(retryTarget, secondTarget)
                assertTrue(handoff.stage(second, secondTarget) is GphotoTransientStageResult.Staged)
                assertEquals(2, journal.jobs("event-camera").size)
            } finally {
                directory.deleteRecursively()
            }
        }

    private fun fixture(sequence: Long) = GphotoTransientItem(
        generation = 1,
        sequence = sequence,
        event = GphotoCameraEvent(
            type = GphotoEventType.FILE_ADDED,
            objectScope = GphotoObjectScope.TRANSIENT,
            folderBytes = "/".toByteArray(),
            nameBytes = "IMG_0001.JPG".toByteArray(),
            detailBytes = null,
        ),
        identityToken = null,
    )

    private class FakeStream : GphotoTransientObjectStream {
        private var calls = 0

        override fun download(
            folder: ByteArray,
            name: ByteArray,
            stagingFile: File,
        ): GphotoTransientStreamResult {
            calls++
            stagingFile.writeBytes(byteArrayOf(1, 2, 3))
            return if (calls == 1) {
                GphotoTransientStreamResult.Failure(
                    code = -1,
                    message = "simulated stream failure",
                    bytesWritten = 3,
                    stagingFileRemoved = false,
                )
            } else {
                GphotoTransientStreamResult.Success(bytesWritten = 3, totalBytes = 3)
            }
        }
    }
}
