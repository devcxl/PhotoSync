package cn.devcxl.photosync.editor.vision

import org.junit.Assert.assertEquals
import org.junit.Test

import cn.devcxl.photosync.editor.settings.RawDenoiseExportMode
import cn.devcxl.photosync.editor.settings.RawDenoiseIsoThreshold

/**
 * Seam under test: [AutoHighIsoGate] — the six RAW export rules of spec §7.2.
 *
 * The gate decides whether a full-resolution linear decode and a denoise run happen at all, so
 * every row of the table is locked here, including the three short circuits that answer without
 * ever reading the ISO.
 */
class AutoHighIsoGateTest {

    @Test
    fun shouldStaySilentOnTheLegacyPath_whenTheModeIsOff() {
        for (installed in listOf(true, false)) {
            assertEquals(
                RawExportDenoiseDecision.LEGACY_SILENT,
                decide(RawDenoiseExportMode.OFF, 70, 25_600f, installed)
            )
        }
    }

    @Test
    fun shouldStaySilent_whenTheStrengthIsZero() {
        for (mode in RawDenoiseExportMode.entries) {
            assertEquals(
                RawExportDenoiseDecision.LEGACY_SILENT,
                decide(mode, 0, 25_600f, modelInstalled = true)
            )
        }
        assertEquals(
            "a negative strength must behave like zero",
            RawExportDenoiseDecision.LEGACY_SILENT,
            decide(RawDenoiseExportMode.ALWAYS, -10, 25_600f, modelInstalled = true)
        )
    }

    @Test
    fun shouldHintOnce_whenTheModelIsMissingAndTheModeAsksForIt() {
        assertEquals(
            RawExportDenoiseDecision.LEGACY_INSTALL_HINT,
            decide(RawDenoiseExportMode.AUTO_HIGH_ISO, 70, 6400f, modelInstalled = false)
        )
        assertEquals(
            RawExportDenoiseDecision.LEGACY_INSTALL_HINT,
            decide(RawDenoiseExportMode.ALWAYS, 70, 100f, modelInstalled = false)
        )
    }

    @Test
    fun shouldPreferTheOffShortCircuit_whenTheModeIsOffAndTheModelIsMissing() {
        assertEquals(
            RawExportDenoiseDecision.LEGACY_SILENT,
            decide(RawDenoiseExportMode.OFF, 70, 6400f, modelInstalled = false)
        )
    }

    @Test
    fun shouldSkipInference_whenTheAutoModeIsBelowTheThreshold() {
        assertEquals(
            RawExportDenoiseDecision.LEGACY_SILENT,
            decide(RawDenoiseExportMode.AUTO_HIGH_ISO, 70, 800f, modelInstalled = true)
        )
        assertEquals(
            RawExportDenoiseDecision.LEGACY_SILENT,
            decide(RawDenoiseExportMode.AUTO_HIGH_ISO, 70, Float.NaN, modelInstalled = true)
        )
    }

    @Test
    fun shouldDenoise_whenTheAutoModeReachesTheThreshold() {
        for (threshold in RawDenoiseIsoThreshold.entries) {
            assertEquals(
                RawExportDenoiseDecision.DENOISE,
                AutoHighIsoGate.decide(
                    RawDenoiseExportMode.AUTO_HIGH_ISO,
                    strength = 70,
                    effectiveIso = threshold.iso.toFloat(),
                    threshold = threshold,
                    modelInstalled = true
                )
            )
        }
        assertEquals(
            RawExportDenoiseDecision.DENOISE,
            AutoHighIsoGate.decide(
                RawDenoiseExportMode.AUTO_HIGH_ISO,
                70,
                3200f,
                RawDenoiseIsoThreshold.ISO_3200,
                true
            )
        )
    }

    @Test
    fun shouldIgnoreTheThreshold_whenTheModeIsAlways() {
        for (iso in listOf(1.0f, 50f, 800f, 25_600f)) {
            assertEquals(
                RawExportDenoiseDecision.DENOISE,
                decide(RawDenoiseExportMode.ALWAYS, 70, iso, modelInstalled = true)
            )
        }
    }

    @Test
    fun shouldAgreeWithTheObject_whenTheTopLevelFunctionIsCalled() {
        for (mode in RawDenoiseExportMode.entries) {
            for (installed in listOf(true, false)) {
                for (strength in listOf(0, 70)) {
                    for (iso in listOf(800f, 6400f)) {
                        assertEquals(
                            AutoHighIsoGate.decide(
                                mode,
                                strength,
                                iso,
                                RawDenoiseIsoThreshold.ISO_1600,
                                installed
                            ),
                            decideRawExportDenoise(
                                mode,
                                strength,
                                iso,
                                RawDenoiseIsoThreshold.ISO_1600,
                                installed
                            )
                        )
                    }
                }
            }
        }
    }

    private fun decide(
        mode: RawDenoiseExportMode,
        strength: Int,
        effectiveIso: Float,
        modelInstalled: Boolean
    ): RawExportDenoiseDecision = AutoHighIsoGate.decide(
        mode = mode,
        strength = strength,
        effectiveIso = effectiveIso,
        threshold = RawDenoiseIsoThreshold.ISO_1600,
        modelInstalled = modelInstalled
    )
}
