package app.aemu.importer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.OutputStream
import java.nio.file.Files

/** NeoEmu read mode stage 3: boot prep materialises only missing essentials, never parked/existing. */
class ReadModeBootPrepTest {
    /** A classic GSI image: build.prop at the top, the rest of /system below it. */
    private class FakeClassic : ReadModeTree.Backend {
        val files = mapOf(
            "build.prop" to "ro.build.id=test\n".toByteArray(),
            "bin/linker64" to byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()),
            "etc/vintf/manifest.xml" to "<manifest/>\n".toByteArray(),
            "etc/permissions/android.hardware.wifi.xml" to "<permissions/>\n".toByteArray(),
            "etc/init/servicemanager.rc" to "service servicemanager /system/bin/servicemanager\n".toByteArray(),
            "framework/framework.jar" to "jar".toByteArray(),
            "framework/services.jar" to "jar".toByteArray(),
            "apex/com.android.runtime.apex" to "apex".toByteArray(),
            "lib64/libc.so" to "libc".toByteArray(),
        )
        private val dirs = setOf("", "bin", "etc", "etc/vintf", "etc/permissions", "etc/init", "framework", "apex", "lib64")
        override fun lookup(path: String): ReadModeTree.Entry? = when {
            path in dirs -> ReadModeTree.Entry(path, true, false, 0, 0x41ed)
            files.containsKey(path) -> ReadModeTree.Entry(path, false, false, files[path]!!.size.toLong(), 0x81ed)
            else -> null
        }
        override fun list(path: String): List<String> =
            files.keys.filter { it.substringBeforeLast('/', "") == path }.map { it.substringAfterLast('/') }
        override fun copy(path: String, out: OutputStream): Boolean {
            val b = files[path] ?: return false
            out.write(b); return true
        }
    }

    @Test fun materializesMissingEssentialsUnderSystem() {
        val root = Files.createTempDirectory("readmode-boot").toFile()
        try {
            val logs = ArrayList<String>()
            val r = ReadModeBootPrep.prepare(ReadModeTree.of(FakeClassic()), root) { logs.add(it) }
            assertTrue(r.present)
            assertEquals("classic", r.layout)
            assertEquals(0, r.failed)
            assertTrue(File(root, "system/build.prop").isFile)
            assertTrue(File(root, "system/bin/linker64").isFile)
            assertTrue(File(root, "system/etc/vintf/manifest.xml").isFile)
            assertTrue(File(root, "system/framework/framework.jar").isFile)
            assertTrue(File(root, "system/apex/com.android.runtime.apex").isFile)
            // library directories are not part of the essential set
            assertFalse(File(root, "system/lib64/libc.so").exists())
            assertTrue(logs.any { it.contains("materialized") })
        } finally { root.deleteRecursively() }
    }

    @Test fun existingAndParkedFilesAreNeverTouched() {
        val root = Files.createTempDirectory("readmode-boot").toFile()
        try {
            // a TreeFixer-patched build.prop already in the tree must survive boot prep
            val patched = File(root, "system/build.prop").apply {
                parentFile.mkdirs(); writeText("ro.build.id=patched-by-treefixer\n")
            }
            // framework.jar was parked by sanitize(): it must not come back
            File(root, "system/.aemu-parked/system#framework#framework.jar").apply {
                parentFile.mkdirs(); writeText("parked")
            }
            val r = ReadModeBootPrep.prepare(ReadModeTree.of(FakeClassic()), root) {}
            assertEquals("ro.build.id=patched-by-treefixer\n", patched.readText())
            assertFalse(File(root, "system/framework/framework.jar").exists())
            assertTrue(r.parkedKeptAside >= 1)
            assertTrue(r.alreadyThere >= 1)
        } finally { root.deleteRecursively() }
    }

    @Test fun secondBootIsANoOp() {
        val root = Files.createTempDirectory("readmode-boot").toFile()
        try {
            val first = ReadModeBootPrep.prepare(ReadModeTree.of(FakeClassic()), root) {}
            assertTrue(first.materialized > 0)
            val second = ReadModeBootPrep.prepare(ReadModeTree.of(FakeClassic()), root) {}
            assertEquals(0, second.materialized)
            assertEquals(0, second.failed)
        } finally { root.deleteRecursively() }
    }

    @Test fun noStoredImageIsASilentNoOp() {
        val vmDir = Files.createTempDirectory("readmode-vm").toFile()
        val root = Files.createTempDirectory("readmode-boot").toFile()
        try {
            val logs = ArrayList<String>()
            val r = ReadModeBootPrep.prepare(vmDir, root) { logs.add(it) }
            assertFalse(r.present)
            assertTrue(logs.isEmpty())
            assertTrue(root.listFiles().isNullOrEmpty())
        } finally { vmDir.deleteRecursively(); root.deleteRecursively() }
    }

    @Test fun unreadableStoredImageFallsBackToExistingTree() {
        val vmDir = Files.createTempDirectory("readmode-vm").toFile()
        val root = Files.createTempDirectory("readmode-boot").toFile()
        try {
            File(vmDir, "readmode/system.img").apply {
                parentFile.mkdirs(); writeBytes(ByteArray(8192) { 0x41 })
            }
            val logs = ArrayList<String>()
            val r = ReadModeBootPrep.prepare(vmDir, root) { logs.add(it) }
            assertTrue(r.present)
            assertEquals(1, r.failed)
            assertEquals(0, r.materialized)
            assertTrue(logs.any { it.contains("continuing with the existing tree") })
        } finally { vmDir.deleteRecursively(); root.deleteRecursively() }
    }
}
