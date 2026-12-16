package app.aemu.importer

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * NeoEmu read mode, middle way (2026-12-16): a read-mode GSI import extracts only the boot-essential
 * set (see [isEssential]) and keeps the verified image at `readmode/system.img`; everything else is
 * pulled from the image on demand — the stage-3 boot prep materialises missing essentials before
 * every boot, and if a boot never completes, the next boot falls back to extracting the whole image
 * ([beforeBoot]) before TreeFixer runs. A boot that completes marks the sparse tree proven
 * ([markBooted]) and no fallback ever runs for it.
 *
 * State lives in `readmode/sparse.properties`: state=essential-only|essential-booted|full-fallback,
 * attempts=<boots started while essential-only>. No marker (every machine imported before this, and
 * every non-read-mode import) is a silent no-op everywhere here.
 */
internal object ReadModeSparse {

    /**
     * Is [guestPath] (a path in the guest tree, e.g. "system/bin/init" or a system-as-root "init.rc")
     * part of the boot-essential set a sparse import extracts up front? Everything outside /system
     * (the ramdisk top level) is essential. Inside /system the executables, libraries, framework,
     * APEX, config and the system apps are essential — the guest opens real files, so leaving any of
     * those in the image would break the boot, not just slow it. What stays in the image until asked
     * for is the payload a boot does not need: media, fonts, usr/share, tts/speech data, wallpapers.
     */
    fun isEssential(guestPath: String): Boolean {
        val p = guestPath.trim('/')
        if (p.isEmpty()) return true
        if (!p.startsWith("system/")) return true
        val rest = p.removePrefix("system/")
        if (!rest.contains('/')) return true // build.prop and the other top-level files of /system
        val top = rest.substringBefore('/')
        return top !in DEFERRED_DIRS
    }

    /** /system payloads deferred to on-demand materialisation / the full-extraction fallback. */
    private val DEFERRED_DIRS = setOf(
        "media", "fonts", "usr", "tts", "speech", "wallpaper", "sounds", "lost+found",
    )

    private fun marker(vmDir: File) = File(vmDir, "readmode/sparse.properties")

    data class State(val state: String, val attempts: Int)

    fun readState(vmDir: File): State? {
        val f = marker(vmDir)
        if (!f.isFile) return null
        val props = runCatching { ReadModeImport.parseBuildProp(f.readText()) }.getOrNull() ?: return null
        val state = props["state"]?.takeIf { it.isNotEmpty() } ?: return null
        return State(state, props["attempts"]?.toIntOrNull() ?: 0)
    }

    private fun writeState(vmDir: File, state: String, attempts: Int) {
        runCatching {
            val f = marker(vmDir)
            f.parentFile?.mkdirs()
            f.writeText("state=$state\nattempts=$attempts\n")
        }
    }

    /** Called by the import once the verified image is kept with the machine. */
    fun markImported(vmDir: File) = writeState(vmDir, "essential-only", 0)

    /** A completed boot proves the sparse tree; the full-extraction fallback is disarmed for good. */
    fun markBooted(vmDir: File) {
        val s = readState(vmDir) ?: return
        if (s.state == "essential-only") writeState(vmDir, "essential-booted", s.attempts)
    }

    /**
     * Before a boot of a sparse machine: the first attempt boots from the essential set as-is; if a
     * previous attempt never completed (attempts >= 1 and still essential-only), the whole image is
     * extracted into the tree first — the fallback — so a sparse tree that cannot boot repairs
     * itself instead of failing the same way forever. Never throws; a failed fallback only logs and
     * the boot continues with what is there.
     */
    fun beforeBoot(vmDir: File, root: File, log: (String) -> Unit) {
        val s = readState(vmDir) ?: return
        if (s.state != "essential-only") return
        if (s.attempts < 1) {
            writeState(vmDir, "essential-only", s.attempts + 1)
            log("read mode: sparse tree, first boot from the essential set (full-extraction fallback armed)")
            return
        }
        val image = File(vmDir, "readmode/system.img")
        if (!image.isFile || image.length() == 0L) {
            log("read mode: sparse tree did not boot and no stored image is kept, cannot fall back to full extraction")
            return
        }
        val tree = runCatching { ReadModeTree.open(image) }.getOrNull()
        if (tree == null) {
            log("read mode: sparse tree did not boot and the stored image is unreadable, cannot fall back to full extraction")
            return
        }
        val made = tree.use { fullMaterialize(it, root, log) }
        if (made >= 0) {
            writeState(vmDir, "full-fallback", s.attempts + 1)
            log("read mode: sparse tree did not boot, fell back to full extraction ($made file(s) pulled from readmode/system.img)")
        }
    }

    /**
     * Pull every file of the image that the tree does not already have (parked files stay parked,
     * existing files — TreeFixer patches included — are never overwritten). Returns how many files
     * were materialised, or -1 when the image layout is not recognised.
     */
    internal fun fullMaterialize(tree: ReadModeTree, root: File, log: (String) -> Unit): Int {
        val systemAsRoot = tree.lookup("init") != null &&
            tree.lookup("system")?.isDir == true &&
            (tree.lookup("system/build.prop") != null || tree.lookup("system/framework")?.isDir == true)
        val classic = !systemAsRoot && tree.lookup("build.prop") != null
        if (!systemAsRoot && !classic) {
            log("read mode: stored image has no system build.prop, full extraction skipped")
            return -1
        }
        val overlayRoot = if (systemAsRoot) root else File(root, "system")
        var made = 0
        var failed = 0
        tree.walk { path, entry ->
            if (entry.isDir || path.isEmpty()) return@walk
            val guestPath = if (systemAsRoot) path else "system/$path"
            if (File(root, "system/.aemu-parked/" + guestPath.replace('/', '#')).exists()) return@walk
            val dest = File(root, guestPath)
            if (Files.exists(dest.toPath(), LinkOption.NOFOLLOW_LINKS)) return@walk
            val ok = runCatching { tree.materialize(path, overlayRoot) }.getOrNull() != null &&
                Files.exists(dest.toPath(), LinkOption.NOFOLLOW_LINKS)
            if (ok) made++ else failed++
        }
        if (failed > 0) log("read mode: full extraction could not pull $failed file(s) from the stored image")
        return made
    }
}
