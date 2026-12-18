package cn.devcxl.photosync.editor.ui.workspace

/**
 * Window insets in density-independent pixels, expressed relative to the full window.
 *
 * @property left Left safe inset (system bar, cutout or mandatory gesture area).
 * @property top Top safe inset.
 * @property right Right safe inset.
 * @property bottom Bottom safe inset.
 */
data class EditorWorkspaceInsets(
    val left: Float = 0f,
    val top: Float = 0f,
    val right: Float = 0f,
    val bottom: Float = 0f
) {
    /** Returns these insets divided by [density], converting pixels to dp. */
    fun toDp(density: Float): EditorWorkspaceInsets {
        val safeDensity = if (density > 0f && density.isFinite()) density else 1f
        return EditorWorkspaceInsets(
            left = left / safeDensity,
            top = top / safeDensity,
            right = right / safeDensity,
            bottom = bottom / safeDensity
        )
    }

    companion object {
        /** Zero insets, used before the window reports its safe area. */
        val None = EditorWorkspaceInsets()
    }
}

/**
 * Rectangle in safe-content dp coordinates anchored at the window's top-left corner.
 *
 * @property x Left edge, including the left window inset.
 * @property y Top edge, including the top window inset.
 * @property width Width in dp.
 * @property height Height in dp.
 */
data class EditorRect(
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float
) {
    /** Right edge (`x + width`). */
    val right: Float get() = x + width

    /** Bottom edge (`y + height`). */
    val bottom: Float get() = y + height
}

/**
 * Workspace layout class derived from the safe-content rectangle.
 */
enum class EditorLayoutMode {
    /** Normal landscape workspace: `W >= 640dp` and `H >= 320dp`. */
    NORMAL,

    /** Safe narrowed workspace: `W >= 560dp` and `H >= 280dp`, but below the normal threshold. */
    DEGRADED,

    /** Single-window fallback: `W < 560dp` or `H < 280dp`; canvas and drawer are mutually exclusive. */
    SINGLE_WINDOW
}

/**
 * Height tier that chooses the rail/drawer/minimum-canvas budget in normal and degraded layouts.
 */
enum class EditorSizeTier {
    /** Phone landscape: `H < 480dp`. */
    COMPACT,

    /** Small/medium tablet: `480dp <= H < 600dp`. */
    MEDIUM,

    /** Large tablet: `H >= 600dp`. */
    EXPANDED
}

/**
 * Pure geometry budget for one editor workspace state.
 *
 * All values are dp in the safe-content coordinate system: the workspace origin is `(left, top)`,
 * the top bar content occupies `(left, top, W, 36)`, and the canvas/rail/drawer start at
 * `y = top + 36`.
 *
 * @property mode Normal, degraded or single-window layout class.
 * @property tier Height tier used for the normal/degraded rail and drawer base.
 * @property drawerExpanded Whether the parameter drawer is open (single-window drawer state when
 *   [mode] is [EditorLayoutMode.SINGLE_WINDOW]).
 * @property safeContentRect Safe content rectangle after deducting all window insets.
 * @property topBarRect Full-width 36dp top bar content rectangle.
 * @property workspaceRect Area below the top bar inside the safe content rectangle.
 * @property canvasRect Canvas rectangle; zero width when hidden in the single-window drawer state.
 * @property railRect Category rail rectangle; zero width when hidden.
 * @property drawerRect Parameter drawer rectangle; zero width when collapsed.
 * @property railWidth Actual visible rail width.
 * @property drawerBaseWidth Nominal drawer width for the active tier (0 in single-window mode).
 * @property minimumCanvasWidth Minimum canvas width used to clamp the expanded drawer (0 in
 *   single-window mode).
 * @property drawerWidth Actual expanded drawer width, or 0 when collapsed/hidden.
 * @property canvasVisible Whether the canvas is visible.
 * @property railVisible Whether the category rail is visible.
 * @property drawerVisible Whether the drawer is visible.
 */
