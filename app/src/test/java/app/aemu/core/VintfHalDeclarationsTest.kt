package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * NeoEmu 2026-12-15: the firmware's own HAL declarations (Samsung sehhealth, composer@2.1, keymaster@3.0) must survive the
 * engine's device manifest - and the fragment that carries them must not be one libvintf refuses, because a refused
 * fragment leaves hwservicemanager with no device manifest at all (every HAL of the tree then answers "getTransport:
 * Cannot find entry ... in either framework or device manifest"). See VintfHalDeclarations.
 *
 * [Assembly] below is an independent model of libvintf 10's rule (HalManifest::shouldAdd, HalGroup::addAllHals,
 * VintfObject::addDirectoryManifests): a test that asked the object under test whether its own output is acceptable would
 * prove nothing.
 */
class VintfHalDeclarationsTest {

    private fun resource(name: String): String =
        javaClass.classLoader!!.getResourceAsStream("vintf/$name")!!.use { String(it.readBytes()) }

    /** the engine's own device manifest of API 29, as NeoEmu ships it (engines/n64-29-own) */
    private fun engineApi29Manifest(): String {
        val candidates = listOf(
            "src/main/assets/engines/n64-29-own/vendor#etc#vintf#manifest.xml",
            "app/src/main/assets/engines/n64-29-own/vendor#etc#vintf#manifest.xml",
        )
        val f = candidates.map { File(it) }.firstOrNull { it.isFile } ?: error("the engine's API 29 manifest is not on disk: ${candidates.joinToString()}")
        return f.readText()
    }

    private fun s9Manifest(): String = resource("s9-oneui-api29-manifest.xml")

    // ------------------------------------------------------------------ libvintf 10, modelled

    /**
     * A device manifest being assembled the way Android 10's libvintf assembles it, and the way hwservicemanager asks it:
     * `/vendor/etc/vintf/manifest.xml` first, then each file of the fragment directory, and **one refused fragment leaves
     * no device manifest at all** (VintfObject::fetchDeviceHalManifest returns UNKNOWN_ERROR and the service manager holds
     * an empty one).
     */
    private class Assembly {
        private class Decl(val name: String, val version: String, val interfaces: MutableMap<String, MutableSet<String>>)

        private val decls = ArrayList<Decl>()
        private var refused: String? = null

        private data class Parsed(
            val name: String, val version: String, val override: Boolean, val interfaces: Map<String, List<String>>,
        )

        private val block = Regex("<hal\\b[^>]*>.*?</hal>", RegexOption.DOT_MATCHES_ALL)
        private val nameTag = Regex("<name>\\s*([^<\\s]+)\\s*</name>")
        private val versionTag = Regex("<version>\\s*([^<\\s]+)\\s*</version>")
        private val ifaceBlock = Regex("<interface\\b[^>]*>.*?</interface>", RegexOption.DOT_MATCHES_ALL)
        private val instanceTag = Regex("<instance>\\s*([^<\\s]+)\\s*</instance>")

        private fun parse(text: String): List<Parsed> = block.findAll(text).mapNotNull { m ->
            val body = m.value
            val name = nameTag.find(body)?.groupValues?.get(1) ?: return@mapNotNull null
            val version = versionTag.find(body)?.groupValues?.get(1) ?: return@mapNotNull null
            val override = Regex("override\\s*=\\s*\"true\"").containsMatchIn(body.substringBefore('>'))
            val ifaces = ifaceBlock.findAll(body).mapNotNull { i ->
                val iface = nameTag.find(i.value)?.groupValues?.get(1) ?: return@mapNotNull null
                iface to instanceTag.findAll(i.value).map { it.groupValues[1] }.toList()
            }.toMap()
            Parsed(name, version, override, ifaces)
        }.toList()

