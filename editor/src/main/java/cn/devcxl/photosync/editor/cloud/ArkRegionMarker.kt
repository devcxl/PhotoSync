package cn.devcxl.photosync.editor.cloud

import java.io.File

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color

/**
 * Turns a painted region into the prompt-only localization Ark understands.
 *
 * Ark's image API has no mask parameter, so the editable region can only be described in the
 * prompt. The staged mask is decoded here only to read its bounds: the PNG itself is never
 * uploaded. The marker uses Ark's `<bbox>` syntax with 0-999 normalized coordinates.
 */
internal object ArkRegionMarker {

    /** Returns the prompt Ark should receive for [request]. */
    fun localizedPrompt(prompt: String, request: CloudEditRequest): String {
        val mask = request.mask ?: return prompt
        val box = boundingBoxOf(mask.file, request.image.width, request.image.height) ?: return prompt
        return prompt + "\n\n" + INSTRUCTION_PREFIX + "<bbox>" + box + "</bbox>" + INSTRUCTION_SUFFIX
    }

    /**
     * Normalized `x1 y1 x2 y2` bounds of the editable (`alpha = 0`) pixels of [maskFile].
     *
     * @return `null` when the mask cannot be decoded or has no editable pixel.
     */
    fun boundingBoxOf(maskFile: File, width: Int, height: Int): String? {
        if (width <= 0 || height <= 0 || !maskFile.isFile) return null
        val bitmap = BitmapFactory.decodeFile(maskFile.absolutePath) ?: return null
        try {
            return boundsOf(bitmap, width, height)
        } finally {
            bitmap.recycle()
        }
    }

    private fun boundsOf(bitmap: Bitmap, width: Int, height: Int): String? {
        val columns = minOf(bitmap.width, width)
        val rows = minOf(bitmap.height, height)
        val row = IntArray(columns)
        var minX = columns
        var maxX = -1
        var minY = rows
        var maxY = -1
        for (y in 0 until rows) {
            bitmap.getPixels(row, 0, columns, 0, y, columns, 1)
            for (x in 0 until columns) {
                if (Color.alpha(row[x]) != 0) continue
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
        }
        if (maxX < 0) return null
        return "${normalize(minX, width)} ${normalize(minY, height)} " +
            "${normalize(maxX, width)} ${normalize(maxY, height)}"
    }

    /** Maps a pixel index onto Ark's inclusive 0-999 coordinate space. */
    private fun normalize(pixel: Int, size: Int): Int =
        if (size <= 1) 0 else pixel * NORMALIZED_MAX / (size - 1)

    private const val NORMALIZED_MAX = 999

    /** Wording taken from Ark's interaction-editing guide: mark the box, keep the rest. */
    private const val INSTRUCTION_PREFIX = "局部编辑范围：图 1 "
    private const val INSTRUCTION_SUFFIX = " 区域，其余区域保持不变、不要修改。"
}
