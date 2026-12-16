/* NeoEmu, 2026-12-15: Samsung One UI compatibility for the Galaxy S10-S22 and Note20 generations. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

/**
 * Pure recognition rules shared by the Samsung fixes in [TreeFixer], [PropImports] and the CSC importer.
 *
 * The generations in scope are the whole S10, S20, S21 and S22 families (base / + / Ultra / FE / 5G)
 * and the Note20 / Note20 Ultra, Korean SM-G97xN / SM-G98xN / SM-G99xN / SM-S90xN / SM-N98xN included,
 * Exynos and Snapdragon alike. The Note20 is the S20 generation in a Note body (Exynos 990 / Snapdragon
 * 865+, One UI 2.5 on Android 10 to One UI 5.1 on Android 13), so it hits the same CSC/OMC, TEE and VINTF
 * walls; the fixes themselves are gated on generic Samsung detection (brand / manufacturer / SM- model),
 * not on [seriesOf], so they already applied to it. Nothing here
 * keys off one model: the fixes are about what every One UI firmware of Android 9-16 does when its
 * CSC/OMC partition, its secure world and its board HAL declarations are not there, which is the same
 * wall the S9 and A21s logs showed. Keeping the rules in one tested place stops each call site from
 * growing its own S9-only spelling list again.
 */
object SamsungCompat {

    enum class Series(val label: String, val apiRange: IntRange) {
        S10("Galaxy S10", 28..31),
        S20("Galaxy S20", 29..33),
        S21("Galaxy S21", 30..35),
        S22("Galaxy S22", 31..36),
        // S20 generation: Android 10 (One UI 2.5) to Android 13 (One UI 5.1)
        NOTE20("Galaxy Note20", 29..33),
    }

    /** Model numbers of the families, any region/carrier suffix (SM-G973N, SM-G988U1, SM-S908N, SM-N986N, ...). */
    private val MODEL = Regex(
        // G770 = S10 Lite, G780/G781 = S20 FE: the FE/Lite members sit outside the main number block.
        // N980/N981 = Note20 (LTE/5G), N985/N986 = Note20 Ultra (LTE/5G); N97x is the Note10, not matched.
        """(?i)^SM-(G97[0-9]|G770|G98[0-9]|G78[01]|G99[0-9]|S90[0-9]|N98[0156])[A-Z0-9]*$"""
    )

    /** Board codenames of the same families (Exynos and Snapdragon spellings). */
    private val CODENAMES = mapOf(
        // S10 / S10+ / S10e / S10 5G / S10 Lite
        "beyond0" to Series.S10, "beyond1" to Series.S10, "beyond2" to Series.S10,
        "beyondx" to Series.S10, "beyond0lte" to Series.S10, "beyond1lte" to Series.S10,
        "beyond2lte" to Series.S10, "r5q" to Series.S10,
        // S20 / S20+ / S20 Ultra / S20 FE
        "x1s" to Series.S20, "y2s" to Series.S20, "z3s" to Series.S20, "r8s" to Series.S20,
        "x1q" to Series.S20, "y2q" to Series.S20, "z3q" to Series.S20, "r8q" to Series.S20,
        // S21 / S21+ / S21 Ultra / S21 FE
        "o1s" to Series.S21, "t2s" to Series.S21, "p3s" to Series.S21, "r9s" to Series.S21,
        "o1q" to Series.S21, "t2q" to Series.S21, "p3q" to Series.S21, "r9q" to Series.S21,
        // S22 / S22+ / S22 Ultra
        "r0s" to Series.S22, "g0s" to Series.S22, "b0s" to Series.S22,
        "r0q" to Series.S22, "g0q" to Series.S22, "b0q" to Series.S22,
        // Note20 / Note20 Ultra (Exynos c1s/c2s, Snapdragon c1q/c2q)
        "c1s" to Series.NOTE20, "c2s" to Series.NOTE20,
        "c1q" to Series.NOTE20, "c2q" to Series.NOTE20,
    )

    /** The S10-S22 / Note20 family [model] or [device] belongs to, or null for anything else. */
    fun seriesOf(model: String?, device: String? = null): Series? {
        val m = model?.trim().orEmpty()
        MODEL.matchEntire(m)?.let { hit ->
            return when (val block = hit.groupValues[1].uppercase()) {
                "G770" -> Series.S10
                "G780", "G781" -> Series.S20
                else -> when (block.take(3)) {
                    "G97" -> Series.S10
                    "G98" -> Series.S20
                    "G99" -> Series.S21
                    "N98" -> Series.NOTE20
                    else -> Series.S22
                }
            }
        }
        return CODENAMES[device?.trim()?.lowercase()] ?: CODENAMES[m.lowercase()]
    }

