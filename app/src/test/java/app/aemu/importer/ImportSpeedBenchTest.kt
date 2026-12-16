package app.aemu.importer

import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.zip.ZipEntry

/**
 * The measurement behind the import speed-up of NeoEmu 1.0.4-neo, as a test so that the numbers can be reproduced:
 *
 *     ./gradlew :app:testDebugUnitTest --tests 'app.aemu.importer.ImportSpeedBenchTest'
 *
 * It measures two things, each against the code path the branch replaced:
 *
 *  1. [unpackingTheCompressedPartitionImages] - the decode of a firmware's compressed partition images, once as main did
 *     it (one image after the other, on the importing thread) and once through [UnpackPool] (the decode-ahead the branch
 *     adds). The archive, the data and the decoder are the same in both; only the number of threads decoding differs.
 *  2. [thePathCheckPerFileVersusPerFolder] - [FirmwareContainers.destination], which is called for every file written into
 *     the guest tree: the two `canonicalPath` calls per file that main made, against the one answer per folder this branch
 *     keeps.
 *
 * Measured on the JVM, with the Java decoders (no libaemuarc, which is what a phone uses): the absolute numbers are not a
 * phone's, the ratio between the two shapes is what the change is about. Nothing here is asserted on the clock - a test
 * that fails on a slow machine teaches nothing - only on the bytes that came out.
 */
class ImportSpeedBenchTest {

    companion object {
        private const val MEMBERS = 3
        private const val MEMBER_BYTES = 48 shl 20        // 48 MiB of decoded image per member
        private lateinit var dir: File
        private lateinit var zipFile: File

        @BeforeClass @JvmStatic fun buildArchive() {
            // under the module's build dir: /tmp of a CI container can be a 128 MB tmpfs, and an unpacked image is bigger
            dir = File("build/import-bench").apply { deleteRecursively(); mkdirs() }
            zipFile = File(dir, "fw.zip")
            // firmware images are half compressible data, half padding: a tile with both keeps deflate honest
            val tile = ByteArray(1 shl 20)
            val rnd = java.util.Random(20261215)
            for (i in tile.indices) tile[i] = if ((i / 4096) % 3 == 0) rnd.nextInt().toByte() else ((i % 251) xor (i / 512)).toByte()
            org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream(zipFile.outputStream()).use { out ->
                for (m in 0 until MEMBERS) {
                    val e = org.apache.commons.compress.archivers.zip.ZipArchiveEntry(
                        when (m) { 0 -> "system.img"; 1 -> "vendor.img"; else -> "product.img" })
                    e.method = ZipEntry.DEFLATED
                    out.putArchiveEntry(e)
                    var left = MEMBER_BYTES
                    while (left > 0) { out.write(tile); left -= tile.size }
                    out.closeArchiveEntry()
                }
            }
            println("[bench] archive ${zipFile.length() shr 20} MB compressed, $MEMBERS members x ${MEMBER_BYTES shr 20} MB decoded")
        }

        @AfterClass @JvmStatic fun cleanUp() { dir.deleteRecursively() }

        /** One member of the bench archive: where its compressed bytes start and what they are packed with. */
        private class Member(val name: String, val offset: Long, val compressed: Long, val method: Int)

        private fun entries(): List<Member> =
            FileChannel.open(zipFile.toPath(), StandardOpenOption.READ).use { ch ->
                org.apache.commons.compress.archivers.zip.ZipFile.builder().setSeekableByteChannel(ch).get().use { zip ->
                    zip.entries.toList().map { e ->
                        zip.getRawInputStream(e).close()      // fills dataOffset
                        Member(e.name, e.dataOffset, e.compressedSize, e.method)
                    }
                }
            }
    }

    /** Decodes every member through its byte range, counting the bytes: the CPU part of an unpack, no disk. */
    private fun decodeCounted(offset: Long, compressed: Long, method: Int): Long {
        FileChannel.open(zipFile.toPath(), StandardOpenOption.READ).use { ch ->
            val range = ChannelSource(ch, offset, compressed)
            val input = ImportIo.entryDecoded(method, ImportIo.stream(range))!!
            val buffer = ByteArray(1 shl 20)
            var n = 0L
            while (true) {
                val r = input.read(buffer)
                if (r < 0) break
                n += r
            }
            return n
        }
    }

