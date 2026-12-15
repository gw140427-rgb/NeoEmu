package app.aemu.importer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Added for NeoEmu (2026-12-15): the path check every file written into the guest tree goes through.
 *
 * `destination` refuses a path that would land outside the guest root, and to know that it resolves the real path of the
 * tree and of the entry's folder. That was two realpath syscalls over every path component for every single file - tens of
 * thousands of times per firmware - and the import speed-up replaces them with one answer per folder. The answers must not
 * get looser: the escape cases in here are the ones the check exists for.
 */
class GuestPathTest {

    @Test fun aPlainPathLandsInTheTree() {
        val root = Files.createTempDirectory("neoemu-path").toFile()
        try {
            FirmwareContainers.resetGuestTree(root)
            val f = FirmwareContainers.destination(root, "system/bin/sh")
            assertEquals(File(root, "system/bin/sh").absolutePath, f.absolutePath)
        } finally { root.deleteRecursively() }
    }

    /**
     * Fixed for NeoEmu (2026-12-15): asking for the tree root itself ended in "Firmware path escapes guest root" - the
     * check looks at the target's parent, and the parent of the root is outside it by definition. A caller that resolves
     * an empty (or ".") path to the root got an error where it should get the root.
     */
    @Test fun theRootItselfIsNotAPathThatEscapes() {
        val root = Files.createTempDirectory("neoemu-path").toFile()
        try {
            FirmwareContainers.resetGuestTree(root)
            assertEquals(root.absolutePath, FirmwareContainers.destination(root, "").absolutePath)
            assertEquals(root.canonicalPath, FirmwareContainers.destination(root, ".").canonicalPath)
            FirmwareContainers.destination(root, "system")
        } finally { root.deleteRecursively() }
    }

    @Test fun aPathThatClimbsOutIsRefused() {
        val root = Files.createTempDirectory("neoemu-path").toFile()
        try {
            FirmwareContainers.resetGuestTree(root)
            for (bad in listOf("../evil", "a/../../evil", "system/../../evil", "..", "a/..")) {
                val t = runCatching { FirmwareContainers.destination(root, bad) }.exceptionOrNull()
                assertTrue("$bad must be refused, was $t", t is IllegalArgumentException)
            }
            for (bad in listOf("/etc/passwd", "system\\bin\\sh", "system\u0000sh")) {
                val t = runCatching { FirmwareContainers.destination(root, bad) }.exceptionOrNull()
                assertTrue("$bad must be refused, was $t", t is IllegalArgumentException)
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun aFolderThatIsALinkOutOfTheTreeIsRefused() {
        val root = Files.createTempDirectory("neoemu-path").toFile()
        val outside = Files.createTempDirectory("neoemu-outside").toFile()
        try {
            File(root, "system").mkdirs()
            Files.createSymbolicLink(File(root, "escape").toPath(), outside.toPath())
            FirmwareContainers.resetGuestTree(root)
            val t = runCatching { FirmwareContainers.destination(root, "escape/evil.sh") }.exceptionOrNull()
            assertTrue("a write through a link out of the tree must be refused, was $t", t is IllegalArgumentException)
            // and it stays refused after the answers were resolved once for another folder
            FirmwareContainers.destination(root, "system/build.prop")
            val again = runCatching { FirmwareContainers.destination(root, "escape/other.sh") }.exceptionOrNull()
            assertTrue("cached answers must not accept it, was $again", again is IllegalArgumentException)
        } finally {
            root.deleteRecursively()
            outside.deleteRecursively()
        }
    }

    @Test fun aLinkInsideTheTreeIsFine() {
        val root = Files.createTempDirectory("neoemu-path").toFile()
        try {
            File(root, "system/bin").mkdirs()
            Files.createSymbolicLink(File(root, "link").toPath(), File(root, "system").toPath())
            FirmwareContainers.resetGuestTree(root)
            FirmwareContainers.destination(root, "link/bin/sh")
        } finally { root.deleteRecursively() }
    }
}
