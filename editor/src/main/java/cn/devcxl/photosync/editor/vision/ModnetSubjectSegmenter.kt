package cn.devcxl.photosync.editor.vision

import java.io.File
import java.nio.FloatBuffer
import java.util.concurrent.ConcurrentHashMap

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OnnxValue
import ai.onnxruntime.OrtEnvironment
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

import cn.devcxl.photosync.editor.storage.AiAssetKind
import cn.devcxl.photosync.editor.storage.AiAssetRef
import cn.devcxl.photosync.editor.storage.AiAssetStore

/** Native MODNet inference seam; replaceable so preprocessing and caching stay JVM-testable. */
fun interface ModnetInference {

    /**
     * Runs MODNet on [input] and returns the flattened `[1, 1, 512, 512]` probability map.
     *
     * @param session Session opened by [OrtSessionManager] for the MODNet artifact.
     * @param input Normalized NCHW float input; callers may reuse the backing array.
     */
    fun run(session: OrtSessionHandle, input: FloatArray): FloatArray
}

/**
 * [ModnetInference] backed by ONNX Runtime's `Run`.
 *
 * The graph is exported by `Xenova/modnet` with a dynamic input shape; the segmenter always feeds
 * a fixed `512 x 512` tensor because that is the resolution the pinned FP32 artifact was measured
 * at (334 MB peak, 0.14 s on a standard phone).
 */
internal class OnnxModnetInference : ModnetInference {

    override fun run(session: OrtSessionHandle, input: FloatArray): FloatArray {
        val native = session as? OnnxRuntimeSessionHandle
            ?: throw IllegalStateException("MODNet requires an ONNX Runtime session")
        val environment = OrtEnvironment.getEnvironment()
        val shape = longArrayOf(1L, CHANNELS.toLong(), MODEL_SIZE.toLong(), MODEL_SIZE.toLong())
        val buffer = FloatBuffer.wrap(input)
        OnnxTensor.createTensor(environment, buffer, shape).use { tensor ->
            val inputName = native.session.inputNames.firstOrNull()
                ?: throw IllegalStateException("MODNet exposes no input")
            native.session.run(mapOf(inputName to tensor)).use { result ->
                val output = firstTensor(result) ?: throw IllegalStateException("MODNet output missing")
                val copy = output.floatBuffer.duplicate()
                copy.rewind()
                val values = FloatArray(copy.remaining())
                copy.get(values)
                return values
            }
        }
    }

    private fun firstTensor(result: ai.onnxruntime.OrtSession.Result): OnnxTensor? {
        for (index in 0 until result.size()) {
            val value: OnnxValue = result[index]
            if (value is OnnxTensor) return value
        }
        return null
    }

    internal companion object {
        const val MODEL_SIZE = 512
        const val CHANNELS = 3
    }
}

/**
 * MODNet portrait matting on the on-device ONNX Runtime base.
 *
 * ## Pipeline
 * 1. The upright source is bilinearly resized to `512 x 512`, normalized with MODNet's
 *    `(x / 255 - 0.5) / 0.5` transform and written as planar `NCHW` floats.
 * 2. Inference runs through [OrtSessionManager], so the process keeps at most one native session and
 *    a low-memory device releases it immediately after the call.
 * 3. The returned `[1, 1, 512, 512]` map is clamped to `[0, 1]` and stored as a content-addressed
 *    grayscale PNG in [AiAssetStore]. The `subject.maskRef` in the edit graph points at that file,
 *    which makes reopening the editor reuse the cached mask without another inference.
 *
 * Each segment call uses a fresh input array and serializes execution per canonical model path
 * through one cancellable coroutine Mutex shared by direct and runner callers, so concurrent/stale
 * callers can never overwrite each other's input or mask buffers and a cancelled waiter exits without
 * running inference or blocking later tasks.
 */
