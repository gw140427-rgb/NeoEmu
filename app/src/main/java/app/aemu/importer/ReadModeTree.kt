package app.aemu.importer

import java.io.File
import java.io.IOException
import java.io.OutputStream

/**
 * NeoEmu read mode (prototype, 2026-12-16): a partition image kept as one file and read in place
 * through [Ext4Reader]/[ErofsReader] instead of being extracted into a tree at import time.
 *
 * This is the minimal unit the design (~/workspace/your_files/neoemu-read-mode-design.md) builds on:
 * lookup / list / read straight from the image, and [materialize] to pull a single file into an
 * overlay directory only when something needs a real host file (TreeFixer patches, ELF loading).
 * The existing import path is untouched; nothing calls this yet.
 */
class ReadModeTree private constructor(
    private val backend: Backend,
    private val channel: java.nio.channels.FileChannel? = null,
) : java.io.Closeable {

    /** Releases the image file channel [open] took; the tree must not be used afterwards. */
    override fun close() {
        runCatching { channel?.close() }
    }

    // Not sealed: unit tests in another module implement this with fakes.
    interface Backend {
        fun lookup(path: String): Entry?
        fun list(path: String): List<String>
        fun copy(path: String, out: OutputStream): Boolean

        /** Every entry of the image; the real backends override with their readers' own walk. */
        fun walk(visitor: (String, Entry) -> Unit) {
            fun rec(dir: String) {
                for (name in list(dir)) {
                    val path = if (dir.isEmpty()) name else "$dir/$name"
                    val e = lookup(path) ?: continue
                    visitor(path, e)
                    if (e.isDir) rec(path)
                }
            }
            rec("")
        }
    }

    data class Entry(val path: String, val isDir: Boolean, val isLink: Boolean, val size: Long, val mode: Int, val linkTarget: String? = null)

    /** Normalise a guest path; rejects traversal outside the image. */
    fun clean(path: String): String {
        val parts = path.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.any { it == ".." }) throw IOException("read mode: path escapes image: $path")
        return parts.joinToString("/")
    }

    fun lookup(path: String): Entry? = backend.lookup(clean(path))

    fun list(path: String): List<String> = backend.list(clean(path))

    /** Every entry of the image, paths relative to the image root. */
    fun walk(visitor: (String, Entry) -> Unit) = backend.walk(visitor)

    /** Stream a file's bytes from the image without writing anything to disk. */
    fun copyTo(path: String, out: OutputStream): Boolean = backend.copy(clean(path), out)

    fun readBytes(path: String, maxBytes: Long = 64L * 1024 * 1024): ByteArray? {
        val e = lookup(path) ?: return null
        if (e.isDir || e.size > maxBytes) return null
        val buf = java.io.ByteArrayOutputStream()
        return if (copyTo(path, buf)) buf.toByteArray() else null
    }

    /**
     * Pull one file (or symlink) into [overlayRoot] at its guest path and return the host file.
     * Already-materialised files are returned as-is, so repeated boots only pay for new files.
     */
    fun materialize(path: String, overlayRoot: File): File? {
        val rel = clean(path)
        val entry = backend.lookup(rel) ?: return null
        val dest = File(overlayRoot, rel)
        if (entry.isDir) { dest.mkdirs(); return dest }
        if (dest.isFile && dest.length() == entry.size) return dest
        dest.parentFile?.mkdirs()
        if (entry.isLink) {
            val target = entry.linkTarget ?: return null
            if (dest.exists() || java.nio.file.Files.isSymbolicLink(dest.toPath())) dest.delete()
            java.nio.file.Files.createSymbolicLink(dest.toPath(), java.nio.file.Paths.get(target))
            return dest
        }
        val tmp = File(dest.parentFile, dest.name + ".part")
        tmp.outputStream().buffered().use { out ->
            if (!backend.copy(rel, out)) { tmp.delete(); return null }
        }
        if (!tmp.renameTo(dest)) { tmp.copyTo(dest, overwrite = true); tmp.delete() }
        if (entry.mode and 0x49 != 0) dest.setExecutable(true, false)
        return dest
    }

    companion object {
        /** Open an ext4 or EROFS image file for read-mode access; null when neither matches. */
        fun open(image: File): ReadModeTree? {
            val ch = java.io.RandomAccessFile(image, "r").channel
            val src = ChannelSource(ch)
            if (Ext4Reader.probe(src)) return ReadModeTree(Ext4Backend(Ext4Reader(src)), ch)
            if (runCatching { ErofsReader(src) }.isSuccess) return ReadModeTree(ErofsBackend(ErofsReader(src)), ch)
            ch.close()
            return null
        }

        internal fun of(backend: Backend) = ReadModeTree(backend)
    }

    private class Ext4Backend(private val r: Ext4Reader) : Backend {
        override fun lookup(path: String): Entry? = r.lookup(path)?.let {
            Entry(path, it.isDir, it.isLink, it.size, it.mode, if (it.isLink) runCatching { r.linkTarget(it) }.getOrNull() else null)
        }
        override fun list(path: String): List<String> {
            val n = r.lookup(path) ?: return emptyList()
            if (!n.isDir) return emptyList()
            return r.list(n).map { it.name }
        }
        override fun copy(path: String, out: OutputStream): Boolean {
            val n = r.lookup(path) ?: return false
            if (!n.isFile) return false
            r.copy(n, out); return true
        }
        override fun walk(visitor: (String, Entry) -> Unit) = r.walk { path, n ->
            visitor(path, Entry(path, n.isDir, n.isLink, n.size, n.mode,
                if (n.isLink) runCatching { r.linkTarget(n) }.getOrNull() else null))
        }
    }

    private class ErofsBackend(private val r: ErofsReader) : Backend {
        override fun lookup(path: String): Entry? = r.lookup(path)?.let {
            Entry(path, it.type == 3, it.type == 2, it.size, it.mode, it.target.ifEmpty { null })
        }
        override fun list(path: String): List<String> {
            val out = ArrayList<String>()
            r.walk { p, _ ->
                val parent = p.substringBeforeLast('/', "")
                if (parent == path) out.add(p.substringAfterLast('/'))
            }
            return out
        }
        override fun copy(path: String, out: OutputStream): Boolean {
            val n = r.lookup(path) ?: return false
            if (n.type != 1) return false
            r.copy(n, out); return true
        }
        override fun walk(visitor: (String, Entry) -> Unit) = r.walk { path, n ->
            visitor(path, Entry(path, n.type == 3, n.type == 2, n.size, n.mode, n.target.ifEmpty { null }))
        }
    }
}
