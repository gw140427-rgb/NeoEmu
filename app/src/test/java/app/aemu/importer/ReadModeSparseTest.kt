package app.aemu.importer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.OutputStream
import java.nio.file.Files

/** NeoEmu read mode middle way: essential set, sparse state, full-extraction fallback. */
class ReadModeSparseTest {

    @Test fun essentialSetKeepsBootPayloadAndDefersTheRest() {
        // ramdisk top level and /system essentials
        assertTrue(ReadModeSparse.isEssential("init"))
        assertTrue(ReadModeSparse.isEssential("init.rc"))
        assertTrue(ReadModeSparse.isEssential("sepolicy"))
        assertTrue(ReadModeSparse.isEssential("system/build.prop"))
        assertTrue(ReadModeSparse.isEssential("system/bin/init"))
        assertTrue(ReadModeSparse.isEssential("system/lib64/libc.so"))
        assertTrue(ReadModeSparse.isEssential("system/framework/framework.jar"))
        assertTrue(ReadModeSparse.isEssential("system/apex/com.android.runtime.apex"))
        assertTrue(ReadModeSparse.isEssential("system/etc/init/servicemanager.rc"))
        assertTrue(ReadModeSparse.isEssential("system/priv-app/SystemUI/SystemUI.apk"))
        assertTrue(ReadModeSparse.isEssential("system/app/Launcher3/Launcher3.apk"))
        // deferred payload
        assertFalse(ReadModeSparse.isEssential("system/media/audio/ringtones/x.ogg"))
        assertFalse(ReadModeSparse.isEssential("system/fonts/Roboto-Regular.ttf"))
        assertFalse(ReadModeSparse.isEssential("system/usr/share/zoneinfo/tzdata"))
        assertFalse(ReadModeSparse.isEssential("system/tts/lang_pico/en-US.bin"))
        assertFalse(ReadModeSparse.isEssential("system/wallpaper/wallpaper.png"))
    }

    /** A classic GSI image with one essential and one deferred file. */
    private class FakeClassic : ReadModeTree.Backend {
        val files = mapOf(
            "build.prop" to "ro.build.id=test\n".toByteArray(),
            "bin/init" to "init".toByteArray(),
            "media/bootanimation.zip" to "anim".toByteArray(),
            "fonts/Roboto.ttf" to "font".toByteArray(),
        )
        private val dirs = setOf("", "bin", "media", "fonts")
        override fun lookup(path: String): ReadModeTree.Entry? = when {
            path in dirs -> ReadModeTree.Entry(path, true, false, 0, 0x41ed)
            files.containsKey(path) -> ReadModeTree.Entry(path, false, false, files[path]!!.size.toLong(), 0x81ed)
            else -> null
        }
        override fun list(path: String): List<String> {
            val names = LinkedHashSet<String>()
            for (p in files.keys + dirs) {
                if (p.isEmpty()) continue
                if (p.substringBeforeLast('/', "") == path) names.add(p.substringAfterLast('/'))
            }
            return names.toList()
        }
        override fun copy(path: String, out: OutputStream): Boolean {
            val b = files[path] ?: return false
            out.write(b); return true
        }
    }

    @Test fun fullMaterializePullsDeferredFilesAndKeepsExistingAndParked() {
        val root = Files.createTempDirectory("readmode-sparse").toFile()
        try {
            // an already-extracted (and patched) essential must survive; a parked font stays parked
            File(root, "system/build.prop").apply { parentFile.mkdirs(); writeText("patched\n") }
            File(root, "system/.aemu-parked/system#fonts#Roboto.ttf").apply {
                parentFile.mkdirs(); writeText("parked")
            }
            val made = ReadModeSparse.fullMaterialize(ReadModeTree.of(FakeClassic()), root) {}
            assertEquals("patched\n", File(root, "system/build.prop").readText())
            assertTrue(File(root, "system/bin/init").isFile)
            assertTrue(File(root, "system/media/bootanimation.zip").isFile)
            assertFalse(File(root, "system/fonts/Roboto.ttf").exists())
            assertEquals(2, made)
        } finally { root.deleteRecursively() }
    }

    @Test fun sparseStateTransitionsArmAndDisarmTheFallback() {
        val vm = Files.createTempDirectory("readmode-sparse-vm").toFile()
        val root = File(vm, "root").apply { mkdirs() }
        try {
            // no marker: no-op, nothing written
            ReadModeSparse.beforeBoot(vm, root) {}
            assertNull(ReadModeSparse.readState(vm))

            ReadModeSparse.markImported(vm)
            assertEquals(ReadModeSparse.State("essential-only", 0), ReadModeSparse.readState(vm))

            // first boot: attempt counted, fallback armed, no extraction yet
            val logs = ArrayList<String>()
            ReadModeSparse.beforeBoot(vm, root) { logs.add(it) }
            assertEquals(ReadModeSparse.State("essential-only", 1), ReadModeSparse.readState(vm))
            assertTrue(logs.any { it.contains("first boot") })

            // a completed boot disarms the fallback for good
            ReadModeSparse.markBooted(vm)
            assertEquals("essential-booted", ReadModeSparse.readState(vm)?.state)
            ReadModeSparse.beforeBoot(vm, root) {}
            assertEquals("essential-booted", ReadModeSparse.readState(vm)?.state)
        } finally { vm.deleteRecursively() }
    }

    @Test fun failedFirstBootWithoutImageLogsAndKeepsState() {
        val vm = Files.createTempDirectory("readmode-sparse-vm").toFile()
        val root = File(vm, "root").apply { mkdirs() }
        try {
            ReadModeSparse.markImported(vm)
            ReadModeSparse.beforeBoot(vm, root) {} // first attempt, never completed
            val logs = ArrayList<String>()
            ReadModeSparse.beforeBoot(vm, root) { logs.add(it) }
            assertTrue(logs.any { it.contains("cannot fall back") })
            assertEquals("essential-only", ReadModeSparse.readState(vm)?.state)
        } finally { vm.deleteRecursively() }
    }
}
