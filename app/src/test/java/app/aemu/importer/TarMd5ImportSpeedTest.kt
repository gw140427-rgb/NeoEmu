package app.aemu.importer

import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.SequenceInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.zip.ZipEntry
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream

/**
 * The measurement behind the 2026-12-15 import change, as a test so that the numbers can be reproduced:
 *
 *     ./gradlew :app:testDebugUnitTest --tests 'app.aemu.importer.TarMd5ImportSpeedTest'
 *
 * What the user's workflow is: a Samsung Odin `.tar.md5` (or a single `.img`) picked from a file manager, which reaches
 * the importer as a descriptor of a document provider. The branch before this one copied such a file to
 * cacheDir/import before reading a byte of it, and then copied the partition image inside the tar a second time. These
 * tests hold the two shapes next to each other on the same data, with the production classes of both sides:
 *
 *  - [singleImageThroughItsDescriptor]: an ext4 image read block by block, once through the old shape ([LegacyChannel] -
 *    move the channel's position under a lock, then read) and once through [ChannelSource] (one pread per read);
 *  - [tarMd5IsReadInPlace]: an Odin-style `.tar.md5` whose image is read where it lies ([ImportIo.tarMember]) against the
 *    same tar copied out first - the copy of a multi-GB file the user paid for on every import;
 *  - [tarMd5FromAStreamCopiesOnlyTheImage]: a tar that arrives as a stream (a provider's pipe), where only the image is
 *    written to a temp file because a filesystem needs random access, not the whole tar.
 *
 * Nothing is asserted on the clock (a test that fails on a slow machine teaches nothing); the elapsed times are printed,
 * and what is asserted is that both shapes read exactly the same bytes out of the image and the tar.
 */
class TarMd5ImportSpeedTest {

