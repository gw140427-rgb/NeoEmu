/* AEmulator Sunset addition, 2026-10-03. GPL-3.0. */
package app.aemu.core

/**
 * Host window policy never transforms the guest framebuffer or its input axes. The whole VM window (tab bar, guest screen,
 * navigation bar, floating pads) follows the host's rotation as one; the guest keeps its own orientation and size.
 */
internal object HostDisplayPolicy {
    /** Android's own tablet breakpoint (Configuration.SMALLEST_SCREEN_WIDTH_DP_UNDEFINED is 0 on a phone that never reports one). */
    const val TABLET_MIN_WIDTH_DP = 600
    /**
     * Whether the VM window may turn with the host's rotation at all: a tablet (smallest width 600 dp and up) may, a phone's
     * window stays in its natural orientation (its guest UI is laid out for it). Read as the `tablet` flag by the callers
     * (VmActivity, AppSettingsActivity), so every row below (navbar turns, icon rotation, floating pads) depends on it.
     *
     * Fixed for NeoEmu (2026-12-15): the body had become a constant `true`, which made every phone take the tablet path: the
     * navigation bar and the floating pads were rotated by the window's own turn instead of the physical one, so the pads sat
     * 90 degrees off after a rotation (HostDisplayPolicyTest.tabletsCanRotateButPhonesRemainFixed).
     */
    fun rotateWindow(smallestWidthDp: Int) = smallestWidthDp >= TABLET_MIN_WIDTH_DP
    fun controlsTurns(tablet: Boolean, rotateNavbar: Boolean, windowTurns: Int) =
        if (tablet && !rotateNavbar) Math.floorMod(windowTurns, 4) else 0
    fun controlIconRotation(tablet: Boolean, rotateNavbar: Boolean, physicalTurns: Int, windowTurns: Int) =
        if (tablet) if (rotateNavbar) 0f else -Math.floorMod(windowTurns, 4) * 90f
        else iconRotation(physicalTurns, windowTurns)
    /** The floating button bar is laid out in the window's own frame: a tablet's window already turns with the device. */
    fun floatingIconRotation(tablet: Boolean, physicalTurns: Int, windowTurns: Int) =
        if (tablet) 0f else iconRotation(physicalTurns, windowTurns)
    fun iconRotation(physicalTurns: Int, windowTurns: Int): Float =
        -Math.floorMod(physicalTurns - windowTurns, 4) * 90f
    fun iconTurns(angle: Int, previous: Int): Int {
        if (angle !in 0..359) return previous
        val candidate = ((angle + 45) / 90) % 4
        val center = candidate * 90
        val distance = minOf(Math.floorMod(angle - center, 360), Math.floorMod(center - angle, 360))
        return if (distance <= 30) candidate else previous // hysteresis around diagonal positions
    }
}
