package cn.devcxl.photosync.editor.ui.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Seam under test: the pure workspace budget in [EditorWorkspaceLayoutCalculator]. Every expected
 * number comes from the landscape workspace contract (ticket 01) so a threshold or clamp drift is
 * caught without inflating a view or starting any Android engine.
 */
class EditorWorkspaceLayoutCalculatorTest {

    @Test
    fun shouldUseCompactBudget_whenWindowIs640x320Expanded() {
        val layout = EditorWorkspaceLayoutCalculator.calculate(
            windowWidthDp = 640f,
            windowHeightDp = 320f,
            drawerExpanded = true
        )

        assertEquals(EditorLayoutMode.NORMAL, layout.mode)
        assertEquals(EditorSizeTier.COMPACT, layout.tier)
        assertEquals(48f, layout.railWidth)
        assertEquals(244f, layout.drawerBaseWidth)
        assertEquals(280f, layout.minimumCanvasWidth)
        assertEquals(244f, layout.drawerWidth)
        assertEquals(348f, layout.canvasWidth)
        assertEquals(284f, layout.canvasHeight)
        assertEquals(36f, layout.topBarHeight)
        assertTrue(layout.canvasVisible)
        assertTrue(layout.railVisible)
        assertTrue(layout.drawerVisible)
        assertRect(layout.canvasRect, 0f, 36f, 348f, 284f)
        assertRect(layout.drawerRect, 348f, 36f, 244f, 284f)
        assertRect(layout.railRect, 592f, 36f, 48f, 284f)
        assertRect(layout.topBarRect, 0f, 0f, 640f, 36f)
    }

    @Test
    fun shouldUseCompactBudget_whenWindowIs800x360Expanded() {
        val layout = EditorWorkspaceLayoutCalculator.calculate(800f, 360f, drawerExpanded = true)

        assertEquals(EditorLayoutMode.NORMAL, layout.mode)
        assertEquals(EditorSizeTier.COMPACT, layout.tier)
        assertEquals(48f, layout.railWidth)
        assertEquals(244f, layout.drawerWidth)
        assertEquals(508f, layout.canvasWidth)
        assertEquals(324f, layout.canvasHeight)
    }

    @Test
    fun shouldUseCompactBudget_whenWindowIs915x412Expanded() {
        val layout = EditorWorkspaceLayoutCalculator.calculate(915f, 412f, drawerExpanded = true)

        assertEquals(EditorLayoutMode.NORMAL, layout.mode)
        assertEquals(EditorSizeTier.COMPACT, layout.tier)
        assertEquals(48f, layout.railWidth)
        assertEquals(244f, layout.drawerWidth)
        assertEquals(623f, layout.canvasWidth)
        assertEquals(376f, layout.canvasHeight)
    }

    @Test
    fun shouldUseMediumBudget_whenWindowIs853x533Expanded() {
        val layout = EditorWorkspaceLayoutCalculator.calculate(853f, 533f, drawerExpanded = true)

        assertEquals(EditorLayoutMode.NORMAL, layout.mode)
        assertEquals(EditorSizeTier.MEDIUM, layout.tier)
        assertEquals(52f, layout.railWidth)
        assertEquals(272f, layout.drawerBaseWidth)
        assertEquals(320f, layout.minimumCanvasWidth)
        assertEquals(272f, layout.drawerWidth)
        assertEquals(529f, layout.canvasWidth)
        assertEquals(497f, layout.canvasHeight)
    }

    @Test
    fun shouldUseExpandedBudget_whenWindowIs1024x640Expanded() {
        val layout = EditorWorkspaceLayoutCalculator.calculate(1024f, 640f, drawerExpanded = true)

        assertEquals(EditorLayoutMode.NORMAL, layout.mode)
        assertEquals(EditorSizeTier.EXPANDED, layout.tier)
        assertEquals(56f, layout.railWidth)
        assertEquals(300f, layout.drawerBaseWidth)
        assertEquals(360f, layout.minimumCanvasWidth)
        assertEquals(300f, layout.drawerWidth)
        assertEquals(668f, layout.canvasWidth)
        assertEquals(604f, layout.canvasHeight)
    }

    @Test
    fun shouldUseExpandedBudget_whenWindowIs1280x800Expanded() {
        val layout = EditorWorkspaceLayoutCalculator.calculate(1280f, 800f, drawerExpanded = true)

        assertEquals(EditorLayoutMode.NORMAL, layout.mode)
        assertEquals(EditorSizeTier.EXPANDED, layout.tier)
        assertEquals(56f, layout.railWidth)
        assertEquals(300f, layout.drawerWidth)
        assertEquals(924f, layout.canvasWidth)
        assertEquals(764f, layout.canvasHeight)
    }

