package app.aemu.importer

import java.io.File
import app.aemu.archive.ArcStreams
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.zip.ZipArchiveInputStream
import org.apache.commons.compress.compressors.CompressorStreamFactory

/**
 * Samsung CSC (Consumer Software Customization) packages: the carrier / country defaults that live in
 * /system/csc (customer.xml, others.xml, sales_code.dat, ...). Samsung firmware reads them at boot and in several
 * system services; with no real CSC the importer only has an empty stub.
 *
 * Odin ships it as `GT-xxxx-CSC-<code>.tar.md5` holding `csc.rfs`, a small FAT volume with `csc.zip` inside; the
 * zip carries the files of the system/csc folder plus a few carrier apps and libraries. Only the data under system/csc is taken: the
 * carrier apps are bundled extras, and customer.xml may name an input method among them that would then be missing.
 * Content-first: a zip, a (compressed) tar, a FAT image, or any nesting of those is understood whatever its name.
 */
internal object CscPackage {
    private const val MAX_FILE = 4L shl 20
    private const val MAX_TOTAL = 32L shl 20
    private const val MAX_FILES = 256
    private const val MAX_NESTED = 160L shl 20

    private val CONTAINER_EXT = Regex("(?i).*\\.(rfs|img|zip|tar|md5|bin|ext4|gz|xz|bz2|tgz|7z)$")
    // A CSC container is named CSC_* / HOME_CSC_* (or CSC.*), or carries Odin's older middle form GT-xxxx-CSC-<code>.tar.md5: the
    // CSC version code inside a PDA name (AP_G960NKSU1CSC2, BL_G960NKSU1CSC2, ...) also contains "CSC" and must not match, or the
    // whole Odin AP/BL tar is swallowed as a CSC package and the import ends with no system partition. That is why the middle form
    // needs a separator on both sides of the word, which a PDA version code never has.
    private val CSC_WORD = Regex("(?i)^(home_)?csc(_|\\.)")
    /** Fixed for NeoEmu (2026-12-15): Odin's `GT-I5500-CSC-SERJJ2.tar.md5` (the CSC package of the first Galaxy firmwares) was not
     * recognised, so its system/csc (customer.xml, sales_code.dat) was never imported and the guest ran with the empty CSC stub.
     * The package name is the only thing that says so: the volume inside is `csc.rfs` or a zip whose entries say nothing. */
    private val CSC_MIDDLE = Regex("(?i)(^|[-_.])csc([-_.]|$)")
    private val SAFE_NAME = Regex("[A-Za-z0-9._+-]+")
    private val KNOWN = setOf("customer.xml", "others.xml", "sales_code.dat", "contents.db", "isnew_csc.txt", "feature.xml", "cscfeature.xml")

    /** A package or image whose file name says CSC ("GT-I5500-CSC-SERJJ2.tar.md5", "csc.rfs", "CSC_SER.zip"). */
    fun isCscContainer(base: String) = CONTAINER_EXT.matches(base) && (CSC_WORD.containsMatchIn(base) || CSC_MIDDLE.containsMatchIn(base))

