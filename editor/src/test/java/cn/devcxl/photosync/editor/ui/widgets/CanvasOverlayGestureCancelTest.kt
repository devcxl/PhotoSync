package cn.devcxl.photosync.editor.ui.widgets

import java.util.concurrent.TimeUnit

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

import cn.devcxl.photosync.editor.domain.CropRect
import cn.devcxl.photosync.editor.domain.InpaintStroke
import cn.devcxl.photosync.editor.domain.Uv
import cn.devcxl.photosync.editor.render.CanvasLetterbox
import cn.devcxl.photosync.editor.render.CanvasRect
import cn.devcxl.photosync.editor.ui.gesture.CanvasTransform
import cn.devcxl.photosync.editor.ui.gesture.EditorGroup
import cn.devcxl.photosync.editor.ui.gesture.EditorTool

/**
 * Seam under test: every tool overlay must safely cancel its in-flight gesture, stroke and timers
 * when the canvas rectangle changes (including becoming empty in the single-window drawer state),
 * and ignore the rest of the old touch sequence until a fresh ACTION_DOWN.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi")
class CanvasOverlayGestureCancelTest {

    private val initialRect = CanvasRect(32f, 68f, 476f, 276f)
    private val rectChanges = listOf(
        "empty" to CanvasRect(32f, 68f, 0f, 276f),
        "changed" to CanvasRect(40f, 72f, 360f, 240f)
    )

    @Test
    fun shouldCancelCropDragSealUndoAndIgnoreStaleTouchSequence_whenCanvasRectChanges() {
        rectChanges.forEach { (label, target) ->
            val overlay = CropOverlayView(RuntimeEnvironment.getApplication()).apply {
                canvasRect = initialRect
                frameAspect = 1.5f
                group = EditorGroup.GEOMETRY
                tool = EditorTool.CROP
                cropRect = CropRect(0.2f, 0.2f, 0.8f, 0.8f)
                layout(0, 0, 476, 276)
            }
            val listener = RecordingCropListener()
            overlay.listener = listener
            val image = imageRect(initialRect)
            val handleX = image.x + 0.2f * image.width - initialRect.x
            val handleY = image.y + 0.2f * image.height - initialRect.y

            assertTrue(label, overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, handleX, handleY)))
            assertTrue(
                label,
                overlay.dispatchTouchEvent(
                    event(MotionEvent.ACTION_MOVE, handleX + 0.1f * image.width, handleY)
                )
            )
            val dragged = checkNotNull(listener.lastCrop)
            assertEquals(label, 0.3f, dragged.left, 1e-3f)
            assertEquals(label, 1, listener.cropChanges.size)
            assertEquals(label, 0, listener.finished)

            overlay.canvasRect = target
            assertEquals("$label drag must be sealed on rect change", 1, listener.finished)
            val changesAfterCancel = listener.cropChanges.toList()

            assertFalse(
                label,
                overlay.dispatchTouchEvent(
                    event(MotionEvent.ACTION_MOVE, handleX + 0.25f * image.width, handleY)
                )
            )
            assertFalse(
                label,
                overlay.dispatchTouchEvent(
                    event(MotionEvent.ACTION_UP, handleX + 0.25f * image.width, handleY)
                )
            )
            assertEquals(label, changesAfterCancel, listener.cropChanges)
            assertEquals(label, 1, listener.finished)

            overlay.canvasRect = initialRect
            assertFalse(
                "$label stale MOVE after rect restore must be ignored",
                overlay.dispatchTouchEvent(
                    event(MotionEvent.ACTION_MOVE, handleX + 0.3f * image.width, handleY)
                )
            )
            assertFalse(
                "$label stale UP after rect restore must be ignored",
                overlay.dispatchTouchEvent(
                    event(MotionEvent.ACTION_UP, handleX + 0.3f * image.width, handleY)
                )
            )
            assertEquals(label, changesAfterCancel, listener.cropChanges)
            assertEquals(label, 1, listener.finished)

            val current = checkNotNull(listener.lastCrop)
            val newHandleX = image.x + current.left * image.width - initialRect.x
            val newHandleY = image.y + current.top * image.height - initialRect.y
            assertTrue(label, overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, newHandleX, newHandleY)))
            assertTrue(
                "$label fresh DOWN must start a new drag",
                overlay.dispatchTouchEvent(
                    event(MotionEvent.ACTION_MOVE, newHandleX + 0.15f * image.width, newHandleY)
                )
            )
            assertEquals(label, changesAfterCancel.size + 1, listener.cropChanges.size)
            assertTrue(label, checkNotNull(listener.lastCrop).left > current.left)
        }
    }

    @Test
    fun shouldCancelStraightenAndPerspectiveUndoDrags_whenCanvasRectChanges() {
        rectChanges.forEach { (label, target) ->
            val straighten = CropOverlayView(RuntimeEnvironment.getApplication()).apply {
                canvasRect = initialRect
                frameAspect = 1.5f
                group = EditorGroup.GEOMETRY
                tool = EditorTool.STRAIGHTEN
                layout(0, 0, 476, 276)
            }
            val straightenListener = RecordingCropListener()
            straighten.listener = straightenListener
            assertTrue(straighten.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, 100f, 100f)))
            assertTrue(straighten.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, 140f, 100f)))
            assertEquals(label, 0, straightenListener.straightenFinished)
            straighten.canvasRect = target
            assertEquals(label, 1, straightenListener.straightenFinished)
            val deltas = straightenListener.straightenDeltas.size
            assertFalse(straighten.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, 200f, 100f)))
            assertFalse(straighten.dispatchTouchEvent(event(MotionEvent.ACTION_UP, 200f, 100f)))
            assertEquals(label, deltas, straightenListener.straightenDeltas.size)
            assertEquals(label, 1, straightenListener.straightenFinished)

            val perspective = CropOverlayView(RuntimeEnvironment.getApplication()).apply {
                canvasRect = initialRect
                frameAspect = 1.5f
                group = EditorGroup.GEOMETRY
                tool = EditorTool.PERSPECTIVE
                layout(0, 0, 476, 276)
            }
            val perspectiveListener = RecordingCropListener()
            perspective.listener = perspectiveListener
            val image = imageRect(initialRect)
            val pinX = image.x - initialRect.x
            val pinY = image.y - initialRect.y
            assertTrue(perspective.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, pinX, pinY)))
            assertTrue(perspective.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, pinX + 30f, pinY + 20f)))
            assertEquals(label, 0, perspectiveListener.perspectiveFinished)
            perspective.canvasRect = target
            assertEquals(label, 1, perspectiveListener.perspectiveFinished)
            val pinChanges = perspectiveListener.perspectiveChanges
            assertFalse(perspective.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, pinX + 60f, pinY + 40f)))
            assertFalse(perspective.dispatchTouchEvent(event(MotionEvent.ACTION_UP, pinX + 60f, pinY + 40f)))
            assertEquals(label, pinChanges, perspectiveListener.perspectiveChanges)
            assertEquals(label, 1, perspectiveListener.perspectiveFinished)
        }
    }

    @Test
    fun shouldCancelCompareHoldTimerAndRestoreAfter_whenCanvasRectChanges() {
        rectChanges.forEachIndexed { index, (label, target) ->
            val overlay = CropOverlayView(RuntimeEnvironment.getApplication()).apply {
                canvasRect = initialRect
                frameAspect = 1.5f
                group = EditorGroup.TONE
                tool = EditorTool.EXPOSURE
                layout(0, 0, 476, 276)
            }
            val listener = RecordingCropListener()
            overlay.listener = listener
            val image = imageRect(initialRect)
            val localX = image.x + image.width / 2f - initialRect.x
            val localY = image.y + image.height / 2f - initialRect.y

            assertTrue(label, overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, localX, localY)))
            overlay.canvasRect = target
            ShadowLooper.idleMainLooper(COMPARE_HOLD_DELAY_MS + 50L, TimeUnit.MILLISECONDS)
            assertTrue("$label cancelled timer must not start compare", listener.compareEvents.isEmpty())
            assertFalse(label, overlay.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, localX + 20f, localY)))
            assertFalse(label, overlay.dispatchTouchEvent(event(MotionEvent.ACTION_UP, localX + 20f, localY)))
            ShadowLooper.idleMainLooper(COMPARE_HOLD_DELAY_MS + 50L, TimeUnit.MILLISECONDS)
            assertTrue(label, listener.compareEvents.isEmpty())

            overlay.canvasRect = initialRect
            val secondTarget = rectChanges[(index + 1) % rectChanges.size].second
            assertTrue(
                "$label fresh DOWN after restore must be accepted",
                overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, localX, localY))
            )
            ShadowLooper.idleMainLooper(COMPARE_HOLD_DELAY_MS + 50L, TimeUnit.MILLISECONDS)
            assertEquals(label, listOf(true), listener.compareEvents)

            overlay.canvasRect = secondTarget
            assertEquals("$label active compare must restore After", listOf(true, false), listener.compareEvents)
            assertFalse(label, overlay.dispatchTouchEvent(event(MotionEvent.ACTION_UP, localX, localY)))
            assertEquals(label, listOf(true, false), listener.compareEvents)
        }
    }

    @Test
    fun shouldRollBackLiquifyStrokeAndIgnoreStaleSequence_whenCanvasRectChanges() {
        rectChanges.forEach { (label, target) ->
            val overlay = LiquifyBrushOverlayView(RuntimeEnvironment.getApplication()).apply {
                canvasRect = initialRect
                frameAspect = 1.5f
                layout(0, 0, 476, 276)
            }
            val listener = RecordingLiquifyListener()
            overlay.listener = listener
            val image = imageRect(initialRect)
            val localX = image.x + image.width / 2f - initialRect.x
            val localY = image.y + image.height / 2f - initialRect.y

            assertTrue(label, overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, localX, localY)))
            assertTrue(label, overlay.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, localX + 20f, localY)))
            assertEquals(label, 1, listener.begins)
            assertEquals(label, 1, listener.moves.size)

            overlay.canvasRect = target
            assertEquals("$label in-flight liquify stroke must roll back", listOf(false), listener.finished)
            val movesAfterCancel = listener.moves.size
            assertFalse(label, overlay.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, localX + 60f, localY)))
            assertFalse(label, overlay.dispatchTouchEvent(event(MotionEvent.ACTION_UP, localX + 60f, localY)))
            assertEquals(label, movesAfterCancel, listener.moves.size)
            assertEquals(label, listOf(false), listener.finished)

            overlay.canvasRect = initialRect
            assertFalse(
                "$label stale MOVE after restore must be ignored",
                overlay.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, localX + 80f, localY))
            )
            assertFalse(
                "$label stale UP after restore must be ignored",
                overlay.dispatchTouchEvent(event(MotionEvent.ACTION_UP, localX + 80f, localY))
            )
            assertEquals(label, movesAfterCancel, listener.moves.size)
            assertEquals(label, listOf(false), listener.finished)

            assertTrue(
                "$label fresh DOWN after restore must start a stroke",
                overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, localX, localY))
            )
            assertTrue(label, overlay.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, localX + 20f, localY)))
            assertTrue(label, overlay.dispatchTouchEvent(event(MotionEvent.ACTION_UP, localX + 20f, localY)))
            assertEquals(label, 2, listener.begins)
            assertEquals(label, listOf(false, true), listener.finished)
        }
    }

    @Test
    fun shouldAbortInpaintStrokeAndIgnoreStaleSequence_whenCanvasRectChanges() {
        rectChanges.forEach { (label, target) ->
            val overlay = newInpaintOverlay()
            val listener = RecordingInpaintListener()
            overlay.listener = listener
            val image = imageRect(initialRect)
            val localX = image.x + image.width / 2f - initialRect.x
            val localY = image.y + image.height / 2f - initialRect.y

            assertTrue(label, overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, localX, localY)))
            assertTrue(label, overlay.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, localX + 20f, localY)))
            assertEquals(label, 1, listener.lastStrokes.size)
            assertEquals(label, 0, overlay.strokeLayer.strokeCount)

            overlay.canvasRect = target
            assertTrue("$label active inpaint stroke must be dropped", overlay.strokeLayer.isEmpty)
            assertTrue("$label listener must see no active stroke", listener.lastStrokes.isEmpty())
            val strokeEventsAfterCancel = listener.strokeEvents.size
            assertFalse(label, overlay.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, localX + 60f, localY)))
            assertFalse(label, overlay.dispatchTouchEvent(event(MotionEvent.ACTION_UP, localX + 60f, localY)))
            assertEquals(label, strokeEventsAfterCancel, listener.strokeEvents.size)
            assertEquals(label, 0, overlay.strokeLayer.strokeCount)
            assertTrue(label, listener.lastStrokes.isEmpty())

            overlay.canvasRect = initialRect
            assertFalse(
                "$label stale MOVE after restore must be ignored",
                overlay.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, localX + 80f, localY))
            )
            assertFalse(
                "$label stale UP after restore must be ignored",
                overlay.dispatchTouchEvent(event(MotionEvent.ACTION_UP, localX + 80f, localY))
            )
            assertEquals(label, 0, overlay.strokeLayer.strokeCount)
            assertTrue(label, listener.lastStrokes.isEmpty())

            assertTrue(
                "$label fresh DOWN after restore must paint",
                overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, localX, localY))
            )
            assertTrue(label, overlay.dispatchTouchEvent(event(MotionEvent.ACTION_UP, localX, localY)))
            assertEquals(label, 1, overlay.strokeLayer.strokeCount)
            assertEquals(label, 1, listener.lastStrokes.size)
        }
    }

    @Test
    fun shouldResetInpaintPinchTrackerAndIgnoreStaleTwoFingerEvents_whenCanvasRectChanges() {
        rectChanges.forEach { (label, target) ->
            val overlay = newInpaintOverlay()
            val listener = RecordingInpaintListener()
            overlay.listener = listener
            val image = imageRect(initialRect)
            val localX = image.x + image.width / 2f - initialRect.x
            val localY = image.y + image.height / 2f - initialRect.y

            assertTrue(label, overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, localX, localY)))
            assertTrue(
                label,
                overlay.dispatchTouchEvent(
                    twoPointerEvent(
                        MotionEvent.ACTION_POINTER_DOWN or
                            (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                        localX - 40f, localY, localX + 40f, localY
                    )
                )
            )
            overlay.canvasRect = target
            assertTrue(label, overlay.strokeLayer.isEmpty)
            val transformsBefore = listener.transforms.size
            assertFalse(
                "$label stale two-finger MOVE must be ignored",
                overlay.dispatchTouchEvent(
                    twoPointerEvent(MotionEvent.ACTION_MOVE, localX - 80f, localY, localX + 80f, localY)
                )
            )
            assertEquals(label, transformsBefore, listener.transforms.size)

            overlay.canvasRect = initialRect
            assertFalse(
                "$label stale two-finger MOVE after restore must be ignored",
                overlay.dispatchTouchEvent(
                    twoPointerEvent(MotionEvent.ACTION_MOVE, localX - 80f, localY, localX + 80f, localY)
                )
            )
            assertEquals(label, transformsBefore, listener.transforms.size)

            assertTrue(
                "$label fresh DOWN must start a new pinch sequence",
                overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, localX, localY))
            )
            assertTrue(
                label,
                overlay.dispatchTouchEvent(
                    twoPointerEvent(
                        MotionEvent.ACTION_POINTER_DOWN or
                            (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                        localX - 40f, localY, localX + 40f, localY
                    )
                )
            )
            assertTrue(
                label,
                overlay.dispatchTouchEvent(
                    twoPointerEvent(MotionEvent.ACTION_MOVE, localX - 80f, localY, localX + 80f, localY)
                )
            )
            assertEquals(label, transformsBefore + 1, listener.transforms.size)
        }
    }

    @Test
    fun shouldFinishBodyGuideDragSealUndoAndIgnoreStaleSequence_whenCanvasRectChanges() {
        rectChanges.forEach { (label, target) ->
            val overlay = BodyGuideOverlayView(RuntimeEnvironment.getApplication()).apply {
                canvasRect = initialRect
                frameAspect = 1.5f
                waistY = 0.5f
                hipY = 0.8f
                layout(0, 0, 476, 276)
            }
            val listener = RecordingGuideListener()
            overlay.listener = listener
            val image = imageRect(initialRect)
            val localX = image.x + image.width / 2f - initialRect.x
            val waistY = image.y + 0.5f * image.height - initialRect.y

            assertTrue(label, overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, localX, waistY)))
            assertTrue(
                label,
                overlay.dispatchTouchEvent(
                    event(MotionEvent.ACTION_MOVE, localX, waistY + 0.1f * image.height)
                )
            )
            assertEquals(label, 1, listener.changeCount)
            assertEquals(label, 0.6f, listener.lastWaist, 1e-3f)
            assertEquals(label, 0, listener.finished)

            overlay.canvasRect = target
            assertEquals("$label guide drag must be sealed on rect change", 1, listener.finished)
            assertEquals(label, 0.6f, listener.lastWaist, 1e-3f)
            val changesAfterCancel = listener.changeCount
            assertFalse(
                label,
                overlay.dispatchTouchEvent(
                    event(MotionEvent.ACTION_MOVE, localX, waistY + 0.2f * image.height)
                )
            )
            assertFalse(
                label,
                overlay.dispatchTouchEvent(
                    event(MotionEvent.ACTION_UP, localX, waistY + 0.2f * image.height)
                )
            )
            assertEquals(label, changesAfterCancel, listener.changeCount)
            assertEquals(label, 1, listener.finished)
            assertEquals(label, 0.6f, listener.lastWaist, 1e-3f)

            overlay.canvasRect = initialRect
            assertFalse(
                "$label stale MOVE after restore must be ignored",
                overlay.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, localX, waistY + 0.3f * image.height))
            )
            assertFalse(
                "$label stale UP after restore must be ignored",
                overlay.dispatchTouchEvent(event(MotionEvent.ACTION_UP, localX, waistY + 0.3f * image.height))
            )
            assertEquals(label, changesAfterCancel, listener.changeCount)
            assertEquals(label, 1, listener.finished)

            val currentWaistLocal = image.y + 0.6f * image.height - initialRect.y
            assertTrue(
                "$label fresh DOWN after restore must be accepted",
                overlay.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, localX, currentWaistLocal))
            )
            assertTrue(
                label,
                overlay.dispatchTouchEvent(
                    event(MotionEvent.ACTION_MOVE, localX, currentWaistLocal + 0.1f * image.height)
                )
            )
            assertTrue(label, overlay.dispatchTouchEvent(event(MotionEvent.ACTION_UP, localX, currentWaistLocal)))
            assertEquals(label, changesAfterCancel + 1, listener.changeCount)
            assertTrue(label, listener.lastWaist > 0.6f)
            assertEquals(label, 2, listener.finished)
        }
    }

    private fun newInpaintOverlay(): InpaintBrushOverlayView =
        InpaintBrushOverlayView(RuntimeEnvironment.getApplication()).apply {
            canvasRect = initialRect
            frameAspect = 1.5f
            sourceWidth = 1000
            sourceHeight = 1000
            layout(0, 0, 476, 276)
        }

    private fun imageRect(canvasRect: CanvasRect): CanvasRect =
        CanvasLetterbox.imageRect(canvasRect, 1.5f, 1f, 0f, 0f)

    private fun event(action: Int, x: Float, y: Float): MotionEvent {
        val now = SystemClock.uptimeMillis()
        return MotionEvent.obtain(now, now, action, x, y, 0)
    }

    private fun twoPointerEvent(
        action: Int,
        firstX: Float,
        firstY: Float,
        secondX: Float,
        secondY: Float
    ): MotionEvent {
        val now = SystemClock.uptimeMillis()
        val properties = arrayOf(
            MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_FINGER
            },
            MotionEvent.PointerProperties().apply {
                id = 1
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        )
        val coordinates = arrayOf(
            MotionEvent.PointerCoords().apply {
                x = firstX
                y = firstY
                pressure = 1.0f
                size = 1.0f
            },
            MotionEvent.PointerCoords().apply {
                x = secondX
                y = secondY
                pressure = 1.0f
                size = 1.0f
            }
        )
        return MotionEvent.obtain(
            now,
            now,
            action,
            2,
            properties,
            coordinates,
            0,
            0,
            1.0f,
            1.0f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0
        )
    }

    private class RecordingCropListener : CropOverlayView.Listener {
        var lastCrop: CropRect? = null
        var cropChanges = mutableListOf<CropRect>()
        var finished = 0
        var straightenDeltas = mutableListOf<Float>()
        var straightenFinished = 0
        var perspectiveChanges = mutableListOf<FloatArray>()
        var perspectiveFinished = 0
        var compareEvents = mutableListOf<Boolean>()

        override fun onCropChanged(rect: CropRect) {
            lastCrop = rect
            cropChanges += rect
        }

        override fun onCropChangeFinished() {
            finished++
        }

        override fun onStraightenDrag(deltaDegrees: Float) {
            straightenDeltas += deltaDegrees
        }

        override fun onStraightenDragFinished() {
            straightenFinished++
        }

        override fun onPerspectiveChanged(quad: FloatArray) {
            perspectiveChanges += quad
        }

        override fun onPerspectiveChangeFinished() {
            perspectiveFinished++
        }

        override fun onCompareHold(active: Boolean) {
            compareEvents += active
        }
    }

    private class RecordingLiquifyListener : LiquifyBrushOverlayView.Listener {
        var begins = 0
        val moves = mutableListOf<Pair<Uv, Uv>>()
        val finished = mutableListOf<Boolean>()

        override fun onLiquifyStrokeBegin() {
            begins++
        }

        override fun onLiquifyStrokeMove(prevUv: Uv, nextUv: Uv) {
            moves += prevUv to nextUv
        }

        override fun onLiquifyStrokeFinished(committed: Boolean) {
            finished += committed
        }
    }

    private class RecordingInpaintListener : InpaintBrushOverlayView.Listener {
        var lastStrokes: List<InpaintStroke> = emptyList()
        val strokeEvents = mutableListOf<List<InpaintStroke>>()
        val transforms = mutableListOf<CanvasTransform>()

        override fun onInpaintStrokesChanged(strokes: List<InpaintStroke>) {
            lastStrokes = strokes
            strokeEvents += strokes
        }

        override fun onInpaintCanvasTransformChanged(transform: CanvasTransform) {
            transforms += transform
        }
    }

    private class RecordingGuideListener : BodyGuideOverlayView.Listener {
        var lastWaist = 0f
        var changeCount = 0
        var finished = 0

        override fun onGuidesChanged(waistY: Float, hipY: Float) {
            lastWaist = waistY
            changeCount++
        }

        override fun onGuidesChangeFinished() {
            finished++
        }
    }

    private companion object {
        const val COMPARE_HOLD_DELAY_MS = 420L
    }
}