    /** The same, written to a file the way [Importer] spills a member. */
    private fun decodeToFile(offset: Long, compressed: Long, method: Int, out: File): Long {
        FileChannel.open(zipFile.toPath(), StandardOpenOption.READ).use { ch ->
            val range = ChannelSource(ch, offset, compressed)
            val input = ImportIo.entryDecoded(method, ImportIo.stream(range))!!
            val buffer = ByteArray(1 shl 20)
            out.outputStream().buffered(1 shl 18).use { o ->
                var n = 0L
                while (true) {
                    val r = input.read(buffer)
                    if (r < 0) break
                    o.write(buffer, 0, r)
                    n += r
                }
                return n
            }
        }
    }

    @Test fun unpackingTheCompressedPartitionImages() {
        val members = entries()
        val expected = MEMBERS.toLong() * MEMBER_BYTES
        fun mbPerSec(bytes: Long, ms: Long) = if (ms <= 0) 0.0 else (bytes / 1048576.0) / (ms / 1000.0)

        var seqBytes = 0L
        var parBytes = 0L
        val seqTimes = ArrayList<Long>()
        val parTimes = ArrayList<Long>()
        val seqFileTimes = ArrayList<Long>()
        val parFileTimes = ArrayList<Long>()

        repeat(5) { round ->
            // main's shape: one member after the other, on this thread
            val t0 = System.nanoTime()
            seqBytes = members.sumOf { m -> decodeCounted(m.offset, m.compressed, m.method) }
            seqTimes.add((System.nanoTime() - t0) / 1_000_000)

            // this branch's shape: the same decodes, on the pool's threads
            val t1 = System.nanoTime()
            val pool = UnpackPool(UnpackPool.workers())
            try {
                for (m in members) pool.submit(m.name) { decodeCounted(m.offset, m.compressed, m.method) }
                parBytes = members.sumOf { m -> pool.take(m.name) as Long }
            } finally { pool.close() }
            parTimes.add((System.nanoTime() - t1) / 1_000_000)

            // the same two shapes writing the decoded image to disk (what an import really does)
            val t2 = System.nanoTime()
            for (m in members) decodeToFile(m.offset, m.compressed, m.method, File(dir, "seq-${m.name}"))
            seqFileTimes.add((System.nanoTime() - t2) / 1_000_000)
            val t3 = System.nanoTime()
            val pool2 = UnpackPool(UnpackPool.workers())
            try {
                for (m in members) pool2.submit(m.name) { decodeToFile(m.offset, m.compressed, m.method, File(dir, "par-${m.name}")) }
                for (m in members) pool2.take(m.name)
            } finally { pool2.close() }
            parFileTimes.add((System.nanoTime() - t3) / 1_000_000)
            println("[bench] round ${round + 1}: decode ${seqTimes.last()} ms sequential / ${parTimes.last()} ms parallel; " +
                "to disk ${seqFileTimes.last()} ms sequential / ${parFileTimes.last()} ms parallel (${UnpackPool.workers()} workers)")
        }

        assertEquals(expected, seqBytes)
        assertEquals(expected, parBytes)
        fun median(t: List<Long>) = t.sorted()[t.size / 2]
        val seq = median(seqTimes)
        val par = median(parTimes)
        val seqBest = seqTimes.min()
        val parBest = parTimes.min()
        println("[bench] decoded ${seqBytes shr 20} MB, CPU only: sequential $seq ms median (${"%.0f".format(mbPerSec(seqBytes, seq))} MB/s), " +
            "parallel $par ms median (${"%.0f".format(mbPerSec(parBytes, par))} MB/s), speed-up ${"%.2f".format(seq.toDouble() / par)}x")
        println("[bench] same, best of ${seqTimes.size}: sequential $seqBest ms, parallel $parBest ms, " +
            "speed-up ${"%.2f".format(seqBest.toDouble() / parBest)}x")
        // writing the unpacked image out is measured too, but this container's disk stalls for seconds at a time (the same
        // write took 0.4 s and 6 s in two rounds), so only the best round means anything here
        println("[bench] decoded ${seqBytes shr 20} MB to disk: sequential ${seqFileTimes.min()} ms best, " +
            "parallel ${parFileTimes.min()} ms best (noisy: a shared overlay filesystem)")
        assertTrue(seqBytes > 0 && parBytes > 0)
    }

