package com.selfpatch.app.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import kotlin.math.PI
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

        private val LIVE_PRI = Color.parseColor("#00F5D4")
        private val LIVE_IN = Color.parseColor("#A6FFF2")
        private val LIVE_DEEP = Color.parseColor("#004D46")

        private val IDLE_PRI = Color.parseColor("#3B475C")
        private val IDLE_IN = Color.parseColor("#5A6880")
        private val IDLE_DEEP = Color.parseColor("#181F2C")

        private val HALO_STOPS = floatArrayOf(0.25f, 1f)
        private val CORE_STOPS = floatArrayOf(0f, 0.52f, 1f)
    }

    private var listening = false
    private var hasError = false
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

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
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

    fun setOrbState(isListening: Boolean, isError: Boolean) {
        if (listening == isListening && hasError == isError) return
        listening = isListening
        hasError = isError
        cachedStateKey = -1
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
        val stateKey = (if (listening) 1 else 0) or (if (hasError) 2 else 0)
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
            listening -> LIVE_PRI
            else -> IDLE_PRI
        }
        val inner = when {
            hasError -> ERR_IN
            listening -> LIVE_IN
            else -> IDLE_IN
        }
        val deep = when {
            hasError -> ERR_DEEP
            listening -> LIVE_DEEP
            else -> IDLE_DEEP
        }
        activePrimary = pri

        val r = Color.red(pri)
        val g = Color.green(pri)
        val b = Color.blue(pri)

        glowPaint.shader = RadialGradient(
            baseCx, baseCy, baseHaloR,
            intArrayOf(Color.argb(if (listening) 120 else 38, r, g, b), Color.argb(0, r, g, b)),
            HALO_STOPS,
            Shader.TileMode.CLAMP
        )
        corePaint.shader = RadialGradient(
            baseCx - baseCoreR * 0.22f, baseCy - baseCoreR * 0.24f, baseCoreR * 1.25f,
            intArrayOf(inner, pri, deep),
            CORE_STOPS,
            Shader.TileMode.CLAMP
        )
        ringPaint.color = Color.argb(if (listening) 140 else 65, r, g, b)
        ringPaint.strokeWidth = baseMaxR * 0.016f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        ensureCachedShaders()
        if (baseMaxR <= 0f) return

        val wave = ((sin(breathPhase.toDouble()) + 1.0) * 0.5).toFloat()
        val scale = if (listening) 0.94f + 0.08f * wave else 0.90f + 0.02f * wave

        // 1. Ambient outer halo (scaled via matrix, zero shader allocation)
        canvas.save()
        canvas.scale(0.96f + 0.06f * wave, 0.96f + 0.06f * wave, baseCx, baseCy)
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

        // 4. Core gradient sphere + specular highlight (scaled via matrix, zero allocation)
        canvas.save()
        canvas.scale(scale, scale, baseCx, baseCy)
        canvas.drawCircle(baseCx, baseCy, baseCoreR, corePaint)
        canvas.drawCircle(baseCx - baseCoreR * 0.26f, baseCy - baseCoreR * 0.28f, baseCoreR * 0.16f, specPaint)
        canvas.restore()
    }
}