    /**
     * "system/csc/customer.xml", "csc/customer.xml" or a bare "customer.xml" -> "system/csc/customer.xml";
     * the OMC-era spellings keep their partition: "prism/omc/KOO/etc/customer.xml" stays itself, and a bare
     * "omc/KOO/..." (a CSC tar of the S20+ generations) lands in product/omc, where One UI reads it when the
     * prism/optics partitions were not imported. Anything else null.
     */
    fun target(path: String): String? {
        val parts = path.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty() || parts.any { it == ".." || !SAFE_NAME.matches(it) }) return null
        val lower = parts.map { it.lowercase() }
        // OMC tree of Android 10+ Samsung firmware, in whichever partition carries it
        val omcAt = lower.indexOf("omc")
        if (omcAt >= 0) {
            val head = lower.take(omcAt)
            val partition = when {
                head.isEmpty() -> "product"
                head.size == 1 && head[0] in setOf("product", "prism", "optics", "odm", "system") -> head[0]
                head == listOf("system", "product") -> "system/product"
                else -> return null
            }
            val rest = parts.drop(omcAt + 1)
            if (rest.isEmpty()) return null
            val fixed = rest.dropLast(1) + rest.last().let { if (it.lowercase() in KNOWN) it.lowercase() else it }
            return "$partition/omc/" + fixed.joinToString("/")
        }
        val i = lower.indexOfFirst { it == "csc" }
        val rest = when {
            i == 0 || (i == 1 && lower[0] == "system") -> parts.drop(i + 1)
            parts.size == 1 && lower[0] in KNOWN -> parts
            else -> return null
        }
        if (rest.isEmpty()) return null
        val fixed = rest.dropLast(1) + rest.last().let { if (it.lowercase() in KNOWN) it.lowercase() else it }
        return "system/csc/" + fixed.joinToString("/")
    }

    /**
     * The CSC files of [input] as target path -> bytes. [scratch] receives temporary copies that the caller deletes.
     * Fails when nothing that looks like CSC data (customer.xml or sales_code.dat) is found.
     */
    fun read(input: InputStream, name: String, scratch: File): Map<String, ByteArray> {
        val sink = Sink()
        collect(input, name, scratch, 0, sink)
        require(sink.files.keys.any {
            it.endsWith("/customer.xml") || it.endsWith("/sales_code.dat") || it.endsWith("/cscfeature.xml")
        }) {
            "No CSC data (customer.xml, sales_code.dat) found in this file"
        }
        return sink.files
    }

    private class Sink {
        val files = LinkedHashMap<String, ByteArray>()
        private var total = 0L
        fun put(key: String, s: InputStream) {
            val b = s.readNBytesLimited(MAX_FILE)
            check(files.size < MAX_FILES && total + b.size <= MAX_TOTAL) { "CSC package is too large" }
            total += b.size
            files[key] = b
        }
    }

    private fun InputStream.readNBytesLimited(limit: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16384)
        while (true) {
            val n = read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > limit) throw IOException("CSC file is larger than ${limit shr 20} MB")
        }
        return out.toByteArray()
    }

    private class NoClose(s: InputStream) : FilterInputStream(s) { override fun close() {} }

    private fun collect(input: InputStream, name: String, scratch: File, depth: Int, sink: Sink) {
        require(depth <= 5) { "Too many nested archives" }
        val src = input.buffered(65536)
        src.mark(512)
        val head = ByteArray(512)
        var count = 0
        while (count < head.size) { val n = src.read(head, count, head.size - count); if (n < 0) break; count += n }
        src.reset()
        val h = head.copyOf(count)
        fun magic(offset: Int, value: String) = count >= offset + value.length &&
            String(h, offset, value.length, Charsets.ISO_8859_1) == value
        val lower = name.lowercase()
        if (magic(0, "PK\u0003\u0004")) {
            ZipArchiveInputStream(src).use { zip ->
                while (true) {
                    val e = zip.nextZipEntry ?: break
                    if (e.isDirectory) continue
                    val t = target(e.name)
                    if (t != null) sink.put(t, NoClose(zip))
                    else if (isCscContainer(e.name.substringAfterLast('/'))) collect(NoClose(zip), e.name.substringAfterLast('/'), scratch, depth + 1, sink)
                }
            }
            return
        }
        val compressed = runCatching { CompressorStreamFactory.detect(src) }.getOrNull()
        if (compressed != null) {
            ArcStreams.byName(compressed, src).use {
                collect(it, lower.substringBeforeLast('.', lower), scratch, depth + 1, sink)
            }
            return
        }
        if (magic(257, "ustar") || lower.endsWith(".tar") || lower.endsWith(".tar.md5")) {
            TarArchiveInputStream(src).use { tar ->
                while (true) {
                    val e = tar.nextTarEntry ?: break
                    if (!e.isFile) continue
                    val base = PartitionNames.stripOdinMd5(e.name.substringAfterLast('/'))
                    val t = target(e.name)
                    if (t != null) sink.put(t, NoClose(tar))
                    // a CSC tar of the first Samsung Androids names its volume cache.rfs, with nothing about CSC in the name
                    else if (isCscContainer(base) || base.endsWith(".rfs", true)) collect(NoClose(tar), base, scratch, depth + 1, sink)
                }
            }
            return
        }
        // Samsung XSR raw flash dump (cache.rfs of the I5700 Spica and its generation): the FAT volume is inside it
        val xsr = app.aemu.importer.tools.FirmwareToolset.isXsrDump(h)
        if (xsr || FatReader.probe(h)) {
            var img = Files.createTempFile(scratch.toPath(), "csc-", ".img").toFile()
            var flat: File? = null
            try {
                img.outputStream().use { src.copyTo(it, 1 shl 16) }
                if (xsr) {
                    flat = app.aemu.importer.tools.FirmwareToolset.unwrapXsr(img, scratch) { }
                    img.delete(); img = flat
                }
                val fat = FatReader.open(img) ?: throw IOException("Not a FAT volume")
                fat.use {
                    for (e in it.files()) {
                        val base = e.path.substringAfterLast('/')
                        val t = target(e.path)
                        if (t != null && e.size <= MAX_FILE) {
                            val tmp = java.io.ByteArrayOutputStream()
                            it.copy(e, tmp, MAX_FILE)
                            sink.put(t, tmp.toByteArray().inputStream())
                        } else if (isCscContainer(base) && e.size in 1..MAX_NESTED) {
                            val nested = Files.createTempFile(scratch.toPath(), "csc-n-", ".bin").toFile()
                            try {
                                nested.outputStream().use { o -> it.copy(e, o) }
                                nested.inputStream().use { s -> collect(s, base, scratch, depth + 1, sink) }
                            } finally { nested.delete() }
                        }
                    }
                }
            } finally { img.delete(); flat?.delete() }
            return
        }
        throw IOException("Not a CSC package")
    }
}
