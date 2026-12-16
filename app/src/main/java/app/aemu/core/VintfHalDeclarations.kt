package app.aemu.core

/**
 * NeoEmu (2026-12-14, extended 2026-12-15). The VINTF declarations of the firmware's own HALs, rebuilt as a manifest
 * fragment after installNative64() put the engine's device manifest in place of the firmware's.
 *
 * Why: installNative64() puts the engine's device manifest (/vendor/etc/vintf/manifest.xml, engines/n64-<api>-own) in place
 * of the firmware's and keeps the firmware's copy in system/.aemu-parked. The engine's manifest lists the HALs the engine
 * serves and its own health declaration; a vendor's health HAL (Samsung's One UI: vendor.samsung.hardware.health@1.0
 * ISehHealth/sehhealth) is not among them. Android 10's libhidl asks hwservicemanager for the transport of a descriptor
 * BEFORE it asks for the service: with no entry in the device manifest the transport is EMPTY and getService() answers null
 * without a lookup ("getTransport: Cannot find entry ... in either framework or device manifest"), so system_server's
 * BatteryService (One UI: instances [sehhealth, backup]) finds neither instance, throws NoSuchElementException from onStart
 * and zygote follows it down (exit 137, boot loop).
 *
 * **The rule that a fragment has to obey (2026-12-15).** hwservicemanager assembles the device manifest itself
 * (VintfObject::fetchDeviceHalManifest): the monolithic /vendor/etc/vintf/manifest.xml, then every file of
 * /vendor/etc/vintf/manifest/ on top of it. A fragment that declares a HAL whose MAJOR version the manifest already
 * declares is not merged but refused - libvintf's HalManifest::shouldAdd() answers false, HalGroup::addAllHals() logs
 * "HAL \"...\" has a conflict.", addDirectoryManifests() returns UNKNOWN_ERROR, and fetchDeviceHalManifest() returns an
 * error: **the device manifest is then the empty one**, and every HAL lookup in the tree fails - not only the one the
 * fragment named. That is exactly what 1.0.4-neo did with its plain `android.hardware.health@2.0` block against the
 * engine's own `android.hardware.health@2.0` entry: composer@2.1 (SurfaceFlinger: "failed to get hwcomposer service",
 * SIGABRT, fb0 all zeros = black screen), keymaster@3.0 (keystore: "Check failed: device", SIGABRT, 12 restarts, code
 * 134), audio, bluetooth, power, memtrack - everything - answered "Cannot find entry ... in either framework or device
 * manifest."
 *
 * So the declarations the tree has lost are put back under libvintf's own rules:
 *  - a MAJOR version the live manifest does not declare at all: a plain `<hal>` block, as before;
 *  - a MAJOR version it does declare (the health case of the S9): one `<hal ... override="true">` block that carries the
 *    instance set of BOTH sides - the instances the live manifest declares (so overriding loses nothing) and the ones the
 *    fragment adds - because an override replaces the declaration instead of being merged into it.
 *
 * It is pure text work (no Android API) so that it is unit-tested.
 */
object VintfHalDeclarations {

    private val halBlock = Regex("<hal\\b[^>]*>.*?</hal>", RegexOption.DOT_MATCHES_ALL)
    private val nameTag = Regex("<name>\\s*([^<\\s]+)\\s*</name>")
    private val versionTag = Regex("<version>\\s*([^<\\s]+)\\s*</version>")
    private val transportTag = Regex("<transport\\b[^>]*>.*?</transport>", RegexOption.DOT_MATCHES_ALL)
    private val interfaceBlock = Regex("<interface\\b[^>]*>.*?</interface>", RegexOption.DOT_MATCHES_ALL)
    private val instanceTag = Regex("<instance>\\s*([^<\\s]+)\\s*</instance>")
    private val formatAttr = Regex("format\\s*=\\s*\"([^\"]+)\"")

