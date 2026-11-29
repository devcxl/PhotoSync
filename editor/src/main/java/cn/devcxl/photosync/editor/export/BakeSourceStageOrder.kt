package cn.devcxl.photosync.editor.export

import cn.devcxl.photosync.wrapper.LinearRawBuffer

/**
 * The fixed pre-Pass A order of the bake source: **denoise → inpaint**, never the other way round.
 *
 * A repair patch is the pixels the user explicitly asked to replace; running the denoiser after it
 * would smooth the patch edges a second time and break the "alpha = 0 outside the hole" promise of
 * the erase tool. Keeping the order in one tiny function (instead of three call sites in
 * `BakeSourceTextures`) is what makes it directly testable with fakes and impossible to reorder in
 * one path only.
 */
internal object BakeSourceStageOrder {

    /**
     * Applies the denoise filter, then the repair overlay to the resulting buffer.
     *
     * @param buffer Decoded (or extracted) interleaved RGBA16F source.
     * @param denoise Filter returning a new buffer, or `null` to keep [buffer] (model absent or
     *   strength zero).
     * @param inpaint Overlay applier invoked **after** [denoise]; it receives the buffer the
     *   uploader is about to use.
     */
    fun stage(
        buffer: LinearRawBuffer,
        denoise: ((LinearRawBuffer) -> LinearRawBuffer)?,
        inpaint: ((LinearRawBuffer) -> Unit)?
    ): LinearRawBuffer {
        val denoised = denoise?.invoke(buffer) ?: buffer
        inpaint?.invoke(denoised)
        return denoised
    }
}