data class EditorWorkspaceLayout(
    val mode: EditorLayoutMode,
    val tier: EditorSizeTier,
    val drawerExpanded: Boolean,
    val safeContentRect: EditorRect,
    val topBarRect: EditorRect,
    val workspaceRect: EditorRect,
    val canvasRect: EditorRect,
    val railRect: EditorRect,
    val drawerRect: EditorRect,
    val railWidth: Float,
    val drawerBaseWidth: Float,
    val minimumCanvasWidth: Float,
    val drawerWidth: Float,
    val canvasVisible: Boolean,
    val railVisible: Boolean,
    val drawerVisible: Boolean
) {
    /** Safe content width `W` in dp. */
    val safeWidth: Float get() = safeContentRect.width

    /** Safe content height `H` in dp. */
    val safeHeight: Float get() = safeContentRect.height

    /** Fixed top bar content height, 36dp. */
    val topBarHeight: Float get() = topBarRect.height

    /** Height available below the top bar, `H - 36dp`. */
    val workspaceHeight: Float get() = workspaceRect.height

    /** Current canvas width in dp. */
    val canvasWidth: Float get() = canvasRect.width

    /** Current canvas height in dp. */
    val canvasHeight: Float get() = canvasRect.height
}

/**
 * Pure calculator for the landscape editor workspace budget.
 *
 * The calculator has no Android dependencies so the layout matrix can be verified as plain JVM
 * arithmetic before any view, GL surface or AI engine is involved.
 */
object EditorWorkspaceLayoutCalculator {

    /** Fixed top bar content height in dp. */
    const val TOP_BAR_HEIGHT_DP = 36f

    /** Minimum width of the normal layout. */
    const val NORMAL_MIN_WIDTH_DP = 640f

    /** Minimum height of the normal layout. */
    const val NORMAL_MIN_HEIGHT_DP = 320f

    /** Minimum width of the degraded layout. */
    const val DEGRADED_MIN_WIDTH_DP = 560f

    /** Minimum height of the degraded layout. */
    const val DEGRADED_MIN_HEIGHT_DP = 280f

    /** Height boundary between Compact and Medium tiers. */
    const val COMPACT_MAX_HEIGHT_DP = 480f

    /** Height boundary between Medium and Expanded tiers. */
    const val MEDIUM_MAX_HEIGHT_DP = 600f

    private const val COMPACT_RAIL_DP = 48f
    private const val COMPACT_DRAWER_DP = 244f
    private const val COMPACT_MIN_CANVAS_DP = 280f
    private const val MEDIUM_RAIL_DP = 52f
    private const val MEDIUM_DRAWER_DP = 272f
    private const val MEDIUM_MIN_CANVAS_DP = 320f
    private const val EXPANDED_RAIL_DP = 56f
    private const val EXPANDED_DRAWER_DP = 300f
    private const val EXPANDED_MIN_CANVAS_DP = 360f
    private const val DEGRADED_RAIL_DP = 48f
    private const val DEGRADED_DRAWER_DP = 244f
    private const val DEGRADED_MIN_CANVAS_DP = 240f
    private const val SINGLE_WINDOW_RAIL_DP = 48f

