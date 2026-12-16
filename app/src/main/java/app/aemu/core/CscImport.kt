package app.aemu.core

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import app.aemu.importer.CscPackage
import java.io.File
import java.nio.file.Files

/**
 * Samsung CSC data (/system/csc on Android 9, the OMC tree in prism/optics/product from Android 10:
 * customer.xml, others.xml, sales_code.dat, cscfeature.xml, ...), see [CscPackage]. Used by the
 * firmware importer (automatically, when a CSC package is found in the firmware and build.prop says Samsung) and by
 * the VM settings (a CSC file picked by hand). Never touches anything outside the CSC/OMC directories.
 */
internal object CscImport {
    /**
     * build.prop names Samsung as the manufacturer or brand, in whichever partition carries it
     * (S20+ put the identity in product/vendor, system/build.prop alone no longer says it).
     * A tree without any build.prop is not treated as Samsung.
     */
    fun isSamsung(root: File): Boolean = listOf(
        "system/build.prop", "system/system/build.prop", "product/build.prop", "system/product/build.prop",
        "vendor/build.prop", "system/vendor/build.prop", "system_ext/build.prop", "odm/etc/build.prop",
    ).any { rel ->
        runCatching {
            File(root, rel).useLines { lines ->
                lines.any { l ->
                    val s = l.trim()
                    (s.startsWith("ro.product.manufacturer=") || s.startsWith("ro.product.brand=") ||
                        s.startsWith("ro.product.vendor.manufacturer=") || s.startsWith("ro.product.product.manufacturer=")) &&
                        s.substringAfter('=').trim().equals("samsung", true)
                }
            }
        }.getOrDefault(false)
    }

    /** A real CSC/OMC is in place: a sales_code.dat or cscfeature.xml the app did not seed itself. */
    fun present(root: File): Boolean = SamsungCompat.CSC_DIRS.any { dir ->
        File(root, "$dir/sales_code.dat").isFile || File(root, "$dir/cscfeature.xml").isFile ||
            File(root, "$dir/etc/cscfeature.xml").isFile
    }

    /** The directories a CSC/OMC file may land in (see [CscPackage.target]). */
    private val BASES = listOf("system/csc", "product/omc", "system/product/omc", "prism/omc", "optics/omc", "odm/omc", "system/omc")

    /** Writes [files] (target path -> bytes, under a CSC/OMC directory) into [root]; returns how many were written. */
    fun apply(root: File, files: Map<String, ByteArray>): Int {
        val bases = BASES.map { File(root, it).canonicalPath }
        var written = 0
        for ((path, bytes) in files) {
            val f = File(root, path)
            if (bases.none { f.canonicalPath.startsWith(it + File.separator) }) continue
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".aemu-tmp")
            tmp.writeBytes(bytes)
            Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            f.setReadable(true, false)
            written++
        }
        for (rel in BASES) {
            var d: File? = File(root, rel)
            while (d != null && d != root) { d.setReadable(true, false); d.setExecutable(true, false); d = d.parentFile }
        }
        return written
    }

    /** Settings import into an existing Samsung VM: [uri] is a CSC package (tar.md5, zip, csc.rfs, ...). */
    fun install(ctx: Context, id: String, uri: Uri) {
        VmStorageLease(ctx.filesDir).use { lease ->
            lease.acquire()
            GuestStorageWriters.requireIdle(ctx)
            val paths = VmPaths(ctx, id)
            val old = ImageStore.get(ctx, id) ?: error("VM no longer exists")
            require(isSamsung(paths.root)) { "CSC is only imported into Samsung firmware" }
            val name = ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            } ?: "csc.tar.md5"
            val scratch = File(ctx.cacheDir, "csc-import-${System.nanoTime()}").apply { mkdirs() }
            try {
                val files = (ctx.contentResolver.openInputStream(uri) ?: error("Cannot open the CSC file")).use {
                    CscPackage.read(it, name, scratch)
                }
                apply(paths.root, files)
                ImageStore.save(ctx, old.copy(sizeBytes = ImageStore.du(paths.dir)))
            } finally { scratch.deleteRecursively() }
        }
    }
}
