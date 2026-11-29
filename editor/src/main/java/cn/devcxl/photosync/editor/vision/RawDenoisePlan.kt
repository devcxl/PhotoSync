package cn.devcxl.photosync.editor.vision

/**
 * One model request of the RAW denoise engine.
 *
 * The tile covers a fixed `extentWidth × extentHeight` window in source coordinates, always a
 * multiple of 16 pixels. A normal tile's extent equals [RawDenoiseSpec.tileSizePx]; the single tile
 * of an image smaller than the tile is padded *up* to the alignment, and only its
 * [validWidth] × [validHeight] corner exists in the image. Pixels outside that corner are filled by
 * edge replication, never by zero padding: zeroes would drag the model's global mean down and
 * perturb the squeeze-excitation statistics of the whole tile.
 *
 * @property index Zero-based position in the plan, i.e. the execution order.
 * @property column Zero-based tile column of the globally anchored grid.
 * @property row Zero-based tile row of the globally anchored grid.
 * @property originX Source X of the tile's top-left corner.
 * @property originY Source Y of the tile's top-left corner.
 * @property extentWidth Model input width; 16-aligned and ≥ [validWidth].
 * @property extentHeight Model input height; 16-aligned and ≥ [validHeight].
 * @property validWidth Pixels of [extentWidth] that lie inside the image.
 * @property validHeight Pixels of [extentHeight] that lie inside the image.
 * @property leftOverlapPx Measured overlap band shared with the tile to the left; `0` at borders.
 * @property rightOverlapPx Measured overlap band shared with the tile to the right.
 * @property topOverlapPx Measured overlap band shared with the tile above.
 * @property bottomOverlapPx Measured overlap band shared with the tile below.
 */
data class RawDenoiseTile(
    val index: Int,
    val column: Int,
    val row: Int,
    val originX: Int,
    val originY: Int,
    val extentWidth: Int,
    val extentHeight: Int,
    val validWidth: Int,
    val validHeight: Int,
    val leftOverlapPx: Int = 0,
    val rightOverlapPx: Int = 0,
    val topOverlapPx: Int = 0,
    val bottomOverlapPx: Int = 0
) {

    init {
        require(index >= 0 && column >= 0 && row >= 0) { "Denoise tile indices must not be negative" }
        require(originX >= 0 && originY >= 0) { "Denoise tile origin must not be negative" }
        require(extentWidth >= RawDenoiseSpec.TILE_ALIGNMENT_PX) { "Denoise tile extent must be aligned" }
        require(extentHeight >= RawDenoiseSpec.TILE_ALIGNMENT_PX) { "Denoise tile extent must be aligned" }
        require(extentWidth % RawDenoiseSpec.TILE_ALIGNMENT_PX == 0) { "Denoise tile extent must be 16-aligned" }
        require(extentHeight % RawDenoiseSpec.TILE_ALIGNMENT_PX == 0) { "Denoise tile extent must be 16-aligned" }
        require(validWidth in 1..extentWidth) { "Denoise tile valid width must fit its extent" }
        require(validHeight in 1..extentHeight) { "Denoise tile valid height must fit its extent" }
        require(leftOverlapPx in 0 until extentWidth) { "Denoise tile overlaps must stay below the extent" }
        require(rightOverlapPx in 0 until extentWidth) { "Denoise tile overlaps must stay below the extent" }
        require(topOverlapPx in 0 until extentHeight) { "Denoise tile overlaps must stay below the extent" }
        require(bottomOverlapPx in 0 until extentHeight) { "Denoise tile overlaps must stay below the extent" }
    }

    /** True when a tile to the left shares an overlapping band, so a ramp must fade towards it. */
    val hasLeftNeighbor: Boolean
        get() = leftOverlapPx > 0

    /** True when a tile to the right shares an overlapping band. */
    val hasRightNeighbor: Boolean
        get() = rightOverlapPx > 0

    /** True when a tile above shares an overlapping band. */
    val hasTopNeighbor: Boolean
        get() = topOverlapPx > 0

    /** True when a tile below shares an overlapping band. */
    val hasBottomNeighbor: Boolean
        get() = bottomOverlapPx > 0

    /** Number of pixels the model sees for this tile. */
    val pixelCount: Int
        get() = extentWidth * extentHeight
}

/**
 * Deterministic tile grid of one RAW denoise run.
 *
 * The grid is **globally anchored**: every origin is `k × step` of the source coordinate system,
 * with the tail column/row placed at `extent - tile` instead of shrinking its tile. Anchoring is
 * what lets the editor's preview frame and the full-resolution bake describe the same pixels
 * regardless of which region each of them decodes, so a preview and a bake differ only by the
 * decode resolution, never by a different tiling.
 *
 * @property sourceWidth Width of the linear buffer.
 * @property sourceHeight Height of the linear buffer.
 * @property spec Geometry every tile was built from.
 * @property tiles Tiles in row-major execution order.
 */
