package app.aemu.importer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files

/** NeoEmu read mode stage 2: eligibility, build.prop parsing, atomic store, fallback signals. */
class ReadModeImportTest {
    @Test fun eligibleGsiNames() {
        assertTrue(ReadModeImport.isEligible("Evox-12.4-GSI_treble_arm64-ab-VANILLA.img.xz"))
        assertTrue(ReadModeImport.isEligible("system.img"))
        assertTrue(ReadModeImport.isEligible("lineage-gsi.img"))
        assertFalse(ReadModeImport.isEligible("UN1CA.zip"))
        assertFalse(ReadModeImport.isEligible("boot.img"))
        assertFalse(ReadModeImport.isEligible("vendor.img.xz"))
        assertFalse(ReadModeImport.isEligible("super.img"))
        assertFalse(ReadModeImport.isEligible("product.img"))
        assertFalse(ReadModeImport.isEligible("recovery.img"))
    }

    @Test fun parseBuildPropSkipsComments() {
        val props = ReadModeImport.parseBuildProp(
            "# comment\nro.build.id=ABC\nro.build.version.sdk=36\nbroken line\n=novalue\nro.product.model = Pixel\n")
        assertEquals("ABC", props["ro.build.id"])
        assertEquals("36", props["ro.build.version.sdk"])
        assertEquals("Pixel", props["ro.product.model"])
        assertEquals(3, props.size)
        assertTrue(ReadModeImport.describe(props).contains("ro.build.id=ABC"))
    }

    @Test fun storeCopiesAtomicallyAndReportsBytes() {
        val dir = Files.createTempDirectory("readmode-import").toFile()
        try {
            val dest = File(dir, "system.img")
            val data = ByteArray(3 * 1024 * 1024) { (it % 251).toByte() }
            var reported = 0L
            ReadModeImport.store(ByteArrayInputStream(data), xz = false, dest, cancelled = { false }) { reported = it }
            assertTrue(dest.isFile)
            assertEquals(data.size.toLong(), dest.length())
            assertEquals(data.size.toLong(), reported)
            assertFalse(File(dir, "system.img.part").exists())
        } finally { dir.deleteRecursively() }
    }

    @Test fun storeCancelLeavesNoPartialImage() {
        val dir = Files.createTempDirectory("readmode-import").toFile()
        try {
            val dest = File(dir, "system.img")
            try {
                ReadModeImport.store(ByteArrayInputStream(ByteArray(1024)), xz = false, dest, cancelled = { true })
                fail("cancel accepted")
            } catch (e: IOException) {
                assertEquals("cancelled", e.message)
            }
            assertFalse(dest.exists())
            assertFalse(File(dir, "system.img.part").exists())
        } finally { dir.deleteRecursively() }
    }

    @Test fun verifyRejectsNonImageSoCallerFallsBack() {
        val dir = Files.createTempDirectory("readmode-import").toFile()
        try {
            val f = File(dir, "system.img").apply { writeBytes(ByteArray(8192) { 0x41 }) }
            assertNull(ReadModeImport.verify(f))
            assertNull(ReadModeImport.verify(File(dir, "missing.img")))
        } finally { dir.deleteRecursively() }
    }
}
