package app.aemu.importer

import app.aemu.core.SystemLayout

/**
 * Added for NeoEmu (2026-12-15): what an import records beyond the extracted files, in one place so that the normal and the
 * "빠른 임포트" (fast) mode can be read and tested without an Android Context under [Importer].
 *
 * Neither mode changes what is written into the guest tree: every file, its mode and every symlink of the firmware's system /
 * vendor / product partitions are extracted the same way, and the boot ramdisk, the CSC and the guest-side services are handled
 * before either flag is looked at. What [fast] drops is the bookkeeping that only a *later* block-based OTA needs:
 *
 *  - [recordsLayout]: the SHA-1 of every extracted file and the partition layout derived from it (`SystemLayout.Capture`). A
 *    block OTA is applied to the stock image rebuilt from that layout, so without it [app.aemu.core.DeltaOta] refuses the OTA
 *    (the VM keeps working; the update is reported as not applicable) instead of writing a wrong image.
 *  - [recordsSquashLayout]: the same for a SquashFS /system, where the image is described instead of kept.
 *
 * A normal import sets both, which is what makes the machine updatable by a block OTA.
 */
object ImportBookkeeping {
    /** Whether the layout (and with it the per-file digest) of the image mounted at [mount] is recorded. */
    fun recordsLayout(fast: Boolean, mount: String): Boolean = !fast && SystemLayout.partitionOf(mount) != null

    /** Whether a SquashFS image of [mount] has its layout captured instead of the image being kept ([keep] from the caller). */
    fun recordsSquashLayout(fast: Boolean, keep: Boolean): Boolean = !fast && keep
}
