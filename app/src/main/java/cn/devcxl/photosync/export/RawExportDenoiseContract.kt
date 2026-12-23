package cn.devcxl.photosync.export

import java.io.OutputStream

import android.net.Uri

import cn.devcxl.photosync.editor.settings.RawDenoiseExportMode
import cn.devcxl.photosync.editor.settings.RawDenoiseIsoThreshold
import cn.devcxl.photosync.editor.settings.DeviceMemoryTier
import cn.devcxl.photosync.wrapper.LinearRawBuffer

/**
 * Effective RAW-denoise settings of one direct export, snapshotted from `EditorSettings`.
 *
 * The export path never reads `SharedPreferences` itself, so the whole decision input is a plain
 * value that tests can build without an Android context.
 *
 * @property mode User intent; see [RawDenoiseExportMode].
 * @property isoThreshold Gate of [RawDenoiseExportMode.AUTO_HIGH_ISO].
 * @property strength Blend strength in `0..100`; `0` skips the denoiser entirely.
 * @property jpegQuality Encoder quality of the resulting JPEG.
 */
data class RawExportDenoiseSettings(
    val mode: RawDenoiseExportMode = RawDenoiseExportMode.AUTO_HIGH_ISO,
    val isoThreshold: RawDenoiseIsoThreshold = RawDenoiseIsoThreshold.ISO_1600,
    val strength: Int = 70,
    val jpegQuality: Int = 95
)

/**
 * One direct RAW export request, frozen when the user asked for it (spec §7.2).
 *
 * @property path Absolute path of the RAW file.
 * @property displayName File name to publish in the gallery.
 * @property settings Denoise settings snapshot.
 * @property modelInstalled True when the pinned TreeNet Light artifact passed its size check.
 * @property deviceTier Effective AI memory tier that selects the `RawDenoiseSpec` row.
 */
data class RawExportRequest(
    val path: String,
    val displayName: String,
    val settings: RawExportDenoiseSettings,
    val modelInstalled: Boolean,
    val deviceTier: DeviceMemoryTier
)

/** What one direct RAW export produced (spec §7.2/§7.3). */
sealed interface RawExportOutcome {

    /**
     * A gallery entry was written from the linear path.
     *
     * @property uri Published gallery entry.
     * @property denoised True when the TreeNet Light inference contributed to the pixels.
     */
    data class Saved(val uri: Uri, val denoised: Boolean) : RawExportOutcome

    /**
     * The caller has to run the legacy 8-bit path; nothing was written yet.
     *
     * @property showModelHint True when the mode is enabled but the model is missing, so the caller
     *   shows the one-time "download it in the AI settings" notice.
     */
    data class Legacy(val showModelHint: Boolean) : RawExportOutcome
}

/**
 * Streams a linear RAW buffer into an encoded JPEG without materializing an 8-bit bitmap.
 *
 * The production implementation owns the native `JpegStreamWriter`; unit tests inject a fake so the
 * decision and fallback branches of [DenoiseRawExportPipeline] run on the JVM.
 */
fun interface LinearJpegEncoder {

    /**
     * Encodes [source] into [output].
     *
     * @param source Linear RGBA16F buffer, already denoised when the AI path ran.
     * @param output Destination stream owned by the gallery sink.
     * @param quality Baseline JPEG quality.
     * @param onRowsEncoded Called after every strip with `(rowsWritten, totalRows)`; throwing from
     *   it aborts the encode and therefore removes the pending gallery entry.
     */
    fun encode(
        source: LinearRawBuffer,
        output: OutputStream,
        quality: Int,
        onRowsEncoded: (encodedRows: Int, totalRows: Int) -> Unit
    )
}
