package cn.devcxl.photosync.editor.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Seam under test: [EditorCanvasRedrawGate] coalesces every redraw request raised while a resize
 * batch is cancelling/updating state into the single frame requested at the end of the batch.
 */
class EditorCanvasRedrawGateTest {

    @Test
    fun shouldRenderImmediately_whenNoResizeBatchIsActive() {
        var renders = 0
        val gate = EditorCanvasRedrawGate { renders++ }

        gate.request()
        gate.request()

        assertEquals(2, renders)
        assertFalse(gate.isBatching)
    }

    @Test
    fun shouldSuppressIntermediateRequestsAndRenderOnce_whenResizeBatchCompletes() {
        var renders = 0
        val gate = EditorCanvasRedrawGate { renders++ }

        gate.beginBatch()
        assertTrue(gate.isBatching)
        gate.request()
        gate.request()
        gate.request()
        assertEquals(0, renders)

        gate.endBatchWithSingleRedraw()
        assertFalse(gate.isBatching)
        assertEquals(1, renders)

        gate.request()
        assertEquals(2, renders)
    }
}