    @Test
    fun shouldUseDegradedBudget_whenWindowIs600x300Expanded() {
        val layout = EditorWorkspaceLayoutCalculator.calculate(600f, 300f, drawerExpanded = true)

        assertEquals(EditorLayoutMode.DEGRADED, layout.mode)
        assertEquals(EditorSizeTier.COMPACT, layout.tier)
        assertEquals(48f, layout.railWidth)
        assertEquals(244f, layout.drawerBaseWidth)
        assertEquals(240f, layout.minimumCanvasWidth)
        assertEquals(244f, layout.drawerWidth)
        assertEquals(308f, layout.canvasWidth)
        assertEquals(264f, layout.canvasHeight)
    }

    @Test
    fun shouldUseDegradedBudget_whenWindowIsAt560x280ThresholdExpanded() {
        val layout = EditorWorkspaceLayoutCalculator.calculate(560f, 280f, drawerExpanded = true)

        assertEquals(EditorLayoutMode.DEGRADED, layout.mode)
        assertEquals(48f, layout.railWidth)
        assertEquals(244f, layout.drawerBaseWidth)
        assertEquals(240f, layout.minimumCanvasWidth)
        assertEquals(244f, layout.drawerWidth)
        assertEquals(268f, layout.canvasWidth)
        assertEquals(244f, layout.canvasHeight)
    }

    @Test
    fun shouldUseSingleWindowCanvasState_whenWindowIs500x260Collapsed() {
        val layout = EditorWorkspaceLayoutCalculator.calculate(500f, 260f, drawerExpanded = false)

        assertEquals(EditorLayoutMode.SINGLE_WINDOW, layout.mode)
        assertEquals(48f, layout.railWidth)
        assertEquals(0f, layout.drawerWidth)
        assertEquals(452f, layout.canvasWidth)
        assertEquals(224f, layout.canvasHeight)
        assertTrue(layout.canvasVisible)
        assertTrue(layout.railVisible)
        assertFalse(layout.drawerVisible)
        assertRect(layout.canvasRect, 0f, 36f, 452f, 224f)
        assertRect(layout.railRect, 452f, 36f, 48f, 224f)
        assertRect(layout.drawerRect, 500f, 36f, 0f, 224f)
    }

    @Test
    fun shouldUseSingleWindowDrawerState_whenWindowIs500x260Expanded() {
        val layout = EditorWorkspaceLayoutCalculator.calculate(500f, 260f, drawerExpanded = true)

        assertEquals(EditorLayoutMode.SINGLE_WINDOW, layout.mode)
        assertEquals(0f, layout.railWidth)
        assertEquals(500f, layout.drawerWidth)
        assertEquals(0f, layout.canvasWidth)
        assertEquals(224f, layout.canvasHeight)
        assertFalse(layout.canvasVisible)
        assertFalse(layout.railVisible)
        assertTrue(layout.drawerVisible)
        assertRect(layout.canvasRect, 0f, 36f, 0f, 224f)
        assertRect(layout.railRect, 500f, 36f, 0f, 224f)
        assertRect(layout.drawerRect, 0f, 36f, 500f, 224f)
        assertRect(layout.topBarRect, 0f, 0f, 500f, 36f)
    }

    @Test
    fun shouldDeductWindowInsetsAndKeepSafeOrigins_whenWindowIs800x360WithInsets() {
        val insets = EditorWorkspaceInsets(left = 32f, top = 24f, right = 0f, bottom = 16f)

        val layout = EditorWorkspaceLayoutCalculator.calculate(
            windowWidthDp = 800f,
            windowHeightDp = 360f,
            insets = insets,
            drawerExpanded = true
        )

        assertEquals(EditorLayoutMode.NORMAL, layout.mode)
        assertEquals(EditorSizeTier.COMPACT, layout.tier)
        assertRect(layout.safeContentRect, 32f, 24f, 768f, 320f)
        assertEquals(48f, layout.railWidth)
        assertEquals(244f, layout.drawerWidth)
        assertEquals(476f, layout.canvasWidth)
        assertEquals(284f, layout.canvasHeight)
        assertRect(layout.topBarRect, 32f, 24f, 768f, 36f)
        assertRect(layout.canvasRect, 32f, 60f, 476f, 284f)
        assertRect(layout.workspaceRect, 32f, 60f, 768f, 284f)
        assertEquals(800f, layout.topBarRect.right)
        assertEquals(60f, layout.topBarRect.bottom)
        assertEquals(344f, layout.canvasRect.bottom)
    }