data class RawDenoisePlan(
    val sourceWidth: Int,
    val sourceHeight: Int,
    val spec: RawDenoiseSpec,
    val tiles: List<RawDenoiseTile>
) {

    init {
        require(sourceWidth > 0 && sourceHeight > 0) { "Denoise plan needs a positive source size" }
    }

    /** Number of model inferences this plan needs; `0` is impossible for a positive source. */
    val tileCount: Int
        get() = tiles.size
}

/**
 * Builds the globally anchored [RawDenoisePlan] of one linear buffer.
 *
 * ## Rules (spec §6.3)
 * 1. `k × step` origins from `(0, 0)`, so the grid never depends on a crop or a caller region.
 * 2. The tail origin is `extent - tile`: a tile always keeps its full, 16-aligned side, which is
 *    why the last tile of a column may overlap its predecessor by more than [RawDenoiseSpec.overlapPx].
 *    [RawDenoiseTileWeight] ramps on the measured width, so the wider band still sums to one.
 * 3. An image smaller than the tile becomes one tile whose side is the image side rounded **up** to
 *    16 pixels; the model input is filled by edge replication and the engine writes only the
 *    [RawDenoiseTile.validWidth] × [RawDenoiseTile.validHeight] corner.
 */
object RawDenoisePlanner {

    /**
     * Plans [sourceWidth] × [sourceHeight].
     *
     * @param spec Geometry row; defaults to the standard-tier tile.
     * @throws IllegalArgumentException when either side is not positive.
     */
    fun plan(
        sourceWidth: Int,
        sourceHeight: Int,
        spec: RawDenoiseSpec = RawDenoiseSpec.STANDARD
    ): RawDenoisePlan {
        require(sourceWidth > 0 && sourceHeight > 0) { "Denoise plan needs a positive source size" }
        val columns = segments(sourceWidth, spec)
        val rows = segments(sourceHeight, spec)
        val tiles = ArrayList<RawDenoiseTile>(columns.size * rows.size)
        for (rowIndex in rows.indices) {
            for (columnIndex in columns.indices) {
                val column = columns[columnIndex]
                val row = rows[rowIndex]
                tiles += RawDenoiseTile(
                    index = tiles.size,
                    column = columnIndex,
                    row = rowIndex,
                    originX = column.origin,
                    originY = row.origin,
                    extentWidth = column.extent,
                    extentHeight = row.extent,
                    validWidth = minOf(column.extent, sourceWidth - column.origin),
                    validHeight = minOf(row.extent, sourceHeight - row.origin),
                    leftOverlapPx = overlapBefore(columns, columnIndex),
                    rightOverlapPx = overlapAfter(columns, columnIndex),
                    topOverlapPx = overlapBefore(rows, rowIndex),
                    bottomOverlapPx = overlapAfter(rows, rowIndex)
                )
            }
        }
        return RawDenoisePlan(
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight,
            spec = spec,
            tiles = tiles.toList()
        )
    }

    /**
     * Plans the slice-local tiles of a [regionWidth] × [regionHeight] sub-frame of a larger source.
     *
     * A Tier 2 bake uploads one inverse-mapped slice at a time, yet the model must see the **same**
     * global grid as a full-frame run, otherwise two adjacent bands would get different
     * squeeze-excitation statistics and a visible low-frequency seam. Interior origins therefore
     * keep the global `k × step` phase; the first and last tiles of the region are clamped to the
     * region edge (the tail tile uses `regionExtent - tile`), so every region pixel is still
     * covered. Those clamped edge tiles are the documented residual risk of Tier 2.
     *
     * @param sourceWidth Full upright source width the global grid is anchored to.
     * @param sourceHeight Full upright source height the global grid is anchored to.
     * @param regionLeft Left edge of the extracted slice in source pixels.
     * @param regionTop Top edge of the extracted slice in source pixels.
     * @param regionWidth Width of the extracted slice; must be positive.
     * @param regionHeight Height of the extracted slice; must be positive.
     * @param spec Tile geometry row.
     * @return A plan whose tile origins are relative to the region.
     */
    fun planRegion(
        sourceWidth: Int,
        sourceHeight: Int,
        regionLeft: Int,
        regionTop: Int,
        regionWidth: Int,
        regionHeight: Int,
        spec: RawDenoiseSpec = RawDenoiseSpec.STANDARD
    ): RawDenoisePlan {
        require(sourceWidth > 0 && sourceHeight > 0) { "Denoise region needs a positive source size" }
        require(regionWidth > 0 && regionHeight > 0) { "Denoise region must not be empty" }
        require(regionLeft >= 0 && regionTop >= 0) { "Denoise region origin must not be negative" }
        require(regionLeft + regionWidth <= sourceWidth) { "Denoise region must fit the source width" }
        require(regionTop + regionHeight <= sourceHeight) { "Denoise region must fit the source height" }
        val columns = regionSegments(sourceWidth, regionLeft, regionWidth, spec)
        val rows = regionSegments(sourceHeight, regionTop, regionHeight, spec)
        val tiles = ArrayList<RawDenoiseTile>(columns.size * rows.size)
        for (rowIndex in rows.indices) {
            for (columnIndex in columns.indices) {
                val column = columns[columnIndex]
                val row = rows[rowIndex]
                tiles += RawDenoiseTile(
                    index = tiles.size,
                    column = columnIndex,
                    row = rowIndex,
                    originX = column.origin,
                    originY = row.origin,
                    extentWidth = column.extent,
                    extentHeight = row.extent,
                    validWidth = minOf(column.extent, regionWidth - column.origin),
                    validHeight = minOf(row.extent, regionHeight - row.origin),
                    leftOverlapPx = overlapBefore(columns, columnIndex),
                    rightOverlapPx = overlapAfter(columns, columnIndex),
                    topOverlapPx = overlapBefore(rows, rowIndex),
                    bottomOverlapPx = overlapAfter(rows, rowIndex)
                )
            }
        }
        return RawDenoisePlan(
            sourceWidth = regionWidth,
            sourceHeight = regionHeight,
            spec = spec,
            tiles = tiles.toList()
        )
    }

