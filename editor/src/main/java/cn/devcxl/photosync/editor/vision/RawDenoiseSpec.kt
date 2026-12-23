package cn.devcxl.photosync.editor.vision

import cn.devcxl.photosync.editor.settings.DeviceMemoryTier

/**
 * Geometry of one RAW denoise tiling (spec §6.3).
 *
 * Only two rows exist, and both are 16-pixel multiples on every axis:
 *
 * | tier | tile | overlap | step | 24 MP tiles |
 * |---|---|---|---|---|
 * | [STANDARD] | 448 | 64 | 384 | 16 × 11 = 176 |
 * | [LOW] | 256 | 64 | 192 | 31 × 21 = 651 |
 *
 * 448 is the measured sweet spot of the pinned model (fastest per-pixel cost and ≈110 MB of peak
 * activation growth on the desktop bench), and the 16-pixel alignment keeps the graph from taking
 * its own zero-pad route: a tile whose height or width is not a multiple of 16 costs an extra
 * `Pad` + `Slice` (≈6–7 % of node time) and shifts the edge values inside 16–32 px.
 *
 * @property tier Device class the row belongs to.
 * @property tileSizePx Square tile side handed to the model.
 * @property overlapPx Width of the band two neighbouring tiles share.
 */
data class RawDenoiseSpec(
    val tier: DeviceMemoryTier,
    val tileSizePx: Int,
    val overlapPx: Int
) {

    init {
        require(tileSizePx >= TILE_ALIGNMENT_PX) { "Denoise tile must be at least one alignment unit" }
        require(tileSizePx % TILE_ALIGNMENT_PX == 0) { "Denoise tile must be a multiple of $TILE_ALIGNMENT_PX" }
        require(overlapPx >= 0 && overlapPx < tileSizePx) { "Denoise overlap must stay below the tile" }
        require(overlapPx % TILE_ALIGNMENT_PX == 0) { "Denoise overlap must be a multiple of $TILE_ALIGNMENT_PX" }
    }

    /** Distance between two neighbouring tile origins; `tile - overlap`, always 16-aligned. */
    val stepPx: Int
        get() = tileSizePx - overlapPx

    companion object {

        /** Alignment every tile, step and padded single tile keeps. */
        const val TILE_ALIGNMENT_PX = 16

        /** Devices with more than 4 GiB RAM: the measured fastest row of the pinned model. */
        val STANDARD = RawDenoiseSpec(
            tier = DeviceMemoryTier.STANDARD,
            tileSizePx = 448,
            overlapPx = 64
        )

        /** Devices with at most 4 GiB RAM: about a third of the activation memory per tile. */
        val LOW = RawDenoiseSpec(
            tier = DeviceMemoryTier.LOW,
            tileSizePx = 256,
            overlapPx = 64
        )

        /** Resolves the row of [tier]. */
        fun of(tier: DeviceMemoryTier): RawDenoiseSpec = when (tier) {
            DeviceMemoryTier.STANDARD -> STANDARD
            DeviceMemoryTier.LOW -> LOW
        }
    }
}
