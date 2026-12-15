package cn.devcxl.photosync.gphoto

import kotlinx.coroutines.runBlocking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A cleanup failure is recorded, but the caller's cancellation must still win. */
class GphotoCancellationCleanupTest {

    @Test
    fun shouldRecordTypedCleanupError_andNotReplaceCancellation() = runBlocking {
        var recorded: Throwable? = null

        releaseAfterCancelledOpen(
            close = { throw GphotoSessionException(-7, "close failed") },
            recordFailure = { recorded = it },
        )

        assertTrue(recorded is GphotoSessionException)
        assertEquals(-7, (recorded as GphotoSessionException).code)
    }

    @Test
    fun shouldRecordUntypedCleanupError_andStillReturnNormally() = runBlocking {
        var recorded: Throwable? = null

        releaseAfterCancelledOpen(
            close = { throw IllegalStateException("fd already released") },
            recordFailure = { recorded = it },
        )

        assertTrue(recorded is IllegalStateException)
    }

    @Test
    fun shouldNotRecord_whenCleanupSucceeds() = runBlocking {
        var recorded: Throwable? = null

        releaseAfterCancelledOpen(
            close = { },
            recordFailure = { recorded = it },
        )

        assertNull(recorded)
    }
}
