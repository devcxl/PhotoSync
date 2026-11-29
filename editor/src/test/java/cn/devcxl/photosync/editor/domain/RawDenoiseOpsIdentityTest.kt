package cn.devcxl.photosync.editor.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

import cn.devcxl.photosync.editor.vision.AiModelCatalog

/**
 * Seam under test: [RawDenoiseOps] identity semantics and the reset contract.
 *
 * The group is pure parameters, so "enabled" alone decides whether the renderer may skip it; a
 * strength of zero still counts as an edit (the switch is on), while the off state must be
 * indistinguishable from a neutral graph.
 */
class RawDenoiseOpsIdentityTest {

    @Test
    fun shouldBeIdentity_whenTheSwitchIsOff() {
        assertTrue(RawDenoiseOps().isIdentity())
        assertTrue(RawDenoiseOps(enabled = false, strength = 91, isoOverride = 800).isIdentity())
        assertTrue(EditGraph().isIdentity())
    }

    @Test
    fun shouldNotBeIdentity_whenTheSwitchIsOnEvenAtZeroStrength() {
        assertFalse(RawDenoiseOps(enabled = true, strength = 0).isIdentity())
        assertFalse(EditGraph(rawDenoise = RawDenoiseOps(enabled = true)).isIdentity())
    }

    @Test
    fun shouldResetTheDenoiseGroup_whenReturningToTheOriginal() {
        val edited = EditGraph(
            tone = ToneOps(exposure = 0.7f),
            rawDenoise = RawDenoiseOps(
                enabled = true,
                strength = 90,
                isoOverride = 12_800,
                modelId = "treenet-denoise-light"
            )
        )

        val reset = PresetGraphMerger.resetToOriginal(edited)

        assertEquals(RawDenoiseOps(), reset.rawDenoise)
        assertTrue(reset.isIdentity())
    }

    @Test
    fun shouldKeepAValidatedGraphEnabled_whenTheIdIsThePinnedCatalogEntry() {
        val graph = EditGraph(
            rawDenoise = RawDenoiseOps(
                enabled = true,
                strength = 70,
                modelId = AiModelCatalog.RAW_DENOISE_TREENET_LIGHT.id
            )
        )

        val clean = EditValidator.sanitize(graph)

        assertTrue(clean.rawDenoise.enabled)
        assertEquals(AiModelCatalog.RAW_DENOISE_TREENET_LIGHT.id, clean.rawDenoise.modelId)
    }

    @Test
    fun shouldKeepTheDenoiseGroupOutOfPresetMatching_whenItIsTheOnlyEdit() {
        val denoiseOnly = EditGraph(rawDenoise = RawDenoiseOps(enabled = true, strength = 80))

        assertTrue("denoise is not a preset axis", PresetGraphMerger.hasNeutralPresetAxes(denoiseOnly))
    }
}
