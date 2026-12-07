package cn.devcxl.photosync.editor.ui

import cn.devcxl.photosync.editor.cloud.CloudUploadSanitizer
import cn.devcxl.photosync.editor.render.PostPassAFrameRenderer

/**
 * Upload geometry the cloud panel reasons about **without reading pixels**.
 *
 * [PostPassAFrameRenderer] always renders the Post-Pass A frame with [PostPassAFrameRenderer.MAX_EDGE_PX]
 * as its long edge (it resamples to that budget, independently of the source size), and the sanitizer
 * never grows an upload past its own budget. The long edge of the sanitized upload is therefore a
 * constant derived from those two caps — no bitmap has to be rasterized to answer it on the main
 * thread for a panel refresh or for every row of the model picker.
 *
 * This value only feeds **hints** (the disabled generate button, picker row states, model limits).
 * The authoritative check stays in `CloudEditService`, which measures the staged pixels and bytes
 * right before the request and rejects a mismatch; nothing here may be used to skip that check.
 */
internal object CloudUploadGeometry {

    /** Long edge every web-safe cloud upload will have, in pixels. */
    fun expectedUploadLongEdgePx(): Int = minOf(
        PostPassAFrameRenderer.MAX_EDGE_PX,
        CloudUploadSanitizer.DEFAULT_MAX_LONG_EDGE_PX
    )
}
