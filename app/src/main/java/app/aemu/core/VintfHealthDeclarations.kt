package app.aemu.core

/**
 * Added for NeoEmu (2026-12-14). The VINTF declarations of the firmware's own health HAL, rebuilt as a manifest fragment.
 *
 * Why: installNative64() puts the engine's device manifest (/vendor/etc/vintf/manifest.xml, engines/n64-<api>-own) in place of
 * the firmware's and keeps the firmware's copy in system/.aemu-parked. The engine's manifest lists the HALs the engine serves
 * (graphics, audio, keymaster, ...) and its own empty `android.hardware.health@2.0` IHealth/default; a vendor's health HAL is
 * not among them. Android 10's libhidl asks hwservicemanager for the transport of a descriptor BEFORE it asks for the service:
 * with no entry in the device manifest the transport is EMPTY and getService() answers null without a lookup, logging
 * "getTransport: Cannot find entry vendor.samsung.hardware.health@1.0::ISehHealth/sehhealth in either framework or device
 * manifest". system_server's BatteryService (One UI: HealthServiceWrapper, instances [sehhealth, backup]) then finds neither
 * instance, throws NoSuchElementException from onStart, and zygote follows it down (exit 137, boot loop).
 *
 * So the firmware's health declarations have to survive the engine's manifest: this object reads them out of the firmware's
 * original manifest and returns the declarations that the tree does not make any more, as `<hal>` blocks for a fragment in
 * /vendor/etc/vintf/manifest/ (which libvintf reads on top of the monolithic manifest from Android 10 on, API 29).
 *
 * It is pure text work (no Android API) so that it is unit-tested.
 */
object VintfHealthDeclarations {

    private val halBlock = Regex("<hal\\b[^>]*>.*?</hal>", RegexOption.DOT_MATCHES_ALL)
    private val nameTag = Regex("<name>\\s*([^<\\s]+)\\s*</name>")
    private val versionTag = Regex("<version>\\s*([^<\\s]+)\\s*</version>")
    private val transportTag = Regex("<transport\\b[^>]*>.*?</transport>", RegexOption.DOT_MATCHES_ALL)
    private val interfaceBlock = Regex("<interface\\b[^>]*>.*?</interface>", RegexOption.DOT_MATCHES_ALL)
    private val instanceTag = Regex("<instance>\\s*([^<\\s]+)\\s*</instance>")

    /** one `<hal>` of a device manifest, as far as a health declaration needs it. */
    data class Hal(
        val pkg: String,
        val version: String,
        val transport: String,
        val format: String = "hidl",
        val fqnames: List<String> = emptyList(),
        /** interface name to the instance names it declares, in manifest order */
        val interfaces: List<Pair<String, List<String>>>
    ) {
        val instances: Set<Pair<String, String>>
            get() = interfaces.flatMap { (iface, names) -> names.map { iface to it } }.toSet()
    }

    /** the `<hal>` blocks of [manifestText] (a device manifest or a fragment), one [Hal] per block that parses. */
    fun parse(manifestText: String): List<Hal> = halBlock.findAll(manifestText).mapNotNull { m ->
        val block = m.value
        val pkg = nameTag.find(block)?.groupValues?.get(1) ?: return@mapNotNull null
        // AIDL declarations (Android 12+ Samsung health) may carry no <version> at all, only fqnames
        val format = Regex("<hal\\b[^>]*\\bformat=\"([a-z]+)\"").find(block)?.groupValues?.get(1) ?: "hidl"
        val fqnames = Regex("<fqname>\\s*([^<\\s]+)\\s*</fqname>").findAll(block).map { it.groupValues[1] }.toList()
        val version = versionTag.find(block)?.groupValues?.get(1)
            ?: fqnames.firstNotNullOfOrNull { Regex("^@(\\d+)\\.").find(it)?.groupValues?.get(1) }
            ?: if (format == "aidl") "1" else return@mapNotNull null
        val transport = transportTag.find(block)?.value?.trim() ?: "<transport>hwbinder</transport>"
        val interfaces = interfaceBlock.findAll(block).mapNotNull { i ->
            val iface = nameTag.find(i.value)?.groupValues?.get(1) ?: return@mapNotNull null
            iface to instanceTag.findAll(i.value).map { it.groupValues[1] }.toList()
        }.toList()
        // an AIDL block names its instances only in fqnames ("ISehHealth/sehhealth")
        val allInterfaces = if (interfaces.isNotEmpty()) interfaces else
            fqnames.mapNotNull { fq -> fq.substringAfterLast('@').split('/').takeIf { it.size == 2 }?.let { it[0] to listOf(it[1]) } }
                .groupBy({ it.first }, { it.second.single() }).map { (k, v) -> k to v }
        Hal(pkg, version, transport, format, fqnames, allInterfaces)
    }.toList()