        /** HalGroup::addAllHals of one manifest file; the message hwservicemanager logs when a fragment is refused */
        fun addDocument(text: String): String? {
            if (refused != null) return refused
            val parsed = parse(text)
            // a document is added as a whole: a conflict inside it leaves nothing of it behind
            val accepted = ArrayList<Decl>()
            for (h in parsed) {
                val major = h.version.substringBefore('.')
                if (h.override) {
                    // HalManifest::add: an override removes every declaration of that name with that major version
                    decls.removeAll { d -> d.name == h.name && d.version.substringBefore('.') == major }
                } else if (decls.any { d -> d.name == h.name && d.version.substringBefore('.') == major }) {
                    // HalManifest::shouldAdd: false -> addAllHals logs this and the fragment (and with it the whole
                    // device manifest) is refused
                    refused = "HAL \"${h.name}\" has a conflict."
                    return refused
                }
                accepted.add(Decl(h.name, h.version, h.interfaces.mapValues { LinkedHashSet(it.value) }.toMutableMap()))
            }
            decls.addAll(accepted)
            return null
        }

        val refusedBecause: String? get() = refused

        /** `android.hardware.health@2.0::IHealth/sehhealth` for every instance the assembled manifest declares */
        fun instances(): Set<String> {
            if (refused != null) return emptySet()      // no device manifest at all
            return decls.flatMap { d -> d.interfaces.flatMap { (i, ns) -> ns.map { "${d.name}@${d.version}::$i/$it" } } }.toSet()
        }
    }

    private fun assemble(live: String, fragment: String): Assembly =
        Assembly().also { it.addDocument(live); it.addDocument(fragment) }

    // ------------------------------------------------------------------ the failure of 1.0.4-neo, as the S9 saw it

    /** the plain block 1.0.4-neo wrote: the health instances the tree lost, at the major version the engine already has */
    private val plain104Fragment = """
        <manifest version="1.0" type="device">
            <hal format="hidl">
                <name>android.hardware.health</name>
                <transport>hwbinder</transport>
                <version>2.0</version>
                <interface>
                    <name>IHealth</name>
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
        </manifest>
    """.trimIndent()

    @Test fun thePlainHealthBlockOf104VoidsTheWholeDeviceManifest() {
        val engine = engineApi29Manifest()
        // the engine's own manifest does declare composer@2.1 and keymaster@3.0 ...
        assertTrue(engine.contains("android.hardware.graphics.composer"))
        assertTrue(engine.contains("android.hardware.keymaster"))
        val broken = assemble(engine, plain104Fragment)
        // ... but one refused fragment leaves hwservicemanager with none of them: this is the black screen and the
        // keystore crash loop of the S9 with 1.0.4-neo ("Cannot add manifest fragment ...: HAL "android.hardware.health"
        // has a conflict." and then "getTransport: Cannot find entry ..." for every HAL)
        assertEquals("HAL \"android.hardware.health\" has a conflict.", broken.refusedBecause)
        assertEquals(emptySet<String>(), broken.instances())
    }

    // ------------------------------------------------------------------ what this branch writes for the S9

    @Test fun theS9FragmentKeepsTheWholeManifestAndAllThreeHals() {
        val engine = engineApi29Manifest()
        val firmware = s9Manifest()
        val fragment = VintfHalDeclarations.missingBlocks(firmware, engine)
        assertTrue("the fragment must carry the health instances the tree lost", fragment.contains("<name>IHealth</name>"))

        val combined = assemble(engine, fragment)
        assertNull("the fragment must never be refused: ${combined.refusedBecause}", combined.refusedBecause)
        val instances = combined.instances()
        // the three descriptors of the S9 diagnostic, all of which answered "Cannot find entry ..." on 1.0.4-neo
        assertTrue("IComposer@2.1/default", "android.hardware.graphics.composer@2.1::IComposer/default" in instances)
        assertTrue("IKeymasterDevice@3.0/default", "android.hardware.keymaster@3.0::IKeymasterDevice/default" in instances)
        assertTrue("ISehHealth/sehhealth", "vendor.samsung.hardware.health@1.0::ISehHealth/sehhealth" in instances)
        assertTrue("ISehHealth/backup", "vendor.samsung.hardware.health@1.0::ISehHealth/backup" in instances)
        // and the health instance the engine already declared is not lost to the override
        assertTrue("IHealth/default", "android.hardware.health@2.0::IHealth/default" in instances)
        assertTrue("IHealth/sehhealth", "android.hardware.health@2.0::IHealth/sehhealth" in instances)
    }

