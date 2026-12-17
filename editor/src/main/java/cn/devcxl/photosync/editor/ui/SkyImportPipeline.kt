package cn.devcxl.photosync.editor.ui

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import timber.log.Timber

import cn.devcxl.photosync.editor.storage.SkyCustomAsset
import cn.devcxl.photosync.editor.storage.SkyCustomAssetStore

/**
 * Re-encodes a user-selected SAF sky image into the content-addressed custom store.
 *
 * The payload is bounded before decode, sampled down to [SkyCustomAssetStore.MAX_EDGE_PX] and
 * re-encoded as JPEG so the stored file carries no EXIF, no alpha and no multi-megabyte source
 * overhead. Keeping the pipeline out of the UI controller makes it testable without an Activity or an
 * `AlertDialog`, and lets the settings page reuse the exact same import path.
 */
object SkyImportPipeline {

    private const val MAX_IMPORT_EDGE_PX = 4096
    private const val MAX_IMPORT_BYTES = 32 * 1024 * 1024
    private const val BUFFER_BYTES = 16 * 1024

    /** Historical import quality; callers may pass the preview-cache quality setting instead. */
    const val DEFAULT_JPEG_QUALITY = 92

    /** Re-encoded JPEG bytes ready to be staged/published without touching the stream again. */
    internal data class PreparedSkyImport(
        val jpeg: ByteArray,
        val width: Int,
        val height: Int
    )

    /**
     * Imports [input] into [store], or returns `null` for an unreadable/non-JPEG image.
     *
     * @param jpegQuality Quality used for the stored JPEG; the preview-cache quality setting is the
     *   intended source, with [DEFAULT_JPEG_QUALITY] as the code default.
     */
    fun import(
        input: InputStream,
        store: SkyCustomAssetStore,
        jpegQuality: Int = DEFAULT_JPEG_QUALITY
    ): SkyCustomAsset? {
        val lease = store.beginImportLease()
        return try {
            val prepared = prepare(input, jpegQuality) ?: return null
            val staged = store.stageJpeg(
                prepared.jpeg,
                prepared.width,
                prepared.height,
                lease.startDeleteSequence
            ) ?: return null
            store.publishStaged(staged)
        } finally {
            store.endImportLease(lease)
        }
    }

    /**
     * Reads and re-encodes [input] without writing the store, so callers can validate deletion
     * tombstones/task state and stage a temporary file before publishing atomically.
     */
    internal fun prepare(
        input: InputStream,
        jpegQuality: Int = DEFAULT_JPEG_QUALITY
    ): PreparedSkyImport? {
        val payload = try {
            readBounded(input, MAX_IMPORT_BYTES) ?: return null
        } catch (io: IOException) {
            Timber.e(io, "The selected sky could not be read")
            return null
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(payload, 0, payload.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight)
        }
        val decoded = BitmapFactory.decodeByteArray(payload, 0, payload.size, options) ?: return null
        return try {
            val scaled = scaleToMaxEdge(decoded, SkyCustomAssetStore.MAX_EDGE_PX)
            try {
                val jpeg = ByteArrayOutputStream().use { stream ->
                    scaled.compress(
                        Bitmap.CompressFormat.JPEG,
                        jpegQuality.coerceIn(MIN_JPEG_QUALITY, MAX_JPEG_QUALITY),
                        stream
                    )
                    stream.toByteArray()
                }
                PreparedSkyImport(jpeg = jpeg, width = scaled.width, height = scaled.height)
            } finally {
                if (scaled !== decoded && !scaled.isRecycled) scaled.recycle()
            }
        } finally {
            if (!decoded.isRecycled) decoded.recycle()
        }
    }

    private fun scaleToMaxEdge(bitmap: Bitmap, maxEdge: Int): Bitmap {
        val longEdge = maxOf(bitmap.width, bitmap.height)
        if (longEdge <= maxEdge) return bitmap
        val scale = maxEdge.toFloat() / longEdge
        return Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * scale).toInt().coerceAtLeast(1),
            (bitmap.height * scale).toInt().coerceAtLeast(1),
            true
        )
    }

    private fun sampleSizeFor(width: Int, height: Int): Int {
        var sample = 1
        while (maxOf(width / sample, height / sample) > MAX_IMPORT_EDGE_PX * 2) sample *= 2
        return sample
    }

    private fun readBounded(input: InputStream, limit: Int): ByteArray? {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(BUFFER_BYTES)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > limit) {
                Timber.w("Rejected a sky import above the byte budget")
                return null
            }
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    private const val MIN_JPEG_QUALITY = 1
    private const val MAX_JPEG_QUALITY = 100
}
