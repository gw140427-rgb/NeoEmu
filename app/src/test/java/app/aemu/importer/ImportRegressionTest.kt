package app.aemu.importer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption

/** NeoEmu (2026-12-16): regressions from the import speed/bug pass. */
class ImportRegressionTest {

    @Test fun channelSourcePastEndIsEmptyNotNegative() {
        val f = Files.createTempFile("neoemu-src", ".bin").toFile()
        try {
            f.writeBytes(ByteArray(16) { it.toByte() })
            FileChannel.open(f.toPath(), StandardOpenOption.READ).use { ch ->
                val src = ChannelSource(ch, base = 1024)
                assertEquals(0L, src.size)
                val buf = ByteBuffer.allocate(8)
                src.read(0, buf)
                assertTrue(buf.array().all { it == 0.toByte() })
            }
        } finally { f.delete() }
    }

    @Test fun channelSourceReadsItsWindow() {
        val f = Files.createTempFile("neoemu-src", ".bin").toFile()
        try {
            f.writeBytes(ByteArray(64) { it.toByte() })
            FileChannel.open(f.toPath(), StandardOpenOption.READ).use { ch ->
                val src = ChannelSource(ch, base = 10, size = 4)
                val buf = ByteBuffer.allocate(4)
                src.read(0, buf)
                assertEquals(listOf<Byte>(10, 11, 12, 13), buf.array().toList())
            }
        } finally { f.delete() }
    }

    @Test fun guestDestinationRejectsDotDot() {
        val root = Files.createTempDirectory("neoemu-root").toFile()
        try {
            var rejected = false
            try {
                FirmwareContainers.destination(root, "../escape")
            } catch (_: IllegalArgumentException) {
                rejected = true
            }
            assertTrue(rejected)
            assertEquals(File(root, "system/build.prop").path,
                FirmwareContainers.destination(root, "system/build.prop").path)
        } finally { root.deleteRecursively() }
    }
}
