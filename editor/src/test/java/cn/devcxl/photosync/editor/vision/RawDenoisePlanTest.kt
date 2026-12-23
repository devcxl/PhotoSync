package cn.devcxl.photosync.editor.vision

import cn.devcxl.photosync.editor.settings.DeviceMemoryTier

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Seam under test: [RawDenoisePlanner] — the globally anchored tile grid of a RAW denoise run.
 *
 * The plan is the only source of tile geometry: the preview frame, the half-size bake and the
 * full-resolution bake all plan from the same source coordinates, so the tile count and every
 * origin are locked here.
 */
class RawDenoisePlanTest {

    @Test
    fun shouldPlanOneHundredSeventySixTiles_whenA24MegapixelFrameUsesTheStandardSpec() {
        val plan = RawDenoisePlanner.plan(6000, 4000, RawDenoiseSpec.STANDARD)

        assertEquals(16 * 11, plan.tileCount)
        assertEquals(16, plan.tiles.maxOf { it.column } + 1)
        assertEquals(11, plan.tiles.maxOf { it.row } + 1)
    }

    @Test
    fun shouldPlanSixHundredFiftyOneTiles_whenA24MegapixelFrameUsesTheLowSpec() {
        val plan = RawDenoisePlanner.plan(6000, 4000, RawDenoiseSpec.LOW)

        assertEquals(31 * 21, plan.tileCount)
        assertEquals(31, plan.tiles.maxOf { it.column } + 1)
        assertEquals(21, plan.tiles.maxOf { it.row } + 1)
    }

    @Test
    fun shouldPlanThePreviewCounts_whenA2048By1365FrameIsPlanned() {
        assertEquals(24, RawDenoisePlanner.plan(2048, 1365, RawDenoiseSpec.STANDARD).tileCount)
        assertEquals(77, RawDenoisePlanner.plan(2048, 1365, RawDenoiseSpec.LOW).tileCount)
    }

    @Test
    fun shouldPinTheTailOriginToTheImageEdge_whenTheLastTileWouldOverrun() {
        val plan = RawDenoisePlanner.plan(6000, 4000, RawDenoiseSpec.STANDARD)
        val tailColumn = plan.tiles.filter { it.column == 15 }
        val tailRow = plan.tiles.filter { it.row == 10 }

        for (tile in tailColumn) {
            assertEquals(6000 - RawDenoiseSpec.STANDARD.tileSizePx, tile.originX)
            assertEquals(6000, tile.originX + tile.extentWidth)
        }
        for (tile in tailRow) {
            assertEquals(4000 - RawDenoiseSpec.STANDARD.tileSizePx, tile.originY)
            assertEquals(4000, tile.originY + tile.extentHeight)
        }
    }

    @Test
    fun shouldKeepEveryTileAlignedToSixteen_whenTheSpecIsPlanned() {
        for (spec in listOf(RawDenoiseSpec.STANDARD, RawDenoiseSpec.LOW)) {
            for (plan in listOf(
                RawDenoisePlanner.plan(6000, 4000, spec),
                RawDenoisePlanner.plan(2048, 1365, spec),
                RawDenoisePlanner.plan(65, 17, spec)
            )) {
                for (tile in plan.tiles) {
                    assertEquals(0, tile.extentWidth % RawDenoiseSpec.TILE_ALIGNMENT_PX)
                    assertEquals(0, tile.extentHeight % RawDenoiseSpec.TILE_ALIGNMENT_PX)
                    assertTrue(tile.originX + tile.validWidth <= plan.sourceWidth)
                    assertTrue(tile.originY + tile.validHeight <= plan.sourceHeight)
                }
            }
        }
    }

    @Test
    fun shouldPadOneSingleTileToTheAlignment_whenTheImageIsSmallerThanTheTile() {
        val plan = RawDenoisePlanner.plan(100, 60, RawDenoiseSpec.STANDARD)

        assertEquals(1, plan.tileCount)
        val tile = plan.tiles.single()
        assertEquals(112, tile.extentWidth)
        assertEquals(64, tile.extentHeight)
        assertEquals(100, tile.validWidth)
        assertEquals(60, tile.validHeight)
        assertEquals(0, tile.leftOverlapPx)
        assertEquals(0, tile.rightOverlapPx)
        assertEquals(0, tile.topOverlapPx)
        assertEquals(0, tile.bottomOverlapPx)
    }

    @Test
    fun shouldNotPad_whenTheImageExactlyFillsOneTile() {
        val plan = RawDenoisePlanner.plan(448, 448, RawDenoiseSpec.STANDARD)
        val tile = plan.tiles.single()

        assertEquals(448, tile.extentWidth)
        assertEquals(448, tile.extentHeight)
        assertEquals(448, tile.validWidth)
        assertEquals(448, tile.validHeight)
        assertEquals(448 * 448, tile.pixelCount)
    }

    @Test
    fun shouldOverlapMoreThanTheNominalBand_whenTheTailTileFallsBack() {
        val plan = RawDenoisePlanner.plan(480, 448, RawDenoiseSpec.STANDARD)

        assertEquals(2, plan.tileCount)
        val first = plan.tiles[0]
        val second = plan.tiles[1]
        assertEquals(0, first.originX)
        assertEquals(480 - 448, second.originX)
        assertEquals(448 - 32, first.rightOverlapPx)
        assertEquals(448 - 32, second.leftOverlapPx)
    }

    @Test
    fun shouldIndexTilesInRowMajorOrder_whenTheGridHasMoreThanOneRow() {
        val plan = RawDenoisePlanner.plan(640, 640, RawDenoiseSpec.STANDARD)

        assertEquals(4, plan.tileCount)
        assertEquals(listOf(0, 1, 2, 3), plan.tiles.map { it.index })
        assertEquals(
            listOf(0 to 0, 0 to 1, 1 to 0, 1 to 1),
            plan.tiles.map { it.row to it.column }
        )
    }

    @Test
    fun shouldRejectANonPositiveSource_whenPlanning() {
        assertThrows(IllegalArgumentException::class.java) {
            RawDenoisePlanner.plan(0, 448, RawDenoiseSpec.STANDARD)
        }
        assertThrows(IllegalArgumentException::class.java) {
            RawDenoisePlanner.plan(448, -1, RawDenoiseSpec.STANDARD)
        }
    }

    @Test
    fun shouldResolveTheSpecByMemoryTier_whenTheDeviceClassChanges() {
        assertEquals(448, RawDenoiseSpec.of(DeviceMemoryTier.STANDARD).tileSizePx)
        assertEquals(384, RawDenoiseSpec.of(DeviceMemoryTier.STANDARD).stepPx)
        assertEquals(256, RawDenoiseSpec.of(DeviceMemoryTier.LOW).tileSizePx)
        assertEquals(192, RawDenoiseSpec.of(DeviceMemoryTier.LOW).stepPx)
        assertEquals(64, RawDenoiseSpec.of(DeviceMemoryTier.LOW).overlapPx)
    }
}