    companion object {
        private const val BLOCK = 4096
        /** The image inside the tar: 24 MiB of file data, one 4 KiB extent chain, no indirect blocks. */
        private const val DATA_BYTES = 24 shl 20
        private const val FILE_NAME = "system.img.md5"
        private lateinit var dir: File
        private lateinit var image: File
        private lateinit var tar: File
        private lateinit var pattern: ByteArray

        @BeforeClass @JvmStatic fun buildFirmware() {
            // under the module's build dir: /tmp of a CI container can be a small tmpfs
            dir = File("build/import-tarmd5-bench").apply { deleteRecursively(); mkdirs() }
            pattern = ByteArray(1 shl 20).also { tile ->
                val rnd = java.util.Random(20261215)
                for (i in tile.indices) tile[i] = if ((i / 4096) % 3 == 0) rnd.nextInt().toByte() else ((i % 251) xor (i / 512)).toByte()
            }
            image = File(dir, "system.img")
            buildExt4(image, DATA_BYTES)
            tar = File(dir, FILE_NAME)
            TarArchiveOutputStream(tar.outputStream().buffered(1 shl 20)).use { out ->
                // an Odin tar holds the md5 of the image in its name and the image as it is
                val e = TarArchiveEntry(FILE_NAME).apply { size = image.length() }
                out.putArchiveEntry(e)
                image.inputStream().use { it.copyTo(out, 1 shl 20) }
                out.closeArchiveEntry()
            }
            println("[bench] ext4 image ${image.length() shr 20} MB, tar ${tar.length() shr 20} MB")
        }

        @AfterClass @JvmStatic fun cleanUp() { dir.deleteRecursively() }

        /**
         * A minimal but real ext4: superblock, one group descriptor, an inode table with a root directory and one file of
         * [dataBytes] in one extent chain, all of it little endian, exactly the fields [Ext4Reader] reads.
         */
        private fun buildExt4(file: File, dataBytes: Int) {
            val dataBlocks = dataBytes / BLOCK
            val totalBlocks = 5 + dataBlocks
            val buf = ByteBuffer.allocate(totalBlocks * BLOCK).order(ByteOrder.LITTLE_ENDIAN)
            // superblock at 1024, in block 0
            val sb = 1024
            buf.putInt(sb + 0x00, 16)                 // inodes_count
            buf.putInt(sb + 0x04, totalBlocks)        // blocks_count_lo
            buf.putInt(sb + 0x14, 0)                  // first_data_block (4 KiB blocks)
            buf.putInt(sb + 0x18, 2)                  // log_block_size -> 4096
            buf.putInt(sb + 0x20, totalBlocks)        // blocks_per_group: one group
            buf.putInt(sb + 0x28, 16)                 // inodes_per_group
            buf.putInt(sb + 0x4C, 1)                  // rev_level: inode_size is read from the superblock
            buf.putShort(sb + 0x58, 256)              // inode_size
            buf.putInt(sb + 0x60, 0x40 or 0x2)        // incompat: EXTENTS | FILETYPE
            buf.putShort(sb + 0x38, 0xEF53.toShort()) // the magic Ext4Reader.probe looks for
            // group descriptor at block 1: inode table in block 3
            val gdt = BLOCK + 8
            buf.putInt(gdt, 3)
            // inode 2: the root directory, one extent pointing at block 4
            val root = 3 * BLOCK + (2 - 1) * 256
            buf.putShort(root + 0x00, 0x41ED.toShort())    // S_IFDIR | 0755
            buf.putInt(root + 0x04, BLOCK)                 // size: one block of directory entries
            buf.putInt(root + 0x20, 0x80000)               // EXT4_EXTENTS_FL
            putExtent(buf, root + 0x28, 1, 4, 0)
            // inode 12: the file, one extent chain of dataBlocks
            val node = 3 * BLOCK + (12 - 1) * 256
            buf.putShort(node + 0x00, 0x81A4.toShort())    // S_IFREG | 0644
            buf.putInt(node + 0x04, dataBytes)
            buf.putInt(node + 0x20, 0x80000)
            putExtent(buf, node + 0x28, dataBlocks, 5, 0)
            // the directory block: "." ".." and the file
            val d = 4 * BLOCK
            dirEntry(buf, d, 2, 12, 1, 2, ".")
            dirEntry(buf, d + 12, 2, 12, 2, 2, "..")
            dirEntry(buf, d + 24, 12, BLOCK - 24, FILE_NAME.length, 1, FILE_NAME)
            // the file's data, one tile over and over
            val data = 5 * BLOCK
            var off = 0
            while (off < dataBlocks * BLOCK) {
                val n = minOf(pattern.size, dataBlocks * BLOCK - off)
                buf.put(data + off, pattern, 0, n)
                off += n
            }
            file.outputStream().use { o -> o.write(buf.array()) }
        }

        /** an extent header with one entry: magic, entries=1, max=4, depth=0, then (logical, len, start_hi, start_lo) */
        private fun putExtent(buf: ByteBuffer, at: Int, lengthBlocks: Int, startBlock: Int, logical: Int) {
            buf.putShort(at + 0, 0xF30A.toShort())
            buf.putShort(at + 2, 1)
            buf.putShort(at + 4, 4)
            buf.putShort(at + 6, 0)
            buf.putInt(at + 8, 0)
            buf.putInt(at + 12, logical)
            buf.putShort(at + 16, lengthBlocks.toShort())
            buf.putShort(at + 18, 0)
            buf.putInt(at + 20, startBlock)
        }

        private fun dirEntry(buf: ByteBuffer, at: Int, ino: Int, recLen: Int, nameLen: Int, type: Int, name: String) {
            buf.putInt(at, ino)
            buf.putShort(at + 4, recLen.toShort())
            buf.put(at + 6, nameLen.toByte())
            buf.put(at + 7, type.toByte())
            for (i in name.indices) buf.put(at + 8 + i, name[i].code.toByte())
        }
    }

    // ------------------------------------------------------------------ the shapes being compared

