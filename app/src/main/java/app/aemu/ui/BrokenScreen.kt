/* NeoEmu, 2026-12-16: broken-screen mode. Display-only overlay presets for the generations famous for
 * green/pink vertical lines (Note20 Ultra, S20, S21): lines, spiderweb cracks, ink bleed and flicker drawn
 * over the guest picture. Nothing here touches guest execution or input. GPL-3.0; see LICENSE. */
package app.aemu.ui

import kotlin.math.roundToInt
import kotlin.random.Random

/** A vertical line that will not go away: [x] and [width] are fractions of the guest width. */
data class BrokenLine(val x: Float, val width: Float, val pink: Boolean, val alpha: Int)

/** One impact point of the spiderweb: centre and reach as fractions of the guest size. */
data class BrokenImpact(val x: Float, val y: Float, val radius: Float, val seed: Long)

/** A patch of dead pixels / ink bleed, centre and radii as fractions of the guest size. */
data class BrokenInk(val x: Float, val y: Float, val rx: Float, val ry: Float, val seed: Long)

/**
 * How broken one preset looks. [severity] 0..100 is the preset's own level; the settings slider scales it
 * (see [BrokenScreen.effectiveSeverity]), and everything that happens by itself — fake error popups, ghost
 * touches, shaking, glitch bursts — gets more frequent as the effective severity rises.
 */
data class BrokenSpec(
    val severity: Int,
    val lines: List<BrokenLine>,
    val impacts: List<BrokenImpact>,
    val inks: List<BrokenInk>,
    /** 0..1: how hard the picture flickers. */
    val flicker: Float,
)

/** The old-phone presets. Stored by [id] in AppPrefs.HostUiOptions; unknown ids fall back to Note20 Ultra. */
enum class BrokenScreenPreset(val id: String, val spec: BrokenSpec) {
    // The famous one: several green lines, one pink, a corner impact and ink creeping from the bottom edge.
    NOTE20_ULTRA("note20_ultra", BrokenSpec(
        severity = 80,
        lines = listOf(
            BrokenLine(0.31f, 0.004f, pink = false, alpha = 235),
            BrokenLine(0.335f, 0.002f, pink = false, alpha = 160),
            BrokenLine(0.58f, 0.005f, pink = false, alpha = 245),
            BrokenLine(0.62f, 0.0025f, pink = true, alpha = 200),
            BrokenLine(0.87f, 0.003f, pink = false, alpha = 180),
        ),
        impacts = listOf(BrokenImpact(0.08f, 0.06f, 0.42f, seed = 20_986L), BrokenImpact(0.93f, 0.88f, 0.30f, seed = 20_981L)),
        inks = listOf(BrokenInk(0.04f, 0.99f, 0.30f, 0.16f, seed = 71L), BrokenInk(0.98f, 0.42f, 0.10f, 0.22f, seed = 72L)),
        flicker = 0.55f,
    )),
    // S20: the update-did-it generation — one bright green line, light cracks, mild flicker.
    S20("s20", BrokenSpec(
        severity = 45,
        lines = listOf(
            BrokenLine(0.46f, 0.004f, pink = false, alpha = 240),
            BrokenLine(0.71f, 0.002f, pink = true, alpha = 150),
        ),
        impacts = listOf(BrokenImpact(0.88f, 0.10f, 0.34f, seed = 20_988L)),
        inks = listOf(BrokenInk(0.99f, 0.97f, 0.18f, 0.12f, seed = 73L)),
        flicker = 0.30f,
    )),
    // S21 / S21 Ultra: lines in a cluster, a proper spiderweb, ink from the top corner.
    S21("s21", BrokenSpec(
        severity = 65,
        lines = listOf(
            BrokenLine(0.22f, 0.003f, pink = false, alpha = 220),
            BrokenLine(0.245f, 0.002f, pink = false, alpha = 170),
            BrokenLine(0.27f, 0.004f, pink = true, alpha = 215),
            BrokenLine(0.79f, 0.003f, pink = false, alpha = 190),
        ),
        impacts = listOf(BrokenImpact(0.50f, 0.30f, 0.55f, seed = 21_998L), BrokenImpact(0.05f, 0.72f, 0.26f, seed = 21_991L)),
        inks = listOf(BrokenInk(0.02f, 0.02f, 0.24f, 0.14f, seed = 74L), BrokenInk(0.96f, 0.99f, 0.20f, 0.10f, seed = 75L)),
        flicker = 0.45f,
    )),
    // Everything at once, for the screenshot: a wall of lines, three impacts, ink on two sides, hard flicker.
    WRECKED("wrecked", BrokenSpec(
        severity = 100,
        lines = listOf(
            BrokenLine(0.12f, 0.004f, pink = false, alpha = 240),
            BrokenLine(0.30f, 0.006f, pink = false, alpha = 250),
            BrokenLine(0.44f, 0.003f, pink = true, alpha = 230),
            BrokenLine(0.57f, 0.005f, pink = false, alpha = 245),
            BrokenLine(0.73f, 0.003f, pink = true, alpha = 210),
            BrokenLine(0.89f, 0.004f, pink = false, alpha = 235),
        ),
        impacts = listOf(
            BrokenImpact(0.15f, 0.15f, 0.50f, seed = 99_001L),
            BrokenImpact(0.85f, 0.45f, 0.46f, seed = 99_002L),
            BrokenImpact(0.40f, 0.92f, 0.40f, seed = 99_003L),
        ),
        inks = listOf(
            BrokenInk(0.00f, 0.55f, 0.20f, 0.34f, seed = 76L),
            BrokenInk(0.85f, 1.00f, 0.34f, 0.20f, seed = 77L),
            BrokenInk(0.97f, 0.05f, 0.16f, 0.16f, seed = 78L),
        ),
        flicker = 0.85f,
    )),
    ;