    @Test fun theHealthBlockInTheTreeIsAnOverrideCarryingBothSidesInstances() {
        val fragment = VintfHalDeclarations.missingBlocks(s9Manifest(), engineApi29Manifest())
        val health = VintfHalDeclarations.parse(fragment).single { it.pkg == "android.hardware.health" }
        // 2.0 is what the engine's manifest declares: a plain block would be refused
        assertEquals("2.0", health.version)
        assertTrue("a major version the tree has must be an override", fragment.contains("override=\"true\""))
        assertEquals(setOf("IHealth" to "default", "IHealth" to "sehhealth"), health.instances)
        // the vendor's own package is not in the engine's manifest: a plain block is the whole declaration
        val seh = VintfHalDeclarations.parse(fragment).single { it.pkg == "vendor.samsung.hardware.health" }
        assertEquals(setOf("ISehHealth" to "sehhealth", "ISehHealth" to "backup"), seh.instances)
        // and the plain block comes after the override, one <hal> per package and major version (libvintf refuses a
        // <hal> that carries two <interface> nodes of one name, and a repeated major version outright)
        assertEquals(2, VintfHalDeclarations.parse(fragment).size)
        assertTrue(fragment.indexOf("override=\"true\"") < fragment.indexOf("<name>vendor.samsung.hardware.health</name>"))
    }

    @Test fun composerAndKeymasterAreNotTouchedWhileTheEngineDeclaresThem() {
        val fragment = VintfHalDeclarations.missingBlocks(s9Manifest(), engineApi29Manifest())
        // the engine's manifest already declares them (and keymaster 4.0 from the firmware stays out: another major version)
        assertFalse(fragment.contains("android.hardware.graphics.composer"))
        assertFalse(fragment.contains("android.hardware.keymaster"))
        assertFalse(fragment.contains("android.hardware.audio"))
        assertFalse(fragment.contains("android.hardware.power"))
        assertFalse(fragment.contains("miscpower"))
    }

    @Test fun composerAndKeymasterAreRestoredWhenTheEngineManifestLostThem() {
        // an engine manifest without the graphics and keymaster services (a kernel's own manifest that lacks them, or a
        // tree whose engine layer came without one): the tree still runs the firmware's services, so they come back
        val engine = """
            <manifest version="1.0" type="device">
                <hal format="hidl">
                    <name>android.hardware.audio</name>
                    <transport>hwbinder</transport>
                    <version>4.0</version>
                    <interface>
                        <name>IDevicesFactory</name>
                        <instance>default</instance>
                    </interface>
                </hal>
            </manifest>
        """.trimIndent()
        val fragment = VintfHalDeclarations.missingBlocks(s9Manifest(), engine)
        val combined = assemble(engine, fragment)
        assertNull(combined.refusedBecause)
        assertTrue(fragment.contains("<name>android.hardware.graphics.composer</name>"))
        assertTrue(fragment.contains("<name>android.hardware.keymaster</name>"))
        val instances = combined.instances()
        assertTrue("android.hardware.graphics.composer@2.1::IComposer/default" in instances)
        // keymaster: the highest version of the major version the firmware declares is what a block carries
        assertTrue(instances.any { it.startsWith("android.hardware.keymaster@3.0::IKeymasterDevice/default") })
        // 4.0 is a major version of its own: it is not declared (nothing in the tree serves it on this engine)
        assertFalse(instances.any { it.startsWith("android.hardware.keymaster@4.0") })
    }