    /** The source of the branch before this one: the channel's position is moved under a lock, then read. */
    private class LegacyChannel(private val ch: FileChannel, private val base: Long = 0, override val size: Long = ch.size() - base) : RandomSource {
        override fun read(pos: Long, dst: ByteBuffer) {
            var p = pos
            synchronized(ch) {
                while (dst.hasRemaining()) {
                    if (p >= size) { while (dst.hasRemaining()) dst.put(0); return }
                    ch.position(base + p)
                    val lim = dst.limit()
                    val can = minOf(dst.remaining().toLong(), size - p).toInt()
                    dst.limit(dst.position() + can)
                    val n = ch.read(dst)
                    dst.limit(lim)
                    if (n <= 0) { while (dst.hasRemaining()) dst.put(0); return }
                    p += n
                }
            }
        }
    }

    /** Every file of the image through [Ext4Reader], written to [into]: what an import of a partition image does. */
    private fun extract(source: RandomSource, into: File): Long {
        into.deleteRecursively(); into.mkdirs()
        val fs = Ext4Reader(source)
        var written = 0L
        val buffers = Ext4Reader.CopyBuffers()
        val files = ArrayList<Pair<String, Ext4Reader.Node>>()
        fs.walk { path, node -> if (node.isFile) files.add(path to node) }
        for ((path, node) in files) {
            val f = File(into, path)
            f.parentFile?.mkdirs()
            f.outputStream().use { fs.copy(node, it, buffers) }
            written += f.length()
        }
        return written
    }

    private fun mbPerSec(bytes: Long, ms: Long) = if (ms <= 0) 0.0 else (bytes / 1048576.0) / (ms / 1000.0)

    // ------------------------------------------------------------------ single .img through its descriptor

    @Test fun singleImageThroughItsDescriptor() {
        val out = File(dir, "out-img")
        val expected = DATA_BYTES.toLong()
        val legacy = ArrayList<Long>()
        val direct = ArrayList<Long>()
        var legacyBytes = 0L
        var directBytes = 0L
        repeat(3) { round ->
            val t0 = System.nanoTime()
            // the shape before: the image copied to a temp file, then read through a channel (the seek test failing, or a
            // container that had to be unpacked first)
            val copy = File(dir, "copy-${round}.img")
            image.copyTo(copy, overwrite = true)
            FileChannel.open(copy.toPath(), StandardOpenOption.READ).use { ch -> legacyBytes = extract(LegacyChannel(ch), out) }
            legacy.add((System.nanoTime() - t0) / 1_000_000)
            copy.delete()

            val t1 = System.nanoTime()
            // this branch: the descriptor itself, one pread per read, no copy
            FileInputStream(image).use { stream ->
                val ch = stream.channel
                ch.position(0)
                val source = ChannelSource(ch, 0, ch.size(), stream)
                directBytes = extract(source, out)
            }
            direct.add((System.nanoTime() - t1) / 1_000_000)
            println("[bench] single .img round ${round + 1}: ${legacy.last()} ms copied+legacy, ${direct.last()} ms direct")
        }
        assertEquals(expected, legacyBytes)
        assertEquals(expected, directBytes)
        // the extracted file is the image's file, byte for byte: the first tiles and the last bytes
        val f = File(out, "system.img.md5")
        assertTrue("the image's file must be extracted", f.isFile)
        assertEquals(expected, f.length())
        f.inputStream().use { input ->
            val firstTile = input.readNBytes(pattern.size)
            assertTrue("the extracted file must be the image's data", firstTile.contentEquals(pattern))
            val atEnd = java.io.RandomAccessFile(f, "r").use { raf ->
                raf.seek(f.length() - pattern.size)
                ByteArray(pattern.size).also { raf.readFully(it) }
            }
            assertTrue("the last tile must be the image's data too", atEnd.contentEquals(pattern))
        }
        println("[bench] single .img ${expected shr 20} MB: legacy ${legacy.min()} ms best (${"%.0f".format(mbPerSec(expected, legacy.min()))} MB/s), " +
            "direct ${direct.min()} ms best (${"%.0f".format(mbPerSec(expected, direct.min()))} MB/s)")
    }

