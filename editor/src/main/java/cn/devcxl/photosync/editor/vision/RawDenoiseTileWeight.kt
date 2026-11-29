package cn.devcxl.photosync.editor.vision

/**
 * The single implementation of the RAW denoise tile blending rule (spec §6.3).
 *
 * The weight of a tile is the **product** of a horizontal and a vertical ramp, `r_x × r_y`. Two
 * neighbours inside an overlap band of measured width `o` use the complementary pair
 * `r` and `o - r`, so their weights sum to exactly one; at a four-tile junction the product keeps
 * the bilinear partition of unity, while a `min(r_x, r_y)` rule would reach `2` and double-expose
 * the patch.
 *
 * Three properties make the rule safe for a globally anchored grid:
 *
 * 1. **The ramp width is the measured one**, not the constant [RawDenoiseSpec.overlapPx]. A tail
 *    tile placed at `extent - tile` can overlap its predecessor by far more than 64 px, and both
 *    tiles agree on that width because it is derived from their real edges.
 * 2. **No ramp at an image border**, or between tiles whose extents only touch: the weight is `1`.
 * 3. **Only in-image pixels carry weight**: the padded part of a single small-image tile is never
 *    written, so its edge replication cannot leak into the destination.
 */
object RawDenoiseTileWeight {

    /**
     * Blending weight of one source pixel for [tile].
     *
     * @param x Source-space pixel X.
     * @param y Source-space pixel Y.
     * @return `0` outside the tile's in-image area, otherwise `r_x × r_y` in `(0, 1]`.
     */
    fun weightAt(tile: RawDenoiseTile, x: Int, y: Int): Float {
        if (x < tile.originX || x >= tile.originX + tile.validWidth) return 0.0f
        if (y < tile.originY || y >= tile.originY + tile.validHeight) return 0.0f
        var weight = 1.0f
        if (tile.hasLeftNeighbor && x < tile.originX + tile.leftOverlapPx) {
            weight *= (x - tile.originX).toFloat() / tile.leftOverlapPx
        }
        if (tile.hasRightNeighbor && x >= tile.originX + tile.extentWidth - tile.rightOverlapPx) {
            weight *= (tile.originX + tile.extentWidth - x).toFloat() / tile.rightOverlapPx
        }
        if (tile.hasTopNeighbor && y < tile.originY + tile.topOverlapPx) {
            weight *= (y - tile.originY).toFloat() / tile.topOverlapPx
        }
        if (tile.hasBottomNeighbor && y >= tile.originY + tile.extentHeight - tile.bottomOverlapPx) {
            weight *= (tile.originY + tile.extentHeight - y).toFloat() / tile.bottomOverlapPx
        }
        return weight
    }
}
