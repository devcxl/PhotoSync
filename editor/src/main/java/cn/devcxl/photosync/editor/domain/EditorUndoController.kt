package cn.devcxl.photosync.editor.domain

/**
 * Typed parameter keys for [EditorUndoController] coalescing windows.
 *
 * Keys are grouped by the tool that produced the change so a continuous drag on one slider
 * collapses into a single undo step while switching tools always starts a new one.
 */
enum class EditParameterKey {
    TONE_EXPOSURE,
    TONE_BRIGHTNESS,
    TONE_CONTRAST,
    TONE_GLOW,
    TONE_HIGHLIGHTS,
    TONE_SHADOWS,
    TONE_WHITES,
    TONE_BLACKS,
    COLOR_TEMP,
    COLOR_TINT,
    COLOR_SATURATION,
    COLOR_VIBRANCE,
    COLOR_HSL,
    COLOR_CURVE,
    COLOR_SPLIT_TONING,
    COLOR_FADE,
    COLOR_LUT,
    BASE_LOOK,
    GEOMETRY_CROP,
    GEOMETRY_STRAIGHTEN,
    GEOMETRY_PERSPECTIVE,
    GEOMETRY_ROTATE_FLIP,
    GEOMETRY_LIQUIFY,
    DETAIL_CLARITY,
    DETAIL_TEXTURE,
    DETAIL_DEHAZE,
    DETAIL_SHARPEN,
    DETAIL_NOISE_REDUCTION,
    DETAIL_CA_RED_CYAN,
    DETAIL_CA_BLUE_YELLOW,
    DETAIL_CA_DEFRINGE,
    DETAIL_GRAIN,
    DETAIL_VIGNETTE,
    PORTRAIT_SKIN,
    PORTRAIT_RESHAPE,
    PORTRAIT_BODY,
    AI_SUBJECT,
    AI_INPAINT,
    AI_SKY,
    AI_CLOUD,
    AI_RAW_DENOISE,
    PRESET
}

/**
 * Manages immutable [EditGraph] undo/redo snapshots with a rolling coalescing window so
 * continuous slider dragging within [coalesceWindowMs] produces a single undo step.
 */
