package cn.devcxl.photosync.editor.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

import cn.devcxl.photosync.editor.domain.LayerRole
import cn.devcxl.photosync.editor.render.CloudLayerSetInspection
import cn.devcxl.photosync.editor.render.CloudLayerSetStatus
import cn.devcxl.photosync.editor.ui.widgets.CloudLayerProblem

/**
 * Seam under test: [cloudLayerProblem] — the panel mapping must name a single damaged layer while a
 * healthy sibling keeps rendering, instead of collapsing the set into "something is wrong".
 */
class CloudLayerProblemMappingTest {

    @Test
    fun shouldNameTheDamagedRole_whenOnlyTheBackgroundRoleIsDamaged() {
        val inspection = CloudLayerSetInspection(
            status = CloudLayerSetStatus.ASSET_INVALID,
            problems = mapOf(LayerRole.BACKGROUND to CloudLayerSetStatus.ASSET_INVALID)
        )

        assertEquals(CloudLayerProblem.BACKGROUND_DEGRADED, cloudLayerProblem(inspection))
    }

    @Test
    fun shouldNameTheDamagedRole_whenOnlyTheSubjectRoleIsDamaged() {
        val inspection = CloudLayerSetInspection(
            status = CloudLayerSetStatus.ASSET_INVALID,
            problems = mapOf(LayerRole.SUBJECT to CloudLayerSetStatus.ASSET_INVALID)
        )

        assertEquals(CloudLayerProblem.SUBJECT_DEGRADED, cloudLayerProblem(inspection))
    }

    @Test
    fun shouldNameTheBase_whenOnlyTheLegacyBaseIsDamaged() {
        val inspection = CloudLayerSetInspection(
            status = CloudLayerSetStatus.ASSET_INVALID,
            problems = mapOf(LayerRole.UNSPECIFIED to CloudLayerSetStatus.ASSET_INVALID)
        )

        assertEquals(CloudLayerProblem.BASE_DEGRADED, cloudLayerProblem(inspection))
    }

    @Test
    fun shouldPreferTheSharedMaskProblem_whenTheFixedMaskChanged() {
        val inspection = CloudLayerSetInspection(
            status = CloudLayerSetStatus.MASK_CHANGED,
            problems = mapOf(LayerRole.SUBJECT to CloudLayerSetStatus.ASSET_INVALID)
        )

        assertEquals(CloudLayerProblem.MASK_CHANGED, cloudLayerProblem(inspection))
    }

    @Test
    fun shouldNameTheMissingSourceAspect_whenNoBaseSurvives() {
        val inspection = CloudLayerSetInspection(
            status = CloudLayerSetStatus.SOURCE_ASPECT_MISSING,
            problems = mapOf(LayerRole.SUBJECT to CloudLayerSetStatus.SOURCE_ASPECT_MISSING)
        )

        assertEquals(CloudLayerProblem.SOURCE_ASPECT_MISSING, cloudLayerProblem(inspection))
    }

    @Test
    fun shouldNameTheKeptBase_whenTheSourceAspectIsMissingButTheBaseSurvives() {
        val inspection = CloudLayerSetInspection(
            status = CloudLayerSetStatus.SOURCE_ASPECT_MISSING,
            problems = mapOf(LayerRole.SUBJECT to CloudLayerSetStatus.SOURCE_ASPECT_MISSING),
            baseRetained = true
        )

        assertEquals(
            CloudLayerProblem.BASE_KEPT_SOURCE_ASPECT_MISSING,
            cloudLayerProblem(inspection)
        )
    }

    @Test
    fun shouldNameTheZeroOpacity_whenEveryRoleIsFullyTransparent() {
        val inspection = CloudLayerSetInspection(CloudLayerSetStatus.OPACITY_ZERO)

        assertEquals(CloudLayerProblem.OPACITY_ZERO, cloudLayerProblem(inspection))
    }

    @Test
    fun shouldReturnNull_whenEveryLayerIsHealthy() {
        assertNull(cloudLayerProblem(CloudLayerSetInspection(CloudLayerSetStatus.COMPOSED)))
    }
}
