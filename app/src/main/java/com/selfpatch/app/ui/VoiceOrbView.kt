package com.selfpatch.app.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RadialGradient
import android.graphics.Shader
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import com.selfpatch.app.fastvoice.VoiceLevelBus
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Hardware-friendly animated voice orb rendered directly on Canvas.
 * Pulses softly while listening, ripples on command execution, and dims when mic is stopped.
 */
class VoiceOrbView(context: Context) : View(context) {

    companion object {
        private const val FRAME_INTERVAL_MS = 33L // Cap ambient redraw to ~30fps so 120Hz vsync never starves SpeechRecognizer

        private val ERR_PRI = Color.parseColor("#FF4D6D")
        private val ERR_IN = Color.parseColor("#FF9EB0")
        private val ERR_DEEP = Color.parseColor("#6B0F23")

        // Gemini Learning Mode: Electric Cyan + Violet
        private val LIVE_PRI = Color.parseColor("#00F5D4")
        private val LIVE_IN = Color.parseColor("#B8FFF6")
        private val LIVE_DEEP = Color.parseColor("#003A52")
        private val LIVE_ACCENT = Color.parseColor("#B16CFF")

        // Fastest O(1) Mode: Blazing Neon Green + Gold
        private val FAST_PRI = Color.parseColor("#00FF85")
        private val FAST_IN = Color.parseColor("#C6FFE3")
        private val FAST_DEEP = Color.parseColor("#004D28")
        private val FAST_ACCENT = Color.parseColor("#FFD166")

        private val IDLE_PRI = Color.parseColor("#3B475C")
        private val IDLE_IN = Color.parseColor("#5A6880")
        private val IDLE_DEEP = Color.parseColor("#181F2C")

        private val HALO_STOPS = floatArrayOf(0.25f, 1f)
        private val CORE_STOPS = floatArrayOf(0f, 0.52f, 1f)
        private val AURA_STOPS = floatArrayOf(0f, 0.55f, 1f)

        private val ERR_ACCENT = Color.parseColor("#FFC24D")

        private const val TINT_STEPS = 16
        private const val WAVE_POINTS = 96
        private const val SPARK_COUNT = 7
    }

    private var listening = false
    private var hasError = false
    private var fastestMode = false
    private var breathPhase = 0f
    private var rippleProgress = 0f
    private var lastFrameAtMs = 0L

