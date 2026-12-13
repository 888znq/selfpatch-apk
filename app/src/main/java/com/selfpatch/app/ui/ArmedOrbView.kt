package com.selfpatch.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/** Full-screen armed orb: breathing core, rotating lock rings, touch charge and fire shockwave. */
class ArmedOrbView(context: Context) : View(context) {

    enum class Mode { OFF, ARMED, LIVE }

    var mode = Mode.OFF
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private val density = resources.displayMetrics.density
    private val accent = Color.parseColor("#00F5D4")
    private val halo = Paint(Paint.ANTI_ALIAS_FLAG)
    private val core = Paint(Paint.ANTI_ALIAS_FLAG)
    private val flash = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = accent
    }
    private val oval = RectF()

    private var cx = 0f
    private var cy = 0f
    private var r = 0f
    private var lastFrame = 0L
    private var spin = 0f
    private var breath = 0f
    private var charge = 0f
    private var charging = false
    private var burstStart = 0L

    fun fire() {
        burstStart = SystemClock.uptimeMillis()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        cx = w / 2f
        cy = h / 2f
        r = min(w, h) * 0.27f
        if (r <= 0f) return
        halo.shader = RadialGradient(
            cx, cy, r * 1.8f,
            intArrayOf(0x6600F5D4, 0x2200F5D4, 0x0000F5D4),
            floatArrayOf(0.45f, 0.7f, 1f),
            Shader.TileMode.CLAMP
        )
        core.shader = RadialGradient(
            cx - r * 0.25f, cy - r * 0.35f, r * 1.45f,
            intArrayOf(Color.parseColor("#D8FFF8"), accent, Color.parseColor("#0A3A6B"), Color.parseColor("#061650")),
            floatArrayOf(0f, 0.3f, 0.75f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val dt = if (lastFrame == 0L) 16L else (now - lastFrame).coerceAtMost(48L)
        lastFrame = now

        val p = if (burstStart == 0L) 1f else ((now - burstStart) / BURST_MS).coerceIn(0f, 1f)
        if (p >= 1f) burstStart = 0L
        val burst = 1f - p
        charge += ((if (charging) 1f else 0f) - charge) * (dt / 90f).coerceAtMost(1f)

        val speed = when (mode) {
            Mode.OFF -> 0f
            Mode.ARMED -> 1f
            Mode.LIVE -> 2.6f
        }
        spin = (spin + dt * 0.03f * (speed + charge * 5f + burst * 7f)) % 3600f
        breath = (breath + dt * 0.002f * speed) % TAU
        val wave = sin(breath)
        val dim = if (mode == Mode.OFF) 0.35f else 1f

        halo.alpha = (255f * dim * (0.75f + 0.25f * wave + charge * 0.25f)).toInt().coerceIn(0, 255)
        canvas.drawCircle(cx, cy, r * 1.8f, halo)

        if (burst > 0f) {
            ring.strokeWidth = (1f + 4f * burst) * density
            ring.alpha = (220f * burst).toInt()
            canvas.drawCircle(cx, cy, r + r * 1.4f * p, ring)
            ring.alpha = (120f * burst).toInt()
            canvas.drawCircle(cx, cy, r + r * 0.85f * p, ring)
        }

        val squeeze = 1f - 0.1f * charge + 0.08f * burst
        drawArcs(canvas, r * 1.2f * squeeze, spin, 3, 70f, 3f * density, 230f * dim)
        drawArcs(canvas, r * 1.36f * squeeze, -spin * 1.5f, 2, 46f, 2f * density, 160f * dim)
        drawArcs(canvas, r * 1.52f * squeeze, spin * 0.4f, 36, 1f, 3f * density, 110f * dim)

        val coreR = r * (1f + 0.04f * wave - 0.08f * charge + 0.12f * burst * burst)
        core.alpha = (255f * dim).toInt()
        canvas.drawCircle(cx, cy, coreR, core)

        flash.alpha = (150f * burst * burst + 50f * charge).toInt().coerceIn(0, 255)
        if (flash.alpha > 0) canvas.drawCircle(cx, cy, coreR, flash)

        if (mode != Mode.OFF || burst > 0f || charging || charge > 0.01f) {
            postInvalidateOnAnimation()
        } else {
            lastFrame = 0L
        }
    }

    private fun drawArcs(canvas: Canvas, radius: Float, start: Float, count: Int, sweep: Float, width: Float, alphaValue: Float) {
        ring.strokeWidth = width
        ring.alpha = alphaValue.toInt().coerceIn(0, 255)
        oval.set(cx - radius, cy - radius, cx + radius, cy + radius)
        val step = 360f / count
        for (i in 0 until count) canvas.drawArc(oval, start + i * step, sweep, false, ring)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (hypot(event.x - cx, event.y - cy) > r * 1.6f) return false
                charging = true
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                charging = false
                performClick()
            }
            MotionEvent.ACTION_CANCEL -> {
                charging = false
                invalidate()
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        fire()
        return super.performClick()
    }

    private companion object {
        const val TAU = 6.2831855f
        const val BURST_MS = 700f
    }
}
