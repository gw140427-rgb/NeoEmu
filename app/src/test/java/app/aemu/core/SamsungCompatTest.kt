/* NeoEmu, 2026-12-15: S10-S22 / Note20 family recognition and TEE security service spellings. GPL-3.0. */
package app.aemu.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SamsungCompatTest {

    @Test fun wholeS10ToS22AndNote20FamiliesAreRecognised() {
        // Korean models of every variant, plus Snapdragon-region spellings
        for ((model, series) in listOf(
            "SM-G970N" to SamsungCompat.Series.S10, "SM-G973N" to SamsungCompat.Series.S10,
            "SM-G975N" to SamsungCompat.Series.S10, "SM-G977N" to SamsungCompat.Series.S10,
            "SM-G981N" to SamsungCompat.Series.S20, "SM-G986N" to SamsungCompat.Series.S20,
            "SM-G988N" to SamsungCompat.Series.S20, "SM-G781N" to SamsungCompat.Series.S20,
            "SM-G770N" to SamsungCompat.Series.S10, "SM-G990N" to SamsungCompat.Series.S21,
            "SM-G991N" to SamsungCompat.Series.S21, "SM-G996N" to SamsungCompat.Series.S21,
            "SM-G998N" to SamsungCompat.Series.S21,
            "SM-S901N" to SamsungCompat.Series.S22, "SM-S906N" to SamsungCompat.Series.S22,
            "SM-S908N" to SamsungCompat.Series.S22, "SM-S908U1" to SamsungCompat.Series.S22,
            // Note20 / Note20 Ultra: Korean 5G, Exynos LTE, Snapdragon-region spellings
            "SM-N981N" to SamsungCompat.Series.NOTE20, "SM-N986N" to SamsungCompat.Series.NOTE20,
            "SM-N980F" to SamsungCompat.Series.NOTE20, "SM-N985F" to SamsungCompat.Series.NOTE20,
            "SM-N981U1" to SamsungCompat.Series.NOTE20, "SM-N986U1" to SamsungCompat.Series.NOTE20,
            "SM-N9860" to SamsungCompat.Series.NOTE20,
        )) assertEquals(series, SamsungCompat.seriesOf(model), model)
        // codenames, both chip vendors
        assertEquals(SamsungCompat.Series.S10, SamsungCompat.seriesOf(null, "beyond2lte"))
        assertEquals(SamsungCompat.Series.S20, SamsungCompat.seriesOf(null, "z3q"))
        assertEquals(SamsungCompat.Series.S21, SamsungCompat.seriesOf(null, "p3s"))
        assertEquals(SamsungCompat.Series.S22, SamsungCompat.seriesOf(null, "b0q"))
        assertEquals(SamsungCompat.Series.NOTE20, SamsungCompat.seriesOf(null, "c1s"))
        assertEquals(SamsungCompat.Series.NOTE20, SamsungCompat.seriesOf(null, "c2s"))
        assertEquals(SamsungCompat.Series.NOTE20, SamsungCompat.seriesOf(null, "c1q"))
        assertEquals(SamsungCompat.Series.NOTE20, SamsungCompat.seriesOf(null, "c2q"))
        assertNull(SamsungCompat.seriesOf("SM-G960N", "starlteks"))
        // Note10 (N97x) is not the Note20 generation
        assertNull(SamsungCompat.seriesOf("SM-N976N", "d2xks"))
        assertNull(SamsungCompat.seriesOf("SM-A165N", "a16"))
    }

    @Test fun teeSecurityServiceSpellings() {
        for (name in listOf(
            "android.hardware.keymaster@3.0-service.samsung",
            "android.hardware.keymaster@4.0-service.samsung",
            "android.hardware.keymaster@4.0-service.qti",
            "android.hardware.keymaster@4.0-service-qti",
            "android.hardware.keymaster@4.1-service-qti",
            "android.hardware.gatekeeper@1.0-service.qti",
            "android.hardware.gatekeeper@1.0-service-qti",
            "android.hardware.gatekeeper-service.samsung",
            "android.hardware.gatekeeper-service-qti",
            "android.hardware.security.keymint-service.samsung",
            "android.hardware.security.keymint-service.qti",
            "android.hardware.security.keymint@3.0-service.tee",
        )) assertTrue(SamsungCompat.isTeeSecurityService(name), name)
        // the plain passthrough hosts make the software implementation themselves: they stay
        for (name in listOf(
            "android.hardware.keymaster@3.0-service",
            "android.hardware.gatekeeper@1.0-service",
            "android.hardware.health@2.0-service.samsung",
            "vendor.samsung.hardware.light-service",
        )) assertFalse(SamsungCompat.isTeeSecurityService(name), name)
        assertEquals("android.hardware.gatekeeper",
            SamsungCompat.teeSecurityPackage("android.hardware.gatekeeper-service.qti"))
        assertEquals("android.hardware.security.keymint",
            SamsungCompat.teeSecurityPackage("android.hardware.security.keymint-service.samsung"))
    }

    @Test fun cscDirsFollowThePartitionsPresent() {
        assertTrue(SamsungCompat.cscDirWanted("system/csc") { false })
        assertTrue(SamsungCompat.cscDirWanted("prism/omc/KOO") { it == "prism" })
        assertFalse(SamsungCompat.cscDirWanted("prism/omc/KOO") { it == "product" })
        assertTrue(SamsungCompat.cscDirWanted("system/product/omc/KOO") { it == "system" })
    }

    @Test fun bootDefaultsCoverCscAndOmcNames() {
        val d = SamsungCompat.bootDefaults(mapOf("ro.product.device" to "b0s"))
        for (k in listOf("ro.csc.sales_code", "ro.omc.sales_code", "persist.sys.omc.sales_code",
            "ro.boot.csc.sales_code", "ro.boot.sales_code")) assertEquals("KOO", d[k], k)
        assertEquals("b0s", d["ro.boot.product.hardware.sku"])
        assertEquals("1", d["ro.boot.hwversion"])
    }
}
