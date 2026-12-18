package app.aemu.importer

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Added for NeoEmu (2026-12-16): listing a Samsung AP tar by its headers alone. The stream listing
 * walked past every member's data with no progress and no cancel check, so an AP import sat on the
 * file name (and then on a small member like `sboot.bin.lz4`) for minutes and read as a hang.
 * What is asserted: the scan finds the same members a tar reader would, at the offsets their data
 * really starts, without reading the data - and refuses (null, caller falls back) what it does not
 * understand instead of guessing.
 */
class TarScanTest {

    /** A RandomSource over bytes that counts how much was actually read. */
    private class CountingSource(private val bytes: ByteArray) : RandomSource {
        override val size: Long = bytes.size.toLong()
        var readBytes = 0L
        override fun read(pos: Long, dst: ByteBuffer) {
            val n = dst.remaining()
            readBytes += n
            for (i in 0 until n) dst.put(if (pos + i < bytes.size) bytes[(pos + i).toInt()] else 0)
        }
    }

    private fun tarOf(vararg members: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        TarArchiveOutputStream(out).use { tar ->
            for ((name, data) in members) {
                val e = TarArchiveEntry(name).apply { size = data.size.toLong() }
                tar.putArchiveEntry(e)
                tar.write(data)
                tar.closeArchiveEntry()
            }
        }
        return out.toByteArray()
    }

    @Test fun scansAnOdinApTarByHeadersAlone() {
        val system = ByteArray(3 shl 20) { (it % 251).toByte() }
        val bytes = tarOf(
            "sboot.bin.lz4" to ByteArray(1234) { 1 },
            "boot.img.lz4" to ByteArray(64 shl 10) { 2 },
            "system.img.lz4" to system,
            "meta-data/fota.zip" to ByteArray(999) { 3 },
        )
        val src = CountingSource(bytes)
        val entries = TarScan.scan(src)!!
        assertEquals(
            listOf("sboot.bin.lz4", "boot.img.lz4", "system.img.lz4", "meta-data/fota.zip"),
            entries.map { it.name },
        )
        assertEquals(listOf(1234L, 64L shl 10, 3L shl 20, 999L), entries.map { it.size })
        assertTrue(entries.all { it.isFile })
        // the data offsets point at the members' real bytes
        val head = ByteArray(16)
        src.read(entries[2].dataOffset, ByteBuffer.wrap(head))
        assertTrue(head.contentEquals(system.copyOf(16)))
        // headers only: four 512-byte headers (plus the end blocks), never the 3 MB member
        assertTrue("scan read ${src.readBytes} bytes of a ${bytes.size} byte tar", src.readBytes < 8192)
    }

    @Test fun anOdinMd5TrailerAfterTheEndBlocksIsIgnored() {
        val bytes = tarOf("system.img.lz4" to ByteArray(4096) { 7 }) +
            "0123456789abcdef0123456789abcdef  AP_test.tar\n".toByteArray()
        val entries = TarScan.scan(CountingSource(bytes))!!
        assertEquals(listOf("system.img.lz4"), entries.map { it.name })
    }

    @Test fun aTarItDoesNotUnderstandIsRefusedNotGuessed() {
        // not a tar at all
        assertNull(TarScan.scan(CountingSource(ByteArray(4096) { 0x41 })))
        // a header claiming a member past the end of the file
        val bytes = tarOf("system.img" to ByteArray(4096))
        val truncated = bytes.copyOf(1024)
        assertNull(TarScan.scan(CountingSource(truncated)))
    }

    @Test fun cancelPollingStopsTheScan() {
        val bytes = tarOf("a.img" to ByteArray(512), "b.img" to ByteArray(512))
        val seen = ArrayList<String>()
        val t = runCatching {
            TarScan.scan(CountingSource(bytes)) { e ->
                seen.add(e.name)
                throw java.io.IOException("cancelled")
            }
        }.exceptionOrNull()
        assertEquals("cancelled", t!!.message)
        assertEquals(listOf("a.img"), seen)
    }
}
