package app.aemu.importer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream

/**
 * Added for NeoEmu (2026-12-15): the stream shapes and the zip-member rules the import speed-up is built on.
 * These are the JVM-testable halves of it; the pipeline itself (an Android Context, Os.symlink, a guest tree) is not.
 */
class ImportIoTest {
    @Test fun aBufferedStreamIsNotWrappedASecondTime() {
        val buffered = BufferedInputStream(ByteArrayInputStream(ByteArray(16)), 16)
        assertSame(buffered, ImportIo.buffered(buffered))
        val plain = ByteArrayInputStream(ByteArray(16))
        assertTrue(ImportIo.buffered(plain) is BufferedInputStream)
    }

    @Test fun theSameBytesComeOutHoweverTheSourceIsBuffered() {
        val data = ByteArray(300_000) { (it * 31 % 251).toByte() }
        val a = ImportIo.buffered(ByteArrayInputStream(data)).readBytes()
        val b = ByteArrayInputStream(data).readBytes()
        assertEquals(data.size, a.size)
        assertTrue(a.contentEquals(b))
    }

    @Test fun aRandomSourceReadsAsAStreamAndSeeksOnSkip() {
        val data = ByteArray(200_000) { (it % 253).toByte() }
        val src = object : RandomSource {
            override val size: Long = data.size.toLong()
            override fun read(pos: Long, dst: java.nio.ByteBuffer) {
                if (dst.remaining() == 0) return
                val n = minOf(dst.remaining().toLong(), size - pos).toInt()
                dst.put(data, pos.toInt(), n)
            }
        }
        ImportIo.stream(src).use { s -> assertEquals(data.size, s.readBytes().size) }
        ImportIo.stream(src).use { s ->
            assertEquals(0, s.read())                                  // data[0]
            assertEquals(1000L, s.skip(1000))                          // a seek, not a read of every byte
            assertEquals(data[1001].toInt() and 0xff, s.read())
        }
    }

    /**
     * The point of the parallel stage: a member's bytes can be read from its own byte range of the archive, which is what
     * lets two members be decoded at the same time. Both routes must give exactly the archive's own entry stream.
     */
    @Test fun aZipEntryDecodedFromItsByteRangeEqualsTheArchivesOwnStream() {
        val dir = java.nio.file.Files.createTempDirectory("neoemu-zipio").toFile()
        try {
            val zipFile = java.io.File(dir, "fw.zip")
            val stored = ByteArray(64 * 1024) { (it * 7 % 251).toByte() }
            val packed = ByteArray(256 * 1024) { (it / 3 % 61).toByte() }
            org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream(zipFile.outputStream()).use { out ->
                org.apache.commons.compress.archivers.zip.ZipArchiveEntry("system.img").also {
                    it.size = stored.size.toLong()
                    it.method = java.util.zip.ZipEntry.STORED
                    it.crc = java.util.zip.CRC32().also { c -> c.update(stored) }.value
                    it.compressedSize = stored.size.toLong()
                    out.putArchiveEntry(it); out.write(stored); out.closeArchiveEntry()
                }
                org.apache.commons.compress.archivers.zip.ZipArchiveEntry("vendor.img").also {
                    it.size = packed.size.toLong()
                    it.method = java.util.zip.ZipEntry.DEFLATED
                    out.putArchiveEntry(it); out.write(packed); out.closeArchiveEntry()
                }
            }
            java.nio.channels.FileChannel.open(zipFile.toPath(), java.nio.file.StandardOpenOption.READ).use { ch ->
                org.apache.commons.compress.archivers.zip.ZipFile.builder().setSeekableByteChannel(ch).get().use { zip ->
                    for (e in zip.entries) {
                        val expected = zip.getInputStream(e).use { it.readBytes() }
                        zip.getRawInputStream(e).close()      // fills dataOffset, as the importer does
                        val at = e.dataOffset
                        assertTrue("${e.name}: dataOffset $at", at > 0)
                        java.nio.channels.FileChannel.open(zipFile.toPath(), java.nio.file.StandardOpenOption.READ).use { own ->
                            val range = ChannelSource(own, at, e.compressedSize)
                            val decoded = ImportIo.entryDecoded(e.method, ImportIo.stream(range))!!.use { it.readBytes() }
                            assertEquals(e.name, expected.size, decoded.size)
                            assertTrue(e.name, expected.contentEquals(decoded))
                        }
                    }
                }
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun aStoredMemberIsCopiedAndEveryOtherKnownMethodIsDecoded() {
        assertTrue(ImportIo.canDecode(java.util.zip.ZipEntry.STORED))
        assertTrue(ImportIo.canDecode(java.util.zip.ZipEntry.DEFLATED))
        assertTrue(ImportIo.canDecode(ImportIo.LZMA_METHOD))
        assertTrue(ImportIo.canDecode(ImportIo.ZSTD_METHOD))
        assertTrue(ImportIo.canDecode(ImportIo.XZ_METHOD))
        // an encrypted or an exotic entry keeps the archive's own reader
        assertTrue(!ImportIo.canDecode(99))
        assertNull(ImportIo.entryDecoded(99, ByteArrayInputStream(ByteArray(8))))
    }

    /** The members the staging loop stages as a partition: exactly the ones the decode-ahead takes. */
    @Test fun theMembersWorthUnpackingAheadAreThePartitionImages() {
        fun part(n: String, size: Long = 64L shl 20): PartKind? = PartKinds.zipMemberPart(n, size, false, true)?.kind
        assertEquals(PartKind.SYSTEM, part("system.img"))
        assertEquals(PartKind.VENDOR, part("vendor.img"))
        assertEquals(PartKind.EXTRA, part("product.img"))
        assertEquals(PartKind.EXTRA, part("system_ext.img"))
        assertEquals(PartKind.SUPER, part("super.img"))
        assertEquals(PartKind.BOOT, part("boot.img"))
        assertEquals(PartKind.RECOVERY, part("recovery.img", 32L shl 20))
        assertEquals(PartKind.OEM, part("oem.img"))
        // a recovery image the importer refuses by size is not one, and neither is an archive, a log or a symlink entry
        assertNull(PartKinds.zipMemberPart("recovery.img", 64L shl 20, false, true))
        assertNull(part("fota.zip"))
        assertNull(part("bootloader.log"))
        assertNull(PartKinds.zipMemberPart("system.img", 1L shl 20, true, true))
        // a bare name only counts when the caller allows it (a folder or a stub in a rootfs dump must not)
        assertNull(PartKinds.zipMemberPart("vendor", 64L shl 20, false, false))
        assertEquals(PartKind.VENDOR, PartKinds.zipMemberPart("vendor", 64L shl 20, false, true)?.kind)
    }
}
