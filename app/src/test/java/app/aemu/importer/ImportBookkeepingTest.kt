package app.aemu.importer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Added for NeoEmu (2026-12-15): the two import modes. The extraction itself is the same in both (every file, mode and symlink of
 * the partitions, the boot image, the CSC, the guest services); what "빠른 임포트" (fast) drops is the per-file SHA-1 and the
 * partition layout that a block-based OTA needs later, so the machine still boots and only a later block OTA is refused.
 */
class ImportBookkeepingTest {
    @Test fun aNormalImportRecordsTheLayoutOfEveryBlockOtaPartition() {
        for (mount in listOf("system", "vendor", "odm", "system/product", "system/system_ext"))
            assertTrue(mount, ImportBookkeeping.recordsLayout(fast = false, mount = mount))
        // partitions a block OTA never patches have no layout to record
        for (mount in listOf("boot", "recovery", "oem", "data", "preload", "system/preload"))
            assertFalse(mount, ImportBookkeeping.recordsLayout(fast = false, mount = mount))
    }

    @Test fun fastImportRecordsNoLayoutAnywhere() {
        for (mount in listOf("system", "vendor", "odm", "system/product", "system/system_ext"))
            assertFalse(mount, ImportBookkeeping.recordsLayout(fast = true, mount = mount))
        assertFalse(ImportBookkeeping.recordsSquashLayout(fast = true, keep = true))
    }

    @Test fun theSquashfsLayoutNeedsBothTheNormalModeAndTheCallersKeep() {
        assertTrue(ImportBookkeeping.recordsSquashLayout(fast = false, keep = true))
        assertFalse(ImportBookkeeping.recordsSquashLayout(fast = false, keep = false))
        assertFalse(ImportBookkeeping.recordsSquashLayout(fast = true, keep = false))
    }
}
