package app.aemu.importer

import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * NeoEmu read mode, stage 2 (2026-12-16): for a single GSI image (.img / .img.xz) the image is kept
 * as one file and its metadata (build.prop) is read in place through [ReadModeTree], instead of
 * trusting the file name. Boot preparation from the image alone is stage 3 of the design
 * (~/workspace/your_files/neoemu-read-mode-design.md); until then a verified image still completes
 * through the existing extraction, so the machine boots exactly as before and the stored image is
 * what stage 3 will read. Any failure here returns null and the caller falls back to importing the
 * original file the existing way. Cancellation is not a failure: it propagates.
 */
internal object ReadModeImport {
    /** A single GSI image candidate: .img or .img.xz that is not another partition by name. */
    fun isEligible(name: String): Boolean {
        val base = name.replace('\\', '/').substringAfterLast('/')
        val lower = base.lowercase()
        if (!lower.endsWith(".img") && !lower.endsWith(".img.xz")) return false
        if (PartitionNames.isBoot(base) || PartitionNames.isVendor(base) || PartitionNames.isOem(base) ||
            PartitionNames.isRecovery(base) || PartitionNames.isSuper(base) || PartitionNames.extraMount(base) != null
        ) return false
        return true
    }

    fun isXz(name: String): Boolean = name.lowercase().endsWith(".img.xz")

    /** The build.prop locations a GSI image carries: classic /system, or system-as-root one level down. */
    private val BUILD_PROP_PATHS = listOf("build.prop", "system/build.prop", "system/system/build.prop")

    /** Metadata read from the image itself; null when it is not a readable ext4/EROFS system image. */
    fun verify(image: File): Map<String, String>? {
        if (!image.isFile || image.length() == 0L) return null
        val tree = runCatching { ReadModeTree.open(image) }.getOrNull() ?: return null
        tree.use { t ->
            for (path in BUILD_PROP_PATHS) {
                val bytes = runCatching { t.readBytes(path, 1024 * 1024) }.getOrNull() ?: continue
                val props = parseBuildProp(String(bytes, Charsets.UTF_8))
                if (props.isNotEmpty()) return props
            }
        }
        return null
    }

    fun parseBuildProp(text: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (line in text.lineSequence()) {
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#")) continue
            val eq = t.indexOf('=')
            if (eq <= 0) continue
            out[t.substring(0, eq).trim()] = t.substring(eq + 1).trim()
        }
        return out
    }

    /**
     * Copy (or xz-decompress) [input] into [dest] atomically: a .part file renamed on success, removed
     * on any failure, so a half-written image is never mistaken for a stored one. [onBytes] reports the
     * stored size so far. Throws IOException("cancelled") when [cancelled] turns true.
     */
    fun store(input: InputStream, xz: Boolean, dest: File, cancelled: () -> Boolean, onBytes: (Long) -> Unit = {}) {
        dest.parentFile?.mkdirs()
        val part = File(dest.parentFile, dest.name + ".part")
        try {
            val src = if (xz) ImageCodecs.open(ImageCodecs.Codec.XZ, input) else input
            src.use { s ->
                part.outputStream().buffered(1 shl 20).use { out ->
                    val buf = ByteArray(1 shl 20)
                    var total = 0L
                    while (true) {
                        if (cancelled()) throw IOException("cancelled")
                        val n = s.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        out.write(buf, 0, n)
                        total += n
                        onBytes(total)
                    }
                }
            }
            if (part.length() == 0L) throw IOException("read mode: stored image is empty")
            if (!part.renameTo(dest)) {
                part.copyTo(dest, overwrite = true)
                part.delete()
            }
        } catch (t: Throwable) {
            part.delete()
            throw t
        }
    }

    /** One-line metadata summary for the import log; only keys that identify the build. */
    fun describe(props: Map<String, String>): String {
        val keys = listOf(
            "ro.build.version.release", "ro.build.version.sdk", "ro.build.id",
            "ro.product.brand", "ro.product.model", "ro.system.build.id",
        )
        return keys.mapNotNull { k -> props[k]?.takeIf { it.isNotEmpty() }?.let { "$k=$it" } }
            .joinToString(" ").ifEmpty { "build.prop without identity keys" }
    }
}