open class ModnetSubjectSegmenter(
    private val sessions: OrtSessionManager,
    private val assets: AiAssetStore,
    private val inference: ModnetInference = OnnxModnetInference()
) : SubjectSegmenter {

    private fun inferenceMutexFor(modelFile: File): Mutex =
        inferenceMutexes.computeIfAbsent(modelLockKey(modelFile)) { Mutex() }

    /**
     * Serializes [block] with every other direct or runner call for [modelFile] through the shared
     * cancellable [Mutex]. Nested calls from the runner's lock holder reuse the already-held gate
     * instead of deadlocking on the non-reentrant mutex.
     */
    internal suspend fun <T> withModelInference(
        modelFile: File,
        block: suspend () -> T
    ): T {
        val key = modelLockKey(modelFile)
        if (currentCoroutineContext()[HeldInferenceLock]?.modelKey == key) return block()
        return inferenceMutexFor(modelFile).withLock {
            currentCoroutineContext().ensureActive()
            withContext(HeldInferenceLock(key)) { block() }
        }
    }

    /** True when [modelFile] exists and looks like the pinned artifact; no inference is attempted. */
    fun isModelAvailable(modelFile: File): Boolean = modelFile.isFile && modelFile.length() > 0L

    open override suspend fun segment(image: SubjectImage, modelFile: File): Result<SubjectMask> {
        if (!isModelAvailable(modelFile)) {
            return Result.failure(IllegalStateException("MODNet model file is missing"))
        }
        return withModelInference(modelFile) {
            currentCoroutineContext().ensureActive()
            val input = preprocess(image)
            try {
                sessions.withSession(modelFile) { session ->
                    val output = inference.run(session, input)
                    toMask(output)
                }.fold(
                    onSuccess = { mask -> Result.success(mask) },
                    onFailure = { error ->
                        Timber.e(error, "MODNet subject inference failed")
                        Result.failure(error)
                    }
                )
            } catch (oom: OutOfMemoryError) {
                Timber.e(oom, "MODNet subject inference ran out of memory")
                Result.failure(oom)
            } catch (error: RuntimeException) {
                Timber.e(error, "MODNet subject inference failed")
                Result.failure(error)
            }
        }
    }

    private fun modelLockKey(modelFile: File): String = try {
        modelFile.canonicalPath
    } catch (_: Exception) {
        modelFile.absoluteFile.normalize().path
    }

    /**
     * Persists [mask] for [photoId] as `edits/<photoId>/subject_mask_<sha256>.png`.
     *
     * @return The reference to store in `EditGraph.subject.maskRef`, or `null` when encoding or the
     *   atomic write failed.
     */
    open fun saveMask(photoId: Long, mask: SubjectMask): AiAssetRef? {
        val payload = SubjectMaskCodec.encode(mask) ?: return null
        return assets.write(photoId, AiAssetKind.SUBJECT_MASK, payload)
    }

    /**
     * Encodes [mask] as the exact grayscale PNG payload the content-addressed store persists.
     *
     * Exposed for hosts that must stage a mask before the photo id (and therefore the final
     * `edits/<photoId>/` directory) exists.
     */
    fun encodeMask(mask: SubjectMask): ByteArray? = SubjectMaskCodec.encode(mask)

    /**
     * Loads and verifies the mask referenced by a `subject.maskRef` path.
     *
     * @param maskRef Relative path such as `edits/42/subject_mask_<sha256>.png`.
     * @return The mask, or `null` when the file is missing, tampered with or not a supported PNG.
     */
    fun loadMask(maskRef: String): SubjectMask? {
        val digest = digestFromMaskRef(maskRef) ?: return null
        val payload = assets.read(maskRef, digest) ?: return null
        return SubjectMaskCodec.decode(payload)
    }

    /** Loads [reference] through the same verification path as [loadMask]. */
    fun loadMask(reference: AiAssetRef): SubjectMask? = loadMask(reference.relativePath)

    /**
     * Preprocesses [image] into the exact normalized `NCHW` tensor MODNet expects.
     *
     * Every call allocates an independent input array so concurrent/stale calls cannot corrupt each
     * other's tensor values.
     */
    internal fun preprocess(image: SubjectImage): FloatArray {
        val planeSize = OnnxModnetInference.MODEL_SIZE * OnnxModnetInference.MODEL_SIZE
        val values = FloatArray(planeSize * OnnxModnetInference.CHANNELS)
        var index = 0
        for (channel in 0 until OnnxModnetInference.CHANNELS) {
            for (row in 0 until OnnxModnetInference.MODEL_SIZE) {
                val v = (row + 0.5f) / OnnxModnetInference.MODEL_SIZE
                for (column in 0 until OnnxModnetInference.MODEL_SIZE) {
                    val u = (column + 0.5f) / OnnxModnetInference.MODEL_SIZE
                    val value = when (channel) {
                        0 -> image.redAt(u, v)
                        1 -> image.greenAt(u, v)
                        else -> image.blueAt(u, v)
                    }
                    values[index++] = (value - MEAN) / STANDARD_DEVIATION
                }
            }
        }
        return values
    }

    /**
     * Converts the raw output into a `512 x 512` mask, tolerating both `[1,1,512,512]` and
     * `[1,512,512]` output layouts.
     */
    internal fun toMask(output: FloatArray): SubjectMask {
        val expected = OnnxModnetInference.MODEL_SIZE * OnnxModnetInference.MODEL_SIZE
        require(output.size >= expected) { "MODNet output is smaller than 512 x 512" }
        val alpha = FloatArray(expected) { index -> output[index].coerceIn(0.0f, 1.0f) }
        return SubjectMask(OnnxModnetInference.MODEL_SIZE, OnnxModnetInference.MODEL_SIZE, alpha)
    }

    private fun digestFromMaskRef(maskRef: String): String? =
        SubjectMaskCodec.digestFromRef(maskRef)

    private class HeldInferenceLock(val modelKey: String) :
        AbstractCoroutineContextElement(HeldInferenceLock) {

        companion object Key : CoroutineContext.Key<HeldInferenceLock>
    }

    private companion object {
        val inferenceMutexes = ConcurrentHashMap<String, Mutex>()
        const val MEAN = 0.5f
        const val STANDARD_DEVIATION = 0.5f
    }
}
