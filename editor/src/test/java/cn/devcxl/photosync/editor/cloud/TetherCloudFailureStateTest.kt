package cn.devcxl.photosync.editor.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Seam under test: [TetherCloudFailureState] — the process-wide in-memory failure markers for
 * automatic tethered cloud edits.
 */
class TetherCloudFailureStateTest {

    @Before
    fun setUp() {
        TetherCloudFailureState.clearAll()
    }

    @Test
    fun shouldMarkAndClearEachPhotoIndependently() {
        TetherCloudFailureState.markFailed(7L)
        TetherCloudFailureState.markFailed(7L)
        TetherCloudFailureState.markFailed(9L)

        assertTrue(TetherCloudFailureState.isFailed(7L))
        assertTrue(TetherCloudFailureState.isFailed(9L))
        assertEquals(setOf(7L, 9L), TetherCloudFailureState.failedPhotoIds.value)

        TetherCloudFailureState.clear(7L)

        assertFalse(TetherCloudFailureState.isFailed(7L))
        assertTrue(TetherCloudFailureState.isFailed(9L))
        assertEquals(setOf(9L), TetherCloudFailureState.failedPhotoIds.value)
    }

    @Test
    fun shouldIgnoreInvalidPhotoIds() {
        TetherCloudFailureState.markFailed(0L)
        TetherCloudFailureState.markFailed(-4L)

        assertTrue(TetherCloudFailureState.failedPhotoIds.value.isEmpty())
    }
}
