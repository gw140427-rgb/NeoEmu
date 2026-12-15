package app.aemu.core

import org.junit.Assert.*
import org.junit.Test

/**
 * Added for NeoEmu (2026-12-15): the CPU / GPU side of a chip the VM reports, checked as one piece, because that is how a guest
 * sees it - the cpuinfo (core count, core ids, ABI), the GL strings and the Vulkan identity must agree with each other and stay
 * inside what the guest can take. The Mali (Helio G99 / G57, Exynos) and Adreno (Snapdragon 855 and older) paths are both here.
 */
class GpuCpuConfigTest {
    private class Host(val cores: Int = 8) : HostSocSource {
        override fun cpuinfo(): String = ""
        override fun soc0(name: String) = null
        override fun prop(name: String) = null
        override fun cpuFreqKhz(n: Int): Pair<Int, Int>? = null
        override fun cpuCount() = cores
    }

    private fun spec(id: String): SocSpec = SocProfiles.preset(id) ?: error("no preset $id")

    @Test fun helioG99SaysItHasAMaliG57() {
        val s = spec("mt6789")
        assertEquals("Mali-G57 MC2", s.gpuRenderer)
        assertEquals("ARM", s.gpuVendor)
        // Mali-G57 is Valhall: it has a Vulkan driver, so the bridge may report the chip
        val vk = VkIdentity.of(s.gpuVendor, s.gpuRenderer)!!
        assertEquals(VkIdentity.ARM, vk.vendorId)
        assertEquals("Mali-G57", vk.name)                 // the Vulkan driver prints no core count
        assertTrue(vk.deviceId != 0)
    }

    @Test fun snapdragon855SaysItHasAnAdreno640() {
        val s = spec("sm8150")
        assertEquals("Adreno (TM) 640", s.gpuRenderer)
        val vk = VkIdentity.of(s.gpuVendor, s.gpuRenderer)!!
        assertEquals(VkIdentity.QUALCOMM, vk.vendorId)
        assertEquals(0x06040001, vk.deviceId)             // core.major.minor.patch of the kgsl chip id
        assertEquals("Adreno (TM) 640", vk.name)
    }

    @Test fun aGpuWithoutVulkanLeavesThePhonesIdentity() {
        for (id in listOf("mt6589", "msm8225", "s5pc110")) {
            val s = SocProfiles.preset(id) ?: continue
            val vk = VkIdentity.of(s.gpuVendor, s.gpuRenderer)
            if (vk != null) fail("$id (${s.gpuRenderer}) must not claim a Vulkan identity")
        }
    }

    @Test fun theCpuinfoNeverLeavesTheCoreRangeTheGuestCanTake() {
        // a stored custom chip (or a hand-edited settings file) with a core count outside 1..16 is clamped, never 0 processors
        for (n in listOf(0, 1, 4, 16, 99)) {
            val custom = SocSpec(id = "custom", label = "c", manufacturer = "m", model = "x", platform = "", hardware = "",
                arch = 8, clusters = listOf(SocCluster(n, 0x41, 0, 0xd05, 0, 2000, 500)), features = "fp asimd", bogoMips = "26.00",
                isa = SocIsa.ARM)
            val r = SocProfiles.resolve(SocProfiles.CUSTOM, custom, false, true, 33, Host())
            assertTrue("cores $n -> ${r.cpuCount}", r.cpuCount in 1..SocProfiles.MAX_CORES)
            assertEquals(r.cpuCount, Regex("(?m)^processor").findAll(r.cpuinfo).count())
        }
    }

    @Test fun x86CoreIdsFollowThePhysicalCores() {
        val s = spec("z2460")                             // 1 physical core, 2 threads (Saltwell)
        val r = SocProfiles.resolve(s.id, null, false, true, 19, Host(), SocIsa.X86)
        assertEquals(s.cores, r.cpuCount)
        assertEquals(r.cpuCount, Regex("(?m)^processor").findAll(r.cpuinfo).count())
        // core ids run 0..physicalCores-1, siblings next to each other
        val ids = Regex("core id\t\t: (\\d)").findAll(r.cpuinfo).map { it.groupValues[1].toInt() }.toList()
        assertEquals(ids.sorted(), ids)
        assertTrue(ids.all { it < (s.x86?.physicalCores ?: 1) })
        assertFalse(r.cpuinfo.contains("Hardware"))
    }

    @Test fun everyArmPresetNamesAGpuFamilyTheGuestKnows() {
        for (p in SocProfiles.presetsFor(SocIsa.ARM)) {
            if (p.gpuRenderer.isBlank()) continue
            val r = p.gpuRenderer
            val known = Regex("Adreno|Mali|Immortalis|PowerVR|Xclipse|Tegra|GeForce|VideoCore|GC\\d|Mali-").containsMatchIn(r)
            assertTrue("${p.id}: $r", known)
            assertTrue("${p.id}: $r", r.none { it < ' ' })
        }
    }
}
