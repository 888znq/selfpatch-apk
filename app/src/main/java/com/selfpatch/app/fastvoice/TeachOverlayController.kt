package com.selfpatch.app.fastvoice

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.selfpatch.app.MyAccessibilityService
import java.util.concurrent.Executors

/**
 * Zero-animation, non-touchable background overlay:
 * - Tiny static status dot (Green = Fastest O(1), Cyan = Gemini Live, Red = Stopped) — never blocks taps.
 * - Brief static target ring whenever Gemini or a macro taps an element.
 */
object TeachOverlayController {

    private const val TAG = "GeminiLearner"
    private val NAVY = Color.parseColor("#000432")
    private val GREEN = Color.parseColor("#00FF85")   // Fastest Saved Task
    private val CYAN = Color.parseColor("#00F5D4")    // Gemini Performing
    private val GOLD = Color.parseColor("#FFD166")    // Tap Executed
    private val MAGENTA = Color.parseColor("#D946EF") // Done Save -> Saved to Fastest
    private val RED = Color.parseColor("#FF3D5A")     // Failed / Error

    private val mainHandler = Handler(Looper.getMainLooper())
    private val domRefreshExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SmartDomOverlay").apply { isDaemon = true }
    }

    @Volatile var isAttached: Boolean = false
        private set
    @Volatile var isDomLayerVisible: Boolean = false
        private set

    @Volatile private var lastDomRefreshMs = 0L
    @Volatile private var geminiActive = false

    private var windowManager: WindowManager? = null
    private var dotView: StaticStatusDotView? = null
    private var flashOverlayView: ScreenEventFlashOverlayView? = null
    private var usingA11yOverlay = false
    private var dp = 1f

    fun attach(context: Context) {
        val ctx = MyAccessibilityService.instance ?: context.applicationContext
        mainHandler.post { attachOnMain(ctx) }
    }

    fun onAccessibilityDisconnected() {
        mainHandler.post {
            if (usingA11yOverlay) detachOnMain()
        }
    }

    fun detach() {
        mainHandler.post { detachOnMain() }
    }

    fun setAutoDomVisible(visible: Boolean) {
        // Keep DOM scraping 100% silent in the background — zero visual clutter over apps
        isDomLayerVisible = false
        if (visible) scheduleLiveDomRefresh(force = true)
    }

    fun toggleUserDomOverlay() {
        isDomLayerVisible = false
    }

    fun scheduleLiveDomRefresh(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastDomRefreshMs < 240L) return
        lastDomRefreshMs = now
        domRefreshExec.execute {
            runCatching { FastAccessibilityActuator.scrapeFullDom(maxElements = 240, publishToOverlay = false) }
        }
    }

    fun updateDomElements(elements: List<FastAccessibilityActuator.DomElement>) {
        // DOM elements stay hidden in memory for Gemini's neural engine
    }

    fun flashFastestTask(taskName: String, detail: String = "") {
        if (flashOverlayView == null) return
        val cleanName = taskName.trim().ifBlank { "Saved Task" }
        val sub = detail.ifBlank { cleanName }
        mainHandler.post {
            flashOverlayView?.showEventFlash(
                accentColor = GREEN,
                title = "⚡ FASTEST SAVED TASK",
                detail = "$cleanName · $sub",
                durationMs = 680L,
                priority = false
            )
        }
    }

    fun flashGeminiPerforming(actionLabel: String, detail: String = "") {
        if (flashOverlayView == null) return
        val cleanAction = actionLabel.trim().ifBlank { "Executing" }
        val sub = if (detail.isNotBlank()) "$cleanAction · $detail" else cleanAction
        mainHandler.post {
            flashOverlayView?.showEventFlash(
                accentColor = CYAN,
                title = "✦ GEMINI PERFORMING",
                detail = sub,
                durationMs = 760L,
                priority = false
            )
        }
    }

    fun flashTapAt(x: Float, y: Float, label: String = "") {
        if (flashOverlayView == null) return
        val actor = if (geminiActive || GeminiLearnerService.isSessionActive() || GeminiLiveVoiceSession.isActive) {
            "GEMINI TAP"
        } else {
            "FASTEST TAP"
        }
        val coords = if (x >= 0f && y >= 0f) "@(${x.toInt()},${y.toInt()})" else ""
        val sub = listOf(label.trim(), coords).filter { it.isNotEmpty() }.joinToString(" ")
        mainHandler.post {
            flashOverlayView?.showEventFlash(
                accentColor = GOLD,
                title = "◎ $actor",
                detail = sub.ifBlank { "Tap executed" },
                durationMs = 420L,
                tapX = x,
                tapY = y,
                priority = false
            )
        }
    }

    fun flashFailed(taskName: String, reason: String) {
        if (flashOverlayView == null) return
        mainHandler.post {
            flashOverlayView?.showEventFlash(
                accentColor = RED,
                title = "✕ TASK FAILED",
                detail = "${taskName.take(22)} · ${reason.take(28)}",
                durationMs = 1000L,
                priority = false
            )
        }
    }

    fun flashRollback(taskName: String, detail: String = "Guide next tap by voice") {
        if (flashOverlayView == null) return
        val clean = taskName.trim().ifBlank { "Task" }
        mainHandler.post {
            flashOverlayView?.showEventFlash(
                accentColor = RED,
                title = "↶ ROLLED BACK",
                detail = "${clean.take(20)} · ${detail.take(26)}",
                durationMs = 1350L,
                priority = true
            )
        }
    }

    fun showSavedBanner(triggerName: String, stepCount: Int, templateAdded: Boolean = false) {
        val clean = triggerName.trim().ifBlank { "Task" }
        val suffix = if (templateAdded) "[$stepCount s + \$1 TPL]" else "[$stepCount step(s)]"
        mainHandler.post {
            flashOverlayView?.showEventFlash(
                accentColor = MAGENTA,
                title = "✓ AUTO-SAVED TO FASTEST",
                detail = "${clean.take(26)} $suffix",
                durationMs = 1800L,
                priority = true
            )
        }
    }

    fun pushAudioLevel(level: Float) {}

    fun setSpeakingState(speaking: Boolean) {}

    fun syncAutoSaveBadge() {}

    fun syncModeBadge() {
        mainHandler.post { dotView?.invalidate() }
    }

    fun updateStatus(heard: String, status: String, isTeach: Boolean, isBusy: Boolean = false) {
        geminiActive = isTeach || GeminiLearnerService.isSessionActive() || GeminiLiveVoiceSession.isActive
        mainHandler.post {
            if (!isAttached) return@post
            dotView?.invalidate()
        }
    }

    private fun attachOnMain(ctx: Context) {
        val a11ySvc = MyAccessibilityService.instance
        val wantA11y = a11ySvc != null
        if (isAttached && usingA11yOverlay == wantA11y) {
            dotView?.invalidate()
            return
        }
        detachOnMain()

        val hostCtx: Context = a11ySvc ?: ctx.applicationContext
        val overlayType = when {
            a11ySvc != null -> WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && Settings.canDrawOverlays(hostCtx) ->
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else -> {
                Log.w(TAG, "Overlay skipped: neither AccessibilityService nor SYSTEM_ALERT_WINDOW active")
                return
            }
        }

        dp = hostCtx.resources.displayMetrics.density
        val wm = hostCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return

        val dotSize = px(12)
        val dotParams = WindowManager.LayoutParams(
            dotSize,
            dotSize,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = px(10)
            y = px(10)
        }

        val flashLayer = ScreenEventFlashOverlayView(hostCtx, dp).apply {
            visibility = View.GONE
        }
        val flashParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )

        val dot = StaticStatusDotView(hostCtx, dp)
        runCatching {
            wm.addView(dot, dotParams)
            windowManager = wm
            flashOverlayView = null
            dotView = dot
            usingA11yOverlay = (overlayType == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
            isAttached = true
            isDomLayerVisible = false
            Log.i(TAG, "Status dot overlay attached; event flash animations removed (a11y=$usingA11yOverlay)")
        }.onFailure { err ->
            runCatching { wm.removeViewImmediate(flashLayer) }
            runCatching { wm.removeViewImmediate(dot) }
            Log.w(TAG, "Overlay attach failed: ${err.message}")
        }
    }

    private fun detachOnMain() {
        val d = dotView
        val f = flashOverlayView
        val wm = windowManager
        dotView = null
        flashOverlayView = null
        windowManager = null
        isAttached = false
        usingA11yOverlay = false
        if (wm != null) {
            if (d != null) runCatching { wm.removeViewImmediate(d) }
            if (f != null) runCatching { wm.removeViewImmediate(f) }
        }
    }

    private fun px(v: Int): Int = (v * dp).toInt().coerceAtLeast(1)

    private class StaticStatusDotView(ctx: Context, private val density: Float) : View(ctx) {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (1.5f * density).coerceAtLeast(2f)
            color = NAVY
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width * 0.5f
            val cy = height * 0.5f
            val r = minOf(cx, cy) - borderPaint.strokeWidth
            if (r <= 1f) return
            fillPaint.color = when {
                !FastVoiceService.isRunning -> RED
                geminiActive -> CYAN
                else -> GREEN
            }
            canvas.drawCircle(cx, cy, r, fillPaint)
            canvas.drawCircle(cx, cy, r, borderPaint)
        }
    }

    private class ScreenEventFlashOverlayView(ctx: Context, private val density: Float) : View(ctx) {
        private var eventColor = GREEN
        private var eventTitle = ""
        private var eventDetail = ""
        private var tapX = -1f
        private var tapY = -1f
        private var priorityLockUntilMs = 0L

        private val washPaint = Paint().apply { style = Paint.Style.FILL }
        private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (7f * density).coerceAtLeast(10f)
        }
        private val cardFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(238, 0, 4, 50)
        }
        private val cardStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (2.2f * density).coerceAtLeast(3f)
        }
        private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = (13.5f * density).coerceAtLeast(28f)
            typeface = Typeface.MONOSPACE
            isFakeBoldText = true
            textAlign = Paint.Align.CENTER
        }
        private val detailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#EEF4FF")
            textSize = (11.5f * density).coerceAtLeast(23f)
            typeface = Typeface.MONOSPACE
            isFakeBoldText = true
            textAlign = Paint.Align.CENTER
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (3.2f * density).coerceAtLeast(6f)
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val cardRect = RectF()
        private val hideRunnable = Runnable {
            tapX = -1f
            tapY = -1f
            visibility = GONE
        }

        fun showEventFlash(
            accentColor: Int,
            title: String,
            detail: String,
            durationMs: Long,
            tapX: Float = -1f,
            tapY: Float = -1f,
            priority: Boolean = false
        ) {
            val now = SystemClock.elapsedRealtime()
            if (!priority && now < priorityLockUntilMs) return
            if (priority) {
                priorityLockUntilMs = now + 1100L
            }
            eventColor = accentColor
            eventTitle = title.take(34)
            eventDetail = detail.take(48)
            this.tapX = tapX
            this.tapY = tapY
            visibility = VISIBLE
            invalidate()
            removeCallbacks(hideRunnable)
            postDelayed(hideRunnable, durationMs.coerceIn(240L, 2600L))
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val r = Color.red(eventColor)
            val g = Color.green(eventColor)
            val b = Color.blue(eventColor)

            // 1) Whole-screen translucent color flash + bold glowing screen border
            washPaint.color = Color.argb(66, r, g, b)
            canvas.drawRect(0f, 0f, w, h, washPaint)

            val halfStroke = framePaint.strokeWidth * 0.5f
            framePaint.color = Color.argb(235, r, g, b)
            canvas.drawRect(halfStroke, halfStroke, w - halfStroke, h - halfStroke, framePaint)

            // 2) Crisp high-contrast navy event banner with clear text explaining what just happened
            val padH = 16f * density
            val padV = 11f * density
            val gapLine = 7f * density
            val titleW = titlePaint.measureText(eventTitle)
            val detailW = detailPaint.measureText(eventDetail)
            val maxBoxW = (w - 28f * density).coerceAtLeast(120f)
            val boxW = (maxOf(titleW, detailW) + padH * 2f).coerceIn(180f * density, maxBoxW)
            val titleH = titlePaint.textSize
            val detailH = detailPaint.textSize
            val boxH = padV * 2f + titleH + gapLine + detailH

            val left = (w - boxW) * 0.5f
            val top = 46f * density
            cardRect.set(left, top, left + boxW, top + boxH)
            canvas.drawRoundRect(cardRect, 8f * density, 8f * density, cardFillPaint)
            cardStrokePaint.color = eventColor
            canvas.drawRoundRect(cardRect, 8f * density, 8f * density, cardStrokePaint)

            val cx = w * 0.5f
            titlePaint.color = eventColor
            canvas.drawText(eventTitle, cx, top + padV + titleH * 0.88f, titlePaint)
            canvas.drawText(eventDetail, cx, top + padV + titleH + gapLine + detailH * 0.88f, detailPaint)

            // 3) Target ring + center dot on exact tap coordinates when a tap occurred
            if (tapX >= 0f && tapY >= 0f) {
                ringPaint.color = eventColor
                dotPaint.color = eventColor
                canvas.drawCircle(tapX, tapY, 22f * density, ringPaint)
                canvas.drawCircle(tapX, tapY, 5.5f * density, dotPaint)
            }
        }
    }
}
