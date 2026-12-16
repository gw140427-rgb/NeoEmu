/* NeoEmu, 2026-12-14: a /bin/hw service whose HAL the device manifest no longer declares is not
 * started (Galaxy A21s: TreeFixer parks the board's VINTF fragments, the board's drm/cas/light/wifi
 * services then abort in registerAsService and restart for ever). GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class InitPlanVintfTest {
    @get:Rule val tmp = TemporaryFolder()

    /** The engine's manifest as it stands after the board's fragments were parked (API 31 shape). */
    private fun tree(manifest: Boolean = true): File {
        val r = tmp.newFolder()
        if (manifest) {
            val dir = File(r, "vendor/etc/vintf").apply { mkdirs() }
            File(dir, "manifest.xml").writeText(
                """
                <manifest version="1.0" type="device">
                    <hal format="hidl"><name>android.hardware.drm</name><transport>hwbinder</transport>
                        <version>1.0</version>
                        <interface><name>IDrmFactory</name><instance>default</instance></interface></hal>
                    <hal format="hidl"><name>android.hardware.audio</name><transport>hwbinder</transport>
                        <version>7.0</version>
                        <interface><name>IDevicesFactory</name><instance>default</instance></interface></hal>
                    <hal format="hidl"><name>android.hardware.keymaster</name><transport>hwbinder</transport>
                        <version>3.0</version>
                        <interface><name>IKeymasterDevice</name><instance>default</instance></interface></hal>
                    <hal format="hidl"><name>android.hardware.light</name><transport>hwbinder</transport>
                        <version>2.0</version>
                        <interface><name>ILight</name><instance>default</instance></interface></hal>
                    <hal format="aidl"><name>android.hardware.health</name>
                        <fqname>IHealth/default</fqname></hal>
                </manifest>
                """.trimIndent()
            )
        }
        return r
    }

    private fun service(root: File, name: String, bin: String, disabled: Boolean = false): InitPlan.RcService {
        File(root, bin.removePrefix("/")).apply { parentFile?.mkdirs(); writeText("x") }
        return InitPlan.RcService(name, listOf(bin)).also { it.disabled = disabled }
    }

    @Test fun undeclaredHalServicesAreNotStarted() {
        val r = tree()
        val services = listOf(
            // declared, and the version the declaration covers: started
            service(r, "vendor.drm-hal-1-0", "/vendor/bin/hw/android.hardware.drm@1.0-service"),
            service(r, "vendor.audio-hal", "/vendor/bin/hw/android.hardware.audio@2.0-service"),
            service(r, "vendor.light-hal", "/vendor/bin/hw/android.hardware.light@2.0-service.samsung"),
            service(r, "vendor.health-hal", "/vendor/bin/hw/android.hardware.health-service.example"),
            // newer than the declaration, or not declared at all: hwservicemanager refuses these
            service(r, "vendor.drm-clearkey-hal-1-4", "/vendor/bin/hw/android.hardware.drm@1.4-service.clearkey"),
            service(r, "vendor.cas-hal-1-2", "/vendor/bin/hw/android.hardware.cas@1.2-service"),
            service(r, "vendor.keymaster-4-0", "/vendor/bin/hw/android.hardware.keymaster@4.0-service"),
            service(r, "vendor.samsung.hardware.light-default", "/vendor/bin/hw/vendor.samsung.hardware.light-service"),
            service(r, "vendor.memtrack-hal-1-0", "/vendor/bin/hw/android.hardware.memtrack@1.0-service"),
            // started on purpose although undeclared (a client waits for it without a timeout)
            service(r, "vendor.thermal-hal", "/vendor/bin/hw/android.hardware.thermal-service.qcom", disabled = true),
            // framework HAL: declared by the framework manifest, not the device one (Galaxy S22 / API 36:
            // PowerManagerService.nativeAcquireSuspendBlocker waits for it without a timeout)
            service(r, "system_suspend", "/system/bin/hw/android.system.suspend-service").also { it.cls = "core" },
            // not named after a package, and not a HAL service at all: left alone
            service(r, "sec-foo", "/vendor/bin/hw/sec-foo-service"),
            service(r, "vendor.daemon", "/vendor/bin/some-daemon"),
        )
        val plan = InitPlan.plan(InitPlan.Rc(services.associateBy { it.name }, emptyMap(), emptyList()), 31, r)
        assertEquals(
            setOf(
                "vendor.drm-hal-1-0", "vendor.audio-hal", "vendor.light-hal", "vendor.health-hal",
                "vendor.thermal-hal", "system_suspend", "sec-foo", "vendor.daemon",
            ),
            plan.map { it.name }.toSet(),
        )
    }

    @Test fun suspendServiceIsStartedEvenWhenDisabled() {
        val r = tree()
        // the HIDL-era spelling, disabled in its rc: libpower still waits for it without a timeout
        val sv = service(r, "system_suspend", "/system/bin/hw/android.system.suspend@1.0-service", disabled = true)
        assertTrue(InitPlan.halServiceDeclared(sv, InitPlan.declaredHals(r)))
        val plan = InitPlan.plan(InitPlan.Rc(mapOf(sv.name to sv), emptyMap(), emptyList()), 36, r)
        assertEquals(setOf("system_suspend"), plan.map { it.name }.toSet())
    }

    @Test fun noManifestLeavesEveryServiceAlone() {
        val r = tree(manifest = false)
        assertNull(InitPlan.declaredHals(r))
        val sv = service(r, "vendor.cas-hal-1-2", "/vendor/bin/hw/android.hardware.cas@1.2-service")
        assertTrue(InitPlan.halServiceDeclared(sv, InitPlan.declaredHals(r)))
    }

    @Test fun fragmentDeclarationsCount() {
        val r = tree()
        val frag = File(r, "vendor/etc/vintf/manifest").apply { mkdirs() }
        File(frag, "android.hardware.cas@1.2-service.xml").writeText(
            """<manifest version="1.0" type="device">
                   <hal format="hidl"><name>android.hardware.cas</name><transport>hwbinder</transport>
                       <version>1.2</version>
                       <interface><name>IMediaCasService</name><instance>default</instance></interface></hal>
               </manifest>"""
        )
        val declared = InitPlan.declaredHals(r)
        val cas = service(r, "vendor.cas-hal-1-2", "/vendor/bin/hw/android.hardware.cas@1.2-service")
        assertTrue(InitPlan.halServiceDeclared(cas, declared))
        val newer = service(r, "vendor.cas-hal-1-3", "/vendor/bin/hw/android.hardware.cas@1.3-service")
        assertFalse(InitPlan.halServiceDeclared(newer, declared))
    }
}