    companion object {
        fun of(id: String?): BrokenScreenPreset = entries.firstOrNull { it.id == id } ?: NOTE20_ULTRA
    }
}

object BrokenScreen {
    /** Preset severity scaled by the settings level (0..100, 60 = as the preset ships). */
    fun effectiveSeverity(preset: BrokenScreenPreset, level: Int): Int =
        (preset.spec.severity * level.coerceIn(0, 100) / 60f).roundToInt().coerceIn(0, 100)

    /**
     * Mean milliseconds between fake error popups at [severity]: about every 45 s when barely broken,
     * about every 4 s when wrecked. The overlay randomises around this.
     */
    fun popupIntervalMs(severity: Int): Long {
        val s = severity.coerceIn(0, 100) / 100f
        return (45_000f - 41_000f * s * s).roundToInt().toLong().coerceAtLeast(3_500L)
    }

    /** Mean milliseconds between ghost touches at [severity]. */
    fun ghostIntervalMs(severity: Int): Long {
        val s = severity.coerceIn(0, 100) / 100f
        return (18_000f - 15_500f * s).roundToInt().toLong().coerceAtLeast(2_000L)
    }

    /** Mean milliseconds between glitch bursts (flip / wrong colours / garbled text) at [severity]. */
    fun glitchIntervalMs(severity: Int): Long {
        val s = severity.coerceIn(0, 100) / 100f
        return (30_000f - 26_000f * s * s).roundToInt().toLong().coerceAtLeast(3_000L)
    }

    /** How many fake popups may stack at once at [severity]: the worse it is, the more pile up. */
    fun maxPopups(severity: Int): Int = when {
        severity >= 85 -> 3
        severity >= 55 -> 2
        else -> 1
    }

    /** Next delay around [meanMs], 0.4x..1.6x, so events feel like they happen by themselves. */
    fun jitteredDelay(meanMs: Long, rnd: Random): Long =
        (meanMs * (0.4f + rnd.nextFloat() * 1.2f)).roundToInt().toLong().coerceAtLeast(400L)
}
