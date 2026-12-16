/* NeoEmu, 2026-12-16: broken-screen mode overlay. Display only: this view never takes touches and never
 * talks to the guest, so guest execution and real input are untouched. The fake error popups, ghost touches,
 * shaking and glitch bursts are all drawn here; how often they happen scales with the severity.
 * GPL-3.0; see LICENSE. */
package app.aemu.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import app.aemu.R
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

class BrokenScreenOverlayView(context: Context) : View(context) {

    private var preset: BrokenScreenPreset = BrokenScreenPreset.NOTE20_ULTRA
    private var level: Int = 60
    private var severity: Int = 0
    private var enabledMode: Boolean = false
    private var effects: Set<BrokenEffect> = BrokenEffect.entries.toSet()
    private var startedAt = 0L

    private val rnd = Random(System.nanoTime())
    private var running = false
    private var nextPopupAt = 0L
    private var nextGhostAt = 0L
    private var nextGlitchAt = 0L
    private var shakeUntil = 0L

    // Brick stage: black screen until the power button revives it. Display only — the guest keeps
    // running underneath; a long power press additionally reboots the guest for real (VmActivity).
    private var bricked = false
    private var brickSince = 0L
    private var brickAgainAt = 0L
    private var bootUntil = 0L
    private var bootLoopsLeft = 0

    // Extra-effect bursts, each with its own next/until clock.
    private var nextThermalAt = 0L; private var thermalUntil = 0L
    private var nextCameraAt = 0L; private var cameraUntil = 0L
    private var nextSpeakerAt = 0L; private var speakerUntil = 0L
    private var nextBootLoopAt = 0L; private var bootLoopUntil = 0L
    private var nextDownloadAt = 0L; private var downloadUntil = 0L
    private var nextRecoveryAt = 0L; private var recoveryUntil = 0L
    private var nextSpenAt = 0L; private var spenUntil = 0L

    private data class Popup(val text: String, val bornAt: Long, val ttlMs: Long, val dx: Float, val dy: Float)
    private data class Ghost(var x: Float, var y: Float, var vx: Float, var vy: Float, val bornAt: Long, val ttlMs: Long)
    private enum class Glitch { FLIP, COLORS, GARBLE, TEAR, RGB }
    private var glitch: Glitch? = null
    private var glitchUntil = 0L
    private var glitchSeed = 0L