class EditorUndoController(
    initialGraph: EditGraph = EditGraph(),
    private val maxDepth: Int = DEFAULT_MAX_UNDO_DEPTH,
    private val coalesceWindowMs: Long = DEFAULT_COALESCE_WINDOW_MS
) {
    private val undoStack = ArrayDeque<EditGraph>()
    private val redoStack = ArrayDeque<EditGraph>()

    var currentGraph: EditGraph = EditValidator.sanitize(initialGraph)
        private set

    var onStepPushed: (() -> Unit)? = null

    /**
     * Veto hook consulted before any graph change is recorded.
     *
     * Returning `false` leaves the current graph untouched, which is how the P4 geometry guard keeps
     * a cloud layer bound to the framing it was generated for. It is invoked on the caller's thread
     * and must not mutate the controller.
     */
    var parameterGuard: ((EditGraph, EditParameterKey) -> Boolean)? = null

    /**
     * Optional gate consulted before any graph write, undo or redo is applied.
     *
     * Returning `false` rejects the operation without mutating the graph or undo stacks, which is
     * how the editor UI's non-modal export edit-lock prevents changes while a bake runs. Defaults to
     * unguarded so domain-only callers keep their existing semantics.
     */
    var editGuard: (() -> Boolean)? = null

    private var activeTransactionKey: EditParameterKey? = null
    private var lastDragTimestampMs: Long = 0L

    val undoDepth: Int
        get() = undoStack.size

    val redoDepth: Int
        get() = redoStack.size

    val canUndo: Boolean
        get() = undoStack.isNotEmpty()

    val canRedo: Boolean
        get() = redoStack.isNotEmpty()

    /**
     * Resets the controller to [graph] and clears both undo and redo history.
     */
    fun resetTo(graph: EditGraph) {
        undoStack.clear()
        redoStack.clear()
        activeTransactionKey = null
        lastDragTimestampMs = 0L
        currentGraph = EditValidator.sanitize(graph)
    }

    /**
     * Records a parameter change during slider dragging or discrete clicks.
     */
    fun onParameterDrag(
        newGraph: EditGraph,
        parameterKey: EditParameterKey,
        timestampMs: Long = System.currentTimeMillis(),
        canCommit: () -> Boolean = { true }
    ): EditGraph {
        if (!editsAllowed()) return currentGraph
        val sanitized = EditValidator.sanitize(newGraph)
        if (sanitized == currentGraph) {
            return currentGraph
        }
        if (parameterGuard?.invoke(sanitized, parameterKey) == false) {
            return currentGraph
        }
        if (!canCommit()) return currentGraph
        val withinWindow = activeTransactionKey == parameterKey &&
            (timestampMs - lastDragTimestampMs) in 0..coalesceWindowMs
        val previousKey = activeTransactionKey
        var pushed = false
        var evicted: EditGraph? = null
        if (!withinWindow) {
            if (undoStack.size >= maxDepth) {
                evicted = undoStack.removeFirst()
            }
            undoStack.addLast(currentGraph)
            activeTransactionKey = parameterKey
            pushed = true
            onStepPushed?.invoke()
        }
        if (!canCommit()) {
            if (pushed) {
                undoStack.removeLastOrNull()
                evicted?.let { undoStack.addFirst(it) }
                activeTransactionKey = previousKey
            }
            return currentGraph
        }
        lastDragTimestampMs = timestampMs
        redoStack.clear()
        currentGraph = sanitized
        return currentGraph
    }

    /**
     * Updates `geometry.liquify` on the current snapshot without pushing a duplicate parameter
     * undo step, because stroke undo/redo is owned by [LiquifyHistory].
     */
    fun replaceLiquifyRefInPlace(liquify: LiquifyRef?) {
        if (!editsAllowed()) return
        val updated = currentGraph.copy(
            geometry = currentGraph.geometry.copy(liquify = liquify)
        )
        if (updated.geometry == currentGraph.geometry) return
        if (parameterGuard?.invoke(updated, EditParameterKey.GEOMETRY_LIQUIFY) == false) return
        currentGraph = updated
    }

    /**
     * Seals the current coalescing transaction when the user lifts their finger from a slider.
     */
    fun onParameterRelease() {
        activeTransactionKey = null
        lastDragTimestampMs = 0L
    }

    /**
     * Reverts to the previous snapshot on the undo stack, if any, preserving the active
     * liquify mesh reference which is managed independently by [LiquifyHistory].
     */
    fun undo(): EditGraph {
        if (!editsAllowed()) return currentGraph
        onParameterRelease()
        val previous = undoStack.removeLastOrNull() ?: return currentGraph
        val liveLiquify = currentGraph.geometry.liquify
        redoStack.addLast(currentGraph)
        currentGraph = previous.copy(geometry = previous.geometry.copy(liquify = liveLiquify))
        return currentGraph
    }

    /**
     * Re-applies the most recently undone snapshot, if any.
     */
    fun redo(): EditGraph {
        if (!editsAllowed()) return currentGraph
        onParameterRelease()
        val next = redoStack.removeLastOrNull() ?: return currentGraph
        val liveLiquify = currentGraph.geometry.liquify
        pushUndoSnapshot(currentGraph)
        currentGraph = next.copy(geometry = next.geometry.copy(liquify = liveLiquify))
        return currentGraph
    }

    private fun editsAllowed(): Boolean = editGuard?.invoke() != false

    private fun pushUndoSnapshot(snapshot: EditGraph) {
        if (undoStack.size >= maxDepth) {
            undoStack.removeFirst()
        }
        undoStack.addLast(snapshot)
    }

    companion object {
        const val DEFAULT_MAX_UNDO_DEPTH = 50
        const val DEFAULT_COALESCE_WINDOW_MS = 300L
    }
}
