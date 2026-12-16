package app.aemu.importer

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile

/**
 * Сборка system.img из блочной OTA (system.new.dat + system.transfer.list, Android 5.0+).
 * В полных OTA встречаются только команды new/zero/erase — их и поддерживаем.
 * Результат — разреженный файл (дыры не занимают место на диске).
 */
object TransferList {
    private const val BLOCK = 4096
    private const val MAX_BLOCKS = 16L * 1024 * 1024 // 64 GiB of 4 KiB blocks

    private val DATA_NAME = Regex("(?i)(?:.*/)?([a-z0-9_]+)\\.new\\.dat(?:\\.(br|xz|lzma|gz|zst|lz4|bz2))?(?:\\.(\\d+))?")

    fun isDataName(name: String) = DATA_NAME.matches(name)

    fun dataIndex(name: String): Int = DATA_NAME.matchEntire(name)?.groupValues?.get(3)?.toIntOrNull() ?: -1

    fun dataCodec(name: String): String? = when (DATA_NAME.matchEntire(name)?.groupValues?.get(2)?.lowercase()) {
        "br" -> "br"
        "xz" -> "xz"
        "lzma" -> "lzma"
        "gz" -> "gz"
        "zst" -> "zstd"
        "lz4" -> "lz4-framed"
        "bz2" -> "bzip2"
        else -> null
    }

    fun openData(parts: List<InputStream>, codec: String?): InputStream {
        val joined: InputStream = if (parts.size == 1) parts[0]
            else java.io.SequenceInputStream(java.util.Collections.enumeration(parts))
        return if (codec == null) joined else app.aemu.archive.ArcStreams.byName(codec, joined)
    }

    /**
     * [progress] is called with (blocks written from the data stream, blocks the list writes in total) as the
     * image is built, and [cancelled] is polled between chunks. NeoEmu (2026-12-16): a multi-GB
     * system.new.dat.br (UN1CA One UI 9 port, 6.7 GB zip) decompresses for minutes on one thread, and this
     * loop reported nothing and never looked at the cancel flag, so the import screen sat on a static
     * "building system.img" line and the cancel button did nothing - it looked hung.
     */
    fun build(list: String, data: InputStream, out: File,
              progress: (doneBlocks: Long, totalBlocks: Long) -> Unit = { _, _ -> },
              cancelled: () -> Boolean = { false }) {
        val lines = list.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.size < 2) throw IOException("transfer.list: missing header")
        val version = lines[0].toIntOrNull() ?: throw IOException("transfer.list: no version")
        val totalBlocks = lines[1].toLongOrNull() ?: throw IOException("transfer.list: bad block count")
        // a partition image is at most tens of GB; an unbounded count overflows setLength into a bogus file
        if (totalBlocks < 0 || totalBlocks > MAX_BLOCKS) throw IOException("transfer.list: bad block count $totalBlocks")
        val cmdStart = if (version >= 2) 4 else 2
        val cmds = lines.drop(cmdStart).map { it.split(Regex("\\s+")).filter { t -> t.isNotEmpty() } }
        var imageBlocks = totalBlocks
        for (c in cmds) for (t in c) if (t.indexOf(',') > 0) {
            val v = t.split(',').mapNotNull { it.toLongOrNull() }
            var i = 2
            while (i < v.size) { if (v[i] > imageBlocks) imageBlocks = v[i]; i += 2 }
            if (imageBlocks > MAX_BLOCKS) throw IOException("transfer.list: image too large")
        }
        // blocks the data stream has to deliver: the denominator for progress (zero/erase write nothing)
        var newBlocks = 0L
        for (c in cmds) if (c.firstOrNull() == "new" && c.size >= 2)
            for ((a, b) in ranges(c[1])) newBlocks += b - a
        var doneBlocks = 0L
        progress(0, newBlocks)
        RandomAccessFile(out, "rw").use { raf ->
            raf.setLength(0) // a leftover file from a cancelled build must not leak old bytes into zero ranges
            raf.setLength(imageBlocks * BLOCK)
            val buf = ByteArray(BLOCK * 1024)
            val longs = java.nio.ByteBuffer.wrap(buf).asLongBuffer()
            for (parts in cmds) {
                if (parts.isEmpty()) continue
                when (parts[0]) {
                    "new" -> {
                        if (parts.size < 2) throw IOException("transfer.list: malformed new command")
                        for ((a, b) in ranges(parts[1])) {
                        var blk = a
                        while (blk < b) {
                            if (cancelled()) throw IOException("cancelled")
                            val n = minOf(1024L, b - blk).toInt()
                            readFully(data, buf, n * BLOCK)
                            // zero blocks stay holes in the sparse file. The scan compares 8 bytes at a time:
                            // the old byte-at-a-time Kotlin loop walked every byte of a multi-GB image (twice,
                            // once as the run start and once as the run end) on the import thread.
                            fun isZero(block: Int): Boolean {
                                val from = block * (BLOCK / 8)
                                for (j in from until from + BLOCK / 8) if (longs.get(j) != 0L) return false
                                return true
                            }
                            var k = 0
                            while (k < n) {
                                if (isZero(k)) { k++; continue }
                                var e = k + 1
                                while (e < n && !isZero(e)) e++
                                raf.seek((blk + k) * BLOCK)
                                raf.write(buf, k * BLOCK, (e - k) * BLOCK)
                                k = e
                            }
                            blk += n
                            doneBlocks += n
                            progress(doneBlocks, newBlocks)
                        }
                    }
                    }
                    "zero", "erase" -> {
                        // holes are already zero, but a zero/erase after a "new" over the same range must
                        // actually clear what was written, in command order
                        if (parts.size >= 2) for ((a, b) in ranges(parts[1])) {
                            if (cancelled()) throw IOException("cancelled")
                            val zeros = ByteArray(BLOCK * 256)
                            var blk = a
                            while (blk < b) {
                                val n = minOf(256L, b - blk).toInt()
                                raf.seek(blk * BLOCK); raf.write(zeros, 0, n * BLOCK); blk += n
                            }
                        }
                    }
                    "move", "bsdiff", "imgdiff", "stash", "free" -> throw IOException("this is an incremental OTA, a full firmware is required")
                    else -> throw IOException("transfer.list: unknown command \"${parts[0]}\"")
                }
            }
        }
    }

    private fun ranges(s: String): List<Pair<Long, Long>> {
        val v = s.split(',').map { it.toLongOrNull() ?: throw IOException("transfer.list: invalid rangeset") }
        if (v.isEmpty() || v[0] < 0 || v[0] > Int.MAX_VALUE || v.size != v[0].toInt() + 1 || v[0] % 2L != 0L)
            throw IOException("transfer.list: invalid rangeset")
        val out = ArrayList<Pair<Long, Long>>()
        var i = 1
        while (i + 1 < v.size) {
            val a = v[i]; val b = v[i + 1]
            if (a < 0 || b < a || b > MAX_BLOCKS) throw IOException("transfer.list: invalid range $a,$b")
            out.add(a to b); i += 2
        }
        return out
    }

    private fun readFully(i: InputStream, b: ByteArray, n: Int) {
        var off = 0
        while (off < n) {
            val k = i.read(b, off, n - off)
            if (k <= 0) throw IOException("system.new.dat is truncated: it has less data than the transfer list writes")
            off += k
        }
    }
}
