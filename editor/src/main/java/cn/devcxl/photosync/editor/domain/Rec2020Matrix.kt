package cn.devcxl.photosync.editor.domain

/**
 * D65 linear-light sRGB ⇄ linear-light Rec.2020 conversion (spec §6.3).
 *
 * The pinned TreeNet Light artifact declares its input and output as `linear-rec2020-rgb`, so the
 * linear buffer is converted into Rec.2020 before inference and back afterwards. The measured
 * difference between feeding sRGB directly and doing the round trip is small (≤1.8 % channel delta
 * on saturated patches, ≤0.4 % on the grey axis, 0.76 dB PSNR), but the model is not
 * channel-independent, so the documented colour space is what the engine follows.
 *
 * The coefficients are derived from the CIE 1931 primaries of both spaces and the shared D65
 * white point (`M = solve(XYZ_2020, XYZ_sRGB)`), not copied from a table:
 *
 * | space | red | green | blue | white |
 * |---|---|---|---|---|
 * | sRGB | (0.640, 0.330) | (0.300, 0.600) | (0.150, 0.060) | (0.3127, 0.3290) |
 * | Rec.2020 | (0.708, 0.292) | (0.170, 0.797) | (0.131, 0.046) | (0.3127, 0.3290) |
 *
 * Because both matrices share the white point, every row sums to exactly one: neutral grey maps
 * onto itself and no channel receives a cast from the conversion.
 *
 * The type is pure arithmetic with no Android or ONNX Runtime dependency, so both directions are
 * locked by JVM tests; the render pipeline (Pass A–D, all shaders) is untouched.
 */
object Rec2020Matrix {

    /** Number of matrix rows and columns. */
    const val DIMENSION: Int = 3

    private val SRGB_TO_REC2020 = floatArrayOf(
        0.6274039f, 0.3292830f, 0.0433131f,
        0.0690973f, 0.9195404f, 0.0113623f,
        0.0163914f, 0.0880133f, 0.8955953f
    )

    private val REC2020_TO_SRGB = floatArrayOf(
        1.6604910f, -0.5876411f, -0.0728499f,
        -0.1245505f, 1.1328999f, -0.0083494f,
        -0.0181508f, -0.1005789f, 1.1187297f
    )

    /**
     * Converts one linear sRGB pixel into linear Rec.2020.
     *
     * @param destination Receives the three converted channels; must hold at least [DIMENSION].
     */
    fun toRec2020(red: Float, green: Float, blue: Float, destination: FloatArray) {
        transform(SRGB_TO_REC2020, red, green, blue, destination)
    }

    /**
     * Converts one linear Rec.2020 pixel back into linear sRGB.
     *
     * @param destination Receives the three converted channels; must hold at least [DIMENSION].
     */
    fun toSrgb(red: Float, green: Float, blue: Float, destination: FloatArray) {
        transform(REC2020_TO_SRGB, red, green, blue, destination)
    }

    /**
     * Applies a row-major 3×3 [matrix] to one pixel.
     *
     * @param matrix Nine coefficients in row-major order.
     * @throws IllegalArgumentException when the matrix or the destination has the wrong size.
     */
    fun transform(
        matrix: FloatArray,
        red: Float,
        green: Float,
        blue: Float,
        destination: FloatArray
    ) {
        require(matrix.size == DIMENSION * DIMENSION) { "Matrix must be 3x3" }
        require(destination.size >= DIMENSION) { "Destination must hold 3 channels" }
        val convertedRed = matrix[0] * red + matrix[1] * green + matrix[2] * blue
        val convertedGreen = matrix[3] * red + matrix[4] * green + matrix[5] * blue
        val convertedBlue = matrix[6] * red + matrix[7] * green + matrix[8] * blue
        destination[0] = convertedRed
        destination[1] = convertedGreen
        destination[2] = convertedBlue
    }

    /**
     * Returns a copy of [row] of the linear sRGB → linear Rec.2020 matrix.
     *
     * @throws IllegalArgumentException when [row] is outside `0..2`.
     */
    fun sRgbToRec2020Row(row: Int): FloatArray = rowOf(SRGB_TO_REC2020, row)

    /**
     * Returns a copy of [row] of the linear Rec.2020 → linear sRGB matrix.
     *
     * @throws IllegalArgumentException when [row] is outside `0..2`.
     */
    fun rec2020ToSrgbRow(row: Int): FloatArray = rowOf(REC2020_TO_SRGB, row)

    private fun rowOf(matrix: FloatArray, row: Int): FloatArray {
        require(row in 0 until DIMENSION) { "Row must be in 0..2" }
        val offset = row * DIMENSION
        return floatArrayOf(matrix[offset], matrix[offset + 1], matrix[offset + 2])
    }
}