    @Test fun aPlainBlockNeverRepeatsAMajorVersionOfTheLiveManifest() {
        val live = engineApi29Manifest()
        val assembled = Assembly().also { it.addDocument(live) }
        val fragment = VintfHalDeclarations.missingBlocks(s9Manifest(), live)
        // every block of the fragment that names a major version the live manifest has is an override
        for (hal in VintfHalDeclarations.parse(fragment)) {
            val inLive = VintfHalDeclarations.parse(live).any { it.pkg == hal.pkg && it.major == hal.major }
            if (inLive) assertTrue("${hal.pkg}@${hal.version} must be an override", fragment.contains("override=\"true\">\n        <name>${hal.pkg}</name>"))
        }
        assertNull(assembled.addDocument(fragment))
    }

    // ------------------------------------------------------------------ the rules the object must keep

    @Test fun nothingToDoWhenTheTreeDeclaresItAll() {
        val firmware = s9Manifest()
        assertEquals("", VintfHalDeclarations.missingBlocks(firmware, firmware))
    }

    @Test fun anotherMajorVersionOfAPackageIsLeftAlone() {
        val firmware = """
            <hal format="hidl">
                <name>vendor.samsung.hardware.health</name>
                <transport>hwbinder</transport>
                <version>1.0</version>
                <interface>
                    <name>ISehHealth</name>
                    <instance>default</instance>
                </interface>
            </hal>
        """.trimIndent()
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
        assertEquals("", VintfHalDeclarations.missingBlocks(firmware, live))
    }

    @Test fun packagesThatAreNotBootCriticalAreNotDeclared() {
        val firmware = """
            <hal format="hidl">
                <name>vendor.samsung.hardware.miscpower</name>
                <transport>hwbinder</transport>
                <version>2.0</version>
                <interface>
                    <name>ISehMiscPower</name>
                    <instance>default</instance>
                </interface>
            </hal>
            <hal format="hidl">
                <name>android.hardware.thermal</name>
                <transport>hwbinder</transport>
                <version>1.0</version>
                <interface>
                    <name>IThermal</name>
                    <instance>default</instance>
                </interface>
            </hal>
        """.trimIndent()
        assertEquals("", VintfHalDeclarations.missingBlocks(firmware, ""))
    }

    @Test fun theCallerDecidesWhichPackagesMayComeBack() {
        val firmware = """
            <hal format="hidl">
                <name>android.hardware.graphics.composer</name>
                <transport>hwbinder</transport>
                <version>2.1</version>
                <interface>
                    <name>IComposer</name>
                    <instance>default</instance>
                </interface>
            </hal>
        """.trimIndent()
        // TreeFixer passes a filter of its own: a HAL the tree cannot start is not declared
        assertEquals("", VintfHalDeclarations.missingBlocks(firmware, "") { false })
        assertTrue(VintfHalDeclarations.missingBlocks(firmware, "") { true }.contains("IComposer"))
    }

    @Test fun aPassthroughTransportIsKeptWhole() {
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
        val out = VintfHalDeclarations.missingBlocks(firmware, "")
        assertTrue(out.contains("<transport arch=\"32+64\">passthrough</transport>"))
    }

    @Test fun anOverrideKeepsTheTransportTheTreeHas() {
        val engine = """
            <hal format="hidl">
                <name>android.hardware.keymaster</name>
                <transport>hwbinder</transport>
                <version>3.0</version>
                <interface>
                    <name>IKeymasterDevice</name>
                    <instance>default</instance>
                </interface>
            </hal>
        """.trimIndent()
        val firmware = """
            <hal format="hidl">
                <name>android.hardware.keymaster</name>
                <transport arch="32+64">passthrough</transport>
                <version>3.0</version>
                <interface>
                    <name>IKeymasterDevice</name>
                    <instance>default</instance>
                    <instance>backup</instance>
                </interface>
            </hal>
        """.trimIndent()
        val out = VintfHalDeclarations.missingBlocks(firmware, engine)
        // the service the tree runs is the binder one of the engine: an override that said passthrough would send every
        // client to a library the tree does not have
        assertTrue(out.contains("<transport>hwbinder</transport>"))
        assertFalse(out.contains("passthrough"))
        assertTrue(out.contains("<instance>backup</instance>"))
        assertTrue(out.contains("<instance>default</instance>"))
    }

