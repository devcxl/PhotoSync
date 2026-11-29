package cn.devcxl.photosync.editor.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

import cn.devcxl.photosync.wrapper.LinearRawBuffer

/**
 * Seam under test: [BakeSourceStageOrder].
 *
 * The bake's pre-Pass A order is fixed: denoise first, repair patches last. A patch is the pixel set
 * the user explicitly replaced, so any filter after it would smooth the patch edge a second time
 * and break the erase contract.
 */
class BakeRawDenoiseOrderTest {

    @Test
    fun shouldRunDenoiseThenInpaint_whenBothStagesAreActive() {
        val source = uniformFrame(32, 24)
        val denoised = uniformFrame(32, 24, value = 0.42f)
        val calls = mutableListOf<String>()
        var repairedFrame: LinearRawBuffer? = null

        val staged = BakeSourceStageOrder.stage(
            buffer = source,
            denoise = { frame ->
                calls += "denoise"
                assertEquals(source, frame)
                denoised
            },
            inpaint = { frame ->
                calls += "inpaint"
                repairedFrame = frame
            }
        )

        assertEquals(listOf("denoise", "inpaint"), calls)
        assertSame("the repaired frame must be the denoised one", denoised, staged)
        assertSame(denoised, repairedFrame)
    }

    @Test
    fun shouldRepairTheDecodeDirectly_whenTheModelIsAbsent() {
        val source = uniformFrame(32, 24)
        var repairedFrame: LinearRawBuffer? = null

        val staged = BakeSourceStageOrder.stage(
            buffer = source,
            denoise = null,
            inpaint = { frame -> repairedFrame = frame }
        )

        assertSame(source, staged)
        assertSame(source, repairedFrame)
    }

    @Test
    fun shouldNeverFilterAfterTheRepair_whenTheStageCompletes() {
        val source = uniformFrame(32, 24)
        val calls = mutableListOf<String>()

        BakeSourceStageOrder.stage(
            buffer = source,
            denoise = { frame ->
                calls += "denoise"
                frame
            },
            inpaint = { calls += "inpaint" }
        )

        assertEquals("inpaint must be the terminal stage", "inpaint", calls.last())
        assertEquals(2, calls.size)
    }

    private fun uniformFrame(width: Int, height: Int, value: Float = 0.2f): LinearRawBuffer {
        val samples = FloatArray(width * height * 4)
        for (index in 0 until width * height) {
            samples[index * 4] = value
            samples[index * 4 + 1] = value
            samples[index * 4 + 2] = value
            samples[index * 4 + 3] = 1.0f
        }
        return LinearRawBuffer.fromSamples(width, height, 1.0f, 800f, samples)
    }
}
