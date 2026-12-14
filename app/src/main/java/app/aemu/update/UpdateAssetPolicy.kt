package app.aemu.update

/** Sunset modification, 2026-10-02: never cross-install distribution variants.
 * Modified for AEmulator Plus, 2026-10-04: single package, app.aemu.plus; no clone. GPL-3.0; see NOTICE.md.
 * Modified for NeoEmu, 2026-12-14: an update was not offered at all for a release whose APK was attached under another
 * name. The fork's own releases did that: v1.0.2-neo carries `NeoEmu-1.0.2-neo-app.aemu.plus.apk` (accepted) while
 * v1.0.1-neo carries `NeoEmu-1.0.1-neo.apk` (refused by the old rule, which demanded the "-app.aemu.plus.apk" suffix),
 * so "check for updates" answered "you have the latest version" for a phone that was a release behind. */
object UpdateAssetPolicy {
    const val PACKAGE = "app.aemu.plus"

    /** an APK of another distribution (the Sunset build, a clone) — never installed over this one */
    private val otherVariant = Regex("-app\\.aemu([a-z0-9_.]*)\\.apk$", RegexOption.IGNORE_CASE)

    fun matches(name: String, applicationId: String): Boolean {
        if (applicationId != PACKAGE) return false
        val lower = name.trim().lowercase()
        if (!lower.endsWith(".apk")) return false
        if (lower.endsWith("-$PACKAGE.apk")) return true
        // "…-app.aemu.apk" / "…-app.aemu.clone.apk" and the like belong to another variant
        if (otherVariant.containsMatchIn(lower)) return false
        // any other .apk of the release: the download checks the package id of the file itself before it is installed
        return true
    }
}
