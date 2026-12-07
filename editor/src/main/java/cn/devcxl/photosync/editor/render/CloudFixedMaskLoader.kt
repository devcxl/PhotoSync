package cn.devcxl.photosync.editor.render

import cn.devcxl.photosync.editor.domain.AiAssetStore
import cn.devcxl.photosync.editor.domain.GeometryMath
import cn.devcxl.photosync.editor.domain.GeometryOps
import cn.devcxl.photosync.editor.vision.SubjectMask
import cn.devcxl.photosync.editor.vision.SubjectMaskCodec

/**
 * Reads the graph's fixed `SubjectMask` and maps it into the Post-Pass A output frame.
 *
 * The preview, the export bake and the relight statistics must sample the *same* silhouette: a local
 * layer is pasted through this coverage, and the relight proposal is estimated only inside it. A crop,
 * rotation, flip, straighten or perspective therefore maps the pre-crop mask through the same Pass A
 * inverse the frame went through, driven by the upright pre-crop source aspect.
 *
 * The loader never guesses an aspect: without one, a non-identity framing is refused (`null`) rather
 * than stretching the mask across the crop.
 */
internal class CloudFixedMaskLoader(private val assets: AiAssetStore) {

    /**
     * @param maskRef Content-addressed fixed-mask reference (`subject_mask_<sha>.png`).
     * @param sourceAspect Width/height ratio of the upright pre-crop source, or `null` when unknown.
     * @return Frame-sized coverage in `0..1`, or `null` when the reference is absent, escaping,
     *   tampered with, not a decodable mask, or cannot be mapped without a source aspect.
     */
    fun coverage(
        maskRef: String,
        geometry: GeometryOps,
        width: Int,
        height: Int,
        sourceAspect: Float?
    ): FloatArray? {
        if (width <= 0 || height <= 0) return null
        val reference = maskRef.trim()
        if (reference.isEmpty()) return null
        val digest = SubjectMaskCodec.digestFromRef(reference) ?: return null
        val payload = assets.read(reference, digest) ?: return null
        val subjectMask = SubjectMaskCodec.decode(payload) ?: return null
        if (geometry.isIdentity()) return resample(subjectMask, width, height)
        val aspect = sourceAspect?.takeIf { it.isFinite() && it > 0.0f } ?: return null
        val inverse = GeometryMath.buildPassAInverseMatrix(geometry, aspect)
        val coverage = FloatArray(width * height)
        for (row in 0 until height) {
            val v = (row + 0.5f) / height
            for (column in 0 until width) {
                val u = (column + 0.5f) / width
                val source = inverse.map(u, v)
                coverage[row * width + column] = subjectMask.sample(source.u, source.v)
            }
        }
        return coverage
    }

    private fun resample(mask: SubjectMask, width: Int, height: Int): FloatArray {
        if (mask.width == width && mask.height == height) return mask.alpha.copyOf()
        val coverage = FloatArray(width * height)
        for (row in 0 until height) {
            val v = (row + 0.5f) / height
            for (column in 0 until width) {
                val u = (column + 0.5f) / width
                coverage[row * width + column] = mask.sample(u, v)
            }
        }
        return coverage
    }
}