    /**
     * Computes the workspace budget for a window in dp.
     *
     * @param windowWidthDp Full window width in dp, including any system insets.
     * @param windowHeightDp Full window height in dp, including any system insets.
     * @param insets Safe-area insets in dp.
     * @param drawerExpanded Whether the parameter drawer is expanded.
     * @return Pure layout budget for the resulting safe content rectangle.
     */
    fun calculate(
        windowWidthDp: Float,
        windowHeightDp: Float,
        insets: EditorWorkspaceInsets = EditorWorkspaceInsets.None,
        drawerExpanded: Boolean = false
    ): EditorWorkspaceLayout {
        val width = windowWidthDp.coerceAtLeast(0f)
        val height = windowHeightDp.coerceAtLeast(0f)
        val safeWidth = (width - insets.left - insets.right).coerceAtLeast(0f)
        val safeHeight = (height - insets.top - insets.bottom).coerceAtLeast(0f)
        val mode = resolveMode(safeWidth, safeHeight)
        val tier = resolveTier(safeHeight)
        val workspaceHeight = (safeHeight - TOP_BAR_HEIGHT_DP).coerceAtLeast(0f)
        val workspaceTop = insets.top + TOP_BAR_HEIGHT_DP
        val safeContentRect = EditorRect(insets.left, insets.top, safeWidth, safeHeight)
        val topBarRect = EditorRect(insets.left, insets.top, safeWidth, TOP_BAR_HEIGHT_DP)
        val workspaceRect = EditorRect(insets.left, workspaceTop, safeWidth, workspaceHeight)

        return when (mode) {
            EditorLayoutMode.NORMAL, EditorLayoutMode.DEGRADED -> {
                val railWidth = if (mode == EditorLayoutMode.DEGRADED) {
                    DEGRADED_RAIL_DP
                } else {
                    railFor(tier)
                }
                val drawerBaseWidth = if (mode == EditorLayoutMode.DEGRADED) {
                    DEGRADED_DRAWER_DP
                } else {
                    drawerBaseFor(tier)
                }
                val minimumCanvasWidth = if (mode == EditorLayoutMode.DEGRADED) {
                    DEGRADED_MIN_CANVAS_DP
                } else {
                    minimumCanvasFor(tier)
                }
                val maxDrawerWidth = (safeWidth - railWidth - minimumCanvasWidth).coerceAtLeast(0f)
                val drawerWidth = if (drawerExpanded) minOf(drawerBaseWidth, maxDrawerWidth) else 0f
                val canvasWidth = (safeWidth - railWidth - drawerWidth).coerceAtLeast(0f)
                val canvasRect = EditorRect(insets.left, workspaceTop, canvasWidth, workspaceHeight)
                val drawerRect = EditorRect(
                    insets.left + canvasWidth,
                    workspaceTop,
                    drawerWidth,
                    workspaceHeight
                )
                val railRect = EditorRect(
                    insets.left + safeWidth - railWidth,
                    workspaceTop,
                    railWidth,
                    workspaceHeight
                )
                EditorWorkspaceLayout(
                    mode = mode,
                    tier = tier,
                    drawerExpanded = drawerExpanded,
                    safeContentRect = safeContentRect,
                    topBarRect = topBarRect,
                    workspaceRect = workspaceRect,
                    canvasRect = canvasRect,
                    railRect = railRect,
                    drawerRect = drawerRect,
                    railWidth = railWidth,
                    drawerBaseWidth = drawerBaseWidth,
                    minimumCanvasWidth = minimumCanvasWidth,
                    drawerWidth = drawerWidth,
                    canvasVisible = true,
                    railVisible = true,
                    drawerVisible = drawerExpanded
                )
            }

            EditorLayoutMode.SINGLE_WINDOW -> singleWindowLayout(
                drawerExpanded = drawerExpanded,
                insets = insets,
                safeWidth = safeWidth,
                workspaceTop = workspaceTop,
                workspaceHeight = workspaceHeight,
                safeContentRect = safeContentRect,
                topBarRect = topBarRect,
                workspaceRect = workspaceRect,
                tier = tier
            )
        }
    }

    /**
     * Computes the workspace budget from pixel metrics and a display density.
     *
     * @param windowWidthPx Full window width in pixels.
     * @param windowHeightPx Full window height in pixels.
     * @param insetsPx Safe-area insets in pixels.
     * @param density Display density (`dp -> px` factor); non-positive values fall back to 1.
     * @param drawerExpanded Whether the parameter drawer is expanded.
     */
    fun calculatePx(
        windowWidthPx: Int,
        windowHeightPx: Int,
        insetsPx: EditorWorkspaceInsets,
        density: Float,
        drawerExpanded: Boolean
    ): EditorWorkspaceLayout {
        val safeDensity = if (density > 0f && density.isFinite()) density else 1f
        return calculate(
            windowWidthDp = windowWidthPx / safeDensity,
            windowHeightDp = windowHeightPx / safeDensity,
            insets = insetsPx.toDp(safeDensity),
            drawerExpanded = drawerExpanded
        )
    }

