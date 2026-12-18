package com.selfpatch.app.hot

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

private data class Mission(val name: String, val done: Int, val total: Int, val color: Int)

private data class Stat(val label: String, val value: String, val color: Int)

private fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

private fun hex(s: String): Int = Color.parseColor(s)

private fun rounded(color: Int, r: Float): GradientDrawable {
    val g = GradientDrawable()
    g.setColor(color)
    g.cornerRadius = r
    return g
}

private fun label(ctx: Context, s: String, sp: Float, color: Int, bold: Boolean): TextView {
    val t = TextView(ctx)
    t.text = s
    t.textSize = sp
    t.setTextColor(color)
    if (bold) t.typeface = Typeface.DEFAULT_BOLD
    return t
}

/** Animated progress ring, drawn by hand on a Canvas. */
private class RingView(
    ctx: Context,
    private val target: Float,
    private val ringColor: Int,
    private val caption: String
) : View(ctx) {
    private var shown = 0f
    private val track = Paint(Paint.ANTI_ALIAS_FLAG)
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG)
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sub = Paint(Paint.ANTI_ALIAS_FLAG)
    private val box = RectF()

    init {
        track.style = Paint.Style.STROKE
        track.color = hex("#22FFFFFF")
        arc.style = Paint.Style.STROKE
        arc.color = ringColor
        arc.strokeCap = Paint.Cap.ROUND
        txt.color = Color.WHITE
        txt.textAlign = Paint.Align.CENTER
        txt.typeface = Typeface.DEFAULT_BOLD
        sub.color = hex("#FF9A9AB0")
        sub.textAlign = Paint.Align.CENTER
        val a = ValueAnimator.ofFloat(0f, target)
        a.duration = 1100
        a.startDelay = 150
        a.interpolator = DecelerateInterpolator()
        a.addUpdateListener {
            shown = it.animatedValue as Float
            invalidate()
        }
        a.start()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val s = minOf(w, h)
        val stroke = s * 0.11f
        track.strokeWidth = stroke
        arc.strokeWidth = stroke
        box.set((w - s) / 2 + stroke, (h - s) / 2 + stroke, (w + s) / 2 - stroke, (h + s) / 2 - stroke)
        canvas.drawArc(box, 0f, 360f, false, track)
        canvas.drawArc(box, -90f, 360f * shown, false, arc)
        txt.textSize = s * 0.24f
        sub.textSize = s * 0.12f
        canvas.drawText("${(shown * 100).toInt()}%", w / 2, h / 2 + s * 0.05f, txt)
        canvas.drawText(caption, w / 2, h / 2 + s * 0.22f, sub)
    }
}

/** Three phase-shifted sine waves that keep animating while the dashboard is open. */
private class WaveView(ctx: Context) : View(ctx) {
    private var phase = 0f
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val colors = intArrayOf(hex("#FF7C4DFF"), hex("#FF00E5FF"), hex("#FF69F0AE"))
    private val anim = ValueAnimator.ofFloat(0f, 6.2831853f)

    init {
        p.style = Paint.Style.STROKE
        p.strokeWidth = 4f
        anim.duration = 2600
        anim.repeatCount = ValueAnimator.INFINITE
        anim.interpolator = LinearInterpolator()
        anim.addUpdateListener {
            phase = it.animatedValue as Float
            invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        anim.start()
    }

    override fun onDetachedFromWindow() {
        anim.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        for (k in 0 until 3) {
            path.reset()
            var x = 0f
            while (x <= w) {
                val ang = (x / w * 6.2831853f * (1 + k) + phase * (k + 1)).toDouble()
                val y = h / 2 + Math.sin(ang).toFloat() * h * (0.38f - k * 0.08f)
                if (x == 0f) path.moveTo(x, y) else path.lineTo(x, y)
                x += 6f
            }
            p.color = colors[k]
            p.alpha = 220 - k * 50
            canvas.drawPath(path, p)
        }
    }
}

private fun statCard(ctx: Context, s: Stat): View {
    val c = LinearLayout(ctx)
    c.orientation = LinearLayout.VERTICAL
    c.gravity = Gravity.CENTER_VERTICAL
    c.background = rounded(hex("#FF1B1B26"), ctx.dp(16).toFloat())
    c.setPadding(ctx.dp(14), ctx.dp(12), ctx.dp(14), ctx.dp(12))
    c.addView(label(ctx, s.value, 20f, s.color, true))
    c.addView(label(ctx, s.label, 11f, hex("#FF8A8A99"), false))
    return c
}

private fun missionRow(ctx: Context, m: Mission, index: Int): View {
    val row = LinearLayout(ctx)
    row.orientation = LinearLayout.VERTICAL
    row.setPadding(0, ctx.dp(8), 0, ctx.dp(8))
    val top = LinearLayout(ctx)
    top.orientation = LinearLayout.HORIZONTAL
    top.addView(label(ctx, m.name, 14f, Color.WHITE, true), LinearLayout.LayoutParams(0, WRAP, 1f))
    top.addView(label(ctx, "${m.done}/${m.total}", 13f, m.color, true))
    row.addView(top)
    val track = FrameLayout(ctx)
    track.background = rounded(hex("#22FFFFFF"), ctx.dp(5).toFloat())
    val bar = View(ctx)
    bar.background = rounded(m.color, ctx.dp(5).toFloat())
    bar.pivotX = 0f
    bar.scaleX = 0f
    track.addView(bar, FrameLayout.LayoutParams(MATCH, MATCH))
    val lp = LinearLayout.LayoutParams(MATCH, ctx.dp(10))
    lp.topMargin = ctx.dp(6)
    row.addView(track, lp)
    bar.animate().scaleX(m.done.toFloat() / m.total).setDuration(900).setStartDelay(200L + index * 120L).start()
    return row
}

/** Full-screen Kotlin dashboard: a KT button on the right opens and closes it. */
object KtDashboard {
    private const val TAG_VIEW = "sp-kt-dash"

