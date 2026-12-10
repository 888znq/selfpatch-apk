package com.selfpatch.app.vani

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.provider.Settings
import android.view.View
import android.widget.LinearLayout
import androidx.core.graphics.ColorUtils
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Hardware-accelerated 3D glowing liquid-metal orb for Vani.
 * Zero per-frame allocations in onDraw() to preserve sub-500ms STT/barge-in speed.
 */
class OrbView(ctx: Context) : View(ctx) {
    companion object {
        const val COLOR_NAVY = 0xFF050712.toInt()
        const val COLOR_ACTIVE = 0xFF38BDF8.toInt()
        const val COLOR_ERROR = 0xFFFF3D5A.toInt()

        private val SWEEP_IDLE = intArrayOf(
            0xFF94A3B8.toInt(), 0xFF38BDF8.toInt(), 0xFF6366F1.toInt(), 0xFFE2E8F0.toInt(), 0xFF94A3B8.toInt(),
        )
        private val SWEEP_LISTEN = intArrayOf(
            0xFF00FF85.toInt(), 0xFF22D3EE.toInt(), 0xFFFFFFFF.toInt(), 0xFF38BDF8.toInt(), 0xFF00FF85.toInt(),
        )
        private val SWEEP_SPEAK = intArrayOf(
            0xFFC084FC.toInt(), 0xFFF472B6.toInt(), 0xFFFFFFFF.toInt(), 0xFF38BDF8.toInt(), 0xFFC084FC.toInt(),
        )
        private val SWEEP_WORK = intArrayOf(
            0xFF38BDF8.toInt(), 0xFFFFFFFF.toInt(), 0xFFA855F7.toInt(), 0xFF7DD3FC.toInt(), 0xFF38BDF8.toInt(),
        )
        private val SWEEP_ERROR = intArrayOf(
            0xFFFF3D5A.toInt(), 0xFFF59E0B.toInt(), 0xFFFFB4B4.toInt(), 0xFFE11D48.toInt(), 0xFFFF3D5A.toInt(),
        )
    }

    var accent: Int = COLOR_ACTIVE
        set(v) {
            field = v
            invalidate()
        }

    /** 0 idle/off, 1 listening, 2 speaking, 3 working, 4 error. */
    @Volatile var mode = 0
    @Volatile var strokeMul = 1f
    @Volatile private var level = 0f

    fun push(l: Float) {
        val clamped = l.coerceIn(0f, 1f)
        if (clamped > level) level = clamped
    }

    private val still = runCatching {
        Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }.getOrDefault(false)

    private var smoothLevel = 0f
    private var spin = 0f
    private var speed = 1f
    private var t = 0f
    private var lastNs = 0L
    private var lastMode = -1

    private val matrixA = Matrix()
    private val matrixB = Matrix()
    private val specMatrix = Matrix()
    private var rimSweep: SweepGradient = SweepGradient(50f, 50f, SWEEP_IDLE, null)
    private var liquidSweep: SweepGradient = SweepGradient(50f, 50f, SWEEP_IDLE, null)