    /**
     * Region-local axis segments that keep the global grid phase.
     *
     * The global segments are computed exactly like [plan]; only those intersecting the region
     * survive, translated by `-regionOrigin`. The region's own first and last segments are added
     * so a slice whose boundaries fall between two global origins is still fully covered.
     */
    private fun regionSegments(
        fullExtent: Int,
        regionOrigin: Int,
        regionExtent: Int,
        spec: RawDenoiseSpec
    ): List<AxisSegment> {
        val tile = spec.tileSizePx
        if (regionExtent <= tile) {
            return listOf(
                AxisSegment(origin = 0, extent = alignUp(regionExtent, RawDenoiseSpec.TILE_ALIGNMENT_PX))
            )
        }
        val tailLocal = regionExtent - tile
        val origins = linkedSetOf(0, tailLocal)
        for (segment in segments(fullExtent, spec)) {
            val start = segment.origin - regionOrigin
            val end = start + segment.extent
            if (end <= 0 || start >= regionExtent) continue
            origins += start.coerceIn(0, tailLocal)
        }
        return origins.sorted().map { AxisSegment(origin = it, extent = tile) }
    }


    /** One axis segment: a tile origin plus the extent the model sees. */
    private data class AxisSegment(val origin: Int, val extent: Int)

    /**
     * Splits one axis into anchored segments.
     *
     * An axis shorter than the tile yields a single segment padded up to the 16-pixel alignment;
     * any other axis walks `k × step` while a full tile still fits, then appends the tail segment
     * at `extent - tile` when the previous segment does not already reach the end.
     */
    private fun segments(extentPx: Int, spec: RawDenoiseSpec): List<AxisSegment> {
        val tile = spec.tileSizePx
        if (extentPx <= tile) {
            val aligned = alignUp(extentPx, RawDenoiseSpec.TILE_ALIGNMENT_PX)
            return listOf(AxisSegment(origin = 0, extent = aligned))
        }
        val tailOrigin = extentPx - tile
        val origins = ArrayList<Int>(extentPx / spec.stepPx + 2)
        var k = 0
        while (k * spec.stepPx + tile < extentPx) {
            origins += k * spec.stepPx
            k++
        }
        if (origins.lastOrNull() != tailOrigin) origins += tailOrigin
        return origins.map { AxisSegment(origin = it, extent = tile) }
    }

    /** Overlap band shared with the segment before [index], or `0` for the first segment. */
    private fun overlapBefore(segments: List<AxisSegment>, index: Int): Int {
        if (index == 0) return 0
        val previous = segments[index - 1]
        val current = segments[index]
        return (previous.origin + previous.extent - current.origin).coerceAtLeast(0)
    }

    /** Overlap band shared with the segment after [index], or `0` for the last segment. */
    private fun overlapAfter(segments: List<AxisSegment>, index: Int): Int {
        if (index == segments.lastIndex) return 0
        val current = segments[index]
        val next = segments[index + 1]
        return (current.origin + current.extent - next.origin).coerceAtLeast(0)
    }

    private fun alignUp(value: Int, alignment: Int): Int =
        ((value + alignment - 1) / alignment) * alignment
}
