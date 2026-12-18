package app.aemu.core

import android.content.Context
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest

/**
 * Added for AEmulator Plus (2026-12-01): the Vulkan bridge (native/vkbridge) for 64-bit guests of Android 7.0+ on the 64-bit engine; since 2026-12-03 also for the
 * 32-bit side of a guest (arm32 for ARM firmware, x86 for x86 and x86-64 firmware), from Android 8.0 only (see [MIN_API_32]):
 * a Vulkan 1.0 driver in the guest (vulkan.default.so, found by the loader's hw_get_module("vulkan")) that sends every call over
 * /dev/socket/aemu_vk to [VkHost], which plays them on the phone's own Vulkan.
 *
 * Opt-in: the "Vulkan renderer" setting ([VmSettings.vulkan], right under Phone GPU) turns it on. What is there: instance, device, queues, buffers, images,
 * memory (a shadow copy of what the program maps, in both directions), pipelines, descriptors, render passes, command buffers,
 * fences, semaphores, and the swapchain side Android's loader needs (VK_ANDROID_native_buffer: a frame is the host's copy of the image,
 * written into the window's gralloc buffer). Compute, offscreen rendering and presenting are tested end to end on a desktop
 * (native/vkbridge/tests), with a stand-in for the loader; not yet on a phone, so nothing is installed unless asked for, and the
 * guest's loader then behaves as before. Not there: Vulkan 1.1+ and extensions. The GPU's identity (name, vendor / device ID) is the VM's chip's ([VkIdentity]) when that chip has Vulkan.
 */
object VulkanBridge {
    const val SOCKET = "aemu_vk"
    /** the lowest API level with a Vulkan loader (Android 7.0) */
    const val MIN_API = 24
    private const val HAL_SYSTEM = "system/lib64/hw/vulkan.default.so"
    private const val HAL_VENDOR = "vendor/lib64/hw/vulkan.default.so"
    /** Added 2026-12-03: the 32-bit drivers' places (a 32-bit process of the guest loads its driver from lib/hw, not lib64/hw) */
    private const val HAL_SYSTEM_32 = "system/lib/hw/vulkan.default.so"
    private const val HAL_VENDOR_32 = "vendor/lib/hw/vulkan.default.so"
    /** Treble (8.0+): the loader opens the driver from the "sphal" namespace (/odm, /vendor), which cannot see /system/lib64/hw ("Could not load vulkan.default.so from sphal namespace") */
    private const val MIN_API_SPHAL = 26

    /**
     * Added 2026-12-03: the lowest API level the 32-bit drivers are used on (Android 8.0). The 64-bit one works from 7.0, the 32-bit ones are only meant for 8.0 and newer,
     * so a guest of 7.x gets the 64-bit driver alone (and a 32-bit-only one of 7.x none).
     */
    const val MIN_API_32 = 26

    private const val ASSET_ARM64 = "engines/vulkan/arm64/system#lib64#hw#vulkan.default.so"
    private const val ASSET_X86_64 = "engines/vulkan/x86_64/system#lib64#hw#vulkan.default.so"
    private const val ASSET_ARM32 = "engines/vulkan/arm32/system#lib#hw#vulkan.default.so"
    private const val ASSET_X86 = "engines/vulkan/x86/system#lib#hw#vulkan.default.so"

    /** one driver of the APK: its width in bits, its asset, and where it goes in a tree (the vendor place on a Treble tree that has the vendor library directory, else the system one) */
    private class Drv(val bits: Int, val asset: String, val halSystem: String, val halVendor: String, val vendorLibDir: String)

    private fun hal(d: Drv, img: GuestImage, root: File): File =
        if (img.api >= MIN_API_SPHAL && File(root, d.vendorLibDir).isDirectory) File(root, d.halVendor) else File(root, d.halSystem)

    private fun drv64(ctx: Context, arch: GuestArch): Drv? = when (arch) {
        GuestArch.ARM -> ASSET_ARM64
        GuestArch.X86_64 -> ASSET_X86_64
        else -> null
    }?.takeIf { EngineAssets.exists(ctx, it) }?.let { Drv(64, it, HAL_SYSTEM, HAL_VENDOR, "vendor/lib64") }

    /** the 32-bit side: the ARM firmware's is arm32, an x86 firmware's (and the 32-bit side of an x86-64 one, run by qemu-i386) is x86 */
    private fun drv32(ctx: Context, arch: GuestArch): Drv? = when (arch) {
        GuestArch.ARM -> ASSET_ARM32
        GuestArch.X86, GuestArch.X86_64 -> ASSET_X86
    }.takeIf { EngineAssets.exists(ctx, it) }?.let { Drv(32, it, HAL_SYSTEM_32, HAL_VENDOR_32, "vendor/lib") }

