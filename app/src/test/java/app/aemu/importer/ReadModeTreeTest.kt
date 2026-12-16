package app.aemu.importer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files

/** NeoEmu read mode prototype: lookup/read/materialize over an image backend, path safety. */
class ReadModeTreeTest {
    private class Fake : ReadModeTree.Backend {
        val files = mapOf(
            "build.prop" to "ro.build.id=test\n".toByteArray(),
            "bin/sh" to byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()),
        )
        override fun lookup(path: String): ReadModeTree.Entry? = when {
            path == "" || path == "bin" -> ReadModeTree.Entry(path, true, false, 0, 0x41ed)
            path == "bin/link" -> ReadModeTree.Entry(path, false, true, 2, 0xa1ff, "sh")
            files.containsKey(path) -> ReadModeTree.Entry(path, false, false, files[path]!!.size.toLong(), 0x81ed)
            else -> null
        }
        override fun list(path: String): List<String> =
            (files.keys + "bin/link").filter { it.substringBeforeLast('/', "") == path }.map { it.substringAfterLast('/') }
        override fun copy(path: String, out: OutputStream): Boolean {
            val b = files[path] ?: return false
            out.write(b); return true
        }
    }

    private fun tree() = ReadModeTree.of(Fake())

    @Test fun lookupAndRead() {
        val t = tree()
        assertEquals("ro.build.id=test\n", String(t.readBytes("/build.prop")!!))
        assertTrue(t.lookup("bin")!!.isDir)
        assertEquals("sh", t.lookup("bin/link")!!.linkTarget)
        assertNull(t.lookup("nope"))
        assertEquals(listOf("link", "sh"), t.list("bin").sorted())
    }

    @Test fun traversalRejected() {
        try { tree().lookup("../etc/passwd"); fail("traversal accepted") } catch (e: IOException) { /* expected */ }
    }

    @Test fun materializePullsOnlyAskedFiles() {
        val overlay = Files.createTempDirectory("readmode").toFile()
        try {
            val t = tree()
            val sh = t.materialize("bin/sh", overlay)!!
            assertTrue(sh.isFile)
            assertEquals(4L, sh.length())
            assertTrue(!File(overlay, "build.prop").exists())
            val link = t.materialize("bin/link", overlay)!!
            assertTrue(Files.isSymbolicLink(link.toPath()))
            // second call returns the cached file untouched
            val again = t.materialize("bin/sh", overlay)!!
            assertEquals(sh.path, again.path)
        } finally { overlay.deleteRecursively() }
    }
}