    /**
     * A keymaster/gatekeeper/KeyMint service program that talks to a secure world the guest does not
     * have: Samsung's TEEGRIS host (".samsung"), Qualcomm's QSEE one ("-qti" / ".qti"), a Trustonic
     * "_tee" one, on HIDL (keymaster@4.0, gatekeeper@1.0) and AIDL (keymint-service, gatekeeper-service)
     * spellings alike. The plain passthrough hosts ("...@3.0-service", "...@1.0-service") are NOT
     * matched: with the board module set aside they make the software implementation themselves.
     */
    private val TEE_SECURITY_SERVICE = Regex(
        """^android\.hardware\.(keymaster|gatekeeper)(@[0-9.]+)?(?:[_-]tee-service(?:\..*)?|-service[.-](?:samsung|qti|tee|amlogic)(?:\..*)?)$""" +
            """|^android\.hardware\.security\.keymint(@[0-9.]+-service(?:\..*)?|-service(?:[.-].+)?)$""" +
            """|^(?:vendor\.samsung\.hardware\.(?:security\.)?(?:keymaster|gatekeeper|keymint)|vendor\.qti\.hardware\.security\.(?:keymaster|gatekeeper|keymint))(?:@[0-9.]+)?-service(?:[.-].*)?$"""
    )

    fun isTeeSecurityService(programName: String): Boolean = TEE_SECURITY_SERVICE.matches(programName)

    /** The HAL package a TEE security service registers, for dropping its declaration with it. */
    fun teeSecurityPackage(programName: String): String? = when {
        "keymint" in programName -> "android.hardware.security.keymint"
        "gatekeeper" in programName -> "android.hardware.gatekeeper"
        "keymaster" in programName -> "android.hardware.keymaster"
        else -> null
    }

    /**
     * Where One UI looks for its CSC/OMC identity, oldest first. Android 9 keeps /system/csc; from
     * Android 10 the OMC tree lives in the prism/optics partitions (and a product/omc copy), keyed by
     * sales code. Seeding only /system/csc left the S20+ generations with an empty sales code again.
     */
    val CSC_DIRS = listOf(
        "system/csc",
        "product/omc/KOO",
        "system/product/omc/KOO",
        "prism/omc/KOO",
        "optics/omc/KOO",
        "odm/omc/KOO",
        "system/omc/KOO",
    )

    /** Partitions whose presence means the matching [CSC_DIRS] entry is a place the firmware reads. */
    fun cscDirWanted(dir: String, partitionExists: (String) -> Boolean): Boolean {
        if (dir == "system/csc") return true
        val partition = dir.substringBefore('/')
        // system/product is the product partition inside a system image, not a partition of its own
        return partitionExists(partition) || (dir.startsWith("system/product/") && partitionExists("system"))
    }

    /**
     * Boot-loader / CSC properties Samsung framework code reads before anything can supply them here.
     * An empty value is not harmless: SystemServiceRegistry parses some of these numerically in its
     * class initializer (S9 log, NumberFormatException for ""), and the OMC-era names are read by the
     * S20+ generations instead of the CSC-era ones. Neutral Korean-open defaults, only for keys
     * neither the settings nor the firmware define.
     */
    fun bootDefaults(firmware: Map<String, String>): LinkedHashMap<String, String> = linkedMapOf(
        "ro.boot.hwversion" to "1",
        "ro.boot.hwc" to "GL",
        "ro.boot.product.hardware.sku" to (firmware["ro.product.device"] ?: firmware["ro.product.system.device"] ?: "samsung"),
        "ro.csc.sales_code" to "KOO",
        "ro.csc.country_code" to "KOREA",
        "ro.csc.countryiso_code" to "KR",
        "persist.sys.sales_code" to "KOO",
        "persist.sys.csc.sales_code" to "KOO",
        "ro.omc.sales_code" to "KOO",
        "ro.csc.omc_code" to "KOO",
        "ro.boot.sales_code" to "KOO",
        "ro.boot.csc.sales_code" to "KOO",
        "persist.sys.omc.sales_code" to "KOO",
        "ro.omc.country_code" to "KOREA",
        "ro.omc.countryiso_code" to "KR",
        "ro.build.changelist" to (firmware["ro.build.changelist"] ?: "0"),
    )
}
