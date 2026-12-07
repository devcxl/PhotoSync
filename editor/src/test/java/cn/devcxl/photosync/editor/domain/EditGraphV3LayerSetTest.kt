package cn.devcxl.photosync.editor.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Seam under test: the schema v3 layer set of [EditGraph] and its JSON codec.
 *
 * The split must store an explicit role for every new layer, keep a legacy single layer readable
 * with [LayerRole.UNSPECIFIED], and never let "a layer exists" be read as "it is the foreground".
 */
class EditGraphV3LayerSetTest {

    private val digest = "e".repeat(64)

    private fun layer(role: LayerRole, name: String = "layer") = CloudEditLayerRef(
        imageRelPath = "edits/9/cloud_layer_${name}_$digest.png",
        sha256 = digest,
        opacity = 90,
        geometryDigest = "geo_v3",
        providerTag = "openai",
        role = role
    )

    @Test
    fun shouldRoundTripBothExplicitRoles_whenEncodingAndDecoding() {
        val original = EditGraph(
            cloudLayers = listOf(layer(LayerRole.BACKGROUND, "bg"), layer(LayerRole.SUBJECT, "fg"))
        )

        val decoded = checkNotNull(EditGraphJsonCodec.decode(EditGraphJsonCodec.encode(original)))

        assertEquals(original.cloudLayers.toSet(), decoded.cloudLayers.toSet())
        assertEquals(LayerRole.BACKGROUND, decoded.layerForRole(LayerRole.BACKGROUND)?.role)
        assertEquals(LayerRole.SUBJECT, decoded.layerForRole(LayerRole.SUBJECT)?.role)
        assertTrue(decoded.hasRoleLayers())
    }

    @Test
    fun shouldDecodeALegacySingleLayerAsUnspecified_whenTheNewSetIsAbsent() {
        val json = """
            {
              "schema": 2,
              "cloudLayer": {
                "imageRelPath": "edits/9/cloud_layer_legacy_$digest.png",
                "sha256": "$digest",
                "opacity": 75,
                "geometryDigest": "geo_v2",
                "providerTag": "openai"
              }
            }
        """.trimIndent()

        val decoded = checkNotNull(EditGraphJsonCodec.decode(json))
        val only = decoded.cloudLayers.single()

        assertEquals(LayerRole.UNSPECIFIED, only.role)
        assertEquals(75, only.opacity)
        assertFalse(decoded.hasRoleLayers())
        assertNull("presence of a layer never implies the subject role", decoded.layerForRole(LayerRole.SUBJECT))
    }

    @Test
    fun shouldDecodeAMissingRoleAsUnspecified_whenAReaderWritesTheSetWithoutRole() {
        val json = """
            {
              "schema": 3,
              "cloudLayers": [
                {"imageRelPath": "edits/9/cloud_layer_a_$digest.png", "sha256": "$digest", "opacity": 100}
              ]
            }
        """.trimIndent()

        val decoded = checkNotNull(EditGraphJsonCodec.decode(json))

        assertEquals(LayerRole.UNSPECIFIED, decoded.cloudLayers.single().role)
        assertFalse(decoded.hasRoleLayers())
    }

    @Test
    fun shouldKeepAtMostOneLayerPerRole_whenSanitizingADuplicatedSet() {
        val duplicated = EditGraph(
            cloudLayers = listOf(
                layer(LayerRole.BACKGROUND, "bg1"),
                layer(LayerRole.BACKGROUND, "bg2"),
                layer(LayerRole.SUBJECT, "fg"),
                layer(LayerRole.UNSPECIFIED, "legacy")
            )
        )

        val clean = EditValidator.sanitize(duplicated)

        assertEquals(3, clean.cloudLayers.size)
        assertEquals(LayerRole.SUBJECT, clean.cloudLayers[0].role)
        assertEquals(LayerRole.BACKGROUND, clean.cloudLayers[1].role)
        assertEquals(LayerRole.UNSPECIFIED, clean.cloudLayers[2].role)
        assertEquals("bg1", clean.cloudLayers[1].imageRelPath.substringAfter("cloud_layer_").substringBefore('_'))
    }