    private val popups = mutableListOf<Popup>()
    private val ghosts = mutableListOf<Ghost>()

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT }
    private val monoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.MONOSPACE }

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = GONE
    }

    /** Display only: touches fall through to the guest screen below, always. */
    override fun onTouchEvent(event: MotionEvent): Boolean = false

    fun setMode(enabled: Boolean, preset: BrokenScreenPreset, level: Int,
                effects: Set<BrokenEffect> = BrokenEffect.entries.toSet()) {
        val changed = enabled != enabledMode || preset != this.preset || level != this.level || effects != this.effects
        enabledMode = enabled
        this.preset = preset
        this.level = level
        this.effects = effects
        severity = if (enabled) BrokenScreen.effectiveSeverity(preset, level) else 0
        visibility = if (enabled) VISIBLE else GONE
        if (!enabled) {
            popups.clear(); ghosts.clear(); glitch = null
            bricked = false; bootUntil = 0L; bootLoopsLeft = 0
            stopLoop()
        } else if (changed) {
            val now = SystemClock.uptimeMillis()
            startedAt = now
            // First popup/ghost/glitch come soon after switching on, then at the severity's pace.
            nextPopupAt = now + BrokenScreen.jitteredDelay(BrokenScreen.popupIntervalMs(severity) / 3, rnd)
            nextGhostAt = now + BrokenScreen.jitteredDelay(BrokenScreen.ghostIntervalMs(severity) / 2, rnd)
            nextGlitchAt = now + BrokenScreen.jitteredDelay(BrokenScreen.glitchIntervalMs(severity) / 2, rnd)
            val fx = BrokenScreen.effectIntervalMs(severity)
            nextThermalAt = now + BrokenScreen.jitteredDelay(fx / 3, rnd)
            nextCameraAt = now + BrokenScreen.jitteredDelay(fx / 2, rnd)
            nextSpeakerAt = now + BrokenScreen.jitteredDelay(fx / 2, rnd)
            nextBootLoopAt = now + BrokenScreen.jitteredDelay(fx, rnd)
            nextDownloadAt = now + BrokenScreen.jitteredDelay(fx * 2, rnd)
            nextRecoveryAt = now + BrokenScreen.jitteredDelay(fx * 2 + fx / 2, rnd)
            nextSpenAt = now + BrokenScreen.jitteredDelay(fx / 3, rnd)
            // The brick preset dies shortly after the machine opens; other presets start alive.
            bricked = false; bootUntil = 0L; bootLoopsLeft = 0
            brickAgainAt = if (preset.spec.brick) now + 2_500L else 0L
            startLoop()
        }
        invalidate()
    }

    /** True while the brick stage has the screen black. */
    val isBricked: Boolean get() = enabledMode && bricked

    /** Kill the picture now (menu: "brick it"). Only works while broken-screen mode is on. */
    fun brickNow() {
        if (!enabledMode) return
        bricked = true
        brickSince = SystemClock.uptimeMillis()
        bootUntil = 0L; bootLoopsLeft = 0
        popups.clear(); ghosts.clear()
        startLoop()
        invalidate()
    }

    /**
     * The power button against a brick: boot-logo theatre, a couple of boot loops if that effect is
     * on, then the (still broken) picture comes back. Returns true when it handled the press, so
     * VmActivity does not also send the key to the guest.
     */
    fun reviveWithPower(): Boolean {
        if (!isBricked) return false
        val now = SystemClock.uptimeMillis()
        bricked = false
        bootUntil = now + 2_600L
        bootLoopsLeft = if (BrokenEffect.BOOT_LOOP in effects) 2 else 0
        // A brick preset does not stay alive for long.
        brickAgainAt = if (preset.spec.brick) now + 45_000L + rnd.nextLong(30_000L) else 0L
        startLoop()
        invalidate()
        return true
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            step()
            invalidate()
            postDelayed(this, TICK_MS)
        }
    }

    private fun startLoop() {
        if (running || !isAttachedToWindow) return
        running = true
        postDelayed(tick, TICK_MS)
    }

    private fun stopLoop() {
        running = false
        removeCallbacks(tick)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (enabledMode) startLoop()
    }

    override fun onDetachedFromWindow() {
        stopLoop()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE && enabledMode) startLoop() else if (visibility != VISIBLE) stopLoop()
    }

    private fun step() {
        val now = SystemClock.uptimeMillis()
        // Brick stage: die when told to, stay dead until the power button, loop the boot logo a
        // couple of times on the way back if the boot-loop effect is on.
        if (!bricked && brickAgainAt in 1..now && bootUntil <= now) brickNow()
        if (bootUntil in 1..now) {
            if (bootLoopsLeft > 0) {
                bootLoopsLeft--
                bootUntil = now + 1_400L // black gap, then the logo again (drawn while bootUntil runs)
            } else bootUntil = 0L
        }
        if (bricked) return // a brick does nothing, beautifully

        fun burst(nextAt: Long, effect: BrokenEffect, meanMs: Long, fire: (Long) -> Unit): Long {
            if (now < nextAt) return nextAt
            if (effect in effects) fire(now)
            return now + BrokenScreen.jitteredDelay(meanMs, rnd)
        }
        val fx = BrokenScreen.effectIntervalMs(severity)
        nextThermalAt = burst(nextThermalAt, BrokenEffect.THERMAL, fx) { thermalUntil = it + 6_000L + rnd.nextLong(6_000L) }
        nextCameraAt = burst(nextCameraAt, BrokenEffect.CAMERA_BLUR, fx) { cameraUntil = it + 4_000L + rnd.nextLong(4_000L) }
        nextSpeakerAt = burst(nextSpeakerAt, BrokenEffect.SPEAKER_CRACKLE, fx) { speakerUntil = it + 2_500L + rnd.nextLong(2_500L) }
        nextBootLoopAt = burst(nextBootLoopAt, BrokenEffect.BOOT_LOOP, fx * 2) { bootLoopUntil = it + 7_000L }
        nextDownloadAt = burst(nextDownloadAt, BrokenEffect.DOWNLOAD_MODE, fx * 3) { downloadUntil = it + 6_000L }
        nextRecoveryAt = burst(nextRecoveryAt, BrokenEffect.RECOVERY_MODE, fx * 3) { recoveryUntil = it + 6_000L }
        nextSpenAt = burst(nextSpenAt, BrokenEffect.SPEN_FINGERPRINT, fx) { spenUntil = it + 4_500L }

        if (now >= nextPopupAt) {
            if (popups.size < BrokenScreen.maxPopups(severity)) {
                val errors = resources.getStringArray(R.array.broken_fake_errors)
                if (errors.isNotEmpty()) popups += Popup(
                    text = errors[rnd.nextInt(errors.size)],
                    bornAt = now,
                    ttlMs = 3_500L + rnd.nextLong(3_500L),
                    dx = (rnd.nextFloat() - 0.5f) * 0.10f,
                    dy = (rnd.nextFloat() - 0.5f) * 0.16f + popups.size * 0.045f,
                )
            }
            nextPopupAt = now + BrokenScreen.jitteredDelay(BrokenScreen.popupIntervalMs(severity), rnd)
        }
        popups.removeAll { now - it.bornAt > it.ttlMs }

        if (now >= nextGhostAt) {
            ghosts += Ghost(
                x = 0.15f + rnd.nextFloat() * 0.7f,
                y = 0.15f + rnd.nextFloat() * 0.7f,
                vx = (rnd.nextFloat() - 0.5f) * 0.0016f,
                vy = (rnd.nextFloat() - 0.5f) * 0.0016f,
                bornAt = now,
                ttlMs = 1_800L + rnd.nextLong(2_200L),
            )
            nextGhostAt = now + BrokenScreen.jitteredDelay(BrokenScreen.ghostIntervalMs(severity), rnd)
        }
        for (g in ghosts) {
            g.x = (g.x + g.vx).coerceIn(0.02f, 0.98f)
            g.y = (g.y + g.vy).coerceIn(0.02f, 0.98f)
            if (rnd.nextFloat() < 0.03f) { // the phantom finger changes its mind
                g.vx = (rnd.nextFloat() - 0.5f) * 0.0022f
                g.vy = (rnd.nextFloat() - 0.5f) * 0.0022f
            }
        }
        ghosts.removeAll { now - it.bornAt > it.ttlMs }

        if (now >= nextGlitchAt) {
            glitch = Glitch.entries[rnd.nextInt(Glitch.entries.size)]
            glitchSeed = rnd.nextLong()
            glitchUntil = now + 350L + rnd.nextLong(900L)
            if (severity >= 50 && rnd.nextFloat() < 0.6f) shakeUntil = now + 300L + rnd.nextLong(700L)
            nextGlitchAt = now + BrokenScreen.jitteredDelay(BrokenScreen.glitchIntervalMs(severity), rnd)
        }
        if (glitch != null && now > glitchUntil) glitch = null
    }

    override fun onDraw(canvas: Canvas) {
        if (!enabledMode || width == 0 || height == 0) return
        val now = SystemClock.uptimeMillis()
        val w = width.toFloat()
        val h = height.toFloat()
        val spec = preset.spec
        val sev = severity / 100f

        // Full-screen stages take over the whole guest picture.
        when {
            bricked -> { drawBrick(canvas, w, h, now); return }
            bootUntil > now -> { drawBootLogo(canvas, w, h, now); return }
            downloadUntil > now && BrokenEffect.DOWNLOAD_MODE in effects -> { drawDownloadMode(canvas, w, h, now); return }
            recoveryUntil > now && BrokenEffect.RECOVERY_MODE in effects -> { drawRecoveryMode(canvas, w, h, now); return }
            bootLoopUntil > now && BrokenEffect.BOOT_LOOP in effects -> { drawBootLoop(canvas, w, h, now); return }
        }

        canvas.save()
        // The whole picture shakes by itself now and then; worse presets also tremble a little all the time.
        val shaking = now < shakeUntil
        val amp = (if (shaking) 7f else 0f) + sev * sev * 1.6f
        if (amp > 0.2f) canvas.translate((rnd.nextFloat() - 0.5f) * 2f * amp, (rnd.nextFloat() - 0.5f) * 2f * amp)
        if (glitch == Glitch.FLIP) {
            // Upside down for a blink: the overlay flips, the guest underneath never knows.
            canvas.translate(0f, h)
            canvas.scale(1f, -1f)
        }

        drawLines(canvas, w, h, now, sev)
        for (impact in spec.impacts) drawCracks(canvas, w, h, impact)
        for (ink in spec.inks) drawInk(canvas, w, h, ink)
        drawFlicker(canvas, w, h, now, spec.flicker, sev)
        when (glitch) {
            Glitch.COLORS -> drawWrongColors(canvas, w, h)
            Glitch.GARBLE -> drawGarbledText(canvas, w, h)
            Glitch.TEAR -> drawTearing(canvas, w, h)
            Glitch.RGB -> drawRgbSplit(canvas, w, h, now, sev)
            Glitch.FLIP, null -> Unit
        }
        for (g in ghosts) drawGhost(canvas, w, h, g, now)
        for (p in popups) drawPopup(canvas, w, h, p, now)
        canvas.restore()

        // Extra dying-phone effects, drawn steady (not shaking with the picture).
        if (BrokenEffect.BURN_IN in effects) drawBurnIn(canvas, w, h, sev)
        if (cameraUntil > now && BrokenEffect.CAMERA_BLUR in effects) drawCameraBlur(canvas, w, h, now)
        if (thermalUntil > now && BrokenEffect.THERMAL in effects) drawThermal(canvas, w, h, now)
        if (speakerUntil > now && BrokenEffect.SPEAKER_CRACKLE in effects) drawSpeakerCrackle(canvas, w, h, now)
        if (spenUntil > now && BrokenEffect.SPEN_FINGERPRINT in effects) drawSpenFingerprint(canvas, w, h, now)
        if (BrokenEffect.BATTERY_DRAIN in effects || BrokenEffect.NO_CHARGE in effects) drawBattery(canvas, w, h, now)
    }

    // ---- brick / boot / download / recovery full-screen stages (all theatre; guest untouched) ----

    private fun fillBlack(canvas: Canvas, w: Float, h: Float) {
        paint.style = Paint.Style.FILL; paint.xfermode = null
        paint.color = Color.BLACK; paint.alpha = 255
        canvas.drawRect(0f, 0f, w, h, paint)
    }

    private fun centreText(canvas: Canvas, w: Float, y: Float, text: String, size: Float, color: Int, alpha: Int = 255, bold: Boolean = false) {
        textPaint.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        textPaint.textSize = size; textPaint.color = color; textPaint.alpha = alpha
        textPaint.textAlign = Paint.Align.CENTER
        canvas.drawText(text, w / 2f, y, textPaint)
        textPaint.textAlign = Paint.Align.LEFT
    }

    private fun drawBrick(canvas: Canvas, w: Float, h: Float, now: Long) {
        fillBlack(canvas, w, h)
        // One green line survives, because of course it does. And a faint LED blink up top.
        paint.style = Paint.Style.FILL; paint.xfermode = null
        paint.color = Color.rgb(0, 255, 65); paint.alpha = 70
        canvas.drawRect(w * 0.5f - 1f, 0f, w * 0.5f + 1f, h, paint)
        if ((now / 900L) % 4L == 0L) {
            paint.color = Color.rgb(255, 60, 60); paint.alpha = 160
            canvas.drawCircle(w * 0.5f, h * 0.03f, w * 0.008f + 2f, paint)
        }
        // After a while, a whisper of a hint so nobody is stuck with a black guest forever.
        if (now - brickSince > 5_000L) {
            centreText(canvas, w, h * 0.94f, context.getString(R.string.broken_brick_hint),
                w * 0.034f, Color.rgb(120, 120, 128), alpha = 150)
        }
    }

    private fun drawBootLogo(canvas: Canvas, w: Float, h: Float, now: Long) {
        fillBlack(canvas, w, h)
        // Logo, black gap, logo again while boot loops remain.
        val phase = (bootUntil - now) % 1_400L
        if (bootLoopsLeft > 0 && phase < 450L) return
        centreText(canvas, w, h * 0.46f, context.getString(R.string.broken_boot_logo),
            w * 0.085f, Color.WHITE, bold = true)
        centreText(canvas, w, h * 0.52f, context.getString(R.string.broken_boot_sub),
            w * 0.036f, Color.rgb(160, 160, 168))
        // A progress bar that never quite finishes.
        val t = ((now % 2_600L) / 2_600f)
        paint.style = Paint.Style.FILL; paint.xfermode = null
        paint.color = Color.rgb(60, 60, 68); paint.alpha = 255
        canvas.drawRect(w * 0.3f, h * 0.58f, w * 0.7f, h * 0.58f + 5f, paint)
        paint.color = Color.rgb(0, 200, 255)
        canvas.drawRect(w * 0.3f, h * 0.58f, w * (0.3f + 0.38f * t), h * 0.58f + 5f, paint)
    }

    private fun drawBootLoop(canvas: Canvas, w: Float, h: Float, now: Long) {
        // Logo for a bit, black for a bit, repeat. It is never going to finish booting.
        val cycle = (bootLoopUntil - now) % 2_333L
        if (cycle < 800L) { fillBlack(canvas, w, h); return }
        bootUntil = now + cycle // reuse the logo drawing for this cycle
        drawBootLogo(canvas, w, h, now)
        bootUntil = 0L
    }

    private fun drawDownloadMode(canvas: Canvas, w: Float, h: Float, now: Long) {
        paint.style = Paint.Style.FILL; paint.xfermode = null
        paint.color = Color.rgb(0, 128, 128); paint.alpha = 255
        canvas.drawRect(0f, 0f, w, h, paint)
        centreText(canvas, w, h * 0.30f, context.getString(R.string.broken_download_title),
            w * 0.07f, Color.WHITE, bold = true)
        centreText(canvas, w, h * 0.38f, context.getString(R.string.broken_download_sub),
            w * 0.038f, Color.rgb(220, 245, 245))
        // Stuck at 47% forever.
        paint.color = Color.rgb(0, 90, 90)
        canvas.drawRect(w * 0.18f, h * 0.48f, w * 0.82f, h * 0.48f + h * 0.02f, paint)
        paint.color = Color.WHITE
        canvas.drawRect(w * 0.18f, h * 0.48f, w * (0.18f + 0.64f * 0.47f), h * 0.48f + h * 0.02f, paint)
        centreText(canvas, w, h * 0.56f, "47%", w * 0.05f, Color.WHITE, bold = true)
        if ((now / 700L) % 2L == 0L) {
            centreText(canvas, w, h * 0.64f, context.getString(R.string.broken_download_warn),
                w * 0.036f, Color.rgb(255, 230, 150))
        }
    }

    private fun drawRecoveryMode(canvas: Canvas, w: Float, h: Float, now: Long) {
        fillBlack(canvas, w, h)
        monoPaint.textAlign = Paint.Align.LEFT
        monoPaint.textSize = w * 0.042f
        val lines = context.resources.getStringArray(R.array.broken_recovery_lines)
        val highlight = ((now / 1_100L) % maxOf(1, lines.size - 1)).toInt() + 1
        var y = h * 0.16f
        for ((i, line) in lines.withIndex()) {
            if (i == highlight) {
                paint.style = Paint.Style.FILL; paint.xfermode = null
                paint.color = Color.rgb(0, 90, 200); paint.alpha = 255
                canvas.drawRect(w * 0.06f, y - monoPaint.textSize, w * 0.94f, y + monoPaint.textSize * 0.35f, paint)
            }
            monoPaint.color = if (i == 0) Color.rgb(255, 210, 60) else Color.rgb(210, 220, 255)
            monoPaint.alpha = 255
            canvas.drawText(line, w * 0.09f, y, monoPaint)
            y += monoPaint.textSize * 1.7f
        }
    }

    // ---- extra effect bursts ----

    private fun banner(canvas: Canvas, w: Float, h: Float, topFrac: Float, title: String, body: String, accent: Int) {
        val left = w * 0.07f; val right = w * 0.93f
        val top = h * topFrac; val pad = w * 0.04f
        val titleSize = w * 0.044f; val bodySize = w * 0.037f
        val bottom = top + pad * 2f + titleSize * 1.4f + bodySize * 1.5f
        paint.style = Paint.Style.FILL; paint.xfermode = null
        paint.color = Color.rgb(28, 28, 34); paint.alpha = 238
        canvas.drawRoundRect(RectF(left, top, right, bottom), w * 0.04f, w * 0.04f, paint)
        paint.color = accent; paint.alpha = 255
        canvas.drawRect(left, top, left + w * 0.014f, bottom, paint)
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.typeface = Typeface.DEFAULT_BOLD; textPaint.textSize = titleSize
        textPaint.color = Color.WHITE; textPaint.alpha = 255
        canvas.drawText(title, left + pad, top + pad + titleSize, textPaint)
        textPaint.typeface = Typeface.DEFAULT; textPaint.textSize = bodySize
        textPaint.color = Color.rgb(200, 200, 208)
        canvas.drawText(body, left + pad, top + pad + titleSize * 1.4f + bodySize, textPaint)
    }

    private fun drawThermal(canvas: Canvas, w: Float, h: Float, now: Long) {
        // Brightness drops hard and stays dropped while the warning is up.
        paint.style = Paint.Style.FILL; paint.xfermode = null
        paint.color = Color.BLACK; paint.alpha = BrokenScreen.thermalDimAlpha(severity)
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.color = Color.rgb(255, 90, 0); paint.alpha = 26
        canvas.drawRect(0f, 0f, w, h, paint)
        banner(canvas, w, h, 0.06f,
            context.getString(R.string.broken_thermal_title, BrokenScreen.fakeTemperatureC(severity)),
            context.getString(R.string.broken_thermal_body), Color.rgb(255, 120, 0))
    }

    private fun drawBattery(canvas: Canvas, w: Float, h: Float, now: Long) {
        val charging = BrokenEffect.NO_CHARGE in effects
        val pct = BrokenScreen.batteryPercentAt(now - startedAt, severity, charging)
        // Fake status pill, top right: percent falling off a cliff, plug with an X when not charging.
        val pillW = w * 0.34f; val pillH = h * 0.045f
        val left = w - pillW - w * 0.03f; val top = h * 0.025f
        paint.style = Paint.Style.FILL; paint.xfermode = null
        paint.color = Color.BLACK; paint.alpha = 190
        canvas.drawRoundRect(RectF(left, top, left + pillW, top + pillH), pillH / 2f, pillH / 2f, paint)
        val low = pct <= 20
        paint.color = if (low && (now / 500L) % 2L == 0L) Color.rgb(255, 60, 60) else Color.WHITE
        paint.alpha = 255
        val bx = left + pillW * 0.08f; val by = top + pillH * 0.28f
        val bw = pillW * 0.34f; val bh = pillH * 0.44f
        paint.style = Paint.Style.STROKE; paint.strokeWidth = 2.5f
        canvas.drawRoundRect(RectF(bx, by, bx + bw, by + bh), 4f, 4f, paint)
        paint.style = Paint.Style.FILL
        canvas.drawRect(bx + bw, by + bh * 0.3f, bx + bw + 4f, by + bh * 0.7f, paint)
        paint.color = if (low) Color.rgb(255, 60, 60) else Color.rgb(0, 220, 110)
        canvas.drawRect(bx + 3f, by + 3f, bx + 3f + (bw - 6f) * pct / 100f, by + bh - 3f, paint)
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.typeface = Typeface.DEFAULT_BOLD; textPaint.textSize = pillH * 0.52f
        textPaint.color = if (low) Color.rgb(255, 90, 90) else Color.WHITE; textPaint.alpha = 255
        val label = if (charging) "$pct% ✕⚡" else "$pct%"
        canvas.drawText(label, bx + bw + pillW * 0.10f, top + pillH * 0.70f, textPaint)
        if (charging && (now / 1_600L) % 3L == 0L) {
            banner(canvas, w, h, 0.10f, context.getString(R.string.broken_no_charge_title),
                context.getString(R.string.broken_no_charge_body), Color.rgb(255, 200, 0))
        } else if (BrokenEffect.BATTERY_DRAIN in effects && low && (now / 1_600L) % 3L == 1L) {
            banner(canvas, w, h, 0.10f, context.getString(R.string.broken_battery_title, pct),
                context.getString(R.string.broken_battery_body), Color.rgb(255, 60, 60))
        }
    }

    private fun drawCameraBlur(canvas: Canvas, w: Float, h: Float, now: Long) {
        // A milky veil and focus brackets hunting back and forth: never locks, never sharp.
        paint.style = Paint.Style.FILL; paint.xfermode = null
        paint.color = Color.WHITE; paint.alpha = 58
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.color = Color.rgb(180, 200, 220); paint.alpha = 40
        canvas.drawRect(w * 0.012f, 0f, w, h, paint) // doubled edge, like a smeared lens
        val hunt = 0.30f + sin(now / 280.0).toFloat() * 0.10f
        val cx = w * 0.5f; val cy = h * 0.46f
        val half = w * hunt / 2f; val arm = w * 0.07f
        paint.style = Paint.Style.STROKE; paint.strokeWidth = 4f
        paint.color = if ((now / 600L) % 2L == 0L) Color.rgb(255, 210, 0) else Color.WHITE
        paint.alpha = 230
        for ((sx, sy) in listOf(-1f to -1f, 1f to -1f, -1f to 1f, 1f to 1f)) {
            val x = cx + sx * half; val y = cy + sy * half
            canvas.drawLine(x, y, x - sx * arm, y, paint)
            canvas.drawLine(x, y, x, y - sy * arm, paint)
        }
        centreText(canvas, w, h * 0.78f, context.getString(R.string.broken_camera_body),
            w * 0.038f, Color.WHITE, alpha = 220)
    }

    private fun drawSpeakerCrackle(canvas: Canvas, w: Float, h: Float, now: Long) {
        // Visual only: a waveform tearing itself apart. No host audio is played.
        val midY = h * 0.82f; val amp = h * 0.055f
        val r = Random(now / 90L)
        paint.style = Paint.Style.STROKE; paint.xfermode = null
        paint.strokeWidth = 3.5f; paint.color = Color.rgb(255, 80, 80); paint.alpha = 235
        val path = Path()
        val steps = 48
        for (i in 0..steps) {
            val x = w * 0.08f + w * 0.84f * i / steps
            val spike = if (r.nextFloat() < 0.18f) (r.nextFloat() - 0.5f) * 2.4f else (r.nextFloat() - 0.5f)
            val y = midY + spike * amp
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        canvas.drawPath(path, paint)
        centreText(canvas, w, h * 0.74f, context.getString(R.string.broken_speaker_body),
            w * 0.038f, Color.rgb(255, 160, 160), alpha = 230)
    }

    private fun drawSpenFingerprint(canvas: Canvas, w: Float, h: Float, now: Long) {
        banner(canvas, w, h, 0.16f, context.getString(R.string.broken_spen_title),
            context.getString(R.string.broken_spen_body), Color.rgb(170, 120, 255))
        // A fingerprint ring that shakes and refuses, low on the screen.
        val cx = w * 0.5f + sin(now / 45.0).toFloat() * w * 0.006f
        val cy = h * 0.80f
        paint.style = Paint.Style.STROKE; paint.xfermode = null
        for (ring in 1..4) {
            paint.color = Color.rgb(255, 90, 90); paint.alpha = 200 - ring * 30
            paint.strokeWidth = 3f
            canvas.drawArc(RectF(cx - w * 0.028f * ring, cy - w * 0.036f * ring,
                cx + w * 0.028f * ring, cy + w * 0.036f * ring), -200f, 220f, false, paint)
        }
        paint.strokeWidth = 5f; paint.color = Color.rgb(255, 60, 60); paint.alpha = 240
        val d = w * 0.055f
        canvas.drawLine(cx - d, cy - d, cx + d, cy + d, paint)
        canvas.drawLine(cx + d, cy - d, cx - d, cy + d, paint)
    }

    private fun drawBurnIn(canvas: Canvas, w: Float, h: Float, sev: Float) {
        // Ghost UI burned into the panel: status bar, keyboard rows, nav buttons, a pink-green tint.
        paint.style = Paint.Style.FILL; paint.xfermode = null
        paint.color = Color.rgb(255, 120, 180); paint.alpha = (18 + sev * 26).toInt()
        canvas.drawRect(0f, 0f, w, h * 0.5f, paint)
        paint.color = Color.rgb(90, 255, 170); paint.alpha = (14 + sev * 20).toInt()
        canvas.drawRect(0f, h * 0.5f, w, h, paint)
        paint.color = Color.WHITE; paint.alpha = (26 + sev * 44).toInt()
        canvas.drawRect(0f, 0f, w, h * 0.035f, paint) // status bar ghost
        for (row in 0..3) { // keyboard ghost
            val y = h * (0.70f + row * 0.055f)
            for (key in 0..9) {
                val x = w * (0.03f + key * 0.097f)
                canvas.drawRoundRect(RectF(x, y, x + w * 0.082f, y + h * 0.042f), 8f, 8f, paint)
            }
        }
        canvas.drawRect(0f, h * 0.955f, w, h, paint) // nav bar ghost
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.typeface = Typeface.DEFAULT; textPaint.textSize = w * 0.04f
        textPaint.color = Color.WHITE; textPaint.alpha = (40 + sev * 60).toInt()
        canvas.drawText("◁   ○   ▢", w / 2f, h * 0.988f, textPaint)
        textPaint.textAlign = Paint.Align.LEFT
    }

    private fun drawLines(canvas: Canvas, w: Float, h: Float, now: Long, sev: Float) {
        for ((i, line) in preset.spec.lines.withIndex()) {
            // Lines wander a little and occasionally jump sideways, more so the worse the preset is.
            val wander = sin(now / 900.0 + i * 1.7).toFloat() * 0.0015f * (0.4f + sev)
            val jump = if ((now / 700 + i * 13) % 17L == 0L) 0.004f * sev else 0f
            val x = (line.x + wander + jump) * w
            val core = (line.width * w).coerceAtLeast(1.5f)
            val color = if (line.pink) Color.rgb(255, 46, 136) else Color.rgb(0, 255, 65)
            paint.style = Paint.Style.FILL
            paint.xfermode = null
            paint.color = color
            paint.alpha = line.alpha / 5
            canvas.drawRect(x - core * 2.5f, 0f, x + core * 2.5f, h, paint)
            paint.alpha = line.alpha
            canvas.drawRect(x - core / 2f, 0f, x + core / 2f, h, paint)
            paint.color = Color.WHITE
            paint.alpha = line.alpha / 3
            canvas.drawRect(x - 0.75f, 0f, x + 0.75f, h, paint)
        }
    }

    private fun drawCracks(canvas: Canvas, w: Float, h: Float, impact: BrokenImpact) {
        val cx = impact.x * w
        val cy = impact.y * h
        val reach = impact.radius * minOf(w, h)
        val r = Random(impact.seed)
        paint.style = Paint.Style.STROKE
        paint.xfermode = null
        paint.strokeCap = Paint.Cap.ROUND
        // Radial cracks, jagged on the way out.
        val rays = 16
        for (ray in 0 until rays) {
            val angle = ray * 2.0 * PI / rays + r.nextFloat() * 0.25
            val len = reach * (0.45f + r.nextFloat() * 0.55f)
            val path = Path()
            path.moveTo(cx, cy)
            var px = cx
            var py = cy
            val steps = 5
            for (s in 1..steps) {
                val t = s / steps.toFloat()
                val jitter = (r.nextFloat() - 0.5f) * reach * 0.05f
                px = cx + (cos(angle) * len * t).toFloat() + jitter
                py = cy + (sin(angle) * len * t).toFloat() + jitter
                path.lineTo(px, py)
            }
            paint.color = Color.BLACK
            paint.alpha = 90
            paint.strokeWidth = 2.6f
            canvas.save(); canvas.translate(1.2f, 1.2f); canvas.drawPath(path, paint); canvas.restore()
            paint.color = Color.WHITE
            paint.alpha = 165
            paint.strokeWidth = 1.4f
            canvas.drawPath(path, paint)
        }
        // Concentric rings, broken into arcs.
        for (ring in 1..4) {
            val rad = reach * ring / 4.5f
            var start = r.nextFloat() * 360f
            repeat(3) {
                val sweep = 40f + r.nextFloat() * 90f
                paint.color = Color.WHITE
                paint.alpha = 120 - ring * 18
                paint.strokeWidth = 1.2f
                canvas.drawArc(RectF(cx - rad, cy - rad, cx + rad, cy + rad), start, sweep, false, paint)
                start += sweep + 25f + r.nextFloat() * 60f
            }
        }
        // The impact crater itself.
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        paint.alpha = 200
        canvas.drawCircle(cx, cy, reach * 0.035f + 2f, paint)
        paint.color = Color.BLACK
        paint.alpha = 140
        canvas.drawCircle(cx, cy, reach * 0.018f + 1f, paint)
    }

    private fun drawInk(canvas: Canvas, w: Float, h: Float, ink: BrokenInk) {
        val cx = ink.x * w
        val cy = ink.y * h
        fun blob(scale: Float): Path {
            val r = Random(ink.seed)
            val path = Path()
            val points = 14
            for (i in 0..points) {
                val angle = i * 2.0 * PI / points
                val wobble = 0.72f + r.nextFloat() * 0.45f
                val px = cx + (cos(angle) * ink.rx * w * wobble * scale).toFloat()
                val py = cy + (sin(angle) * ink.ry * h * wobble * scale).toFloat()
                if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
            }
            path.close()
            return path
        }
        paint.style = Paint.Style.FILL
        paint.xfermode = null
        // Colour fringe where the panel is dying, then the black itself.
        paint.color = Color.rgb(140, 0, 200)
        paint.alpha = 110
        canvas.drawPath(blob(1.06f), paint)
        paint.color = Color.rgb(0, 190, 90)
        paint.alpha = 80
        canvas.save(); canvas.translate(3f, 2f); canvas.drawPath(blob(1.03f), paint); canvas.restore()
        paint.color = Color.BLACK
        paint.alpha = 242
        canvas.drawPath(blob(1f), paint)
    }

    private fun drawFlicker(canvas: Canvas, w: Float, h: Float, now: Long, flicker: Float, sev: Float) {
        if (flicker <= 0f) return
        val wave = (sin(now / 47.0) * 0.5 + sin(now / 13.0) * 0.5).toFloat()
        val drop = if ((now / 90) % 23L == 0L) 0.5f else 0f
        val alpha = ((wave * 0.5f + 0.5f) * flicker * (0.35f + sev) * 90f + drop * 120f).toInt().coerceIn(0, 170)
        if (alpha <= 2) return
        paint.style = Paint.Style.FILL
        paint.xfermode = null
        paint.color = Color.BLACK
        paint.alpha = alpha
        canvas.drawRect(0f, 0f, w, h, paint)
        // A bright band rolling down, like a dying backlight.
        val bandY = ((now % 2600L) / 2600f) * h
        paint.color = Color.WHITE
        paint.alpha = (flicker * 36f).toInt()
        canvas.drawRect(0f, bandY, w, bandY + h * 0.06f, paint)
    }

    private fun drawWrongColors(canvas: Canvas, w: Float, h: Float) {
        paint.style = Paint.Style.FILL
        // Inverted bands where the panel driver gives up; tint where difference blending is unavailable.
        paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.XOR)
        paint.color = Color.WHITE
        paint.alpha = 255
        val r = Random(glitchSeed)
        repeat(3) {
            val y = r.nextFloat() * h * 0.85f
            canvas.drawRect(0f, y, w, y + h * (0.06f + r.nextFloat() * 0.14f), paint)
        }
        paint.xfermode = null
        paint.color = Color.rgb(255, 0, 200)
        paint.alpha = 42
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.color = Color.rgb(0, 255, 220)
        paint.alpha = 30
        canvas.drawRect(0f, h * 0.5f, w, h, paint)
    }

    private fun drawGarbledText(canvas: Canvas, w: Float, h: Float) {
        val glyphs = "�□▯#@$%&*+=<>\\/01ㄱㄴㄷㅁㅂㅅㅇㅈㅊㅋㅌㅍㅎ"
        val r = Random(glitchSeed)
        monoPaint.textSize = w * 0.045f
        repeat(9) {
            val len = 6 + r.nextInt(14)
            val text = buildString { repeat(len) { append(glyphs[r.nextInt(glyphs.length)]) } }
            val x = r.nextFloat() * w * 0.75f
            val y = r.nextFloat() * h
            canvas.save()
            canvas.translate(x, y)
            if (r.nextFloat() < 0.3f) canvas.scale(-1f, 1f) // mirrored, because of course it is
            if (r.nextFloat() < 0.25f) canvas.rotate(180f)
            monoPaint.color = if (r.nextBoolean()) Color.rgb(0, 255, 65) else Color.WHITE
            monoPaint.alpha = 190
            canvas.drawText(text, 0f, 0f, monoPaint)
            canvas.restore()
        }
    }

    private fun drawTearing(canvas: Canvas, w: Float, h: Float) {
        // Horizontal slices shoved sideways: translucent offset bands with hard edges.
        val r = Random(glitchSeed)
        paint.style = Paint.Style.FILL
        paint.xfermode = null
        repeat(6) {
            val y = r.nextFloat() * h
            val bandH = h * (0.02f + r.nextFloat() * 0.07f)
            val shift = (r.nextFloat() - 0.5f) * w * 0.22f
            paint.color = if (r.nextBoolean()) Color.BLACK else Color.WHITE
            paint.alpha = 70
            canvas.drawRect(shift, y, w + shift, y + bandH, paint)
            paint.color = Color.rgb(0, 255, 65)
            paint.alpha = 130
            canvas.drawRect(0f, y, w, y + 2f, paint)
        }
    }

    private fun drawRgbSplit(canvas: Canvas, w: Float, h: Float, now: Long, sev: Float) {
        // Red and cyan ghosts of the lines, drifting apart like a misaligned panel.
        val drift = (sin(now / 160.0).toFloat() * 0.012f + 0.008f) * (0.5f + sev) * w
        paint.style = Paint.Style.FILL
        paint.xfermode = null
        for (line in preset.spec.lines) {
            val x = line.x * w
            val core = (line.width * w).coerceAtLeast(2f)
            paint.color = Color.rgb(255, 0, 60)
            paint.alpha = 130
            canvas.drawRect(x - drift - core / 2f, 0f, x - drift + core / 2f, h, paint)
            paint.color = Color.rgb(0, 230, 255)
            canvas.drawRect(x + drift - core / 2f, 0f, x + drift + core / 2f, h, paint)
        }
        paint.color = Color.rgb(255, 0, 60)
        paint.alpha = 26
        canvas.drawRect(0f, 0f, w / 2f, h, paint)
        paint.color = Color.rgb(0, 230, 255)
        canvas.drawRect(w / 2f, 0f, w, h, paint)
    }

    private fun drawGhost(canvas: Canvas, w: Float, h: Float, ghost: Ghost, now: Long) {
        // A phantom finger: ripple, dot and a short trail. It presses nothing; it only looks like it does.
        val age = (now - ghost.bornAt).toFloat()
        val life = (age / ghost.ttlMs).coerceIn(0f, 1f)
        val fade = (1f - life).coerceAtLeast(0f)
        val cx = ghost.x * w
        val cy = ghost.y * h
        val base = w * 0.055f
        paint.style = Paint.Style.STROKE
        paint.xfermode = null
        for (ring in 0..2) {
            val t = ((age / 650f) + ring / 3f) % 1f
            paint.color = Color.WHITE
            paint.alpha = ((1f - t) * fade * 200f).toInt()
            paint.strokeWidth = 3f
            canvas.drawCircle(cx, cy, base * (0.35f + t * 1.15f), paint)
        }
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        paint.alpha = (fade * 170f).toInt()
        canvas.drawCircle(cx, cy, base * 0.32f, paint)
        paint.color = Color.rgb(0, 255, 65)
        paint.alpha = (fade * 120f).toInt()
        canvas.drawCircle(cx, cy, base * 0.16f, paint)
    }

    private fun drawPopup(canvas: Canvas, w: Float, h: Float, popup: Popup, now: Long) {
        // A fake system error dialog, drawn only. It takes no touches, so the guest stays usable under it.
        val age = now - popup.bornAt
        val appear = (age / 180f).coerceIn(0f, 1f)
        val vanish = ((popup.ttlMs - age) / 300f).coerceIn(0f, 1f)
        val alphaScale = minOf(appear, vanish)
        if (alphaScale <= 0f) return
        val parts = popup.text.split("|", limit = 2)
        val title = parts.getOrElse(0) { "" }
        val body = parts.getOrElse(1) { "" }

        val dialogW = w * 0.80f
        val pad = w * 0.055f
        val titleSize = w * 0.048f
        val bodySize = w * 0.040f
        val bodyLines = body.split("\n")
        val dialogH = pad * 2f + titleSize * 1.5f + bodyLines.size * bodySize * 1.45f + bodySize * 2.6f
        val left = (w - dialogW) / 2f + popup.dx * w
        val top = (h - dialogH) / 2f + popup.dy * h
        val rect = RectF(left, top, left + dialogW, top + dialogH)
        val radius = w * 0.045f

        paint.style = Paint.Style.FILL
        paint.xfermode = null
        paint.color = Color.BLACK
        paint.alpha = (90f * alphaScale).toInt()
        canvas.drawRoundRect(RectF(rect.left, rect.top + 8f, rect.right, rect.bottom + 10f), radius, radius, paint)
        paint.color = Color.rgb(250, 250, 252)
        paint.alpha = (248f * alphaScale).toInt()
        canvas.drawRoundRect(rect, radius, radius, paint)

        var y = top + pad + titleSize
        textPaint.typeface = Typeface.DEFAULT_BOLD
        textPaint.textSize = titleSize
        textPaint.color = Color.rgb(20, 20, 24)
        textPaint.alpha = (255f * alphaScale).toInt()
        canvas.drawText(title, left + pad, y, textPaint)
        y += titleSize * 0.9f
        textPaint.typeface = Typeface.DEFAULT
        textPaint.textSize = bodySize
        textPaint.color = Color.rgb(70, 70, 78)
        for (line in bodyLines) {
            y += bodySize * 1.45f
            canvas.drawText(line, left + pad, y, textPaint)
        }
        // Buttons that do nothing, like the real thing on a dying panel.
        val buttonY = rect.bottom - pad * 0.75f
        paint.color = Color.rgb(225, 225, 230)
        paint.alpha = (255f * alphaScale).toInt()
        canvas.drawRect(left + pad, buttonY - bodySize * 1.7f, rect.right - pad, buttonY - bodySize * 1.7f + 2f, paint)
        textPaint.textSize = bodySize
        textPaint.color = Color.rgb(20, 90, 220)
        val ok = context.getString(R.string.broken_fake_ok)
        val wait = context.getString(R.string.broken_fake_wait)
        textPaint.textAlign = Paint.Align.CENTER
        canvas.drawText(wait, left + dialogW * 0.28f, buttonY, textPaint)
        textPaint.typeface = Typeface.DEFAULT_BOLD
        canvas.drawText(ok, left + dialogW * 0.74f, buttonY, textPaint)
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.typeface = Typeface.DEFAULT
    }

    private companion object {
        const val TICK_MS = 50L
    }
}
