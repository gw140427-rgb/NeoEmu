package app.aemu.core

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LibcPropLayoutTest {
    /**
     * Fixed for NeoEmu (2026-12-15): these three tests read /libc-androidx86-51.so, a test resource that is not in the repository
     * (getResourceAsStream(..)!! threw a NullPointerException, so they never ran here or in CI). The fixture is a 1.2 MB
     * proprietary Android-x86 5.1 library, so it cannot be added back. Instead the parser is exercised on a small ELF32 i386 image
     * built below that has the shape it looks for: a __system_property_read_compat symbol whose body holds "mov eax,[ebp+serial]"
     * and "lea ecx,[ebp+serial+4]".
     */
    private fun elf32I386(serial: Int, machine: Int = 3, valueAdd: Int = serial + 4): ByteArray {
        val d = ByteArray(0x180)
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        // ELF header: class 32, little endian, e_machine, e_shoff at 0x34, four sections of 40 bytes
        d[0] = 0x7f; d[1] = 'E'.code.toByte(); d[2] = 'L'.code.toByte(); d[3] = 'F'.code.toByte()
        d[4] = 1; d[5] = 1
        b.putShort(18, machine.toShort()); b.putInt(32, 0x34); b.putShort(46, 40); b.putShort(48, 4)
        val textOff = 0xe0; val textAddr = 0x1000; val textSize = 0x40
        val symOff = 0x120; val symAddr = 0x2000
        val strOff = 0x140; val strAddr = 0x3000
        val name = "__system_property_read_compat"
        fun section(i: Int, type: Int, addr: Int, off: Int, len: Int, link: Int = 0) {
            val o = 0x34 + i * 40
            b.putInt(o + 4, type); b.putInt(o + 12, addr); b.putInt(o + 16, off); b.putInt(o + 20, len); b.putInt(o + 24, link)
        }
        section(1, 1, textAddr, textOff, textSize)              // .text
        section(2, 2, symAddr, symOff, 32, 3)                 // .symtab, strings in section 3
        section(3, 3, strAddr, strOff, name.length + 2)       // .strtab
        // the body the reader must have: mov eax,[ebp+serial] (8b 85 dd), lea ecx,[ebp+serial+4] (8d 85 dd)
        val text = ByteArray(textSize)
        text[0] = 0x8b.toByte(); text[1] = 0x85.toByte()
        text[6] = 0x8d.toByte(); text[7] = 0x85.toByte()
        text.copyInto(d, textOff)
        b.putInt(textOff + 2, serial)          // the displacement of mov eax,[ebp+serial]
        b.putInt(textOff + 8, valueAdd)        // the displacement of lea ecx,[ebp+valueAdd]
        // .symtab: entry 0 empty, entry 1 the reader (name at strtab offset 1, defined in .text)
        b.putInt(symOff + 16, 1); b.putInt(symOff + 20, textAddr); b.putInt(symOff + 24, textSize); b.putShort(symOff + 30, 1)
        name.toByteArray(Charsets.ISO_8859_1).copyInto(d, strOff + 1)
        return d
    }

    @Test fun androidX86LibcReadsTheSerialAt0x80() {
        assertEquals(0x80, LibcPropLayout.serialOffset(elf32I386(0x80)))
        // the classic layout of every other bionic is read as what it is, not as the Android-x86 one
        assertEquals(0x20, LibcPropLayout.serialOffset(elf32I386(0x20)))
    }

    @Test fun notElf32X86IsUnknown() {
        assertNull(LibcPropLayout.serialOffset(ByteArray(0)))
        assertNull(LibcPropLayout.serialOffset(ByteArray(4096)))
        assertNull(LibcPropLayout.serialOffset(elf32I386(0x80, machine = 40)))   // EM_ARM
        // a body where the value does not start right after the serial is not that reader
        assertNull(LibcPropLayout.serialOffset(elf32I386(0x80, valueAdd = 0x90)))
    }

    @Test fun treeWithoutLibcKeepsTheClassicLayout() {
        val root = Files.createTempDirectory("libcprop").toFile()
        assertEquals(LibcPropLayout.CLASSIC_NAME_MAX, LibcPropLayout.nameMaxFor(root))
        File(root, "system/lib").mkdirs()
        File(root, "system/lib/libc.so").writeBytes(elf32I386(0x80))
        assertEquals(0x80, LibcPropLayout.nameMaxFor(root))
        File(root, "system/lib/libc.so").writeBytes(elf32I386(0x20))
        assertEquals(LibcPropLayout.CLASSIC_NAME_MAX, LibcPropLayout.nameMaxFor(root))
    }

    /** what __system_property_find_compat + read_compat do: TOC at 0x20, serial at [serial], value after it */
    private fun compatGet(f: File, serial: Int, name: String): String? {
        val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until b.getInt(0)) {
            val e = b.getInt(0x20 + i * 4)
            if ((e ushr 24) != name.length) continue
            val off = e and 0xffffff
            if (String(ByteArray(name.length) { b.get(off + it) }) != name) continue
            val len = b.getInt(off + serial) ushr 24
            assertTrue("length byte $len would overflow property_get's 92-byte buffer", len < 92)
            return String(ByteArray(len) { b.get(off + serial + 4 + it) })
        }
        return null
    }

    @Test fun areaFollowsTheDetectedLayout() {
        val f = File.createTempFile("props", ".area")
        PropArea.create(f, 22, 0x80).use { a ->
            for (i in 0 until 130) assertTrue(a.put("ro.test.key$i", "value$i"))
            assertTrue(a.put("ro.kernel.qemu", "1"))
        }
        assertEquals("1", compatGet(f, 0x80, "ro.kernel.qemu"))
        assertEquals("value77", compatGet(f, 0x80, "ro.test.key77"))
        PropArea.open(f)!!.use { a ->
            assertEquals("1", a.get("ro.kernel.qemu"))
            assertEquals(131, a.count)
            assertTrue(a.put("ro.kernel.qemu", "0"))
            assertEquals("0", a.get("ro.kernel.qemu"))
        }
        assertEquals("0", compatGet(f, 0x80, "ro.kernel.qemu"))
    }

    @Test fun classicAreaIsUnchanged() {
        val f = File.createTempFile("props", ".area")
        PropArea.create(f, 22).use { a -> assertTrue(a.put("ro.kernel.qemu", "1")) }
        assertEquals("1", compatGet(f, 32, "ro.kernel.qemu"))
        val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0, b.getInt(PropArea.V1_LAYOUT_MARK_AT))
        assertNotNull(PropArea.open(f))
    }
}