    /** every driver of the APK for this architecture, whether the tree can take it or not */
    private fun drivers(ctx: Context, arch: GuestArch): List<Drv> = listOfNotNull(drv64(ctx, arch), drv32(ctx, arch))

    /**
     * Which driver widths go into a tree of [api] that has a 64-bit side ([lib64]: system/lib64) and / or a 32-bit side ([lib32]: system/lib):
     * 64 from [MIN_API] (Android 7.0), 32 from [MIN_API_32] (Android 8.0).
     */
    internal fun bitsFor(api: Int, lib64: Boolean, lib32: Boolean): List<Int> =
        listOfNotNull(64.takeIf { lib64 && api >= MIN_API }, 32.takeIf { lib32 && api >= MIN_API_32 })

    private fun usable(d: Drv, img: GuestImage, root: File): Boolean =
        d.bits in bitsFor(img.api, File(root, "system/lib64").isDirectory, File(root, "system/lib").isDirectory)

    private fun digest(s: InputStream): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1 shl 16)
        while (true) {
            val n = s.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
        return md.digest()
    }

    /**
     * Added for NeoEmu (2026-12-10): is [f] exactly this driver of the APK - the same bytes, written as a plain file? The size
     * alone used to answer this, and it answers wrongly twice: a firmware whose own `vulkan.default.so` has the same length as
     * ours was taken for ours and deleted when the switch went off, and a symbolic link to the vendor's driver (see [install])
     * has the length of its target. The APK's drivers are a few hundred KB, so reading both costs nothing next to a start.
     */
    private fun isOurs(ctx: Context, asset: String, f: File): Boolean = runCatching {
        f.isFile && !Files.isSymbolicLink(f.toPath()) && f.length() == EngineAssets.size(ctx, asset) &&
            EngineAssets.open(ctx, asset).use { digest(it) }.contentEquals(f.inputStream().use { digest(it) })
    }.getOrDefault(false)

    /**
     * Added for NeoEmu (2026-12-10): puts [asset] at [dst] as a plain file.
     *
     * A link at [dst] is removed first and never written through. Vendors symlink the Vulkan HAL to their own driver
     * (`vendor/lib64/hw/vulkan.default.so -> vulkan.mali.so`, the same in /system and the 32-bit directories); writing the link
     * path opens the target, so the bridge used to truncate the firmware's real Mali driver and fill it with the bridge's bytes.
     * Switching the bridge off then deleted the link and left that driver corrupted for good - the guest's own Vulkan (an app
     * with the setting off, hwui on skiavk) failed to initialize from then on, with nothing in the log pointing at the bridge.
     * (The app's other installers delete a link before writing for this reason: X86SoftwareGles.installMissing,
     * TreeFixer.installAsset.)
     *
     * The file is written beside [dst] and renamed over it, so a start that is interrupted half way never leaves a half driver
     * where a loader will find it.
     */
    private fun install(ctx: Context, asset: String, dst: File) {
        dst.parentFile?.mkdirs()
        val tmp = File(dst.parentFile, dst.name + ".aemu-new")
        tmp.delete()
        try {
            EngineAssets.open(ctx, asset).use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
            tmp.setReadable(true, false); tmp.setExecutable(true, false)
        } catch (t: Throwable) { tmp.delete(); throw t }
        if (Files.isSymbolicLink(dst.toPath()) || dst.exists()) dst.delete()
        if (tmp.renameTo(dst)) return
        // (a rename cannot cross a file system, and the directory may refuse it: the direct write is the fallback)
        if (Files.isSymbolicLink(dst.toPath()) || dst.exists()) {
            // The delete above failed, so the way is not clear: dst.outputStream() would open whatever is still there. A link
            // would truncate the firmware's own driver (see above), and a file that would not be removed is not ours to
            // overwrite either. Fail without writing through it, so the caller logs it and no driver is left half written.
            tmp.delete()
            throw IOException("cannot replace ${dst.path}: it is still there after the delete and the rename failed")
        }
        try {
            EngineAssets.open(ctx, asset).use { i -> dst.outputStream().use { o -> i.copyTo(o) } }
            dst.setReadable(true, false); dst.setExecutable(true, false)
        } finally { tmp.delete() }
    }

    /** this guest could use the bridge: 64-bit engine, a tree with a side the bridge has a driver for (64-bit from Android 7.0, 32-bit from 8.0), and that driver in the APK */
    fun possible(ctx: Context, img: GuestImage, root: File): Boolean =
        img.engine == Engine.N64 && drivers(ctx, img.arch).any { usable(it, img, root) }

    /**
     * Installs the drivers into the tree (vendor/lib64/hw or vendor/lib/hw on 8.0+, else system/lib64/hw; the 32-bit one only on 8.0+, see [MIN_API_32]) and starts [VkHost] when
     * [wanted] (the setting); removes our drivers again when it does not (the same bytes: a firmware's own vulkan.default.so is left alone). Sets the properties the guest
     * needs in [overrides]. Returns true when the host is listening.
     */
    fun prepare(ctx: Context, img: GuestImage, wanted: Boolean, root: File, socket: File, overrides: MutableMap<String, String>, log: (String) -> Unit,
                gpuVendor: String = "", gpuRenderer: String = ""): Boolean {
        val all = drivers(ctx, img.arch)
        if (all.isEmpty()) return false
        for (d in all) {
            val dst = hal(d, img, root)
            // a copy of ours in the other place (this one was installed to system/ before) must go, whichever way the switch is
            for (o in listOf(File(root, d.halSystem), File(root, d.halVendor))) {
                if (o != dst && isOurs(ctx, d.asset, o)) o.delete()
            }
            if (!wanted && isOurs(ctx, d.asset, dst)) { dst.delete(); log("Vulkan bridge: switched off, ${d.bits}-bit driver removed") }
        }
        if (!wanted) return false
        val use = if (img.engine == Engine.N64) all.filter { usable(it, img, root) } else emptyList()
        // (a driver of ours that this tree cannot use - the 32-bit one on Android 7.x - is not left behind either)
        for (d in all) if (d !in use) {
            val dst = hal(d, img, root)
            if (isOurs(ctx, d.asset, dst)) dst.delete()
        }
        if (use.isEmpty()) { log("Vulkan bridge: not for this guest (needs a 64-bit tree of Android $MIN_API+, or a 32-bit one of Android $MIN_API_32+, on the 64-bit engine)"); return false }
        val targets = use.map { it to hal(it, img, root) }
        val r = runCatching {
            for ((d, dst) in targets) {
                if (isOurs(ctx, d.asset, dst)) { dst.setReadable(true, false); dst.setExecutable(true, false) } else install(ctx, d.asset, dst)
            }
            socket.parentFile?.mkdirs()
            // Added 2026-12-01: the guest is shown the Vulkan identity of the chip the VM reports (null: the chip has no Vulkan, or the Host chip: the phone's own)
            val id = VkIdentity.of(gpuVendor, gpuRenderer)
            val applied = VkHost.identity(id)
            log(when {
                id == null -> "Vulkan bridge: guest sees the phone's own GPU identity" + if (gpuRenderer.isNotBlank()) " (${gpuRenderer.take(40)} has no Vulkan identity)" else ""
                applied -> "Vulkan bridge: guest sees ${id.name} (vendor 0x${Integer.toHexString(id.vendorId)}, device 0x${Integer.toHexString(id.deviceId)})"
                else -> "Vulkan bridge: the VM reports ${id.name} but libaemuvk.so predates it: the guest sees the phone's GPU (rebuild it: sh native/vkbridge/build-host-zig.sh)"
            })
            VkHost.start(socket.absolutePath)
        }.getOrElse { it.toString() }
        log("Vulkan bridge (${img.arch.id}, ${targets.joinToString { (d, dst) -> "${d.bits}-bit ${dst.relativeTo(root).path}" }}): $r, shows Vulkan ${guestVulkanVersion(img.api)}")
        if (r == "ok") log("Vulkan bridge host: ${VkHost.probe()}")
        if (r != "ok") { for ((d, dst) in targets) if (isOurs(ctx, d.asset, dst)) dst.delete(); return false }       // (no driver is better than one with nothing behind it: the guest sees no Vulkan)
        overrides["ro.hardware.vulkan"] = "default"
        return true
    }

    /** the lowest API level whose hwui has the Skia Vulkan pipeline selected by debug.hwui.renderer=skiavk and ro.hwui.use_vulkan (Android 10) */
    const val MIN_API_HWUI = 29

    /** the lowest API level whose guest driver shows Vulkan 1.1 (Android 9); below it the driver shows 1.0 (see vk_level in native/vkbridge/guest.c) */
    const val MIN_API_VULKAN_1_1 = 28

    /** the Vulkan version the guest driver shows for [api]: 1.1 on Android 9 and newer, 1.0 on Android 7 / 8 */
    fun guestVulkanVersion(api: Int): String = if (api >= MIN_API_VULKAN_1_1) "1.1" else "1.0"

    /**
     * Whether hwui should draw through Vulkan: the bridge is up ([bridgeUp]: the setting is on and the host listens) and [api] has a Skia Vulkan pipeline
     * (Android 10+, which is also when hwui wants a 1.1 driver: the guest driver shows 1.1 from Android 9). Otherwise hwui stays on Skia over GL, as before.
     */
    fun hwuiVulkan(api: Int, bridgeUp: Boolean): Boolean = bridgeUp && api >= MIN_API_HWUI

    fun stop() = VkHost.stop()
}
