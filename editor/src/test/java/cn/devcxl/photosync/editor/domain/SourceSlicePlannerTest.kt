package cn.devcxl.photosync.editor.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

import cn.devcxl.photosync.editor.vision.RawDenoisePlanner
import cn.devcxl.photosync.editor.vision.RawDenoiseSpec

/**
 * Seam under test: [SourceSlicePlanner.plan] and [RawDenoisePlanner.planRegion].
 *
 * A Tier 2 band must reserve the denoiser's 64 px halo outside the bilinear margin, and its tile
 * grid must keep the full-frame `k × step` phase so two adjacent bands describe the same pixels.
 */
class SourceSlicePlannerTest {

    private val sourceWidth = 4000
    private val sourceHeight = 2000
    private val cropWidth = 4000
    private val cropHeight = 2000

    @Test
    fun shouldLeaveTheSliceUnchanged_whenTheDenoiseHaloIsZero() {
        val band = band(1)

        val request = SourceSlicePlanner.plan(
            postCropToPreCrop = Mat3.identity(),
            band = band,
            cropWidth = cropWidth,
            cropHeight = cropHeight,
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight
        )

        assertEquals(0, request.denoiseHaloPx)
        assertEquals(band.x0 - band.halo - SourceSlicePlanner.MARGIN_PX, request.bounds.left)
        assertEquals(
            band.x0 - band.halo + band.fboWidth + SourceSlicePlanner.MARGIN_PX,
            request.bounds.right
        )
    }

    @Test
    fun shouldExpandBySixtyFourPixels_whenTheDenoiseHaloIsRequested() {
        val band = band(1)

        val plain = SourceSlicePlanner.plan(
            postCropToPreCrop = Mat3.identity(),
            band = band,
            cropWidth = cropWidth,
            cropHeight = cropHeight,
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight
        )
        val denoised = SourceSlicePlanner.plan(
            postCropToPreCrop = Mat3.identity(),
            band = band,
            cropWidth = cropWidth,
            cropHeight = cropHeight,
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight,
            denoiseHaloPx = SourceSlicePlanner.DENOISE_HALO_PX
        )

        assertEquals(SourceSlicePlanner.DENOISE_HALO_PX, denoised.denoiseHaloPx)
        assertEquals(SourceSlicePlanner.DENOISE_HALO_PX, plain.bounds.left - denoised.bounds.left)
        assertEquals(SourceSlicePlanner.DENOISE_HALO_PX, denoised.bounds.right - plain.bounds.right)
        assertEquals(SourceSlicePlanner.DENOISE_HALO_PX, plain.bounds.top - denoised.bounds.top)
        assertEquals(SourceSlicePlanner.DENOISE_HALO_PX, denoised.bounds.bottom - plain.bounds.bottom)
    }

    @Test
    fun shouldKeepTheSameUploadLimitVerdict_whenOnlyTheHaloGrows() {
        val band = ColumnBandTiling.fullFrame(cropWidth, cropHeight)
        val maxEdge = SourceSlicePlanner.MARGIN_PX + SourceSlicePlanner.DENOISE_HALO_PX

        val plain = SourceSlicePlanner.plan(
            Mat3.identity(), band, cropWidth, cropHeight, sourceWidth, sourceHeight,
            maxEdgePx = maxEdge
        )
        val denoised = SourceSlicePlanner.plan(
            Mat3.identity(), band, cropWidth, cropHeight, sourceWidth, sourceHeight,
            maxEdgePx = maxEdge, denoiseHaloPx = SourceSlicePlanner.DENOISE_HALO_PX
        )

        assertTrue(plain.exceedsUploadLimit)
        assertTrue(
            "the uploader budget is still judged on the extracted box, not on the halo constant",
            denoised.exceedsUploadLimit
        )
    }

    @Test
    fun shouldKeepTheGlobalTilePhase_whenPlanningASliceRegion() {
        val fullWidth = 3840
        val fullHeight = 2160
        val regionLeft = 500
        val regionTop = 300
        val regionWidth = 2500
        val regionHeight = 1500

        val plan = RawDenoisePlanner.planRegion(
            sourceWidth = fullWidth,
            sourceHeight = fullHeight,
            regionLeft = regionLeft,
            regionTop = regionTop,
            regionWidth = regionWidth,
            regionHeight = regionHeight,
            spec = RawDenoiseSpec.STANDARD
        )

        assertEquals(regionWidth, plan.sourceWidth)
        assertEquals(regionHeight, plan.sourceHeight)
        assertEquals(0, plan.tiles.first { it.column == 0 && it.row == 0 }.originX)
        for (tile in plan.tiles) {
            val globalOrigin = tile.originX + regionLeft
            val anchored = tile.originX == 0 || tile.originX == regionWidth - RawDenoiseSpec.STANDARD.tileSizePx
            if (!anchored) {
                assertEquals(
                    "interior slices must keep the global k × step phase",
                    0,
                    globalOrigin % RawDenoiseSpec.STANDARD.stepPx
                )
            }
            assertEquals(0, tile.extentWidth % RawDenoiseSpec.TILE_ALIGNMENT_PX)
            assertEquals(0, tile.extentHeight % RawDenoiseSpec.TILE_ALIGNMENT_PX)
        }
        assertEquals(0, plan.tiles.minOf { it.originX })
        assertEquals(regionWidth - RawDenoiseSpec.STANDARD.tileSizePx, plan.tiles.maxOf { it.originX })
    }

    @Test
    fun shouldPadASingleSmallSliceToTheAlignment_whenTheRegionIsSmallerThanATile() {
        val plan = RawDenoisePlanner.planRegion(
            sourceWidth = 500,
            sourceHeight = 400,
            regionLeft = 10,
            regionTop = 12,
            regionWidth = 100,
            regionHeight = 60,
            spec = RawDenoiseSpec.LOW
        )

        val tile = plan.tiles.single()
        assertEquals(0, tile.originX)
        assertEquals(0, tile.originY)
        assertEquals(112, tile.extentWidth)
        assertEquals(100, tile.validWidth)
        assertEquals(0, tile.extentHeight % RawDenoiseSpec.TILE_ALIGNMENT_PX)
    }

    private fun band(index: Int): ColumnBand {
        val strip = ColumnBandTiling.rowStrip(cropHeight, 1)
        return ColumnBandTiling.columnBand(cropWidth, cropHeight, strip, index)
    }
}