    private var cachedW = 0
    private var cachedH = 0
    private var cachedStateKey = -1
    private var baseCx = 0f
    private var baseCy = 0f
    private var baseMaxR = 0f
    private var baseCoreR = 0f
    private var baseHaloR = 0f
    private var activePrimary = IDLE_PRI
    private var activeAccent = LIVE_ACCENT
    private var tintFilters: Array<PorterDuffColorFilter> = emptyArray()
    private var shownLevel = 0f
    private var shownBeat = 0f
    private var shownPitch = 0.5f
    private var orbitAngle = 0f
    private var wavePhase = 0f
    private var lastDrawNs = 0L
    private val wavePath = Path()

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val auraPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val beatPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val sparkPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val specPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(95, 255, 255, 255)
    }

    private val breathAnim = ValueAnimator.ofFloat(0f, (2.0 * PI).toFloat()).apply {
        duration = 2600L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            val now = android.os.SystemClock.uptimeMillis()
            if (now - lastFrameAtMs < FRAME_INTERVAL_MS) return@addUpdateListener
            lastFrameAtMs = now
            breathPhase = it.animatedValue as Float
            invalidate()
        }
    }

    private var rippleAnim: ValueAnimator? = null

    init {
        isClickable = true
        isFocusable = true
        contentDescription = "Voice Assistant Orb"
    }

    fun setOrbState(isListening: Boolean, isError: Boolean, isFastestMode: Boolean = fastestMode) {
        val modeChanged = fastestMode != isFastestMode
        if (listening == isListening && hasError == isError && !modeChanged) return
        listening = isListening
        hasError = isError
        fastestMode = isFastestMode
        cachedStateKey = -1
        if (modeChanged) triggerPulse()
        invalidate()
    }

    fun triggerPulse() {
        rippleAnim?.cancel()
        rippleAnim = ValueAnimator.ofFloat(0.01f, 1f).apply {
            duration = 550L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                rippleProgress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun syncAnimLifecycle() {
        val shouldRun = isAttachedToWindow && visibility == VISIBLE && windowVisibility == VISIBLE
        if (shouldRun) {
            if (!breathAnim.isStarted) breathAnim.start()
            else if (breathAnim.isPaused) breathAnim.resume()
        } else {
            if (breathAnim.isRunning) breathAnim.pause()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncAnimLifecycle()
    }

    override fun onDetachedFromWindow() {
        breathAnim.cancel()
        rippleAnim?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncAnimLifecycle()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        syncAnimLifecycle()
    }

    private fun ensureCachedShaders() {
        val stateKey = (if (listening) 1 else 0) or (if (hasError) 2 else 0) or (if (fastestMode) 4 else 0)
        if (cachedW == width && cachedH == height && cachedStateKey == stateKey) return

        cachedW = width
        cachedH = height
        cachedStateKey = stateKey
        baseCx = width * 0.5f
        baseCy = height * 0.5f
        baseMaxR = min(width, height) * 0.46f
        if (baseMaxR <= 0f) return

        baseCoreR = baseMaxR * 0.54f
        baseHaloR = baseMaxR * (if (listening) 0.96f else 0.72f)

        val pri = when {
            hasError -> ERR_PRI
            !listening -> IDLE_PRI
            fastestMode -> FAST_PRI
            else -> LIVE_PRI
        }
        val inner = when {
            hasError -> ERR_IN
            !listening -> IDLE_IN
            fastestMode -> FAST_IN
            else -> LIVE_IN
        }
        val deep = when {
            hasError -> ERR_DEEP
            !listening -> IDLE_DEEP
            fastestMode -> FAST_DEEP
            else -> LIVE_DEEP
        }
        activePrimary = pri

        val r = Color.red(pri)
        val g = Color.green(pri)
        val b = Color.blue(pri)

        glowPaint.shader = RadialGradient(
            baseCx, baseCy, baseHaloR,
            intArrayOf(Color.argb(if (listening) 128 else 38, r, g, b), Color.argb(0, r, g, b)),
            HALO_STOPS,
            Shader.TileMode.CLAMP
        )
        corePaint.shader = RadialGradient(
            baseCx - baseCoreR * 0.22f, baseCy - baseCoreR * 0.24f, baseCoreR * 1.25f,
            intArrayOf(inner, pri, deep),
            CORE_STOPS,
            Shader.TileMode.CLAMP
        )
        ringPaint.color = Color.argb(if (listening) 150 else 65, r, g, b)
        ringPaint.strokeWidth = baseMaxR * 0.016f

        activeAccent = when {
            hasError -> ERR_ACCENT
            fastestMode -> FAST_ACCENT
            else -> LIVE_ACCENT
        }
        auraPaint.shader = RadialGradient(
            baseCx, baseCy, baseMaxR,
            intArrayOf(Color.argb(200, 255, 255, 255), Color.argb(70, 255, 255, 255), Color.argb(0, 255, 255, 255)),
            AURA_STOPS,
            Shader.TileMode.CLAMP
        )
        tintFilters = Array(TINT_STEPS) { i ->
            PorterDuffColorFilter(lerpColor(pri, activeAccent, i / (TINT_STEPS - 1f)), PorterDuff.Mode.SRC_IN)
        }
        wavePaint.strokeWidth = baseMaxR * 0.02f
    }

    private fun lerpColor(a: Int, b: Int, t: Float): Int {
        val k = t.coerceIn(0f, 1f)
        val ia = (Color.alpha(a) + (Color.alpha(b) - Color.alpha(a)) * k).toInt()
        val ir = (Color.red(a) + (Color.red(b) - Color.red(a)) * k).toInt()
        val ig = (Color.green(a) + (Color.green(b) - Color.green(a)) * k).toInt()
        val ib = (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * k).toInt()
        return Color.argb(ia, ir, ig, ib)
    }

    private fun withAlpha(c: Int, a: Int): Int =
        Color.argb(a.coerceIn(0, 255), Color.red(c), Color.green(c), Color.blue(c))

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        ensureCachedShaders()
        if (baseMaxR <= 0f) return

        val nowNs = System.nanoTime()
        val dt = if (lastDrawNs == 0L) 0.033f else ((nowNs - lastDrawNs) / 1_000_000_000f).coerceIn(0.001f, 0.1f)
        lastDrawNs = nowNs

        val live = !hasError && android.os.SystemClock.uptimeMillis() - VoiceLevelBus.updatedAtMs < 220L
        val targetLevel = if (live) VoiceLevelBus.level else 0f
        val targetBeat = if (live) VoiceLevelBus.beat else 0f
        shownLevel += (targetLevel - shownLevel) * (if (targetLevel > shownLevel) 0.65f else 0.16f)
        shownBeat += (targetBeat - shownBeat) * (if (targetBeat > shownBeat) 0.85f else 0.30f)
        shownPitch += (VoiceLevelBus.pitch - shownPitch) * 0.15f
        val twoPi = (2.0 * PI).toFloat()
        orbitAngle = (orbitAngle + dt * (0.5f + 5f * shownLevel)) % twoPi
        wavePhase = (wavePhase + dt * (1.2f + 9f * shownLevel)) % twoPi

        val lvl = shownLevel
        val reactive = live || lvl > 0.02f
        val wave = ((sin(breathPhase.toDouble()) + 1.0) * 0.5).toFloat()
        val scale = (if (listening) 0.94f + 0.08f * wave else 0.90f + 0.02f * wave) + 0.10f * lvl
        val tint = tintFilters.getOrNull((shownPitch.coerceIn(0f, 1f) * (TINT_STEPS - 1)).toInt())

        if (reactive && lvl > 0.02f && tint != null) {
            auraPaint.colorFilter = tint
            auraPaint.alpha = (lvl * 235f).toInt().coerceIn(0, 255)
            val auraScale = 0.76f + 0.28f * lvl + 0.03f * wave
            canvas.save()
            canvas.scale(auraScale, auraScale, baseCx, baseCy)
            canvas.drawCircle(baseCx, baseCy, baseMaxR, auraPaint)
            canvas.restore()
        }

        val haloScale = if (reactive) 0.93f + 0.05f * wave + 0.10f * lvl else 0.96f + 0.06f * wave
        glowPaint.alpha = if (reactive) ((0.45f + 0.55f * lvl) * 255f).toInt().coerceIn(0, 255) else 255
        canvas.save()
        canvas.scale(haloScale, haloScale, baseCx, baseCy)
        canvas.drawCircle(baseCx, baseCy, baseHaloR, glowPaint)
        canvas.restore()

        // 2. Execution shockwave ripple
        if (rippleProgress in 0.01f..0.99f) {
            val coreR = baseCoreR * scale
            val rad = coreR + (baseMaxR - coreR) * rippleProgress
            val a = ((1f - rippleProgress) * 210f).toInt().coerceIn(0, 255)
            ripplePaint.color = Color.argb(a, Color.red(activePrimary), Color.green(activePrimary), Color.blue(activePrimary))
            ripplePaint.strokeWidth = baseMaxR * 0.032f * (1f - rippleProgress * 0.5f)
            canvas.drawCircle(baseCx, baseCy, rad, ripplePaint)
        }

        // 3. Thin breathing orbital ring
        canvas.drawCircle(baseCx, baseCy, baseCoreR * scale * (1.18f + 0.06f * wave), ringPaint)

        if (reactive) {
            drawBeat(canvas, scale)
            drawVoiceWave(canvas, scale, lvl)
            drawSparks(canvas, lvl)
        }

        corePaint.alpha = if (reactive) ((0.62f + 0.38f * lvl) * 255f).toInt().coerceIn(0, 255) else 255
        specPaint.alpha = if (reactive) (60 + 150f * lvl).toInt().coerceIn(0, 255) else 95

        // 4. Core gradient sphere + specular highlight (scaled via matrix, zero allocation)
        canvas.save()
        canvas.scale(scale, scale, baseCx, baseCy)
        canvas.drawCircle(baseCx, baseCy, baseCoreR, corePaint)
        canvas.drawCircle(baseCx - baseCoreR * 0.26f, baseCy - baseCoreR * 0.28f, baseCoreR * 0.16f, specPaint)
        canvas.restore()
    }

    private fun drawBeat(canvas: Canvas, scale: Float) {
        val b = shownBeat
        if (b <= 0.03f) return
        val rad = baseCoreR * scale * (1.10f + 0.60f * (1f - b))
        beatPaint.color = withAlpha(lerpColor(activePrimary, activeAccent, shownPitch), (b * 210f).toInt())
        beatPaint.strokeWidth = baseMaxR * (0.010f + 0.030f * b)
        canvas.drawCircle(baseCx, baseCy, rad, beatPaint)
    }

    private fun drawVoiceWave(canvas: Canvas, scale: Float, lvl: Float) {
        val lobes = 3 + (shownPitch.coerceIn(0f, 1f) * 6f).toInt()
        val baseR = baseCoreR * scale * 1.30f
        val amp = baseMaxR * (0.015f + 0.085f * lvl)
        wavePaint.color = withAlpha(lerpColor(activePrimary, activeAccent, shownPitch), (90f + 160f * lvl).toInt())
        val step = (2.0 * PI).toFloat() / WAVE_POINTS
        wavePath.reset()
        for (i in 0..WAVE_POINTS) {
            val t = (i % WAVE_POINTS) * step
            val r = baseR + amp * sin(lobes * t + wavePhase) + amp * 0.45f * sin((lobes + 2) * t - wavePhase * 1.7f)
            val x = baseCx + r * cos(t)
            val y = baseCy + r * sin(t)
            if (i == 0) wavePath.moveTo(x, y) else wavePath.lineTo(x, y)
        }
        wavePath.close()
        canvas.drawPath(wavePath, wavePaint)
    }

    private fun drawSparks(canvas: Canvas, lvl: Float) {
        val base = lerpColor(Color.WHITE, activePrimary, 0.35f)
        sparkPaint.color = withAlpha(lerpColor(base, activeAccent, shownPitch), (60f + 195f * lvl).toInt())
        val orbitR = baseMaxR * (0.80f + 0.12f * lvl)
        val sz = baseMaxR * (0.012f + 0.022f * lvl)
        val spread = (2.0 * PI).toFloat() / SPARK_COUNT
        for (i in 0 until SPARK_COUNT) {
            val ang = orbitAngle * (if (i % 2 == 0) 1f else -0.7f) + i * spread
            val rr = orbitR * (0.94f + 0.06f * sin(wavePhase + i))
            canvas.drawCircle(baseCx + rr * cos(ang), baseCy + rr * sin(ang), sz, sparkPaint)
        }
    }
}