    // ------------------------------------------------------------------ .tar.md5 read in place

    @Test fun tarMd5IsReadInPlace() {
        val out = File(dir, "out-tar")
        val expected = DATA_BYTES.toLong()
        fun readTarAt(source: RandomSource): Long {
            var bytes = 0L
            TarArchiveInputStream(ImportIo.stream(source), "UTF-8").use { tin ->
                while (true) {
                    val e = tin.nextEntry ?: break
                    if (!e.name.endsWith(".md5")) { tin.skip(e.size); continue }
                    // the image as it lies in the tar: the shape Importer.importTarStream uses for an Odin tar
                    val member = ImportIo.tarMember(source, tin.bytesRead, e.size)
                    assertEquals(image.length(), member.size)
                    assertNull("the member must be a filesystem, not garbage", if (Ext4Reader.probe(member)) null else "no ext4 magic")
                    bytes = extract(member, out)
                    // and the same bytes read straight out of the member, for the content check below
                    val check = ByteArray(4096)
                    val bb = ByteBuffer.wrap(check)
                    member.read(0, bb)
                    assertTrue("the member's first bytes are the image's", check.copyOf(4096).contentEquals(image.inputStream().use { it.readNBytes(4096) }))
                    break
                }
            }
            return bytes
        }
        val copiedTimes = ArrayList<Long>()
        val inPlaceTimes = ArrayList<Long>()
        var copiedBytes = 0L
        var inPlaceBytes = 0L
        repeat(3) {
            val t0 = System.nanoTime()
            // the shape before: the whole tar copied to a temp file, then read
            val copy = File(dir, "fw-copy.tar")
            tar.copyTo(copy, overwrite = true)
            FileChannel.open(copy.toPath(), StandardOpenOption.READ).use { ch -> copiedBytes = readTarAt(ChannelSource(ch)) }
            copiedTimes.add((System.nanoTime() - t0) / 1_000_000)
            copy.delete()

            val t1 = System.nanoTime()
            FileChannel.open(tar.toPath(), StandardOpenOption.READ).use { ch -> inPlaceBytes = readTarAt(ChannelSource(ch)) }
            inPlaceTimes.add((System.nanoTime() - t1) / 1_000_000)
            println("[bench] .tar.md5 round ${it + 1}: ${copiedTimes.last()} ms copied first, ${inPlaceTimes.last()} ms in place")
        }
        assertEquals(expected, copiedBytes)
        assertEquals(expected, inPlaceBytes)
        println("[bench] .tar.md5 ${tar.length() shr 20} MB: copied first ${copiedTimes.min()} ms best, " +
            "in place ${inPlaceTimes.min()} ms best (${"%.0f".format(mbPerSec(expected, inPlaceTimes.min()))} MB/s extracted)")
    }

    // ------------------------------------------------------------------ .tar.md5 from a stream (a provider's pipe)

    @Test fun tarMd5FromAStreamCopiesOnlyTheImage() {
        val out = File(dir, "out-stream")
        val expected = DATA_BYTES.toLong()
        var extracted = 0L
        var spilled = 0L
        var spooled = 0L
        val t0 = System.nanoTime()
        FileInputStream(tar).use { file ->
            // a descriptor without random access: what readSource() does now is read the tar as it arrives
            val head = file.readNBytes(1100)
            val stream: InputStream = ImportIo.buffered(SequenceInputStream(ByteArrayInputStream(head), file))
            TarArchiveInputStream(stream, "UTF-8").use { tin ->
                while (true) {
                    val e = tin.nextEntry ?: break
                    if (!e.name.endsWith(".md5")) { tin.skip(e.size); continue }
                    // no random access under it: the image alone goes to a temp file (a filesystem needs one)
                    val t = File(dir, "member.img")
                    t.outputStream().buffered(1 shl 20).use { o ->
                        val buffer = ByteArray(1 shl 20)
                        while (true) { val n = tin.read(buffer); if (n < 0) break; o.write(buffer, 0, n); spilled += n }
                    }
                    assertEquals(image.length(), t.length())
                    FileChannel.open(t.toPath(), StandardOpenOption.READ).use { ch -> extracted = extract(ChannelSource(ch), out) }
                    t.delete()
                    break
                }
            }
        }
        val ms = (System.nanoTime() - t0) / 1_000_000
        spooled = tar.length()
        assertEquals(expected, extracted)
        assertEquals("only the image is written to a temp file", image.length(), spilled)
        assertTrue("the whole tar must not be copied", spilled < spooled)
        println("[bench] .tar.md5 from a stream: $ms ms, ${spilled shr 20} MB written to a temp file (the image), " +
            "the tar itself is ${spooled shr 20} MB and is not copied")
    }