    @Test
    fun shouldDeductAllFourInsets_whenRightAndBottomInsetsArePresent() {
        val insets = EditorWorkspaceInsets(left = 10f, top = 20f, right = 30f, bottom = 40f)

        val layout = EditorWorkspaceLayoutCalculator.calculate(
            windowWidthDp = 850f,
            windowHeightDp = 450f,
            insets = insets,
            drawerExpanded = true
        )

        assertRect(layout.safeContentRect, 10f, 20f, 810f, 390f)
        assertEquals(EditorLayoutMode.NORMAL, layout.mode)
        assertEquals(EditorSizeTier.COMPACT, layout.tier)
        assertEquals(48f, layout.railWidth)
        assertEquals(244f, layout.drawerWidth)
        assertEquals(810f - 48f - 244f, layout.canvasWidth)
        assertEquals(390f - 36f, layout.canvasHeight)
        assertRect(layout.canvasRect, 10f, 56f, 518f, 354f)
        assertEquals(820f, layout.railRect.right)
        assertEquals(410f, layout.canvasRect.bottom)
    }

    @Test
    fun shouldConvertPixelBoundsAndInsetsWithDensity_whenCalculatingFromPx() {
        val fromPx = EditorWorkspaceLayoutCalculator.calculatePx(
            windowWidthPx = 1600,
            windowHeightPx = 720,
            insetsPx = EditorWorkspaceInsets(left = 64f, top = 48f, right = 0f, bottom = 32f),
            density = 2f,
            drawerExpanded = true
        )
        val fromDp = EditorWorkspaceLayoutCalculator.calculate(
            windowWidthDp = 800f,
            windowHeightDp = 360f,
            insets = EditorWorkspaceInsets(left = 32f, top = 24f, right = 0f, bottom = 16f),
            drawerExpanded = true
        )

        assertEquals(fromDp, fromPx)
    }

    @Test
    fun shouldCollapseDrawerToZeroAndGiveWidthToCanvas_whenDrawerIsCollapsed() {
        val layout = EditorWorkspaceLayoutCalculator.calculate(800f, 360f, drawerExpanded = false)

        assertEquals(EditorLayoutMode.NORMAL, layout.mode)
        assertEquals(48f, layout.railWidth)
        assertEquals(0f, layout.drawerWidth)
        assertEquals(752f, layout.canvasWidth)
        assertEquals(324f, layout.canvasHeight)
        assertFalse(layout.drawerVisible)
        assertRect(layout.drawerRect, 752f, 36f, 0f, 324f)
    }

    @Test
    fun shouldSelectNormalAndDegradedOnlyAtInclusiveThresholds() {
        assertEquals(
            EditorLayoutMode.NORMAL,
            EditorWorkspaceLayoutCalculator.calculate(640f, 320f).mode
        )
        assertEquals(
            EditorLayoutMode.DEGRADED,
            EditorWorkspaceLayoutCalculator.calculate(639f, 320f).mode
        )
        assertEquals(
            EditorLayoutMode.DEGRADED,
            EditorWorkspaceLayoutCalculator.calculate(640f, 319f).mode
        )
        assertEquals(
            EditorLayoutMode.DEGRADED,
            EditorWorkspaceLayoutCalculator.calculate(560f, 280f).mode
        )
        assertEquals(
            EditorLayoutMode.SINGLE_WINDOW,
            EditorWorkspaceLayoutCalculator.calculate(559f, 320f).mode
        )
        assertEquals(
            EditorLayoutMode.SINGLE_WINDOW,
            EditorWorkspaceLayoutCalculator.calculate(640f, 279f).mode
        )
        assertEquals(
            EditorLayoutMode.DEGRADED,
            EditorWorkspaceLayoutCalculator.calculate(639f, 319f).mode
        )
    }

