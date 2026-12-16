package app.aemu.importer

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * NeoEmu read mode, stage 3 (2026-12-16): boot preparation from the stored image.
 *
 * Stage 2 keeps a verified GSI image at `<vm>/readmode/system.img` but still completes the import
 * by extracting the whole tree, so the guest boots exactly as before. This stage connects that
 * stored image to the boot path: before [app.aemu.core.TreeFixer.fixup] runs (GuestVm.doBoot),
 * the files TreeFixer and the early boot read or patch are materialised from the image into the
 * guest tree — but only the ones that are missing. Existing files are never overwritten (TreeFixer
 * patches and engine files must survive), and files sanitize() parked in `system/.aemu-parked`
 * are never resurrected. A machine without a stored image is a silent no-op, and every failure
 * here only logs and lets the boot continue with the existing tree (the fallback), so a broken
 * stored image cannot make a previously bootable machine unbootable.
 *
 * What this is not: a sparse tree that boots from the image alone. The guest processes still open
 * real host files under `root/` (see the design doc), so libraries and apps that were never
 * extracted are still absent. Materialising the boot-essential set below repairs a tree whose
 * config/framework/apex files went missing and proves the image-to-tree path on real hardware;
 * serving every guest open from the image would need the shim to intercept open/stat/mmap/execve,
 * which is a separate, much larger change.
 */
internal object ReadModeBootPrep {

    data class Result(
        val present: Boolean,
        val materialized: Int = 0,
        val alreadyThere: Int = 0,
        val parkedKeptAside: Int = 0,
        val failed: Int = 0,
        val layout: String? = null,
    )

    /** Single files TreeFixer / early boot read or patch, as guest paths. Missing ones are restored. */
    private val ESSENTIAL_FILES = listOf(
        "system/build.prop",
        "system/bin/linker64",
        "system/bin/linker",
        "system/bin/app_process64",
        "system/bin/app_process32",
        "system/bin/sh",
        "system/etc/ld.config.txt",
        "system/etc/ld.config.64.txt",
        "system/etc/ld.config.32.txt",
        "system/etc/hosts",
        "system/etc/resolv.conf",
        "system/framework/framework.jar",
        "system/framework/services.jar",
        "system/framework/ext.jar",
    )

    /**
     * Directories TreeFixer scans (vintf manifests, permissions, init rc, sysconfig) plus the
     * payloads it unpacks or loads by name (framework jars, APEX modules). One level, files and
     * links only, optionally filtered by extension. Library directories are deliberately absent:
     * they are most of the image, and a parked HAL must stay parked.
     */
    private val ESSENTIAL_DIRS: List<Pair<String, Set<String>?>> = listOf(
        "system/etc" to setOf("xml", "txt", "conf", "prop", "rc"),
        "system/etc/vintf" to null,
        "system/etc/vintf/manifest" to null,
        "system/etc/permissions" to null,
        "system/etc/init" to null,
        "system/etc/sysconfig" to null,
        "system/framework" to setOf("jar"),
        "system/apex" to setOf("apex", "capex"),
    )

    /**
     * Prepare [root] from `<vmDir>/readmode/system.img` if one is stored. Never throws: a missing
     * image is a no-op and any other failure logs and returns, leaving the existing tree to boot.
     */
    fun prepare(vmDir: File, root: File, log: (String) -> Unit): Result {
        val image = File(vmDir, "readmode/system.img")
        if (!image.isFile || image.length() == 0L) return Result(present = false)
        val tree = runCatching { ReadModeTree.open(image) }.getOrNull()
        if (tree == null) {
            log("read mode: stored image is not a readable ext4/EROFS system image, continuing with the existing tree")
            return Result(present = true, failed = 1)
        }
        return tree.use { prepare(it, root, log) }
    }

    /** The same preparation over an already-open [tree]; split out so tests can drive a fake image. */
    internal fun prepare(tree: ReadModeTree, root: File, log: (String) -> Unit): Result {
        // Layout, mirroring Importer.importImageRaw: a system-as-root partition carries init and a
        // system/ folder at its top level and lands in the guest root as-is; a classic GSI image is
        // the /system partition itself and lands under root/system/.
        val systemAsRoot = tree.lookup("init") != null &&
            tree.lookup("system")?.isDir == true &&
            (tree.lookup("system/build.prop") != null || tree.lookup("system/framework")?.isDir == true)
        val classic = !systemAsRoot && tree.lookup("build.prop") != null
        if (!systemAsRoot && !classic) {
            log("read mode: stored image has no system build.prop, continuing with the existing tree")
            return Result(present = true, failed = 1)
        }
        val layout = if (systemAsRoot) "system-as-root" else "classic"
        val overlayRoot = if (systemAsRoot) root else File(root, "system")
        fun imagePath(guestPath: String): String? = when {
            systemAsRoot -> guestPath
            guestPath.startsWith("system/") -> guestPath.removePrefix("system/")
            else -> null
        }

        var materialized = 0
        var alreadyThere = 0
        var parked = 0
        var failed = 0

        fun restore(guestPath: String) {
            val rel = imagePath(guestPath) ?: return
            val dest = File(root, guestPath)
            // sanitize() parked this file on purpose (vendor HALs and the like): restoring it
            // would undo the import-time fix, so a parked file stays parked.
            if (File(root, "system/.aemu-parked/" + guestPath.replace('/', '#')).exists()) { parked++; return }
            if (Files.exists(dest.toPath(), LinkOption.NOFOLLOW_LINKS)) { alreadyThere++; return }
            val entry = runCatching { tree.lookup(rel) }.getOrNull() ?: return
            if (entry.isDir) return
            val made = runCatching { tree.materialize(rel, overlayRoot) }.getOrNull()
            if (made != null && Files.exists(dest.toPath(), LinkOption.NOFOLLOW_LINKS)) materialized++ else failed++
        }

        ESSENTIAL_FILES.forEach(::restore)
        for ((guestDir, extensions) in ESSENTIAL_DIRS) {
            val imageDir = imagePath(guestDir) ?: continue
            val names = runCatching { tree.list(imageDir) }.getOrDefault(emptyList())
            for (name in names) {
                if (name.isEmpty() || name.contains('/') || name == "." || name == "..") continue
                if (extensions != null && name.substringAfterLast('.', "").lowercase() !in extensions) continue
                restore("$guestDir/$name")
            }
        }

        if (materialized > 0 || failed > 0) {
            log(
                "read mode: boot prep materialized $materialized file(s) from readmode/system.img " +
                    "($layout, $alreadyThere already there, $parked parked kept aside" +
                    (if (failed > 0) ", $failed failed" else "") + ")",
            )
        } else {
            log("read mode: boot prep found the tree complete ($layout, $alreadyThere essential file(s) already there, $parked parked kept aside)")
        }
        return Result(true, materialized, alreadyThere, parked, failed, layout)
    }
}