    @Test fun monolithicFormHasNoManifestWrapper() {
        val out = VintfHalDeclarations.missingBlocksForMonolithic(s9Manifest(), "")
        assertFalse(out.contains("<manifest"))
        assertTrue(out.contains("<name>vendor.samsung.hardware.health</name>"))
        // Android 8.1 reads the monolithic manifest only; what is inserted there is a bare list of <hal> blocks
        val text = "<manifest version=\"1.0\" type=\"device\">\n</manifest>\n".replace("</manifest>", out + "</manifest>")
        assertTrue(VintfHalDeclarations.parse(text).isNotEmpty())
    }

    @Test fun theFragmentIsWellFormedXml() {
        val fragment = VintfHalDeclarations.missingBlocks(s9Manifest(), engineApi29Manifest())
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(ByteArrayInputStream(fragment.toByteArray()))
        assertEquals("manifest", doc.documentElement.tagName)
        val hals = doc.getElementsByTagName("hal")
        assertTrue(hals.length >= 2)
        // libvintf refuses a <hal> with two <interface> nodes of one name: instances are merged into one node here
        val names = HashSet<String>()
        for (i in 0 until hals.length) {
            val hal = hals.item(i)
            val children = hal.childNodes
            val ifaces = ArrayList<String>()
            for (c in 0 until children.length) {
                if (children.item(c).nodeName == "interface") {
                    val inner = children.item(c).childNodes
                    for (k in 0 until inner.length) if (inner.item(k).nodeName == "name") ifaces.add(inner.item(k).textContent)
                }
            }
            assertEquals("interface names must be unique inside one <hal>", ifaces.size, ifaces.toSet().size)
            names.add(ifaces.joinToString())
        }
    }

    @Test fun theParserReadsTheEngineManifestAsTheEngineWroteIt() {
        val hals = VintfHalDeclarations.parse(engineApi29Manifest())
        assertTrue(hals.any { it.pkg == "android.hardware.graphics.composer" && it.version == "2.1" && it.instances.contains("IComposer" to "default") })
        assertTrue(hals.any { it.pkg == "android.hardware.keymaster" && it.version == "3.0" && it.instances.contains("IKeymasterDevice" to "default") })
        assertTrue(hals.any { it.pkg == "android.hardware.health" && it.instances.contains("IHealth" to "default") })
        assertTrue(hals.all { it.major.isNotEmpty() && it.transport.contains("transport") })
        assertNotNull(hals.firstOrNull { it.format == "hidl" })
    }

    @Test fun aidlHealthDeclarationIsRebuiltAsAidl() {
        // Android 12+ Samsung: the vendor health HAL is AIDL, fqnames only, no <version>
        val firmware = """
            <hal format="aidl">
                <name>vendor.samsung.hardware.health</name>
                <fqname>ISehHealth/sehhealth</fqname>
            </hal>
        """.trimIndent()
        val out = VintfHalDeclarations.missingBlocks(firmware, "")
        assertTrue(out.contains("<hal format=\"aidl\">"))
        assertTrue(out.contains("<fqname>ISehHealth/sehhealth</fqname>"))
        assertFalse(out.contains("<transport>"))
    }

    @Test fun healthPackagesAreToldApartFromTheRest() {
        assertTrue(VintfHalDeclarations.isHealthPackage("android.hardware.health"))
        assertTrue(VintfHalDeclarations.isHealthPackage("vendor.samsung.hardware.health"))
        assertTrue(VintfHalDeclarations.isHealthPackage("vendor.qti.hardware.health"))
        assertFalse(VintfHalDeclarations.isHealthPackage("vendor.samsung.hardware.healthcheck"))
        assertFalse(VintfHalDeclarations.isHealthPackage("android.hardware.power"))
        assertTrue(VintfHalDeclarations.isRestorablePackage("android.hardware.graphics.composer"))
        assertTrue(VintfHalDeclarations.isRestorablePackage("android.hardware.keymaster"))
        assertFalse(VintfHalDeclarations.isRestorablePackage("android.hardware.audio"))
    }
}
