/* NeoEmu, 2026-12-11: the newest Android release this build prepares a guest for, in one place. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

/**
 * Android 18 ("Daifuku", API level 38) is the newest release a firmware may be imported and booted as. Its first beta
 * came out on 2026-12-03 (DP21.261120.006); while the beta runs, the platform reports the API level of the last
 * release with a minor number (37.2), which [app.aemu.importer.Analyzer] reads as 38 where the build names the coming
 * release (ro.build.version.release "18", codename "Daifuku"), and the final release reports 38.
 *
 * No kernel of its own exists for it yet: native/guest64/38 and assets/engines/n64-38 (the runner libaemu64_38.so, its
 * binder daemon and its per-release rules) are not built, so a firmware of 18 runs on the kernel of 17 - [NEWEST_KERNEL_API],
 * see [Kernel64.forApi]. What this object is for is the other half: the rules that stop at a release number. A cap of
 * 37 in one of them would quietly take the emulated hardware away from a firmware of 18 (Wi-Fi, the camera, the GPS
 * receiver), so they end at [NEWEST_API] instead: a release newer than the newest one known runs with the newest rules
 * that exist, never with none.
 */
object AndroidRelease {
    /** The newest release with emulated-hardware rules of its own: Android 18 (API level 38). */
    const val NEWEST_API = 38
    /** The same release by name, for a log line or a warning. */
    const val NEWEST_NAME = "Android 18"
    /** The newest release a kernel exists for: Android 17 (API level 37). A newer one runs on it. */
    const val NEWEST_KERNEL_API = 37

    /** True for a release newer than the newest one this build knows (a preview of the next one, a renumbered build). */
    fun isNewerThanKnown(api: Int): Boolean = api > NEWEST_API

    /** The release whose rules a firmware of [api] gets: itself up to [NEWEST_API], [NEWEST_API] for anything newer. */
    fun newestRules(api: Int): Int = if (api > NEWEST_API) NEWEST_API else api

    /**
     * The kernel (see [Kernel64]) a firmware of [api] runs on: its own where one exists, never newer than
     * [NEWEST_KERNEL_API] - a release newer than every kernel runs on the newest one.
     */
    fun kernelApi(api: Int): Int = if (api > NEWEST_KERNEL_API) NEWEST_KERNEL_API else api
}