    /** one `<hal>` of a device manifest, as far as a declaration needs it. */
    data class Hal(
        val pkg: String,
        val version: String,
        /** the whole `<transport ...>...</transport>` element, so that `arch="32+64"` survives */
        val transport: String,
        /** interface name to the instance names it declares, in manifest order */
        val interfaces: List<Pair<String, List<String>>>,
        /** `hidl` (the default of the schema) or `aidl` */
        val format: String = "hidl",
    ) {
        /** `2.1` -> `2`: what libvintf compares when it decides whether a fragment is in conflict */
        val major: String get() = version.substringBefore('.')

        val minor: Int get() = version.substringAfter('.', "0").toIntOrNull() ?: 0

        val instances: Set<Pair<String, String>>
            get() = interfaces.flatMap { (iface, names) -> names.map { iface to it } }.toSet()
    }

    /** the `<hal>` blocks of [manifestText] (a device manifest or a fragment), one [Hal] per block that parses. */
    fun parse(manifestText: String): List<Hal> = halBlock.findAll(manifestText).mapNotNull { m ->
        val block = m.value
        val pkg = nameTag.find(block)?.groupValues?.get(1) ?: return@mapNotNull null
        val format = formatAttr.find(m.value.substringBefore('>'))?.groupValues?.get(1) ?: "hidl"
        // AIDL declarations (Android 12+ Samsung health) may carry no <version> at all, only fqnames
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
        Hal(pkg, version, transport, allInterfaces, format)
    }.toList()

    /**
     * True when [pkg] is the firmware's own health HAL: android.hardware.health (the vendor's healthd-derived HAL) or a
     * vendor's own health package (vendor.samsung.hardware.health, vendor.qti.hardware.health, ...). Anything else that merely
     * has "health" in its name (android.hardware.health.storage, a fitness app's service) is left out.
     */
    fun isHealthPackage(pkg: String): Boolean =
        pkg == "android.hardware.health" || pkg.endsWith(".hardware.health") || pkg.endsWith(".hardware.health.storage")

    /**
     * The packages this object may declare: the ones a boot of the engine's tree depends on (and that system_server asks
     * for by name) and whose declaration the engine's manifest can lose when it replaces the firmware's. Everything else a firmware declares stays out - a HAL
     * that is declared but never registers is waited for without end.
     */
    fun isRestorablePackage(pkg: String): Boolean =
        isHealthPackage(pkg) || pkg == "android.hardware.graphics.composer" || pkg == "android.hardware.keymaster" ||
            pkg == "android.hardware.memtrack"

    /**
     * The declarations of [firmware] that [live] does not have, as text for a /vendor/etc/vintf/manifest/ fragment, or ""
     * when the tree already declares everything. [wanted] decides which packages may be declared (default: the
     * boot-critical ones this object knows, see [isRestorablePackage]).
     *
     * A package the live manifest declares at another MAJOR version, and a package an earlier start already added to the
     * fragment, are skipped: what a firmware has that is not a restorable HAL is never touched.
     */
    fun missingBlocks(firmware: String, live: String, wanted: (String) -> Boolean = ::isRestorablePackage): String {
        val body = blocks(firmware, live, wanted)
        if (body.isBlank()) return ""
        return "<manifest version=\"1.0\" type=\"device\">\n$body</manifest>\n"
    }

    /** the fragment body of [missingBlocks] without the `<manifest>` wrapper, for a monolithic manifest (API 28 and older). */
    fun missingBlocksForMonolithic(firmware: String, live: String, wanted: (String) -> Boolean = ::isRestorablePackage): String =
        blocks(firmware, live, wanted)