    @Test
    fun shouldPickHeightTierAtExactBoundaries() {
        val compactLow = EditorWorkspaceLayoutCalculator.calculate(1200f, 479f, drawerExpanded = true)
        val compactHigh = EditorWorkspaceLayoutCalculator.calculate(1200f, 320f, drawerExpanded = true)
        val mediumLow = EditorWorkspaceLayoutCalculator.calculate(1200f, 480f, drawerExpanded = true)
        val mediumHigh = EditorWorkspaceLayoutCalculator.calculate(1200f, 599f, drawerExpanded = true)
        val expandedLow = EditorWorkspaceLayoutCalculator.calculate(1200f, 600f, drawerExpanded = true)

        assertEquals(EditorSizeTier.COMPACT, compactLow.tier)
        assertEquals(EditorSizeTier.COMPACT, compactHigh.tier)
        assertEquals(48f, compactHigh.railWidth)
        assertEquals(244f, compactHigh.drawerBaseWidth)
        assertEquals(280f, compactHigh.minimumCanvasWidth)

        assertEquals(EditorSizeTier.MEDIUM, mediumLow.tier)
        assertEquals(EditorSizeTier.MEDIUM, mediumHigh.tier)
        assertEquals(52f, mediumLow.railWidth)
        assertEquals(272f, mediumLow.drawerBaseWidth)
        assertEquals(320f, mediumLow.minimumCanvasWidth)

        assertEquals(EditorSizeTier.EXPANDED, expandedLow.tier)
        assertEquals(56f, expandedLow.railWidth)
        assertEquals(300f, expandedLow.drawerBaseWidth)
        assertEquals(360f, expandedLow.minimumCanvasWidth)
    }

    @Test
    fun shouldClampMediumDrawerToPreserve320Canvas_whenAvailableWidthIsBelowBase() {
        val clamped = EditorWorkspaceLayoutCalculator.calculate(
            windowWidthDp = 640f,
            windowHeightDp = 500f,
            drawerExpanded = true
        )
        val atBase = EditorWorkspaceLayoutCalculator.calculate(
            windowWidthDp = 644f,
            windowHeightDp = 500f,
            drawerExpanded = true
        )

        assertEquals(EditorLayoutMode.NORMAL, clamped.mode)
        assertEquals(EditorSizeTier.MEDIUM, clamped.tier)
        assertEquals(268f, clamped.drawerWidth)
        assertEquals(320f, clamped.canvasWidth)
        assertEquals(272f, atBase.drawerWidth)
        assertEquals(320f, atBase.canvasWidth)
    }

    @Test
    fun shouldClampExpandedDrawerToPreserve360Canvas_whenAvailableWidthIsBelowBase() {
        val clamped = EditorWorkspaceLayoutCalculator.calculate(
            windowWidthDp = 640f,
            windowHeightDp = 700f,
            drawerExpanded = true
        )
        val atBase = EditorWorkspaceLayoutCalculator.calculate(
            windowWidthDp = 716f,
            windowHeightDp = 700f,
            drawerExpanded = true
        )

        assertEquals(EditorLayoutMode.NORMAL, clamped.mode)
        assertEquals(EditorSizeTier.EXPANDED, clamped.tier)
        assertEquals(224f, clamped.drawerWidth)
        assertEquals(360f, clamped.canvasWidth)
        assertEquals(300f, atBase.drawerWidth)
        assertEquals(360f, atBase.canvasWidth)
    }

    @Test
    fun shouldKeepCanvasHeightFixedAtSafeHeightMinusTopBarAcrossTiersAndDrawerStates() {
        val scenes = listOf(
            640f to 320f,
            800f to 360f,
            853f to 533f,
            1024f to 640f,
            600f to 300f,
            560f to 280f,
            500f to 260f
        )

        scenes.forEach { (width, height) ->
            listOf(false, true).forEach { expanded ->
                val layout = EditorWorkspaceLayoutCalculator.calculate(width, height, drawerExpanded = expanded)
                assertEquals(36f, layout.topBarHeight)
                assertEquals(height - 36f, layout.workspaceHeight)
                assertEquals(height - 36f, layout.canvasHeight)
                assertEquals(height - 36f, layout.drawerRect.height)
                assertEquals(height - 36f, layout.railRect.height)
                assertEquals(36f, layout.canvasRect.y)
            }
        }
    }

    @Test
    fun shouldProduceIdenticalLayout_whenSameSafeRectIsRecalculatedAfter180Flip() {
        val first = EditorWorkspaceLayoutCalculator.calculate(800f, 360f, drawerExpanded = true)
        val rotated = EditorWorkspaceLayoutCalculator.calculate(800f, 360f, drawerExpanded = true)

        assertEquals(first, rotated)
        assertEquals(first.topBarRect, rotated.topBarRect)
        assertEquals(first.canvasRect, rotated.canvasRect)
    }

    private fun assertRect(rect: EditorRect, x: Float, y: Float, width: Float, height: Float) {
        assertEquals(x, rect.x, TOLERANCE)
        assertEquals(y, rect.y, TOLERANCE)
        assertEquals(width, rect.width, TOLERANCE)
        assertEquals(height, rect.height, TOLERANCE)
    }

    private companion object {
        const val TOLERANCE = 0.001f
    }
}
