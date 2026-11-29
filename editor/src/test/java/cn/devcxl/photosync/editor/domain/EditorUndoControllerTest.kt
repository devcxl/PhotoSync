package cn.devcxl.photosync.editor.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Seam under test: [EditorUndoController] coalescing for the RAW-denoise controls.
 *
 * The switch, the strength slider and the ISO picker all use [EditParameterKey.AI_RAW_DENOISE]:
 * a three-step strength drag inside the window must be one undo step, while switching to another
 * tool starts a new one.
 */
class EditorUndoControllerTest {

    @Test
    fun shouldCoalesceThreeStrengthTicks_whenTheyStayInsideTheWindow() {
        val controller = EditorUndoController()
        val timestamp = 1_000L

        commit(controller, strength = 70, timestamp = timestamp)
        commit(controller, strength = 75, timestamp = timestamp + 50L)
        commit(controller, strength = 80, timestamp = timestamp + 100L)

        assertEquals("one drag is one undo step", 1, controller.undoDepth)
        assertEquals(80, controller.currentGraph.rawDenoise.strength)

        controller.undo()
        assertEquals(70, controller.currentGraph.rawDenoise.strength)
    }

    @Test
    fun shouldStartANewStep_whenTheToolKeyChanges() {
        val controller = EditorUndoController()
        controller.onParameterRelease()
        controller.onParameterDrag(
            enabledStrength(70),
            EditParameterKey.AI_RAW_DENOISE,
            timestampMs = 1_000L
        )
        controller.onParameterDrag(
            EditGraph(rawDenoise = RawDenoiseOps(enabled = true, strength = 70), tone = ToneOps(exposure = 0.2f)),
            EditParameterKey.TONE_EXPOSURE,
            timestampMs = 1_010L
        )
        controller.onParameterDrag(
            enabledStrength(90),
            EditParameterKey.AI_RAW_DENOISE,
            timestampMs = 1_020L
        )

        assertEquals(3, controller.undoDepth)
    }

    @Test
    fun shouldTreatTurningTheSwitchOnAsOneStep() {
        val controller = EditorUndoController()
        controller.onParameterRelease()

        val enabled = controller.onParameterDrag(
            EditGraph(rawDenoise = RawDenoiseOps(enabled = true, strength = 70)),
            EditParameterKey.AI_RAW_DENOISE
        )

        assertTrue(enabled.rawDenoise.enabled)
        assertEquals(1, controller.undoDepth)
        controller.undo()
        assertTrue(controller.currentGraph.rawDenoise.isIdentity())
    }

    private fun enabledStrength(strength: Int): EditGraph =
        EditGraph(rawDenoise = RawDenoiseOps(enabled = true, strength = strength))

    private fun commit(controller: EditorUndoController, strength: Int, timestamp: Long) {
        controller.onParameterDrag(enabledStrength(strength), EditParameterKey.AI_RAW_DENOISE, timestamp)
    }
}