    private fun blocks(firmware: String, live: String, wanted: (String) -> Boolean): String {
        val declared = parse(firmware).filter { wanted(it.pkg) }
        if (declared.isEmpty()) return ""
        val existing = parse(live)
        // One major version per package, decided before anything is written:
        //  - the tree declares the package: only a major version it has can be declared (a second major version of one
        //    package is a HAL of another service, and declaring one that never registers makes its clients wait);
        //  - it has none: the lowest major version the firmware declares, which is the one a vendor's own service of that
        //    release registers (Samsung's keymaster service serves 3.0, not the 4.0 library next to it).
        val chosen = LinkedHashMap<String, String>()
        for (pkg in declared.map { it.pkg }.distinct()) {
            val fwMajors = declared.filter { it.pkg == pkg }.map { it.major }.distinct()
            val liveMajors = existing.filter { it.pkg == pkg }.map { it.major }.distinct()
            val take = if (liveMajors.isEmpty()) fwMajors.minByOrNull { it.toIntOrNull() ?: 0 } else fwMajors.firstOrNull { it in liveMajors }
            if (take != null) chosen[pkg] = take
        }
        val out = StringBuilder()
        val written = HashSet<Pair<String, String>>()
        for (hal in declared) {
            if (chosen[hal.pkg] != hal.major) continue
            if (!written.add(hal.pkg to hal.major)) continue
            val sameMajor = declared.filter { it.pkg == hal.pkg && it.major == hal.major }
            val wantedInstances = LinkedHashMap<String, LinkedHashSet<String>>()
            for (h in sameMajor) for ((iface, names) in h.interfaces) {
                wantedInstances.getOrPut(iface) { LinkedHashSet() }.addAll(names)
            }
            if (wantedInstances.isEmpty()) continue
            val liveSameMajor = existing.filter { it.pkg == hal.pkg && it.major == hal.major }
            if (liveSameMajor.isEmpty()) {
                // not declared at all: a plain block
                val version = highest(sameMajor.map { it.version })
                out.append(if (out.isEmpty()) "" else "\n")
                emit(out, hal.pkg, version, sameMajor.first().transport, wantedInstances, sameMajor.first().format, override = false)
                continue
            }
            // the tree declares this major version already: a plain block would void the WHOLE device manifest, so the
            // instances it has are carried over into an override block
            val known = liveSameMajor.flatMap { it.instances }.toSet()
            val added = LinkedHashMap<String, LinkedHashSet<String>>()
            for ((iface, names) in wantedInstances) {
                val keep = names.filter { (iface to it) !in known }
                if (keep.isNotEmpty()) added.getOrPut(iface) { LinkedHashSet() }.addAll(keep)
            }
            if (added.isEmpty()) continue
            val merged = LinkedHashMap<String, LinkedHashSet<String>>()
            for (h in liveSameMajor) for ((iface, names) in h.interfaces) {
                merged.getOrPut(iface) { LinkedHashSet() }.addAll(names)
            }
            for ((iface, names) in added) merged.getOrPut(iface) { LinkedHashSet() }.addAll(names)
            val version = highest(liveSameMajor.map { it.version } + sameMajor.map { it.version })
            out.append(if (out.isEmpty()) "" else "\n")
            emit(out, hal.pkg, version, liveSameMajor.first().transport, merged, liveSameMajor.first().format, override = true)
        }
        if (out.isEmpty()) return ""
        return "$out\n"
    }

    private fun emit(
        out: StringBuilder,
        pkg: String,
        version: String,
        transport: String,
        interfaces: Map<String, Set<String>>,
        format: String,
        override: Boolean,
    ) {
        out.append("    <hal format=\"").append(format).append('"')
        if (override) out.append(" override=\"true\"")
        out.append(">\n")
        out.append("        <name>").append(pkg).append("</name>\n")
        if (format == "aidl") {
            for ((iface, names) in interfaces) for (n in names)
                out.append("        <fqname>").append(iface).append('/').append(n).append("</fqname>\n")
        } else {
            out.append("        ").append(transport).append('\n')
            out.append("        <version>").append(version).append("</version>\n")
            for ((iface, names) in interfaces) {
                out.append("        <interface>\n")
                out.append("            <name>").append(iface).append("</name>\n")
                for (n in names) out.append("            <instance>").append(n).append("</instance>\n")
                out.append("        </interface>\n")
            }
        }
        out.append("    </hal>")
    }

    /** the highest version of one major version ("2.10" > "2.9"), the one a block declares */
    private fun highest(versions: List<String>): String = versions.maxByOrNull { v ->
        val parts = v.split('.')
        (parts.getOrNull(0)?.toIntOrNull() ?: 0).toLong() * 1_000_000_000 +
            (parts.getOrNull(1)?.toIntOrNull() ?: 0).toLong() * 10_000 +
            (parts.getOrNull(2)?.toIntOrNull() ?: 0)
    } ?: versions.first()
}