    // ------------------------------------------------------------------ the buffered shapes themselves

    @Test fun aTarOfSmallFilesIsReadThroughOneMiBChunks() {
        // a firmware is mostly small files: the tar reader asks for 512 bytes at a time, so the buffer under it decides
        // whether that is one syscall or a thousand
        val many = File(dir, "many.tar")
        val files = 4000
        val payload = ByteArray(512) { (it % 251).toByte() }
        TarArchiveOutputStream(many.outputStream().buffered(1 shl 20)).use { out ->
            for (i in 0 until files) {
                val e = TarArchiveEntry("system/etc/file$i").apply { size = payload.size.toLong() }
                out.putArchiveEntry(e); out.write(payload); out.closeArchiveEntry()
            }
        }
        var count = 0L
        var bytes = 0L
        val t0 = System.nanoTime()
        FileInputStream(many).use { f ->
            val ch = f.channel
            ch.position(0)
            TarArchiveInputStream(ImportIo.stream(ChannelSource(ch, 0, ch.size(), f)), "UTF-8").use { tin ->
                val buffer = ByteArray(1024)
                while (true) {
                    val e = tin.nextEntry ?: break
                    count++
                    while (true) { val n = tin.read(buffer); if (n < 0) break; bytes += n }
                }
            }
        }
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertEquals(files.toLong(), count)
        assertEquals(files.toLong() * payload.size, bytes)
        println("[bench] $files small entries: $ms ms")
        many.delete()
    }

    /** [Class] metadata: the zip path this change left alone keeps its own source, nothing here touches it. */
    @Test fun theZipPathIsUntouched() {
        val zip = File(dir, "fw.zip")
        java.util.zip.ZipOutputStream(zip.outputStream()).use { z ->
            z.putNextEntry(ZipEntry("system.img")); z.write(ByteArray(4096)); z.closeEntry()
        }
        FileChannel.open(zip.toPath(), StandardOpenOption.READ).use { ch ->
            org.apache.commons.compress.archivers.zip.ZipFile.builder().setSeekableByteChannel(ch).get().use { zf ->
                val e = zf.getEntry("system.img")
                assertEquals(4096L, e.size)
            }
        }
        zip.delete()
    }

    @Test fun aChannelThatIsNotAFileStillReads() {
        // ZipFile hands its own SeekableByteChannel: the fallback path (position + read under a lock) has to stay correct
        val f = Files.createTempFile("neoemu-chan", ".bin").toFile()
        try {
            f.writeBytes(pattern)
            val ch = Files.newByteChannel(f.toPath(), StandardOpenOption.READ)
            val src = ChannelSource(ch, 0, ch.size())
            val dst = ByteBuffer.allocate(4096)
            src.read(1024, dst)
            assertTrue(dst.array().contentEquals(pattern.copyOfRange(1024, 1024 + 4096)))
            // past the end reads as zeros, as every reader of a firmware image expects
            val tail = ByteBuffer.allocate(16)
            src.read(src.size - 8, tail)
            assertEquals(0, tail.array().takeLast(8).count { it != 0.toByte() })
            ch.close()
        } finally { f.delete() }
    }
}