    private fun singleWindowLayout(
        drawerExpanded: Boolean,
        insets: EditorWorkspaceInsets,
        safeWidth: Float,
        workspaceTop: Float,
        workspaceHeight: Float,
        safeContentRect: EditorRect,
        topBarRect: EditorRect,
        workspaceRect: EditorRect,
        tier: EditorSizeTier
    ): EditorWorkspaceLayout {
        if (drawerExpanded) {
            return EditorWorkspaceLayout(
                mode = EditorLayoutMode.SINGLE_WINDOW,
                tier = tier,
                drawerExpanded = true,
                safeContentRect = safeContentRect,
                topBarRect = topBarRect,
                workspaceRect = workspaceRect,
                canvasRect = EditorRect(insets.left, workspaceTop, 0f, workspaceHeight),
                railRect = EditorRect(insets.left + safeWidth, workspaceTop, 0f, workspaceHeight),
                drawerRect = EditorRect(insets.left, workspaceTop, safeWidth, workspaceHeight),
                railWidth = 0f,
                drawerBaseWidth = 0f,
                minimumCanvasWidth = 0f,
                drawerWidth = safeWidth,
                canvasVisible = false,
                railVisible = false,
                drawerVisible = true
            )
        }
        val railWidth = SINGLE_WINDOW_RAIL_DP
        val canvasWidth = (safeWidth - railWidth).coerceAtLeast(0f)
        return EditorWorkspaceLayout(
            mode = EditorLayoutMode.SINGLE_WINDOW,
            tier = tier,
            drawerExpanded = false,
            safeContentRect = safeContentRect,
            topBarRect = topBarRect,
            workspaceRect = workspaceRect,
            canvasRect = EditorRect(insets.left, workspaceTop, canvasWidth, workspaceHeight),
            railRect = EditorRect(
                insets.left + safeWidth - railWidth,
                workspaceTop,
                railWidth,
                workspaceHeight
            ),
            drawerRect = EditorRect(insets.left + safeWidth, workspaceTop, 0f, workspaceHeight),
            railWidth = railWidth,
            drawerBaseWidth = 0f,
            minimumCanvasWidth = 0f,
            drawerWidth = 0f,
            canvasVisible = true,
            railVisible = true,
            drawerVisible = false
        )
    }

    private fun resolveMode(safeWidth: Float, safeHeight: Float): EditorLayoutMode = when {
        safeWidth >= NORMAL_MIN_WIDTH_DP && safeHeight >= NORMAL_MIN_HEIGHT_DP ->
            EditorLayoutMode.NORMAL

        safeWidth >= DEGRADED_MIN_WIDTH_DP && safeHeight >= DEGRADED_MIN_HEIGHT_DP ->
            EditorLayoutMode.DEGRADED

        else -> EditorLayoutMode.SINGLE_WINDOW
    }

    private fun resolveTier(safeHeight: Float): EditorSizeTier = when {
        safeHeight < COMPACT_MAX_HEIGHT_DP -> EditorSizeTier.COMPACT
        safeHeight < MEDIUM_MAX_HEIGHT_DP -> EditorSizeTier.MEDIUM
        else -> EditorSizeTier.EXPANDED
    }

    private fun railFor(tier: EditorSizeTier): Float = when (tier) {
        EditorSizeTier.COMPACT -> COMPACT_RAIL_DP
        EditorSizeTier.MEDIUM -> MEDIUM_RAIL_DP
        EditorSizeTier.EXPANDED -> EXPANDED_RAIL_DP
    }

    private fun drawerBaseFor(tier: EditorSizeTier): Float = when (tier) {
        EditorSizeTier.COMPACT -> COMPACT_DRAWER_DP
        EditorSizeTier.MEDIUM -> MEDIUM_DRAWER_DP
        EditorSizeTier.EXPANDED -> EXPANDED_DRAWER_DP
    }

    private fun minimumCanvasFor(tier: EditorSizeTier): Float = when (tier) {
        EditorSizeTier.COMPACT -> COMPACT_MIN_CANVAS_DP
        EditorSizeTier.MEDIUM -> MEDIUM_MIN_CANVAS_DP
        EditorSizeTier.EXPANDED -> EXPANDED_MIN_CANVAS_DP
    }
}
