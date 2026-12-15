package app.aemu.core

import org.junit.Assert.*
import org.junit.Test

/**
 * NeoEmu 2026-12-14: the firmware's health HAL declarations must survive the engine's device manifest
 * (Samsung sehhealth / BatteryService crash). See VintfHealthDeclarations.
 */
class VintfHealthDeclarationsTest {

    private val samsungHealth = """
        <hal format="hidl">
            <name>android.hardware.health</name>
            <transport>hwbinder</transport>
            <version>2.0</version>
            <interface>
                <name>IHealth</name>
                <instance>default</instance>
                <instance>sehhealth</instance>
            </interface>
        </hal>
        <hal format="hidl">
            <name>vendor.samsung.hardware.health</name>
            <transport>hwbinder</transport>
            <version>1.0</version>
            <interface>
                <name>ISehHealth</name>
                <instance>sehhealth</instance>
                <instance>backup</instance>
            </interface>
        </hal>
    """.trimIndent()

    private val engineManifest = """
        <manifest version="1.0" type="device">
        <hal format="hidl">
            <name>android.hardware.keymaster</name>
            <transport>hwbinder</transport>
            <version>3.0</version>
            <interface>
                <name>IKeymasterDevice</name>
                <instance>default</instance>
            </interface>
        </hal>
        <hal format="hidl">
            <name>android.hardware.health</name>
            <transport>hwbinder</transport>
            <version>2.0</version>
            <interface>
                <name>IHealth</name>
                <instance>default</instance>
            </interface>
        </hal>
        </manifest>
    """.trimIndent()

    @Test fun restoresTheVendorHealthPackageAndTheMissingInstance() {
        val out = VintfHealthDeclarations.missingHealthBlocks(samsungHealth, engineManifest)
        assertTrue(out.startsWith("<manifest version=\"1.0\" type=\"device\">"))
        // the vendor package is what BatteryService asks for on One UI
        assertTrue(out.contains("<name>vendor.samsung.hardware.health</name>"))
        assertTrue(out.contains("<name>ISehHealth</name>"))
        assertTrue(out.contains("<instance>sehhealth</instance>"))
        assertTrue(out.contains("<instance>backup</instance>"))
        // IHealth/default is declared already: only the instance the tree lost comes back
        assertTrue(out.contains("<name>IHealth</name>"))
        assertEquals(0, Regex("<instance>default</instance>").findAll(out).count())
        assertTrue(out.contains("<instance>sehhealth</instance>"))
    }

    @Test fun nothingToDoWhenTheTreeAlreadyDeclaresIt() {
        val live = engineManifest + samsungHealth
        assertEquals("", VintfHealthDeclarations.missingHealthBlocks(samsungHealth, live))
    }

    @Test fun aPackageDeclaredAtAnotherMajorVersionIsNotDeclaredTwice() {
        val live = """
            <hal format="hidl">
                <name>vendor.samsung.hardware.health</name>
                <transport>hwbinder</transport>
                <version>2.0</version>
                <interface>
                    <name>ISehHealth</name>
                    <instance>default</instance>
                </interface>
            </hal>
        """.trimIndent()
        assertFalse(VintfHealthDeclarations.missingHealthBlocks(samsungHealth, live)
            .contains("<name>vendor.samsung.hardware.health</name>"))
    }

    @Test fun firmwareWithoutAHealthHalAddsNothing() {
        val firmware = """
            <hal format="hidl">
                <name>android.hardware.power</name>
                <transport>hwbinder</transport>
                <version>1.0</version>
                <interface>
                    <name>IPower</name>
                    <instance>default</instance>
                </interface>
            </hal>
        """.trimIndent()
        assertEquals("", VintfHealthDeclarations.missingHealthBlocks(firmware, ""))
    }

    @Test fun aPassthroughTransportIsKept() {
        val firmware = """
            <hal format="hidl">
                <name>android.hardware.health</name>
                <transport arch="32+64">passthrough</transport>
                <version>2.0</version>
                <interface>
                    <name>IHealth</name>
                    <instance>default</instance>
                </interface>
            </hal>
        """.trimIndent()
        val out = VintfHealthDeclarations.missingHealthBlocks(firmware, "")
        assertTrue(out.contains("<transport arch=\"32+64\">passthrough</transport>"))
    }

    @Test fun monolithicFormHasNoManifestWrapper() {
        val out = VintfHealthDeclarations.missingHealthBlocksForMonolithic(samsungHealth, "")
        assertFalse(out.contains("<manifest"))
        assertTrue(out.trimEnd().endsWith("</hal>"))
        assertTrue(out.contains("<name>vendor.samsung.hardware.health</name>"))
    }

    @Test fun aidlHealthDeclarationIsRebuiltAsAidl() {
        // Android 12+ Samsung: the vendor health HAL is AIDL, fqnames only, no <version>
        val firmware = """
            <hal format="aidl">
                <name>vendor.samsung.hardware.health</name>
                <fqname>ISehHealth/sehhealth</fqname>
            </hal>
        """.trimIndent()
        val out = VintfHealthDeclarations.missingHealthBlocks(firmware, "")
        assertTrue(out.contains("<hal format=\"aidl\">"))
        assertTrue(out.contains("<fqname>ISehHealth/sehhealth</fqname>"))
        assertFalse(out.contains("<transport>"))
    }

    @Test fun otherInterfacesOfAPackageAreNotConfusedWithHealth() {
        assertTrue(VintfHealthDeclarations.isHealthPackage("android.hardware.health"))
        assertTrue(VintfHealthDeclarations.isHealthPackage("vendor.samsung.hardware.health"))
        assertTrue(VintfHealthDeclarations.isHealthPackage("vendor.qti.hardware.health"))
        assertFalse(VintfHealthDeclarations.isHealthPackage("vendor.samsung.hardware.healthcheck"))
        assertFalse(VintfHealthDeclarations.isHealthPackage("android.hardware.power"))
    }
}