    private val missions = listOf(
        Mission("Cerberus", 20, 62, hex("#FF7C4DFF")),
        Mission("Condylostylus", 7, 8, hex("#FF00E5FF")),
        Mission("Eaglehawk", 7, 25, hex("#FF69F0AE")),
        Mission("Hephaestus", 5, 11, hex("#FFFFAB40"))
    )

    @JvmStatic
    fun install(ctx: Context) {
        val act = ctx as? Activity ?: return
        val host = act.findViewById<ViewGroup>(android.R.id.content) ?: return
        val old = host.findViewWithTag<View>(TAG_VIEW)
        if (old != null) host.removeView(old)

        val layer = FrameLayout(act)
        layer.tag = TAG_VIEW

        val panel = FrameLayout(act)
        panel.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(hex("#FF0B0B0F"), hex("#FF14122B"), hex("#FF0B0B0F"))
        )
        panel.isClickable = true
        panel.visibility = View.GONE
        layer.addView(panel, FrameLayout.LayoutParams(MATCH, MATCH))

        val size = act.dp(52)
        val fab = label(act, "KT", 13f, Color.WHITE, true)
        fab.gravity = Gravity.CENTER
        val ovalBg = GradientDrawable()
        ovalBg.shape = GradientDrawable.OVAL
        ovalBg.setColor(hex("#FF7C4DFF"))
        fab.background = ovalBg
        fab.elevation = act.dp(8).toFloat()
        val flp = FrameLayout.LayoutParams(size, size, Gravity.BOTTOM or Gravity.END)
        flp.setMargins(0, 0, act.dp(14), act.dp(120))
        layer.addView(fab, flp)

        fab.setOnClickListener {
            if (panel.visibility == View.VISIBLE) {
                panel.visibility = View.GONE
            } else {
                fill(act, panel)
                panel.alpha = 0f
                panel.visibility = View.VISIBLE
                panel.animate().alpha(1f).setDuration(220).start()
            }
        }

        host.addView(layer, FrameLayout.LayoutParams(MATCH, MATCH))
        Log.i("SelfPatch", "KOTLIN dashboard installed (tap KT)")
    }

    private fun fill(act: Activity, panel: FrameLayout) {
        val t0 = System.nanoTime()
        panel.removeAllViews()
        val content = LinearLayout(act)
        content.orientation = LinearLayout.VERTICAL
        content.setPadding(act.dp(18), act.dp(44), act.dp(18), act.dp(96))

        content.addView(label(act, "SelfPatch Command Center", 24f, Color.WHITE, true))
        content.addView(label(act, "This screen is Kotlin, compiled on your phone", 12f, hex("#FF8A8A99"), false))

        val waveLp = LinearLayout.LayoutParams(MATCH, act.dp(90))
        waveLp.topMargin = act.dp(10)
        content.addView(WaveView(act), waveLp)

        val rt = Runtime.getRuntime()
        val usedMb = (rt.totalMemory() - rt.freeMemory()) / 1048576L
        val stats = listOf(
            Stat("CPU cores", "${rt.availableProcessors()}", hex("#FF00E5FF")),
            Stat("Heap max", "${rt.maxMemory() / 1048576L} MB", hex("#FF7C4DFF")),
            Stat("Heap used", "$usedMb MB", hex("#FF69F0AE")),
            Stat("Android", "SDK ${Build.VERSION.SDK_INT}", hex("#FFFFAB40")),
            Stat("Kotlin stdlib", KotlinVersion.CURRENT.toString(), hex("#FFFF4081")),
            Stat("Device", Build.MODEL ?: "?", hex("#FF40C4FF"))
        )
        for (pair in stats.chunked(2)) {
            val r = LinearLayout(act)
            r.orientation = LinearLayout.HORIZONTAL
            for (s in pair) {
                val lp = LinearLayout.LayoutParams(0, WRAP, 1f)
                lp.setMargins(act.dp(4), act.dp(4), act.dp(4), act.dp(4))
                r.addView(statCard(act, s), lp)
            }
            content.addView(r)
        }

        val head = label(act, "Missions", 16f, Color.WHITE, true)
        head.setPadding(0, act.dp(18), 0, act.dp(6))
        content.addView(head)

        val rings = LinearLayout(act)
        rings.orientation = LinearLayout.HORIZONTAL
        for (m in missions) {
            rings.addView(
                RingView(act, m.done.toFloat() / m.total, m.color, m.name.take(5)),
                LinearLayout.LayoutParams(0, act.dp(96), 1f)
            )
        }
        content.addView(rings)

        missions.forEachIndexed { i, m -> content.addView(missionRow(act, m, i)) }

        val ms = (System.nanoTime() - t0) / 1000000L
        val foot = label(act, "UI built in $ms ms by KtDashboard", 11f, hex("#FF8A8A99"), false)
        foot.setPadding(0, act.dp(14), 0, 0)
        content.addView(foot)

        val sv = ScrollView(act)
        sv.addView(content, ViewGroup.LayoutParams(MATCH, WRAP))
        panel.addView(sv, FrameLayout.LayoutParams(MATCH, MATCH))
    }
}
