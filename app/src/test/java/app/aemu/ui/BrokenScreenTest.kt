package app.aemu.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class BrokenScreenTest {
    @Test fun presetsResolveByIdWithNote20Fallback() {
        assertEquals(BrokenScreenPreset.NOTE20_ULTRA, BrokenScreenPreset.of("note20_ultra"))
        assertEquals(BrokenScreenPreset.S20, BrokenScreenPreset.of("s20"))
        assertEquals(BrokenScreenPreset.S21, BrokenScreenPreset.of("s21"))
        assertEquals(BrokenScreenPreset.WRECKED, BrokenScreenPreset.of("wrecked"))
        assertEquals(BrokenScreenPreset.NOTE20_ULTRA, BrokenScreenPreset.of(null))
        assertEquals(BrokenScreenPreset.NOTE20_ULTRA, BrokenScreenPreset.of("no-such-phone"))
    }

    @Test fun oldPhonePresetsHaveLinesCracksAndInk() {
        for (preset in BrokenScreenPreset.entries) {
            assertTrue(preset.spec.lines.isNotEmpty())
            assertTrue(preset.spec.lines.any { !it.pink })
            assertTrue(preset.spec.impacts.isNotEmpty())
            assertTrue(preset.spec.inks.isNotEmpty())
            assertTrue(preset.spec.flicker > 0f)
            for (line in preset.spec.lines) assertTrue(line.x in 0f..1f && line.width > 0f)
        }
        // Note20 Ultra is the green-line one: more lines than the S20.
        assertTrue(BrokenScreenPreset.NOTE20_ULTRA.spec.lines.size > BrokenScreenPreset.S20.spec.lines.size)
    }

    @Test fun levelScalesSeverity() {
        assertEquals(80, BrokenScreen.effectiveSeverity(BrokenScreenPreset.NOTE20_ULTRA, 60))
        assertEquals(0, BrokenScreen.effectiveSeverity(BrokenScreenPreset.NOTE20_ULTRA, 0))
        assertEquals(100, BrokenScreen.effectiveSeverity(BrokenScreenPreset.NOTE20_ULTRA, 100))
        assertTrue(
            BrokenScreen.effectiveSeverity(BrokenScreenPreset.S21, 100) >
                BrokenScreen.effectiveSeverity(BrokenScreenPreset.S21, 30)
        )
    }

    @Test fun moreBrokenMeansErrorsMoreOften() {
        var lastPopup = Long.MAX_VALUE
        var lastGhost = Long.MAX_VALUE
        var lastGlitch = Long.MAX_VALUE
        for (severity in 0..100 step 10) {
            val popup = BrokenScreen.popupIntervalMs(severity)
            val ghost = BrokenScreen.ghostIntervalMs(severity)
            val glitch = BrokenScreen.glitchIntervalMs(severity)
            assertTrue(popup < lastPopup)
            assertTrue(ghost < lastGhost)
            assertTrue(glitch < lastGlitch)
            lastPopup = popup; lastGhost = ghost; lastGlitch = glitch
        }
        // Wrecked pops an error every few seconds; barely broken, well under a minute apart at most.
        assertTrue(BrokenScreen.popupIntervalMs(100) <= 5_000L)
        assertTrue(BrokenScreen.popupIntervalMs(0) >= 40_000L)
        assertEquals(1, BrokenScreen.maxPopups(10))
        assertEquals(2, BrokenScreen.maxPopups(60))
        assertEquals(3, BrokenScreen.maxPopups(95))
    }

    @Test fun brickPresetResolvesAndIsTheOnlyBrick() {
        assertEquals(BrokenScreenPreset.BRICK, BrokenScreenPreset.of("brick"))
        assertTrue(BrokenScreenPreset.BRICK.spec.brick)
        for (preset in BrokenScreenPreset.entries) {
            if (preset != BrokenScreenPreset.BRICK) assertTrue(!preset.spec.brick)
        }
    }

    @Test fun effectsParseEncodeRoundTrip() {
        assertEquals(BrokenEffect.entries.toSet(), BrokenEffect.parse(null))
        assertEquals(BrokenEffect.entries.toSet(), BrokenEffect.parse(BrokenEffect.DEFAULT_CSV))
        assertEquals(emptySet<BrokenEffect>(), BrokenEffect.parse(""))
        assertEquals(setOf(BrokenEffect.THERMAL, BrokenEffect.BURN_IN),
            BrokenEffect.parse("thermal,burn_in,no-such-effect"))
        val some = setOf(BrokenEffect.BOOT_LOOP, BrokenEffect.NO_CHARGE)
        assertEquals(some, BrokenEffect.parse(BrokenEffect.encode(some)))
    }

    @Test fun batteryDrainsAndChargingStillLoses() {
        assertEquals(87, BrokenScreen.batteryPercentAt(0L, 80, charging = false))
        assertTrue(BrokenScreen.batteryPercentAt(60_000L, 80, charging = false) < 40)
        // Plugged in (no-charge effect): falls slower, but still falls.
        val plugged = BrokenScreen.batteryPercentAt(60_000L, 80, charging = true)
        assertTrue(plugged in 41..86)
        assertEquals(1, BrokenScreen.batteryPercentAt(86_400_000L, 100, charging = false))
        // Worse preset, faster drain; hotter panel, darker screen.
        assertTrue(BrokenScreen.batteryPercentAt(30_000L, 100, false) < BrokenScreen.batteryPercentAt(30_000L, 10, false))
        assertTrue(BrokenScreen.fakeTemperatureC(100) > BrokenScreen.fakeTemperatureC(0))
        assertTrue(BrokenScreen.thermalDimAlpha(100) > BrokenScreen.thermalDimAlpha(0))
        assertTrue(BrokenScreen.effectIntervalMs(100) < BrokenScreen.effectIntervalMs(0))
    }

    @Test fun jitteredDelayStaysAroundTheMean() {
        val rnd = Random(42)
        repeat(200) {
            val d = BrokenScreen.jitteredDelay(10_000L, rnd)
            assertTrue(d in 400L..16_000L)
        }
    }
}
