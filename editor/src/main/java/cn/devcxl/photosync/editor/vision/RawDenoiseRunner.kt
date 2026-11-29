package cn.devcxl.photosync.editor.vision

import java.nio.ShortBuffer

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.TensorInfo

/**
 * Executes one TreeNet Light tile on a loaded ORT session.
 *
 * The seam exists so [RawDenoiser] can be tested on the JVM: the scheduling, the fp16 codec, the
 * guard, the blending and the failure mapping never need a native session when a fake implements
 * this interface. Production uses [OnnxRawDenoiseRunner].
 */
interface RawDenoiseRunner {

    /**
     * True when the session exposes the pinned FP16 contract.
     *
     * The expected signature is `input` (`tensor(float16)` `[1,3,H,W]`, dynamic H/W), `cond`
     * (`tensor(float16)` `[1,1]`) and `output` (`tensor(float16)` `[1,3,H,W]`). A local import that
     * declares anything else must be rejected as [RawDenoiseFailure.BAD_SIGNATURE] **before** the
     * first tile runs: sending fp32 tensors to this graph fails at the runtime with
     * `INVALID_ARGUMENT` instead of a recoverable message.
     */
    fun hasExpectedSignature(handle: OrtSessionHandle): Boolean

    /**
     * Runs one tile.
     *
     * @param input Planar RGB half-float bits, `3 * width * height` entries in `R, G, B` plane order.
     * @param cond Half-float bits of the ISO conditioning scalar.
     * @param width Tile extent width, a multiple of 16.
     * @param height Tile extent height, a multiple of 16.
     * @return Planar RGB half-float bits of the model output, same order and length as [input].
     * @throws OrtException when ONNX Runtime rejects the request.
     */
    fun run(
        handle: OrtSessionHandle,
        input: ShortArray,
        cond: Short,
        width: Int,
        height: Int
    ): ShortArray
}

/**
 * [RawDenoiseRunner] backed by the pinned TreeNet Light graph.
 *
 * Both inputs are built as `FLOAT16` tensors from `ShortBuffer`s: the measured artifact rejects a
 * fp32 `input` or `cond` outright, and the model applies its own `mean = 0` /
 * `std = 0.066650390625` normalisation, so the caller must not pre-normalise anything.
 */
class OnnxRawDenoiseRunner : RawDenoiseRunner {

    override fun hasExpectedSignature(handle: OrtSessionHandle): Boolean {
        val session = (handle as? OnnxRuntimeSessionHandle)?.session ?: return false
        val inputs = session.inputInfo
        if (inputs.keys != INPUT_NAMES) return false
        val input = inputs[INPUT_NAME]?.tensorInfo() ?: return false
        val cond = inputs[COND_NAME]?.tensorInfo() ?: return false
        val outputs = session.outputInfo
        if (outputs.keys != OUTPUT_NAMES) return false
        val output = outputs[OUTPUT_NAME]?.tensorInfo() ?: return false
        return input.type == OnnxJavaType.FLOAT16 &&
            input.shape.size == IMAGE_RANK &&
            cond.type == OnnxJavaType.FLOAT16 &&
            cond.shape.size == COND_RANK &&
            output.type == OnnxJavaType.FLOAT16 &&
            output.shape.size == IMAGE_RANK
    }

    override fun run(
        handle: OrtSessionHandle,
        input: ShortArray,
        cond: Short,
        width: Int,
        height: Int
    ): ShortArray {
        val session = (handle as? OnnxRuntimeSessionHandle)?.session
            ?: throw IllegalStateException("RAW denoise requires a native ONNX Runtime session")
        require(width > 0 && height > 0) { "RAW denoise tile must not be empty" }
        val plane = width * height
        require(input.size == CHANNELS * plane) { "RAW denoise input must be [1,3,H,W]" }
        val environment = OrtEnvironment.getEnvironment()
        val inputTensor = OnnxTensor.createTensor(
            environment,
            ShortBuffer.wrap(input),
            longArrayOf(1, CHANNELS.toLong(), height.toLong(), width.toLong()),
            OnnxJavaType.FLOAT16
        )
        return inputTensor.use {
            OnnxTensor.createTensor(
                environment,
                ShortBuffer.wrap(shortArrayOf(cond)),
                longArrayOf(1, 1),
                OnnxJavaType.FLOAT16
            ).use { condTensor ->
                session.run(mapOf(INPUT_NAME to inputTensor, COND_NAME to condTensor)).use { result ->
                    val output = result.get(0) as? OnnxTensor
                        ?: throw OrtException("RAW denoise produced a non-tensor output")
                    val buffer = output.shortBuffer
                    if (buffer.remaining() != CHANNELS * plane) {
                        throw OrtException(
                            "RAW denoise output has ${buffer.remaining()} values, " +
                                "expected ${CHANNELS * plane}"
                        )
                    }
                    val shorts = ShortArray(CHANNELS * plane)
                    buffer.get(shorts)
                    shorts
                }
            }
        }
    }

    private fun ai.onnxruntime.NodeInfo.tensorInfo(): TensorInfo? = info as? TensorInfo

    private companion object {
        const val CHANNELS = 3
        const val IMAGE_RANK = 4
        const val COND_RANK = 2
        const val INPUT_NAME = "input"
        const val COND_NAME = "cond"
        const val OUTPUT_NAME = "output"
        val INPUT_NAMES: Set<String> = setOf(INPUT_NAME, COND_NAME)
        val OUTPUT_NAMES: Set<String> = setOf(OUTPUT_NAME)
    }
}