    /**
     * True when [pkg] is the firmware's own health HAL: android.hardware.health (the vendor's healthd-derived HAL) or a
     * vendor's own health package (vendor.samsung.hardware.health, vendor.qti.hardware.health, ...). Anything else that merely
     * has "health" in its name (android.hardware.health.storage, a fitness app's service) is left out.
     */
    fun isHealthPackage(pkg: String): Boolean =
        pkg == "android.hardware.health" || pkg.endsWith(".hardware.health") || pkg.endsWith(".hardware.health.storage")

    /**
     * The `<hal>` blocks of the firmware's manifest ([firmware]) that [live] does not declare any more, as text for a
     * /vendor/etc/vintf/manifest/ fragment, or "" when the tree already declares everything.
     *
     * Only declarations the tree has really lost are rebuilt: an interface instance that [live] declares is dropped from the
     * block, and a block that keeps nothing goes. A package the tree declares at another major version is skipped altogether
     * (two major versions of one package in the device manifest are a VINTF conflict, and libvintf then reads none of it), and
     * whatever a firmware has that is not a health HAL is never touched.
     */
    fun missingHealthBlocks(firmware: String, live: String): String {
        val wanted = parse(firmware).filter { isHealthPackage(it.pkg) }
        if (wanted.isEmpty()) return ""
        val declared = parse(live)
        val out = StringBuilder()
        for (hal in wanted) {
            val same = declared.filter { it.pkg == hal.pkg }
            if (same.any { it.version != hal.version }) continue          // a VINTF conflict, not a missing declaration
            val known = same.flatMap { it.instances }.toSet()
            val interfaces = hal.interfaces.mapNotNull { (iface, names) ->
                val keep = names.filter { (iface to it) !in known }
                if (keep.isEmpty()) null else iface to keep
            }
            if (interfaces.isEmpty()) continue
            if (out.isNotEmpty()) out.append('\n')
            out.append("    <hal format=\"").append(hal.format).append("\">\n")
            out.append("        <name>").append(hal.pkg).append("</name>\n")
            if (hal.format == "hidl") {
                out.append("        ").append(hal.transport).append('\n')
                out.append("        <version>").append(hal.version).append("</version>\n")
            }
            if (hal.format == "aidl") {
                for ((iface, names) in interfaces) for (n in names)
                    out.append("        <fqname>").append(iface).append('/').append(n).append("</fqname>\n")
            } else for ((iface, names) in interfaces) {
                out.append("        <interface>\n")
                out.append("            <name>").append(iface).append("</name>\n")
                for (n in names) out.append("            <instance>").append(n).append("</instance>\n")
                out.append("        </interface>\n")
            }
            out.append("    </hal>")
        }
        if (out.isEmpty()) return ""
        return "<manifest version=\"1.0\" type=\"device\">\n$out\n</manifest>\n"
    }

    /** the fragment body of [missingHealthBlocks] without the `<manifest>` wrapper, for a monolithic manifest (API 28 and older). */
    fun missingHealthBlocksForMonolithic(firmware: String, live: String): String {
        val fragment = missingHealthBlocks(firmware, live)
        if (fragment.isBlank()) return ""
        val start = fragment.indexOf('\n') + 1
        val end = fragment.lastIndexOf("</manifest>")
        if (end <= start) return ""
        return fragment.substring(start, end).trimEnd() + "\n"
    }
}