    private val outerCoronaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val metalBodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        shader = RadialGradient(
            37f, 33f, 52f,
            intArrayOf(
                0xFFFFFFFF.toInt(),
                0xFFD8E1EC.toInt(),
                0xFF6B778D.toInt(),
                0xFF1F2636.toInt(),
                0xFF0A0D16.toInt(),
            ),
            floatArrayOf(0f, 0.17f, 0.44f, 0.78f, 1f),
            Shader.TileMode.CLAMP,
        )
    }
    private val innerGlowReflectPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val liquidBandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val rimGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val rimCrispPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val specularDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        shader = RadialGradient(
            38f, 34f, 15f,
            intArrayOf(0xF5FFFFFF.toInt(), 0x66E2F1FF.toInt(), 0x00FFFFFF),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP,
        )
    }
    private val orbitRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val coreRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val eqBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val rect = RectF()

    private fun glowColorFor(m: Int): Int = when (m) {
        1 -> 0xFF22D3EE.toInt()
        2 -> 0xFFC084FC.toInt()
        3 -> 0xFF60A5FA.toInt()
        4 -> 0xFFFF3D5A.toInt()
        else -> 0xFF6366F1.toInt()
    }

    private fun sweepColorsFor(m: Int): IntArray = when (m) {
        1 -> SWEEP_LISTEN
        2 -> SWEEP_SPEAK
        3 -> SWEEP_WORK
        4 -> SWEEP_ERROR
        else -> SWEEP_IDLE
    }

    private fun ensureModeShaders(m: Int) {
        if (m == lastMode) return
        lastMode = m
        val glowCol = glowColorFor(m)
        val pal = sweepColorsFor(m)

        rimSweep = SweepGradient(50f, 50f, pal, null)
        liquidSweep = SweepGradient(50f, 50f, pal.reversedArray(), null)
        rimGlowPaint.shader = rimSweep
        rimCrispPaint.shader = rimSweep
        liquidBandPaint.shader = liquidSweep

        outerCoronaPaint.shader = RadialGradient(
            50f, 50f, 50f,
            intArrayOf(
                ColorUtils.setAlphaComponent(glowCol, 0xCC),
                ColorUtils.setAlphaComponent(glowCol, 0x66),
                ColorUtils.setAlphaComponent(glowCol, 0x1E),
                0x00000000,
            ),
            floatArrayOf(0.45f, 0.68f, 0.86f, 1f),
            Shader.TileMode.CLAMP,
        )

        // Colored metallic bounce light along the lower-right edge of the steel sphere
        innerGlowReflectPaint.shader = RadialGradient(
            64f, 66f, 34f,
            intArrayOf(
                ColorUtils.setAlphaComponent(glowCol, 0xA8),
                ColorUtils.setAlphaComponent(glowCol, 0x34),
                0x00000000,
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
    }

    override fun onDraw(c: Canvas) {
        val now = System.nanoTime()
        val dt = if (lastNs == 0L) 0.016f else min(0.05f, (now - lastNs) / 1_000_000_000f)
        lastNs = now

        val curMode = mode
        ensureModeShaders(curMode)

        if (!still) {
            val targetSpeed = when (curMode) {
                1 -> 2.4f + smoothLevel * 2.5f
                2 -> 2.2f + smoothLevel * 2.2f
                3 -> 4.6f
                4 -> 1.1f
                else -> 0.8f
            }
            speed += (targetSpeed - speed) * min(1f, dt * 3.5f)
            spin += dt * speed
            t += dt
        }

        level *= exp(-dt * 5.2f)
        smoothLevel += (level - smoothLevel) * min(1f, dt * 14f)

        val size = min(width, height).toFloat()
        if (size <= 0f) return
        val scale = size / 100f
        val px = resources.displayMetrics.density
        val active = curMode in 1..3
        val baseStroke = max(1.0f, 1.3f * px / scale) * strokeMul
        val breathe = sin(t * 2.0f) * 1.15f
        val pulseR = 29.5f + breathe * 0.55f + smoothLevel * 3.6f

        c.save()
        c.translate((width - size) / 2f, (height - size) / 2f)
        c.scale(scale, scale)

        // 1. Outer glowing energy corona
        val coronaScale = 0.88f + breathe * 0.02f + smoothLevel * 0.14f
        c.save()
        c.scale(coronaScale, coronaScale, 50f, 50f)
        outerCoronaPaint.alpha = if (active) (200 + (smoothLevel * 55f).toInt()).coerceAtMost(255) else 155
        c.drawCircle(50f, 50f, 50f, outerCoronaPaint)
        c.restore()

        // Rotate sweeping chrome reflections
        matrixA.setRotate((spin * 46f) % 360f, 50f, 50f)
        rimSweep.setLocalMatrix(matrixA)
        matrixB.setRotate((-spin * 64f) % 360f, 50f, 50f)
        liquidSweep.setLocalMatrix(matrixB)

        // 2. Soft glowing halo right outside the metal sphere
        rimGlowPaint.strokeWidth = (4.8f + smoothLevel * 4.2f) * strokeMul
        rimGlowPaint.alpha = if (active) (115 + (smoothLevel * 80f).toInt()).coerceAtMost(215) else 75
        c.drawCircle(50f, 50f, pulseR + 1.4f, rimGlowPaint)

        // 3. 3D Brushed Liquid-Metal Sphere body
        c.drawCircle(50f, 50f, pulseR, metalBodyPaint)

        // 4. Colored metallic bounce reflection on the dark side of the sphere
        innerGlowReflectPaint.alpha = if (active) (165 + (smoothLevel * 75f).toInt()).coerceAtMost(245) else 115
        c.drawCircle(50f, 50f, pulseR - 0.5f, innerGlowReflectPaint)

        // 5. Internal liquid-metal sheen arc
        liquidBandPaint.strokeWidth = baseStroke * 1.4f
        liquidBandPaint.alpha = if (active) 135 else 75
        rect.set(50f - (pulseR - 3.6f), 50f - (pulseR - 3.6f), 50f + (pulseR - 3.6f), 50f + (pulseR - 3.6f))
        c.drawArc(rect, (spin * 55f) % 360f, 115f, false, liquidBandPaint)
        c.drawArc(rect, (spin * 55f + 185f) % 360f, 75f, false, liquidBandPaint)

        // 6. Crisp glowing metallic rim edge
        rimCrispPaint.strokeWidth = (1.35f + smoothLevel * 0.9f) * strokeMul
        rimCrispPaint.alpha = if (active) 245 else 175
        c.drawCircle(50f, 50f, pulseR, rimCrispPaint)

        // 6b. Outer orbital energy arc & inner core plasma ring
        orbitRingPaint.color = glowColorFor(curMode)
        orbitRingPaint.strokeWidth = (1.1f + smoothLevel * 1.1f) * strokeMul
        orbitRingPaint.alpha = if (active) (135 + (smoothLevel * 95f).toInt()).coerceAtMost(230) else 70
        val orbitR = pulseR + 5.2f + sin(t * 2.6f) * 0.7f
        rect.set(50f - orbitR, 50f - orbitR, 50f + orbitR, 50f + orbitR)
        c.drawArc(rect, (spin * 82f) % 360f, 68f + smoothLevel * 45f, false, orbitRingPaint)
        c.drawArc(rect, (-spin * 68f + 190f) % 360f, 44f + smoothLevel * 30f, false, orbitRingPaint)

        coreRingPaint.color = Color.WHITE
        coreRingPaint.strokeWidth = 0.75f * strokeMul
        coreRingPaint.alpha = if (active) 110 else 48
        c.drawCircle(50f, 50f, pulseR * 0.62f, coreRingPaint)

        // 7. Moving specular light glint on the curved metal surface
        val glintDx = cos(t * 1.3f) * 2.2f
        val glintDy = sin(t * 1.1f) * 1.8f
        specMatrix.setTranslate(glintDx, glintDy)
        specularDotPaint.shader.setLocalMatrix(specMatrix)
        specularDotPaint.alpha = (210 + (smoothLevel * 45f).toInt()).coerceAtMost(255)
        c.drawCircle(38f + glintDx, 34f + glintDy, 14.5f, specularDotPaint)

        // 8. Subtle glowing voice wave inside the metal core when speaking/listening loudly
        if ((curMode == 1 || curMode == 2) && smoothLevel > 0.06f) {
            eqBarPaint.color = ColorUtils.setAlphaComponent(Color.WHITE, (150 + (smoothLevel * 105f).toInt()).coerceAtMost(245))
            for (i in 0 until 5) {
                val centerWeight = 1f - kotlin.math.abs(i - 2) * 0.2f
                val h = 3.2f + 15.5f * smoothLevel * centerWeight * (0.55f + 0.45f * sin(t * 12f + i * 1.3f))
                val x = 50f - 9.6f + i * 4.2f
                rect.set(x, 50f - h / 2f, x + 2.4f, 50f + h / 2f)
                c.drawRoundRect(rect, 1.2f, 1.2f, eqBarPaint)
            }
        }

        c.restore()
        if (!still) postInvalidateOnAnimation()
    }
}

/**
 * Gemini-style pill container with a deep obsidian glass fill and an animated sweeping aurora border.
 * Used by OverlayManager for the floating pill over other apps.
 */
class GeminiPillLayout(ctx: Context) : LinearLayout(ctx) {
    @Volatile var mode = 0
    @Volatile private var level = 0f

    fun pushLevel(l: Float) {
        val c = l.coerceIn(0f, 1f)
        if (c > level) level = c
    }

    private val still = runCatching {
        Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }.getOrDefault(false)

    private var smoothLevel = 0f
    private var angle = 0f
    private var lastNs = 0L
    private var shaderMode = -1
    private var shaderW = 0
    private var shaderH = 0
    private var borderSweep: SweepGradient? = null
    private val shaderMatrix = Matrix()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xEB0A0D1E.toInt()
    }
    private val glowStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val pillRect = RectF()
    private val glowRect = RectF()

    init {
        setWillNotDraw(false)
    }

    private fun colorsFor(m: Int): IntArray = when (m) {
        1 -> intArrayOf(0xFF00FF85.toInt(), 0xFF22D3EE.toInt(), 0xFF3B82F6.toInt(), 0xFFA855F7.toInt(), 0xFF00FF85.toInt())
        2 -> intArrayOf(0xFFA855F7.toInt(), 0xFFEC4899.toInt(), 0xFF38BDF8.toInt(), 0xFFC084FC.toInt(), 0xFFA855F7.toInt())
        3 -> intArrayOf(0xFF38BDF8.toInt(), 0xFFC084FC.toInt(), 0xFFFFFFFF.toInt(), 0xFF4F46E5.toInt(), 0xFF38BDF8.toInt())
        4 -> intArrayOf(0xFFFF3D5A.toInt(), 0xFFF59E0B.toInt(), 0xFFFF3D5A.toInt(), 0xFFE11D48.toInt(), 0xFFFF3D5A.toInt())
        else -> intArrayOf(0xFF3B82F6.toInt(), 0xFFA855F7.toInt(), 0xFF22D3EE.toInt(), 0xFF6366F1.toInt(), 0xFF3B82F6.toInt())
    }

    private fun ensureBorderShader(w: Int, h: Int, m: Int) {
        if (w <= 0 || h <= 0) return
        if (borderSweep != null && w == shaderW && h == shaderH && m == shaderMode) return
        shaderW = w
        shaderH = h
        shaderMode = m
        val s = SweepGradient(w / 2f, h / 2f, colorsFor(m), null)
        borderSweep = s
        borderPaint.shader = s
        glowStrokePaint.shader = s
    }

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return

        val now = System.nanoTime()
        val dt = if (lastNs == 0L) 0.016f else min(0.05f, (now - lastNs) / 1_000_000_000f)
        lastNs = now

        val curMode = mode
        ensureBorderShader(w, h, curMode)

        if (!still) {
            val degPerSec = when (curMode) {
                1 -> 125f + smoothLevel * 120f
                2 -> 115f + smoothLevel * 100f
                3 -> 220f
                4 -> 70f
                else -> 38f
            }
            angle = (angle + dt * degPerSec) % 360f
        }
        level *= exp(-dt * 5.2f)
        smoothLevel += (level - smoothLevel) * min(1f, dt * 14f)

        val d = resources.displayMetrics.density
        val inset = 3.2f * d
        val strokeW = (1.65f + smoothLevel * 0.85f) * d
        val radius = max(0f, (h - inset * 2f) / 2f)

        borderSweep?.let { s ->
            shaderMatrix.setRotate(angle, w / 2f, h / 2f)
            s.setLocalMatrix(shaderMatrix)
        }

        glowRect.set(inset * 0.7f, inset * 0.7f, w - inset * 0.7f, h - inset * 0.7f)
        glowStrokePaint.strokeWidth = (4.2f + smoothLevel * 2.5f) * d
        glowStrokePaint.alpha = if (curMode in 1..3) (68 + (smoothLevel * 55f).toInt()).coerceAtMost(135) else 40
        canvas.drawRoundRect(glowRect, radius + d, radius + d, glowStrokePaint)

        pillRect.set(inset, inset, w - inset, h - inset)
        canvas.drawRoundRect(pillRect, radius, radius, fillPaint)

        borderPaint.strokeWidth = strokeW
        borderPaint.alpha = if (curMode in 1..4) 240 else 155
        canvas.drawRoundRect(pillRect, radius, radius, borderPaint)

        super.onDraw(canvas)
        if (!still) postInvalidateOnAnimation()
    }
}