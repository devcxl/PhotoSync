package cn.devcxl.photosync.editor.cloud

import android.graphics.Bitmap
import android.graphics.Color

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Seam under test: [ArkSplitRoleMapper] and [ArkSplitComposer] — native layers become exactly two
 * roles, placed by their bounds, with every layer's fate enumerable.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArkSplitRoleMapperTest {

    @Test
    fun shouldMapALayerOverTheSubjectToTheSubjectRole() {
        val plan = planOf(
            subjectAt = { u, _ -> if (u < 0.5f) 1.0f else 0.0f },
            layer("person", 0, 0, 10, 10, Color.RED, opaque = true)
        )

        assertNotNull(plan)
        assertEquals(1, plan!!.subjectLayers.size)
        assertEquals(ArkSplitUse.SUBJECT, plan.decisions.single().use)
        recycle(plan)
    }

    @Test
    fun shouldMergeALayerThatMissesTheSubjectIntoTheBackground() {
        val plan = planOf(
            subjectAt = { u, _ -> if (u < 0.5f) 1.0f else 0.0f },
            layer("floor", 10, 0, 20, 10, Color.BLUE, opaque = true),
            layer("person", 0, 0, 10, 10, Color.RED, opaque = true)
        )

        assertEquals(
            listOf("person", "floor"),
            plan!!.decisions.map { it.name }
        )
        assertEquals(
            listOf(ArkSplitUse.SUBJECT, ArkSplitUse.BACKGROUND_MERGE),
            plan.decisions.map { it.use }
        )
        assertEquals(1, plan.backgroundLayers.size)
        recycle(plan)
    }

    @Test
    fun shouldDropATransparentLayer_andKeepItEnumerable() {
        val plan = planOf(
            subjectAt = { u, _ -> if (u < 0.5f) 1.0f else 0.0f },
            layer("ghost", 10, 0, 20, 10, Color.TRANSPARENT, opaque = false),
            layer("person", 0, 0, 10, 10, Color.RED, opaque = true)
        )

        assertEquals(
            listOf("person", "ghost"),
            plan!!.decisions.map { it.name }
        )
        assertEquals(ArkSplitUse.DROPPED, plan.decisions.last().use)
        assertTrue(plan.backgroundLayers.isEmpty())
        recycle(plan)
    }

    @Test
    fun shouldReturnNoPlan_whenNoLayerOverlapsTheSubject() {
        val plan = planOf(
            subjectAt = { _, _ -> 0.0f },
            layer("floor", 0, 0, 10, 10, Color.BLUE, opaque = true)
        )

        assertNull("A split without a subject layer is unusable", plan)
    }

    @Test
    fun shouldOrderDecisionsByZIndex_whenTheArrayIsShuffled() {
        val plan = planOf(
            subjectAt = { u, _ -> if (u < 0.5f) 1.0f else 0.0f },
            layer("top", 0, 0, 10, 10, Color.RED, opaque = true, z = 3),
            layer("bottom", 0, 0, 10, 10, Color.RED, opaque = true, z = 1),
            layer("middle", 0, 0, 10, 10, Color.RED, opaque = true, z = 2)
        )

        assertEquals(
            listOf("bottom", "middle", "top"),
            plan!!.decisions.map { it.name }
        )
        recycle(plan)
    }

    private fun planOf(
        subjectAt: (Float, Float) -> Float,
        vararg layers: ArkSplitDecodedLayer
    ): ArkSplitPlan? = ArkSplitRoleMapper.plan(ArkSplitDecode.Ok(base(), layers.toList()), subjectAt)

    private fun base(): ArkSplitDecodedLayer =
        ArkSplitDecodedLayer(
            descriptor = ArkSplitLayerDescriptor(
                name = "base",
                zIndex = 0,
                bounds = null,
                payload = ArkSplitPayload.Inline(ByteArray(0))
            ),
            bitmap = bitmap(20, 10, Color.GREEN, opaque = true),
            sourceWidth = 20,
            sourceHeight = 10
        )

    private fun layer(
        name: String,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        color: Int,
        opaque: Boolean,
        z: Int = 1
    ): ArkSplitDecodedLayer = ArkSplitDecodedLayer(
        descriptor = ArkSplitLayerDescriptor(
            name = name,
            zIndex = z,
            bounds = ArkSplitBounds(left, top, right, bottom),
            payload = ArkSplitPayload.Inline(ByteArray(0))
        ),
        bitmap = bitmap(right - left, bottom - top, color, opaque),
        sourceWidth = right - left,
        sourceHeight = bottom - top
    )

    private fun bitmap(width: Int, height: Int, color: Int, opaque: Boolean): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    private fun recycle(plan: ArkSplitPlan) {
        plan.base.bitmap.recycle()
        plan.subjectLayers.forEach { it.bitmap.recycle() }
        plan.backgroundLayers.forEach { it.bitmap.recycle() }
    }
}
