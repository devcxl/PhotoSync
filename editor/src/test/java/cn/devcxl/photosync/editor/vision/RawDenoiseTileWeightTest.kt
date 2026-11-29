package cn.devcxl.photosync.editor.vision

import kotlin.math.abs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Seam under test: [RawDenoiseTileWeight] — the partition-of-unity invariant of the tile blending.
 *
 * The engine accumulates `weight × (model - source)` into the output, so the weights of every tile
 * covering a pixel must sum to exactly one; anything else would either double-expose a seam or
 * leave a pixel partly at the source value.
 */
class RawDenoiseTileWeightTest {

    @Test
    fun shouldSumToOneAcrossTheWholeGrid_whenTwoColumnTilesCoverEveryPixel() {
        val plan = RawDenoisePlanner.plan(640, 448, RawDenoiseSpec.STANDARD)

        assertEquals(2, plan.tileCount)
        assertEveryPixelSumsToOne(plan)
    }

    @Test
    fun shouldSumToOneAtTheJunction_whenFourTilesMeet() {
        val plan = RawDenoisePlanner.plan(640, 640, RawDenoiseSpec.STANDARD)

        assertEquals(4, plan.tileCount)
        assertEveryPixelSumsToOne(plan)
        for (y in 192 until 448 step 17) {
            for (x in 192 until 448 step 17) {
                assertEquals(1.0f, weightSum(plan, x, y), PARTITION_TOLERANCE)
            }
        }
    }

    @Test
    fun shouldUseTheWidenedBand_whenTheTailTileFallsBackAndOverlapsMore() {
        val plan = RawDenoisePlanner.plan(480, 448, RawDenoiseSpec.STANDARD)

        assertEquals(2, plan.tileCount)
        assertEveryPixelSumsToOne(plan)
        val first = plan.tiles[0]
        val second = plan.tiles[1]
        assertEquals(EXPECTED_TAIL_OVERLAP, first.rightOverlapPx)
        assertEquals(EXPECTED_TAIL_OVERLAP, second.leftOverlapPx)
        assertEquals(1.0f, RawDenoiseTileWeight.weightAt(first, 32, 200), PARTITION_TOLERANCE)
        assertEquals(0.0f, RawDenoiseTileWeight.weightAt(second, 32, 200), PARTITION_TOLERANCE)
        assertEquals(
            1.0f,
            RawDenoiseTileWeight.weightAt(first, 447, 200) +
                RawDenoiseTileWeight.weightAt(second, 447, 200),
            PARTITION_TOLERANCE
        )
    }

    @Test
    fun shouldNotRampAtTheImageBorder_whenATileHasNoNeighbour() {
        val plan = RawDenoisePlanner.plan(448, 448, RawDenoiseSpec.STANDARD)
        val tile = plan.tiles.single()

        for (y in 0 until 448 step 37) {
            for (x in 0 until 448 step 37) {
                assertEquals(1.0f, RawDenoiseTileWeight.weightAt(tile, x, y), PARTITION_TOLERANCE)
            }
        }
    }

    @Test
    fun shouldIgnoreThePaddedArea_whenTheImageIsSmallerThanOneTile() {
        val plan = RawDenoisePlanner.plan(100, 60, RawDenoiseSpec.STANDARD)
        val tile = plan.tiles.single()

        assertEquals(1.0f, RawDenoiseTileWeight.weightAt(tile, 0, 0), PARTITION_TOLERANCE)
        assertEquals(1.0f, RawDenoiseTileWeight.weightAt(tile, 99, 59), PARTITION_TOLERANCE)
        assertEquals(0.0f, RawDenoiseTileWeight.weightAt(tile, 100, 0), PARTITION_TOLERANCE)
        assertEquals(0.0f, RawDenoiseTileWeight.weightAt(tile, 0, 60), PARTITION_TOLERANCE)
        assertEquals(0.0f, RawDenoiseTileWeight.weightAt(tile, 111, 63), PARTITION_TOLERANCE)
    }

    @Test
    fun shouldComplementEachOther_whenTwoTilesShareTheBand() {
        val plan = RawDenoisePlanner.plan(640, 448, RawDenoiseSpec.STANDARD)
        val first = plan.tiles[0]
        val second = plan.tiles[1]

        for (x in 192 until 448) {
            val sum = RawDenoiseTileWeight.weightAt(first, x, 100) +
                RawDenoiseTileWeight.weightAt(second, x, 100)
            assertTrue("weights at x=$x must sum to one, was $sum", abs(sum - 1.0f) < PARTITION_TOLERANCE)
        }
        assertEquals(1.0f, RawDenoiseTileWeight.weightAt(first, 192, 100), PARTITION_TOLERANCE)
        assertEquals(0.0f, RawDenoiseTileWeight.weightAt(second, 192, 100), PARTITION_TOLERANCE)
    }

    @Test
    fun shouldRampMonotonically_whenWalkingFromOneTileIntoTheNext() {
        val plan = RawDenoisePlanner.plan(640, 448, RawDenoiseSpec.STANDARD)
        val first = plan.tiles[0]

        var previous = Float.MAX_VALUE
        for (x in 192 until 448) {
            val weight = RawDenoiseTileWeight.weightAt(first, x, 100)
            assertTrue("weight must decrease towards the neighbour at x=$x", weight <= previous)
            previous = weight
        }
    }

    private fun assertEveryPixelSumsToOne(plan: RawDenoisePlan) {
        for (y in 0 until plan.sourceHeight step 23) {
            for (x in 0 until plan.sourceWidth step 23) {
                assertEquals("weights at ($x, $y)", 1.0f, weightSum(plan, x, y), PARTITION_TOLERANCE)
            }
        }
    }

    private fun weightSum(plan: RawDenoisePlan, x: Int, y: Int): Float =
        plan.tiles.sumOf { RawDenoiseTileWeight.weightAt(it, x, y).toDouble() }.toFloat()

    private companion object {
        const val PARTITION_TOLERANCE = 1e-6f
        const val EXPECTED_TAIL_OVERLAP = 416
    }
}
