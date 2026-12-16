package app.aemu.importer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException

/** NeoEmu (2026-12-16): building system.img from a block OTA must report progress and honour cancel. */
class TransferListProgressTest {
    private fun list(newBlocks: Int): String =
        "4\n$newBlocks\n0\n0\nnew 2,0,$newBlocks\n"

    @Test fun progressReportsBlocksWritten() {
        val blocks = 3000 // > one 1024-block chunk, so progress fires more than once
        val data = ByteArray(blocks * 4096) { 1 }
        val out = File.createTempFile("tlx", ".raw")
        try {
            val seen = ArrayList<Pair<Long, Long>>()
            TransferList.build(list(blocks), ByteArrayInputStream(data), out,
                progress = { done, total -> seen.add(done to total) })
            assertEquals(blocks * 4096L, out.length())
            assertTrue("progress fired: $seen", seen.size >= 3)
            assertEquals(0L to blocks.toLong(), seen.first())
            assertEquals(blocks.toLong() to blocks.toLong(), seen.last())
            assertTrue(seen.zipWithNext().all { (a, b) -> b.first >= a.first })
        } finally { out.delete() }
    }

    @Test fun zeroBlocksStayHolesAndDataLands() {
        // 4 blocks: data, zero, data, zero - written through the zero-run scan
        val data = ByteArray(4 * 4096)
        data[0] = 7; data[2 * 4096] = 9
        val out = File.createTempFile("tlx", ".raw")
        try {
            TransferList.build(list(4), ByteArrayInputStream(data), out)
            val raw = out.readBytes()
            assertEquals(4 * 4096, raw.size)
            assertEquals(7, raw[0].toInt())
            assertEquals(0, raw[4096].toInt())
            assertEquals(9, raw[2 * 4096].toInt())
            assertEquals(0, raw[3 * 4096].toInt())
        } finally { out.delete() }
    }

    @Test fun cancelStopsTheBuild() {
        val blocks = 5000
        val data = ByteArray(blocks * 4096) { 1 }
        val out = File.createTempFile("tlx", ".raw")
        try {
            var calls = 0
            try {
                TransferList.build(list(blocks), ByteArrayInputStream(data), out,
                    cancelled = { ++calls > 1 })
                fail("cancelled build should throw")
            } catch (e: IOException) {
                assertEquals("cancelled", e.message)
            }
        } finally { out.delete() }
    }

    @Test fun unknownCommandAndStaleBytesAreRejected() {
        val out = File.createTempFile("tlx", ".raw")
        try {
            out.writeBytes(ByteArray(8192) { 5 })
            // zero range over a stale file: old bytes must not survive
            TransferList.build("4\n2\n0\n0\nzero 2,0,2\n", ByteArrayInputStream(ByteArray(0)), out)
            assertTrue(out.readBytes().all { it == 0.toByte() })
            try {
                TransferList.build("4\n1\n0\n0\nbogus 2,0,1\n", ByteArrayInputStream(ByteArray(4096)), out)
                fail("unknown command should throw")
            } catch (e: IOException) { assertTrue(e.message!!.contains("unknown command")) }
        } finally { out.delete() }
    }
}
