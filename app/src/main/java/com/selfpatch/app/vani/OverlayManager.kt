package com.selfpatch.app.vani

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Floating draggable Gemini-style animated pill overlay for Vani voice mode.
 * Mirrors live mode, captions, and RMS audio levels to MainActivity when in foreground,
 * and glides smoothly over other apps when MainActivity moves to background.
 */
class OverlayManager private constructor(private val ctx: Context) {
    interface UiMirror {
        fun onMode(mode: Int)
        fun onCaption(text: String, isError: Boolean)
        fun onLevel(level: Float)
        fun onOverlayActive(shown: Boolean)
    }

    companion object {
        const val ORB_IDLE = 0
        const val ORB_LISTENING = 1
        const val ORB_SPEAKING = 2
        const val ORB_WORKING = 3
        const val ORB_ERROR = 4

        private const val COLOR_NAVY = 0xFF0A0D1E.toInt()
        private const val COLOR_ACTIVE = 0xFF38BDF8.toInt()
        private const val COLOR_MINT = 0xFF00FF85.toInt()
        private const val COLOR_VIOLET = 0xFFC084FC.toInt()
        private const val COLOR_ERROR = 0xFFFF3D5A.toInt()
        private const val COLOR_TEXT = 0xFFF4F7FF.toInt()

        @Volatile private var inst: OverlayManager? = null
        fun get(context: Context): OverlayManager =
            inst ?: synchronized(this) {
                inst ?: OverlayManager(context.applicationContext).also { inst = it }
            }
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var svc: AccessibilityService? = null
    @Volatile private var uiMirror: UiMirror? = null
    @Volatile private var inAppForeground = false

    private var liveView: GeminiPillLayout? = null
    private var liveText: TextView? = null
    private var liveOrb: OrbView? = null
    private var liveCap: View? = null
    private var dragTarget: TextView? = null

    private var lastMode = ORB_IDLE
    private var lastCaption = "Tap orb to speak"
    private var lastIsError = false

    fun attach(s: AccessibilityService) {
        svc = s
    }

    fun detach() {
        main.post {
            hideAll()
            svc = null
        }
    }

    fun setUiMirror(mirror: UiMirror?) {
        uiMirror = mirror
        if (mirror != null) {
            main.post {
                mirror.onOverlayActive(liveView != null)
                mirror.onMode(lastMode)
                mirror.onCaption(lastCaption, lastIsError)
            }
        }
    }

    fun setInAppForeground(inApp: Boolean) {
        inAppForeground = inApp
        main.post {
            val v = liveView ?: return@post
            v.animate().cancel()
            if (inApp) {
                v.visibility = View.GONE
            } else {
                v.visibility = View.VISIBLE
                v.alpha = 0f
                v.translationY = dp(24).toFloat()
                v.scaleX = 0.92f
                v.scaleY = 0.92f
                v.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(240)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            }
        }
    }

    private fun wm(): WindowManager? = (svc ?: ctx).getSystemService(Context.WINDOW_SERVICE) as? WindowManager
    private fun canDraw(): Boolean = svc != null || Settings.canDrawOverlays(ctx)

    private fun overlayType(): Int =
        if (svc != null) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        else WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

    private fun dp(v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    @SuppressLint("ClickableViewAccessibility")
    fun showLive(onEnd: () -> Unit) = main.post {
        removeLiveNow()
        lastMode = ORB_IDLE
        lastCaption = "Connecting..."
        lastIsError = false
        uiMirror?.onOverlayActive(true)
        uiMirror?.onMode(ORB_IDLE)
        uiMirror?.onCaption(lastCaption, false)

        if (!canDraw()) return@post
        val c: Context = svc ?: ctx
        val dm = ctx.resources.displayMetrics
        val orbSize = dp(40)
        val padH = dp(10)
        val padV = dp(8)

        val orb = OrbView(c).apply {
            accent = COLOR_ACTIVE
            mode = ORB_IDLE
        }

        val maxTextW = minOf(dm.widthPixels - dp(128), dp(224)).coerceAtLeast(dp(140))
        val tv = TextView(c).apply {
            text = "Listening..."
            setTextColor(COLOR_TEXT)
            textSize = 13f
            maxLines = 2
            minWidth = dp(104)
            maxWidth = maxTextW
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(0f, 1.15f)
            includeFontPadding = false
            setPadding(dp(8), dp(2), dp(8), dp(2))
        }

        val closeBtn = TextView(c).apply {
            text = "×"
            setTextColor(0xFFDCE4FF.toInt())
            textSize = 16f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x26FFFFFF)
            }
            setOnClickListener { onEnd() }
        }

        val cap = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(tv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(closeBtn, LinearLayout.LayoutParams(dp(28), dp(28)).apply {
                marginStart = dp(4)
                marginEnd = dp(2)
            })
        }

        val target = TextView(c).apply {
            text = "×"
            gravity = Gravity.CENTER
            setTextColor(COLOR_ERROR)
            textSize = 22f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            alpha = 0f
            visibility = View.GONE
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ColorUtils.setAlphaComponent(COLOR_NAVY, 0xEE))
                setStroke(dp(2), COLOR_ERROR)
            }
        }
        val tp = WindowManager.LayoutParams(
            dp(58), dp(58), overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(44)
        }

        var targetOn = false
        fun overTarget(root: View, p: WindowManager.LayoutParams): Boolean {
            val ocx = p.x + root.width / 2f
            val ocy = p.y + root.height / 2f
            val tcx = dm.widthPixels / 2f
            val tcy = dm.heightPixels - dp(44) - dp(29).toFloat()
            return hypot(ocx - tcx, ocy - tcy) < dp(78)
        }

        val root = GeminiPillLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            mode = ORB_IDLE
            setPadding(padH, padV, padH, padV)
            addView(orb, LinearLayout.LayoutParams(orbSize, orbSize))
            addView(cap, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }

        val approxW = orbSize + maxTextW + dp(56)
        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = ((dm.widthPixels - approxW) / 2).coerceAtLeast(dp(12))
            y = (dm.heightPixels - dp(124)).coerceAtLeast(dp(80))
        }

        var sx = 0f
        var sy = 0f
        var ox = 0
        var oy = 0
        var moved = false

        val dragListener = View.OnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    sx = e.rawX
                    sy = e.rawY
                    ox = p.x
                    oy = p.y
                    moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - sx).toInt()
                    val dy = (e.rawY - sy).toInt()
                    if (!moved && abs(dx) + abs(dy) > 12) {
                        moved = true
                        if (dragTarget == null) {
                            runCatching { wm()?.addView(target, tp); dragTarget = target }
                        }
                        target.visibility = View.VISIBLE
                        target.animate().alpha(1f).setDuration(140).start()
                    }
                    if (moved) {
                        val maxX = (dm.widthPixels - root.width.coerceAtLeast(dp(64))).coerceAtLeast(0)
                        val maxY = (dm.heightPixels - root.height.coerceAtLeast(dp(64))).coerceAtLeast(0)
                        p.x = (ox + dx).coerceIn(0, maxX)
                        p.y = (oy + dy).coerceIn(0, maxY)
                        runCatching { wm()?.updateViewLayout(root, p) }
                        val on = overTarget(root, p)
                        if (on != targetOn) {
                            targetOn = on
                            target.animate().scaleX(if (on) 1.22f else 1f).scaleY(if (on) 1.22f else 1f).setDuration(110).start()
                            (target.background as? GradientDrawable)?.setColor(
                                if (on) COLOR_ERROR else ColorUtils.setAlphaComponent(COLOR_NAVY, 0xEE),
                            )
                            target.setTextColor(if (on) COLOR_NAVY else COLOR_ERROR)
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val close = moved && targetOn && e.action == MotionEvent.ACTION_UP
                    removeDragTarget()
                    targetOn = false
                    if (close) {
                        onEnd()
                    } else if (!moved && e.action == MotionEvent.ACTION_UP) {
                        if (cap.visibility == View.VISIBLE) {
                            cap.visibility = View.GONE
                        } else {
                            cap.visibility = View.VISIBLE
                        }
                    }
                }
            }
            true
        }
        orb.setOnTouchListener(dragListener)
        tv.setOnTouchListener(dragListener)

        root.visibility = if (inAppForeground) View.GONE else View.VISIBLE

        runCatching {
            wm()?.addView(root, p)
            liveView = root
            liveText = tv
            liveOrb = orb
            liveCap = cap
        }.onFailure { return@post }

        // Re-center horizontally once measured
        root.post {
            if (liveView !== root) return@post
            val rw = root.width
            if (rw > 0) {
                p.x = ((dm.widthPixels - rw) / 2).coerceAtLeast(dp(8))
                runCatching { wm()?.updateViewLayout(root, p) }
            }
        }

        if (!inAppForeground) {
            val calm = runCatching {
                Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
            }.getOrDefault(false)
            root.alpha = 0f
            root.translationY = dp(32).toFloat()
            root.scaleX = 0.86f
            root.scaleY = 0.86f
            root.animate()
                .alpha(1f)
                .translationY(0f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(if (calm) 0 else 320)
                .setInterpolator(OvershootInterpolator(1.1f))
                .start()
        }
    }

    private fun removeDragTarget() {
        dragTarget?.let { t ->
            t.animate().cancel()
            runCatching { wm()?.removeView(t) }
        }
        dragTarget = null
    }

    fun updateLive(text: String, isError: Boolean = false) = main.post {
        lastCaption = text
        lastIsError = isError
        uiMirror?.onCaption(text, isError)

        val tv = liveText ?: return@post
        if (isError) liveView?.mode = ORB_ERROR

        val you = text.startsWith("You:")
        val vani = text.startsWith("Vani:")
        val fast = text.startsWith("Fast:")
        when {
            you || vani || fast -> {
                val n = when {
                    you -> 4
                    else -> 5
                }
                val prefixColor = when {
                    you -> COLOR_MINT
                    vani -> COLOR_VIOLET
                    else -> COLOR_ACTIVE
                }
                val sp = SpannableString(text)
                sp.setSpan(ForegroundColorSpan(prefixColor), 0, n, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sp.setSpan(StyleSpan(Typeface.BOLD), 0, n, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                tv.text = sp
            }
            isError -> {
                val sp = SpannableString(text)
                sp.setSpan(ForegroundColorSpan(COLOR_ERROR), 0, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                tv.text = sp
            }
            else -> tv.text = text
        }
    }

    fun setLiveMode(m: Int) = main.post {
        lastMode = m
        uiMirror?.onMode(m)
        liveView?.mode = m
        val o = liveOrb ?: return@post
        o.mode = m
        o.accent = if (m == ORB_ERROR || m == ORB_IDLE) COLOR_ERROR else COLOR_ACTIVE
    }

    fun pushLiveLevel(l: Float) {
        liveOrb?.push(l)
        liveView?.pushLevel(l)
        uiMirror?.onLevel(l)
    }

    private fun removeLiveNow() {
        removeDragTarget()
        liveView?.let { v ->
            v.animate().cancel()
            runCatching { wm()?.removeView(v) }
        }
        liveView = null
        liveText = null
        liveOrb = null
        liveCap = null
        uiMirror?.onOverlayActive(false)
    }

    fun hideLive() = main.post {
        lastMode = ORB_IDLE
        uiMirror?.onMode(ORB_IDLE)
        val v = liveView ?: run {
            uiMirror?.onOverlayActive(false)
            return@post
        }
        v.animate().alpha(0f).translationY(dp(18).toFloat()).setDuration(180).withEndAction {
            if (liveView === v) removeLiveNow() else runCatching { wm()?.removeView(v) }
        }.start()
    }

    fun hideAll() {
        removeLiveNow()
    }
}