    /**
     * [FirmwareContainers.destination] for every file of a tree. [before] is what main did: canonicalPath of the root and of
     * the folder, per file. [after] is the branch: the root is resolved once for the import and each folder once.
     */
    @Test fun thePathCheckPerFileVersusPerFolder() {
        val root = Files.createTempDirectory("neoemu-pathbench").toFile()
        try {
            val folders = (0 until 60).map { d -> File(root, "system/app/package$d/lib/arm64").apply { mkdirs() } }
            val paths = folders.flatMap { f -> (0 until 100).map { n -> f.relativeTo(root).path + "/library$n.so" } }
            fun before(root: File, relative: String): File {
                val file = File(root, relative)
                val parent = file.parentFile!!
                val rootReal = root.canonicalPath
                val real = parent.canonicalPath
                require(real == rootReal || real.startsWith(rootReal + File.separator))
                return file
            }
            val beforeTimes = ArrayList<Long>()
            val afterTimes = ArrayList<Long>()
            repeat(3) {
                val t0 = System.nanoTime()
                for (p in paths) before(root, p)
                beforeTimes.add((System.nanoTime() - t0) / 1_000_000)
                FirmwareContainers.resetGuestTree(root)
                val t1 = System.nanoTime()
                for (p in paths) FirmwareContainers.destination(root, p)
                afterTimes.add((System.nanoTime() - t1) / 1_000_000)
                println("[bench] path check ${paths.size} files in ${folders.size} folders: before ${beforeTimes.last()} ms, " +
                    "after ${afterTimes.last()} ms")
            }
            val b = beforeTimes.min()
            val a = afterTimes.min()
            println("[bench] path check: ${paths.size} files, before $b ms best, after $a ms best, ${"%.1f".format(b.toDouble() / a)}x fewer")
            // the answers must be the identical file either way
            FirmwareContainers.resetGuestTree(root)
            for (p in paths) assertEquals(before(root, p).absolutePath, FirmwareContainers.destination(root, p).absolutePath)
        } finally { root.deleteRecursively() }
    }


    /**
     * [ChannelSource] reads from several threads at once: the shape parallel file extraction makes (every worker reads
     * its file out of the one partition image). [locked] is what the source did before - position + read under a lock
     * on the channel, so the workers queued; the branch reads positionally, which a FileChannel allows concurrently.
     * The bytes must be identical either way; the times are printed, not asserted.
     */
    @Test fun parallelReadsOfOneImageVersusTheLockedChannel() {
        val image = File(dir, "image.img")
        val tile = ByteArray(1 shl 20)
        val rnd = java.util.Random(20261215)
        for (i in tile.indices) tile[i] = (rnd.nextInt() and 0xff).toByte()
        image.outputStream().buffered(1 shl 18).use { o -> repeat(96) { o.write(tile) } }
        val threads = UnpackPool.workers().coerceAtLeast(2)
        val readsPerThread = 24
        val chunk = 1 shl 18
        fun run(locked: Boolean): Pair<Long, Long> {
            FileChannel.open(image.toPath(), StandardOpenOption.READ).use { ch ->
                val src = ChannelSource(ch)
                val sums = LongArray(threads)
                val t0 = System.nanoTime()
                val workers = (0 until threads).map { t ->
                    Thread {
                        val buf = ByteArray(chunk)
                        var sum = 0L
                        for (r in 0 until readsPerThread) {
                            val at = ((t * readsPerThread + r) % 96).toLong() * (1 shl 20) + (r % 4) * chunk
                            if (locked) {
                                synchronized(ch) {
                                    ch.position(at)
                                    val bb = java.nio.ByteBuffer.wrap(buf)
                                    while (bb.hasRemaining()) if (ch.read(bb) < 0) break
                                }
                            } else {
                                src.read(at, java.nio.ByteBuffer.wrap(buf))
                            }
                            for (b in buf) sum += b.toInt() and 0xff
                        }
                        sums[t] = sum
                    }.apply { start() }
                }
                workers.forEach { it.join() }
                return sums.sum() to (System.nanoTime() - t0) / 1_000_000
            }
        }
        val lockedTimes = ArrayList<Long>()
        val freeTimes = ArrayList<Long>()
        var lockedSum = 0L
        var freeSum = 0L
        repeat(3) {
            run(true).also { lockedSum = it.first; lockedTimes.add(it.second) }
            run(false).also { freeSum = it.first; freeTimes.add(it.second) }
            println("[bench] parallel image reads ($threads threads): locked channel ${lockedTimes.last()} ms, " +
                "positional ${freeTimes.last()} ms")
        }
        assertEquals(lockedSum, freeSum)
        println("[bench] parallel image reads, best of ${lockedTimes.size}: locked ${lockedTimes.min()} ms, " +
            "positional ${freeTimes.min()} ms")
        image.delete()
    }
}
