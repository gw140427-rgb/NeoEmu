package app.aemu.importer

import app.aemu.core.AndroidRelease
import app.aemu.core.CameraSupport
import app.aemu.core.Engine
import app.aemu.core.GpsEmu
import app.aemu.core.Kernel64
import app.aemu.core.WifiEmu
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * NeoEmu, 2026-12-11: Android 18 (API 38, "Daifuku", Beta 1 of 2026-12-03) - a firmware of it is read as 38, runs on
 * the newest kernel there is (A17, API 37) and keeps the emulated hardware of 17 (see AndroidRelease).
 */
class Android18CompatTest {
    @Test fun android18RunsOnTheNewestKernelThereIs() {
        assertEquals(Kernel64.A17, Kernel64.forApi(38))
        assertEquals(Kernel64.A17, Kernel64.newest)
        // a release beyond 18 as well: it never runs on no engine
        assertEquals(Kernel64.A17, Kernel64.forApi(40))
        // and the kernels of the releases before are untouched
        assertEquals(Kernel64.A16, Kernel64.forApi(36))
        assertEquals(Kernel64.A15, Kernel64.forApi(35))
        assertEquals(Kernel64.A17, Kernel64.forApi(37))
        // the newest kernel has no files of its own for 18: the runner of 37 is the one that runs
        assertEquals("37", Kernel64.forApi(38).tag)
        assertEquals("libaemu64_37.so", Kernel64.forApi(38).runner)
        assertEquals("libbinderd64_37.so", Kernel64.forApi(38).binderd)
    }

    @Test fun emulatedHardwareOf17KeepsWorkingOnAndroid18() {
        assertTrue(WifiEmu.supported(Engine.N64, 38, recovery = false, nativeUi = false))
        assertTrue(CameraSupport.supported(Engine.N64, 38))
        assertTrue(CameraSupport.aidlProviderApplies(Engine.N64, 38))
        assertTrue(CameraSupport.stack34Applies(Engine.N64, 38))
        assertTrue(GpsEmu.supported(Engine.N64, 38, recovery = false, nativeUi = false))
        assertEquals(GpsEmu.Path.AIDL, GpsEmu.path(38, serviceable = true))
        // the camera device of 18 is the 3.4 one, without the vendor tag table (as on 17)
        assertEquals(0x304, CameraSupport.nativeDeviceVersion(38, has34Impl = true))
    }

    @Test fun android18IsReadAsApi38() {
        assertEquals(38, AndroidRelease.NEWEST_API)
        assertEquals(38, Analyzer.guessApi("18"))
        assertEquals(38, Analyzer.guessApi("18.0"))
        assertEquals(37, Analyzer.guessApi("17"))
        assertEquals(38, Analyzer.effectiveApi(38, "REL", "18"))
        // the beta says sdk 37 with the codename of 18, and release "18"
        assertEquals(38, Analyzer.effectiveApi(37, "Daifuku", "18"))
        assertEquals(38, Analyzer.effectiveApi(null, "Daifuku", null))
        // 17 and 16 previews read as their release too, the releases before are unchanged
        assertEquals(37, Analyzer.effectiveApi(36, "Cinnamon Bun", "17"))
        assertEquals(36, Analyzer.effectiveApi(35, "Baklava", "16"))
        assertEquals(37, Analyzer.effectiveApi(37, "REL", "17"))
        assertEquals(36, Analyzer.effectiveApi(36, "REL", "16"))
        assertEquals(19, Analyzer.effectiveApi(19, "REL", "4.4.2"))
    }
}