    @Test
    fun shouldKeepTheLegacyBaseAlongsideBothRoles_whenSanitizingThreeLayers() {
        val graph = EditGraph(
            cloudLayers = listOf(
                layer(LayerRole.UNSPECIFIED, "legacy"),
                layer(LayerRole.SUBJECT, "fg"),
                layer(LayerRole.BACKGROUND, "bg")
            )
        )

        val clean = EditValidator.sanitize(graph)

        assertEquals(
            "the pre-split base is kept so an untouched region can stay on pre-edit pixels",
            setOf(LayerRole.SUBJECT, LayerRole.BACKGROUND, LayerRole.UNSPECIFIED),
            clean.cloudLayers.map { it.role }.toSet()
        )
        assertTrue(clean.hasRoleLayers())
    }

    @Test
    fun shouldRoundTripTheLegacyBaseAlongsideBothRoles_whenEncodingAndDecoding() {
        val original = EditGraph(
            cloudLayers = listOf(
                layer(LayerRole.SUBJECT, "fg"),
                layer(LayerRole.BACKGROUND, "bg"),
                layer(LayerRole.UNSPECIFIED, "legacy")
            )
        )

        val decoded = checkNotNull(EditGraphJsonCodec.decode(EditGraphJsonCodec.encode(original)))

        assertEquals(3, decoded.cloudLayers.size)
        assertEquals(LayerRole.UNSPECIFIED, decoded.layerForRole(LayerRole.UNSPECIFIED)?.role)
        assertEquals(LayerRole.SUBJECT, decoded.layerForRole(LayerRole.SUBJECT)?.role)
        assertEquals(LayerRole.BACKGROUND, decoded.layerForRole(LayerRole.BACKGROUND)?.role)
    }

    @Test
    fun shouldRoundTripTheFixedMaskBinding_whenTheLayerSetIsEncoded() {
        val fixedMask = "edits/9/subject_mask_${digest}.png"
        val original = EditGraph(
            cloudLayers = listOf(layer(LayerRole.SUBJECT).copy(fixedMaskRef = fixedMask))
        )

        val decoded = checkNotNull(EditGraphJsonCodec.decode(EditGraphJsonCodec.encode(original)))

        assertEquals(fixedMask, decoded.cloudLayers.single().fixedMaskRef)
    }

    @Test
    fun shouldDropABlendMaskFromTheFixedMaskField_whenSanitizing() {
        val dirty = EditGraph(
            cloudLayers = listOf(
                layer(LayerRole.SUBJECT).copy(fixedMaskRef = "edits/9/cloud_mask_${digest}.png")
            )
        )

        val clean = EditValidator.sanitize(dirty)

        assertNull("a provider blend mask is not a SubjectMask reference", clean.cloudLayers.single().fixedMaskRef)
    }

    @Test
    fun shouldReplaceOnlyTheMatchingRole_whenApplyingANewLayer() {
        val graph = EditGraph(
            cloudLayers = listOf(layer(LayerRole.SUBJECT, "fg"), layer(LayerRole.BACKGROUND, "bg"))
        )

        val updated = graph.withLayerReplacing(layer(LayerRole.BACKGROUND, "bg2"))

        assertEquals(LayerRole.SUBJECT, updated.cloudLayers[0].role)
        assertTrue(updated.cloudLayers[0].imageRelPath.contains("fg"))
        assertTrue(updated.cloudLayers[1].imageRelPath.contains("bg2"))
    }

    @Test
    fun shouldRemoveOnlyTheSelectedRole_whenClearingOneLayer() {
        val graph = EditGraph(
            cloudLayers = listOf(layer(LayerRole.SUBJECT, "fg"), layer(LayerRole.BACKGROUND, "bg"))
        )

        val cleared = graph.withoutRole(LayerRole.BACKGROUND)

        assertEquals(listOf(LayerRole.SUBJECT), cleared.cloudLayers.map { it.role })
    }
}
