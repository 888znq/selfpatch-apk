package com.selfpatch.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import com.selfpatch.app.fastvoice.HotPushManager
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Bare-metal electric LLF-HS floating weightlessly inside an immersive Milky Way galaxy. */
class ArmedOrbView(context: Context) : View(context) {

    enum class Mode { OFF, ARMED, LIVE }

    var mode = Mode.OFF
        set(value) {
            if (field != value) {
                field = value
                if (value != Mode.OFF) {
                    val now = SystemClock.uptimeMillis()
                    triggerSurge(now, 0.75f)
                    kickAllLegs(0.55f)
                }
                invalidate()
            }
        }

    init {
        isSoundEffectsEnabled = false
        isHapticFeedbackEnabled = false
    }

    private class Bolt {
        val path = Path()
        var birthMs = 0L
        var lifeMs = 45L
        var intensity = 1f
        var widthScale = 1f
        var whiteHot = false
    }

    private class Meteor {
        var active = false
        var startX = 0f
        var startY = 0f
        var vx = 0f
        var vy = 0f
        var birthMs = 0L
        var lifeMs = 500L
        var length = 120f
        var nextSpawnMs = 0L
    }

    private val density = resources.displayMetrics.density

    private var electricBlue = Color.parseColor("#9D4EDD")
    private var electricCyan = Color.parseColor("#D8B4FE")
    private var electricCore = Color.parseColor("#F5EEFF")

    private var themeHaloInner = Color.parseColor("#BC6CFF")
    private var themeHaloMid = Color.parseColor("#7E2EE8")
    private var themeHaloOuter = Color.parseColor("#441894")
    private var themeWashInner = Color.parseColor("#AE56FF")
    private var themeWashMid = Color.parseColor("#5C26B8")
    private var themeGalaxyPrimary = Color.parseColor("#A268FF")
    private var themeGalaxySecondary = Color.parseColor("#582CB2")
    private var themeGalaxyAccent = Color.parseColor("#244098")
    private var themeMeteorOuter = Color.parseColor("#B876FF")
    private var activeOverscan = BACKDROP_OVERSCAN
    private var activeStarCount = LIVE_STAR_COUNT
    private var activeDustCount = DUST_COUNT
    private var activeFgDustStart = FOREGROUND_DUST_START
    private var activeMeteorCount = METEOR_COUNT

    private val hotThemeListener: (List<String>) -> Unit = { changed ->
        if (changed.isEmpty() || changed.any { it.endsWith("hot_theme.json") }) {
            loadHotTheme(rebuildNow = (viewW > 0 && viewH > 0))
        }
    }

    private fun parseHex(obj: JSONObject, key: String, fallback: Int): Int {
        val s = obj.optString(key, "").trim()
        if (s.isEmpty()) return fallback
        return runCatching { Color.parseColor(s) }.getOrDefault(fallback)
    }

    private fun loadHotTheme(rebuildNow: Boolean) {
        val raw = HotPushManager.readAssetText(context, "hot_theme.json") ?: return
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return

        electricBlue = parseHex(obj, "orbPrimary", electricBlue)
        electricCyan = parseHex(obj, "orbSecondary", electricCyan)
        electricCore = parseHex(obj, "orbCore", electricCore)
        brainFillPaint.color = parseHex(obj, "brainFill", brainFillPaint.color)
        glowOuterPaint.color = electricBlue
        glowMidPaint.color = electricCyan
        coreLinePaint.color = electricCore
        jointGlowPaint.color = electricCyan
        boltGlowPaint.color = electricBlue
        boltCyanPaint.color = electricCyan

        themeHaloInner = parseHex(obj, "haloInner", themeHaloInner)
        themeHaloMid = parseHex(obj, "haloMid", themeHaloMid)
        themeHaloOuter = parseHex(obj, "haloOuter", themeHaloOuter)
        themeWashInner = parseHex(obj, "washInner", themeWashInner)
        themeWashMid = parseHex(obj, "washMid", themeWashMid)
        themeGalaxyPrimary = parseHex(obj, "galaxyPrimary", themeGalaxyPrimary)
        themeGalaxySecondary = parseHex(obj, "galaxySecondary", themeGalaxySecondary)
        themeGalaxyAccent = parseHex(obj, "galaxyAccent", themeGalaxyAccent)
        themeMeteorOuter = parseHex(obj, "meteorOuter", themeMeteorOuter)

        activeOverscan = obj.optDouble("backdropOverscan", activeOverscan.toDouble()).toFloat().coerceIn(1.06f, 1.45f)
        activeStarCount = obj.optInt("liveStarCount", activeStarCount).coerceIn(20, LIVE_STAR_COUNT)
        activeDustCount = obj.optInt("dustCount", activeDustCount).coerceIn(4, DUST_COUNT)
        activeFgDustStart = (activeDustCount * 0.55f).toInt().coerceIn(1, activeDustCount)
        activeMeteorCount = obj.optInt("meteorCount", activeMeteorCount).coerceIn(0, METEOR_COUNT)

        if (rebuildNow && viewW > 0 && viewH > 0) {
            rebuildShaders(viewW, viewH)
            rebuildMilkyWayBackdrop(viewW, viewH)
            invalidate()
        }
    }

    private fun rebuildShaders(w: Int, h: Int) {
        if (scale <= 0f || w <= 0 || h <= 0) return
        haloPaint.shader = RadialGradient(
            cx, cy, scale * 1.72f,
            intArrayOf(
                Color.argb(132, Color.red(themeHaloInner), Color.green(themeHaloInner), Color.blue(themeHaloInner)),
                Color.argb(66, Color.red(themeHaloMid), Color.green(themeHaloMid), Color.blue(themeHaloMid)),
                Color.argb(26, Color.red(themeHaloOuter), Color.green(themeHaloOuter), Color.blue(themeHaloOuter)),
                Color.argb(0, 8, 5, 20)
            ),
            floatArrayOf(0f, 0.36f, 0.70f, 1f),
            Shader.TileMode.CLAMP
        )

        cosmicWashPaint.shader = RadialGradient(
            cx, cy, max(w, h) * 0.58f,
            intArrayOf(
                Color.argb(96, Color.red(themeWashInner), Color.green(themeWashInner), Color.blue(themeWashInner)),
                Color.argb(44, Color.red(themeWashMid), Color.green(themeWashMid), Color.blue(themeWashMid)),
                Color.argb(0, 8, 5, 18)
            ),
            floatArrayOf(0f, 0.48f, 1f),
            Shader.TileMode.CLAMP
        )

        galaxyCorePaint.shader = RadialGradient(
            cx, cy, max(w, h) * 0.46f,
            intArrayOf(
                Color.argb(74, Color.red(themeGalaxyPrimary), Color.green(themeGalaxyPrimary), Color.blue(themeGalaxyPrimary)),
                Color.argb(42, Color.red(themeGalaxySecondary), Color.green(themeGalaxySecondary), Color.blue(themeGalaxySecondary)),
                Color.argb(18, Color.red(themeGalaxyAccent), Color.green(themeGalaxyAccent), Color.blue(themeGalaxyAccent)),
                Color.argb(0, 4, 4, 14)
            ),
            floatArrayOf(0f, 0.34f, 0.68f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    // Milky Way backdrop + live space paints (zero per-frame allocations)
    private var milkyWayBitmap: Bitmap? = null
    private var milkyWayW = 0
    private var milkyWayH = 0
    private val bgBitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val bgDestRect = RectF()
    private val spaceStarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val starFlarePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val dustPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val meteorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val cosmicWashPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val galaxyCorePaint = Paint(Paint.ANTI_ALIAS_FLAG)

    // Live parallax twinkling starfield arrays
    private val starX = FloatArray(LIVE_STAR_COUNT)
    private val starY = FloatArray(LIVE_STAR_COUNT)
    private val starR = FloatArray(LIVE_STAR_COUNT)
    private val starDepth = FloatArray(LIVE_STAR_COUNT)
    private val starColor = IntArray(LIVE_STAR_COUNT)
    private val starPhase = FloatArray(LIVE_STAR_COUNT)
    private val starSpeed = FloatArray(LIVE_STAR_COUNT)
    private val starHasFlare = BooleanArray(LIVE_STAR_COUNT)

    // Drifting cosmic dust motes (split behind & in front of the floating LLF-HS for 3D depth)
    private val dustX = FloatArray(DUST_COUNT)
    private val dustY = FloatArray(DUST_COUNT)
    private val dustR = FloatArray(DUST_COUNT)
    private val dustDepth = FloatArray(DUST_COUNT)
    private val dustPhase = FloatArray(DUST_COUNT)
    private val dustColor = IntArray(DUST_COUNT)

    private val meteors = Array(METEOR_COUNT) { Meteor() }

    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val brainFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#5B21B6")
    }
    private val glowOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = electricBlue
    }
    private val glowMidPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = electricCyan
    }
    private val coreLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = electricCore
    }
    private val jointGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = electricCyan
    }
    private val jointCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val boltGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.MITER
        color = electricBlue
    }
    private val boltCyanPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.MITER
        color = electricCyan
    }
    private val boltCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.MITER
        color = Color.WHITE
    }

    private val brainOutlinePath = Path()
    private val brainGyriPath = Path()
    private val legsUpperPath = Path()
    private val legsMidPath = Path()
    private val legsTipPath = Path()

    // Base rest coordinates + live kinematic coordinates for 8 articulated legs (4 joints each).
    private val baseLegX = FloatArray(LEG_COUNT * JOINTS_PER_LEG)
    private val baseLegY = FloatArray(LEG_COUNT * JOINTS_PER_LEG)
    private val legX = FloatArray(LEG_COUNT * JOINTS_PER_LEG)
    private val legY = FloatArray(LEG_COUNT * JOINTS_PER_LEG)

    // Bare-metal damped spring-reflex state per leg (angular flick + radial knee snap).
    private val legAngle = FloatArray(LEG_COUNT)
    private val legAngVel = FloatArray(LEG_COUNT)
    private val legFlex = FloatArray(LEG_COUNT)
    private val legFlexVel = FloatArray(LEG_COUNT)

    // Pre-allocated lightning bolt pool + scratch midpoint buffers (zero per-frame allocations).
    private val bolts = Array(BOLT_POOL_SIZE) { Bolt() }
    private val ptsX = FloatArray(9)
    private val ptsY = FloatArray(9)
    private val localPt = FloatArray(2)

    private var viewW = 0
    private var viewH = 0
    private var cx = 0f
    private var cy = 0f
    private var scale = 0f
    private var lastFrameMs = 0L
    private var animTimeSec = 0f
    private var nextBoltSpawnMs = 0L
    private var nextFlashMs = 0L
    private var doubleStrikeMs = 0L
    private var flashEnergy = 0f
    private var charge = 0f
    private var charging = false
    private var skyPanning = false
    private var touchX = 0f
    private var touchY = 0f
    private var lastMoveKickX = 0f
    private var lastMoveKickY = 0f
    private var burstStartMs = 0L
    private var rngState = 0x5E1F9A7C

    // Live floating LLF-HS zero-gravity transform + Milky Way parallax state
    private var floatX = 0f
    private var floatY = 0f
    private var floatRotDeg = 0f
    private var floatScale = 1f
    private var parallaxX = 0f
    private var parallaxY = 0f
    private var targetPanX = 0f
    private var targetPanY = 0f
    private var isWindowVisible = true

    fun fire() {
        val now = SystemClock.uptimeMillis()
        burstStartMs = now
        triggerSurge(now, 1.0f)
        kickAllLegs(1.0f)
        if (scale > 0f) {
            spawnFullDischargeStorm(now)
        }
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        isWindowVisible = windowVisibility == VISIBLE
        lastFrameMs = 0L
        HotPushManager.addListener(hotThemeListener)
        loadHotTheme(rebuildNow = (viewW > 0 && viewH > 0))
        if (viewW > 0 && viewH > 0 && milkyWayBitmap == null) {
            rebuildMilkyWayBackdrop(viewW, viewH)
        }
        postInvalidateOnAnimation()
    }

    override fun onDetachedFromWindow() {
        HotPushManager.removeListener(hotThemeListener)
        milkyWayBitmap?.recycle()
        milkyWayBitmap = null
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        isWindowVisible = visibility == VISIBLE
        if (isWindowVisible) {
            lastFrameMs = 0L
            postInvalidateOnAnimation()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        viewW = w
        viewH = h
        cx = w * 0.5f
        cy = h * 0.5f
        scale = min(w, h) * 0.34f
        if (scale <= 0f || w <= 0 || h <= 0) return

        loadHotTheme(rebuildNow = false)
        rebuildShaders(w, h)

        rebuildMilkyWayBackdrop(w, h)
        initSpaceField(w, h)
        rebuildAnatomyPaths()

        val now = SystemClock.uptimeMillis()
        for (i in 0 until 6) spawnBolt(now, 0.85f)
        for (i in 0 until METEOR_COUNT) {
            meteors[i].active = false
            meteors[i].nextSpawnMs = now + nextRange(1800f + i * 2600f, 5200f + i * 3200f).toLong()
        }
    }

    private fun rebuildMilkyWayBackdrop(w: Int, h: Int) {
        milkyWayBitmap?.recycle()
        milkyWayBitmap = null

        val aspect = h.toFloat() / w.toFloat().coerceAtLeast(1f)
        val bw = (w * 0.80f * BACKDROP_OVERSCAN).toInt().coerceIn(360, 1080)
        val bh = (bw * aspect).toInt().coerceIn(360, 2200)
        milkyWayW = bw
        milkyWayH = bh

        val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val wf = bw.toFloat()
        val hf = bh.toFloat()
        val minDim = min(wf, hf)
        val diag = hypot(wf, hf)

        // Deterministic PRNG for a curated, photorealistic deep-space Milky Way
        var seed = 0x4D11C41B
        fun rnd(): Int {
            var x = seed
            x = x xor (x shl 13)
            x = x xor (x ushr 17)
            x = x xor (x shl 5)
            seed = if (x == 0) 0x2468ACE1 else x
            return x
        }
        fun rf(): Float = (rnd() ushr 8) * (1f / 16777216f)
        fun rr(a: Float, b: Float): Float = a + rf() * (b - a)
        fun rGauss(): Float = (rf() + rf() + rf() - 1.5f) * 0.6667f

        // 1. Deep cosmic void gradient (pitch midnight indigo -> abyssal violet)
        p.shader = LinearGradient(
            0f, 0f, wf, hf,
            intArrayOf(
                Color.rgb(3, 4, 12),
                Color.rgb(9, 7, 24),
                Color.rgb(14, 8, 30),
                Color.rgb(3, 3, 10)
            ),
            floatArrayOf(0f, 0.36f, 0.68f, 1f),
            Shader.TileMode.CLAMP
        )
        c.drawRect(0f, 0f, wf, hf, p)

        // Galactic plane sweeping diagonally from bottom-left to top-right
        val ax0 = wf * 0.03f
        val ay0 = hf * 0.94f
        val ax1 = wf * 0.97f
        val ay1 = hf * 0.06f
        val gdx = ax1 - ax0
        val gdy = ay1 - ay0
        val gLen = hypot(gdx, gdy).coerceAtLeast(1f)
        val ux = gdx / gLen
        val uy = gdy / gLen
        val px = -uy
        val py = ux
        val midX = wf * 0.51f
        val midY = hf * 0.51f

        fun drawNebulaPuff(x: Float, y: Float, rad: Float, innerCol: Int, midCol: Int) {
            if (rad <= 1f) return
            p.shader = RadialGradient(
                x, y, rad,
                intArrayOf(innerCol, midCol, Color.argb(0, Color.red(midCol), Color.green(midCol), Color.blue(midCol))),
                floatArrayOf(0f, 0.44f, 1f),
                Shader.TileMode.CLAMP
            )
            c.drawCircle(x, y, rad, p)
        }

        // 2. Wide outer cosmic indigo, deep sapphire & royal violet Milky Way halo
        for (i in 0 until 36) {
            val t = rr(-0.62f, 0.62f)
            val perp = rGauss() * minDim * 0.30f
            val x = midX + ux * t * diag + px * perp
            val y = midY + uy * t * diag + py * perp
            val rad = minDim * rr(0.30f, 0.62f)
            val coreProx = (1f - abs(t) * 1.18f).coerceIn(0.22f, 1f)
            val a1 = (rr(30f, 58f) * coreProx).toInt().coerceIn(10, 78)
            val a2 = (a1 * 0.44f).toInt()
            when (i % 3) {
                0 -> drawNebulaPuff(x, y, rad, Color.argb(a1, 78, 36, 152), Color.argb(a2, 42, 20, 92))
                1 -> drawNebulaPuff(x, y, rad, Color.argb(a1, 34, 52, 128), Color.argb(a2, 18, 28, 78))
                else -> drawNebulaPuff(x, y, rad, Color.argb(a1, 108, 42, 168), Color.argb(a2, 54, 22, 94))
            }
        }

        // 3. Tilted 4-arm spiral galaxy filaments swirling out of the galactic core
        val armCount = 4
        val twoPi = (2.0 * PI).toFloat()
        for (arm in 0 until armCount) {
            val baseAngle = arm * (twoPi / armCount)
            for (step in 1..28) {
                val u = step / 28f
                val theta = baseAngle + u * 3.15f
                val radial = minDim * (0.04f + 0.66f * u * u)
                val lx = cos(theta) * radial
                val ly = sin(theta) * radial * 0.42f
                val jitter = rGauss() * minDim * 0.032f
                val sx = midX + ux * lx + px * (ly + jitter)
                val sy = midY + uy * lx + py * (ly + jitter)
                val rad = minDim * (0.075f + 0.145f * (1f - u * 0.45f)) * rr(0.78f, 1.22f)
                val fade = (1f - u * 0.72f).coerceIn(0.18f, 1f)
                val a1 = (rr(26f, 54f) * fade).toInt().coerceIn(8, 76)
                val a2 = (a1 * 0.40f).toInt()
                val gp = themeGalaxyPrimary
                val gs = themeGalaxySecondary
                val ga = themeGalaxyAccent
                val eb = electricBlue
                when ((arm + step) % 4) {
                    0 -> drawNebulaPuff(sx, sy, rad, Color.argb(a1, Color.red(gp), Color.green(gp), Color.blue(gp)), Color.argb(a2, Color.red(gs), Color.green(gs), Color.blue(gs)))
                    1 -> drawNebulaPuff(sx, sy, rad, Color.argb(a1, Color.red(eb), Color.green(eb), Color.blue(eb)), Color.argb(a2, Color.red(gs), Color.green(gs), Color.blue(gs)))
                    2 -> drawNebulaPuff(sx, sy, rad, Color.argb(a1, Color.red(ga), Color.green(ga), Color.blue(ga)), Color.argb(a2, Color.red(ga) / 2, Color.green(ga) / 2, Color.blue(ga) / 2))
                    else -> drawNebulaPuff(sx, sy, rad, Color.argb(a1, Color.red(electricCyan), Color.green(electricCyan), Color.blue(electricCyan)), Color.argb(a2, Color.red(gp) / 2, Color.green(gp) / 2, Color.blue(gp) / 2))
                }
            }
        }

        // 4. Mid-band ionized H-alpha magenta, cosmic orchid & sapphire-cyan nebulae
        for (i in 0 until 28) {
            val t = rr(-0.54f, 0.54f)
            val perp = rGauss() * minDim * 0.16f
            val x = midX + ux * t * diag + px * perp
            val y = midY + uy * t * diag + py * perp
            val rad = minDim * rr(0.14f, 0.34f)
            val coreProx = (1f - abs(t) * 1.28f).coerceIn(0.24f, 1f)
            val a1 = (rr(30f, 64f) * coreProx).toInt().coerceIn(10, 88)
            val a2 = (a1 * 0.42f).toInt()
            when (i % 4) {
                0 -> drawNebulaPuff(x, y, rad, Color.argb(a1, 192, 54, 168), Color.argb(a2, 104, 28, 96))
                1 -> drawNebulaPuff(x, y, rad, Color.argb(a1, 132, 62, 236), Color.argb(a2, 64, 28, 132))
                2 -> drawNebulaPuff(x, y, rad, Color.argb(a1, 46, 136, 226), Color.argb(a2, 22, 68, 132))
                else -> drawNebulaPuff(x, y, rad, Color.argb(a1, 214, 96, 198), Color.argb(a2, 112, 44, 122))
            }
        }

        // 5. Luminous galactic bulge & star clouds (warm starlight core -> ultraviolet aura)
        drawNebulaPuff(
            midX - ux * diag * 0.03f,
            midY - uy * diag * 0.03f,
            minDim * 0.54f,
            Color.argb(96, Color.red(themeGalaxyPrimary), Color.green(themeGalaxyPrimary), Color.blue(themeGalaxyPrimary)),
            Color.argb(46, Color.red(themeGalaxySecondary), Color.green(themeGalaxySecondary), Color.blue(themeGalaxySecondary))
        )
        drawNebulaPuff(
            midX + ux * diag * 0.02f,
            midY + uy * diag * 0.02f,
            minDim * 0.30f,
            Color.argb(110, 255, 226, 206),
            Color.argb(48, 192, 122, 248)
        )
        drawNebulaPuff(
            midX + ux * diag * 0.01f,
            midY + uy * diag * 0.01f,
            minDim * 0.14f,
            Color.argb(122, 255, 246, 238),
            Color.argb(52, 228, 182, 255)
        )
        for (i in 0 until 22) {
            val t = rr(-0.46f, 0.46f)
            val sideOff = (if (i % 2 == 0) 1f else -1f) * rr(0.025f, 0.11f) * minDim
            val x = midX + ux * t * diag + px * sideOff
            val y = midY + uy * t * diag + py * sideOff
            val rad = minDim * rr(0.08f, 0.21f)
            val coreProx = (1f - abs(t) * 1.45f).coerceIn(0.24f, 1f)
            val a1 = (rr(36f, 74f) * coreProx).toInt().coerceIn(12, 92)
            val a2 = (a1 * 0.36f).toInt()
            if (i % 3 == 0) {
                drawNebulaPuff(x, y, rad, Color.argb(a1, 255, 222, 188), Color.argb(a2, 168, 108, 214))
            } else {
                drawNebulaPuff(x, y, rad, Color.argb(a1, 198, 152, 255), Color.argb(a2, 96, 58, 178))
            }
        }

        // 6. The Great Rift: volumetric dark molecular dust lanes carving realistic depth
        for (i in 0 until 36) {
            val t = -0.52f + (i / 35f) * 1.04f + rr(-0.024f, 0.024f)
            val waveOff = sin(t * 10.2f) * minDim * 0.042f + rr(-0.026f, 0.026f) * minDim
            val x = midX + ux * t * diag + px * waveOff
            val y = midY + uy * t * diag + py * waveOff
            val rad = minDim * rr(0.055f, 0.140f)
            val a1 = rr(138f, 206f).toInt()
            val a2 = (a1 * 0.46f).toInt()
            drawNebulaPuff(x, y, rad, Color.argb(a1, 4, 3, 10), Color.argb(a2, 9, 6, 20))
        }

        // 7. Distant deep-field background galaxies far off-axis for Hubble-like scale
        val deepGalaxies = arrayOf(
            floatArrayOf(0.18f, 0.22f, 0.065f, -24f),
            floatArrayOf(0.84f, 0.78f, 0.055f, 32f),
            floatArrayOf(0.16f, 0.62f, 0.042f, -48f),
            floatArrayOf(0.82f, 0.34f, 0.048f, 18f)
        )
        for (g in deepGalaxies) {
            val gx = wf * g[0]
            val gy = hf * g[1]
            val gr = minDim * g[2]
            c.save()
            c.translate(gx, gy)
            c.rotate(g[3])
            c.scale(1f, 0.36f)
            drawNebulaPuff(0f, 0f, gr, Color.argb(115, 224, 198, 255), Color.argb(48, 128, 86, 214))
            drawNebulaPuff(0f, 0f, gr * 0.36f, Color.argb(190, 255, 248, 255), Color.argb(65, 210, 174, 255))
            c.restore()
        }

        // 8. Dense astronomical starfield (1,450 stars across spiral arms, galactic river & void)
        p.shader = null
        val starPalette = intArrayOf(
            Color.rgb(255, 255, 255),
            Color.rgb(186, 216, 255),
            Color.rgb(232, 214, 255),
            Color.rgb(255, 238, 204),
            Color.rgb(194, 238, 255),
            Color.rgb(255, 202, 152),
            Color.rgb(212, 182, 255)
        )
        val scaleF = (bw / 720f).coerceIn(0.75f, 1.45f)
        for (i in 0 until 1450) {
            val sx: Float
            val sy: Float
            when {
                i < 860 -> {
                    val t = rr(-0.64f, 0.64f)
                    val perp = rGauss() * minDim * rr(0.08f, 0.34f)
                    sx = midX + ux * t * diag + px * perp
                    sy = midY + uy * t * diag + py * perp
                }
                i < 1160 -> {
                    val arm = i % armCount
                    val u = rf()
                    val theta = arm * (twoPi / armCount) + u * 3.15f + rGauss() * 0.32f
                    val radial = minDim * (0.03f + 0.68f * u * u)
                    val lx = cos(theta) * radial
                    val ly = sin(theta) * radial * 0.42f + rGauss() * minDim * 0.045f
                    sx = midX + ux * lx + px * ly
                    sy = midY + uy * lx + py * ly
                }
                else -> {
                    sx = rf() * wf
                    sy = rf() * hf
                }
            }
            if (sx < 0f || sx > wf || sy < 0f || sy > hf) continue
            val col = starPalette[i % starPalette.size]
            val bright = rf()
            val radius = when {
                bright > 0.985f -> rr(1.45f, 2.35f)
                bright > 0.88f -> rr(0.85f, 1.40f)
                else -> rr(0.38f, 0.82f)
            } * scaleF

            val alpha = when {
                bright > 0.96f -> rr(205f, 255f)
                bright > 0.72f -> rr(115f, 195f)
                else -> rr(45f, 115f)
            }.toInt()

            if (bright > 0.93f) {
                p.color = Color.argb((alpha * 0.30f).toInt(), Color.red(col), Color.green(col), Color.blue(col))
                c.drawCircle(sx, sy, radius * 3.3f, p)
            }
            if (bright > 0.988f) {
                val sp = radius * 5.2f
                p.style = Paint.Style.STROKE
                p.strokeWidth = max(0.75f, radius * 0.42f)
                p.color = Color.argb((alpha * 0.55f).toInt(), Color.red(col), Color.green(col), Color.blue(col))
                c.drawLine(sx - sp, sy, sx + sp, sy, p)
                c.drawLine(sx, sy - sp, sx, sy + sp, p)
                p.style = Paint.Style.FILL
            }
            p.color = Color.argb(alpha, Color.red(col), Color.green(col), Color.blue(col))
            c.drawCircle(sx, sy, radius, p)
        }

        // 9. Subtle deep-space vignette to frame galactic depth
        p.shader = RadialGradient(
            wf * 0.5f, hf * 0.5f, diag * 0.62f,
            intArrayOf(Color.argb(0, 0, 0, 0), Color.argb(38, 4, 3, 12), Color.argb(148, 2, 2, 7)),
            floatArrayOf(0.46f, 0.80f, 1f),
            Shader.TileMode.CLAMP
        )
        c.drawRect(0f, 0f, wf, hf, p)

        milkyWayBitmap = bmp
    }

    private fun initSpaceField(w: Int, h: Int) {
        val wf = w.toFloat()
        val hf = h.toFloat()
        val palette = intArrayOf(
            Color.rgb(255, 255, 255),
            Color.rgb(186, 218, 255),
            Color.rgb(230, 210, 255),
            Color.rgb(255, 238, 206),
            Color.rgb(196, 240, 255),
            Color.rgb(214, 178, 255)
        )
        for (i in 0 until LIVE_STAR_COUNT) {
            starX[i] = nextFloat() * wf
            starY[i] = nextFloat() * hf
            val depth = nextRange(0.18f, 1.0f)
            starDepth[i] = depth
            starR[i] = (0.55f + depth * depth * 1.55f) * density
            starColor[i] = palette[i % palette.size]
            starPhase[i] = nextRange(0f, (2.0 * PI).toFloat())
            starSpeed[i] = nextRange(0.95f, 3.8f)
            starHasFlare[i] = depth > 0.80f && (i % 3 == 0)
        }

        val dustPalette = intArrayOf(
            Color.rgb(176, 98, 255),
            Color.rgb(220, 186, 255),
            Color.rgb(104, 172, 255),
            Color.rgb(234, 126, 248)
        )
        for (i in 0 until DUST_COUNT) {
            dustX[i] = nextFloat() * wf
            dustY[i] = nextFloat() * hf
            val depth = if (i < FOREGROUND_DUST_START) nextRange(0.22f, 0.65f) else nextRange(0.75f, 1.32f)
            dustDepth[i] = depth
            dustR[i] = nextRange(0.95f, 2.55f) * depth * density
            dustPhase[i] = nextRange(0f, (2.0 * PI).toFloat())
            dustColor[i] = dustPalette[i % dustPalette.size]
        }
    }

    private fun rebuildAnatomyPaths() {
        brainOutlinePath.reset()
        brainGyriPath.reset()

        buildHemisphere(-1f)
        buildHemisphere(1f)

        var legIdx = 0
        for (side in 0..1) {
            val s = if (side == 0) -1f else 1f
            for (l in 0 until 4) {
                val base = legIdx * JOINTS_PER_LEG
                val raw = LEG_TEMPLATES[l]
                for (j in 0 until JOINTS_PER_LEG) {
                    val x = cx + s * raw[j * 2] * scale
                    val y = cy + raw[j * 2 + 1] * scale
                    baseLegX[base + j] = x
                    baseLegY[base + j] = y
                    legX[base + j] = x
                    legY[base + j] = y
                }
                legIdx++
            }
        }
        rebuildLegPaths()
    }

    private fun rebuildLegPaths() {
        legsUpperPath.rewind()
        legsMidPath.rewind()
        legsTipPath.rewind()
        for (l in 0 until LEG_COUNT) {
            val base = l * JOINTS_PER_LEG
            legsUpperPath.moveTo(legX[base], legY[base])
            legsUpperPath.lineTo(legX[base + 1], legY[base + 1])

            legsMidPath.moveTo(legX[base + 1], legY[base + 1])
            legsMidPath.lineTo(legX[base + 2], legY[base + 2])

            legsTipPath.moveTo(legX[base + 2], legY[base + 2])
            legsTipPath.lineTo(legX[base + 3], legY[base + 3])
        }
    }

    private fun updateFloatingPose(dtSec: Float) {
        animTimeSec += dtSec
        val t = animTimeSec
        val damp = 1f - charge * 0.25f

        // Smooth zero-gravity multi-harmonic levitation in the Milky Way
        floatX = (sin(t * 0.52f) * 0.085f + cos(t * 0.29f) * 0.045f) * scale * damp
        floatY = (sin(t * 0.78f + 0.65f) * 0.145f + cos(t * 0.37f) * 0.052f) * scale * damp
        floatRotDeg = (sin(t * 0.44f) * 5.2f + cos(t * 0.26f) * 2.3f) * damp
        floatScale = 1.0f + sin(t * 0.61f + 1.2f) * 0.036f + charge * 0.03f

        // Smooth cosmic parallax combines automatic float counter-drift + gentle touch pan
        if (!skyPanning) {
            val decay = (1f - dtSec * 2.4f).coerceIn(0f, 1f)
            targetPanX *= decay
            targetPanY *= decay
        }
        val desiredPx = targetPanX - floatX * 0.22f
        val desiredPy = targetPanY - floatY * 0.22f
        val follow = (dtSec * 6.5f).coerceIn(0.05f, 1f)
        parallaxX += (desiredPx - parallaxX) * follow
        parallaxY += (desiredPy - parallaxY) * follow
    }

    private fun updateSpaceMotion(dtSec: Float, now: Long) {
        val wf = viewW.toFloat()
        val hf = viewH.toFloat()
        if (wf <= 0f || hf <= 0f) return

        // Slow cosmic stream drift along the Milky Way river
        val baseDriftX = 4.2f * density * dtSec
        val baseDriftY = -2.4f * density * dtSec
        for (i in 0 until activeStarCount) {
            val d = starDepth[i]
            var x = starX[i] + baseDriftX * d
            var y = starY[i] + baseDriftY * d
            if (x > wf + 8f) x -= (wf + 16f)
            if (x < -8f) x += (wf + 16f)
            if (y > hf + 8f) y -= (hf + 16f)
            if (y < -8f) y += (hf + 16f)
            starX[i] = x
            starY[i] = y
        }

        for (i in 0 until activeDustCount) {
            val d = dustDepth[i]
            val sway = sin(animTimeSec * 0.7f + dustPhase[i]) * 5.5f * density * dtSec
            var x = dustX[i] + (baseDriftX * 1.9f * d + sway)
            var y = dustY[i] + (baseDriftY * 2.1f * d - 3.0f * density * dtSec * d)
            if (x > wf + 14f) x -= (wf + 28f)
            if (x < -14f) x += (wf + 28f)
            if (y > hf + 14f) y -= (hf + 28f)
            if (y < -14f) y += (hf + 28f)
            dustX[i] = x
            dustY[i] = y
        }

        // Occasional shooting stars gliding across deep space
        for (i in 0 until activeMeteorCount) {
            val m = meteors[i]
            if (m.active) {
                if (now - m.birthMs >= m.lifeMs) {
                    m.active = false
                    m.nextSpawnMs = now + nextRange(3800f, 9200f).toLong()
                }
            } else if (now >= m.nextSpawnMs) {
                m.active = true
                m.birthMs = now
                m.lifeMs = nextRange(420f, 760f).toLong()
                m.startX = nextRange(wf * 0.15f, wf * 0.95f)
                m.startY = nextRange(hf * 0.04f, hf * 0.45f)
                val speed = nextRange(520f, 880f) * density
                val ang = nextRange(2.15f, 2.68f) // Diagonal down-left across the sky
                m.vx = cos(ang) * speed
                m.vy = sin(ang) * speed
                m.length = nextRange(58f, 118f) * density
            }
        }
    }

    private fun drawMilkyWayBackground(canvas: Canvas, now: Long, energy: Float, burst: Float) {
        val wf = viewW.toFloat()
        val hf = viewH.toFloat()

        // 1. Pre-rendered deep-space Milky Way & spiral arms with living rotation + parallax
        val bmp = milkyWayBitmap
        if (bmp != null && !bmp.isRecycled) {
            val extraW = wf * (activeOverscan - 1f) * 0.5f
            val extraH = hf * (activeOverscan - 1f) * 0.5f
            val driftX = (sin(animTimeSec * 0.09f) * extraW * 0.30f + parallaxX * 0.52f)
                .coerceIn(-extraW * 0.65f, extraW * 0.65f)
            val driftY = (cos(animTimeSec * 0.07f) * extraH * 0.30f + parallaxY * 0.52f)
                .coerceIn(-extraH * 0.65f, extraH * 0.65f)
            val skyRot = sin(animTimeSec * 0.055f) * 1.4f
            bgDestRect.set(-extraW + driftX, -extraH + driftY, wf + extraW + driftX, hf + extraH + driftY)
            canvas.save()
            canvas.rotate(skyRot, cx, cy)
            canvas.drawBitmap(bmp, null, bgDestRect, bgBitmapPaint)
            canvas.restore()
        } else {
            canvas.drawColor(Color.rgb(4, 4, 14))
        }

        // Subtle breathing galactic core aura behind the floating orb
        val corePulse = 0.5f + 0.5f * sin(animTimeSec * 0.42f)
        galaxyCorePaint.alpha = (155f + 75f * corePulse + 35f * energy).toInt().coerceIn(0, 255)
        canvas.save()
        canvas.translate(parallaxX * 0.55f, parallaxY * 0.55f)
        val coreScale = 0.96f + 0.08f * corePulse
        canvas.scale(coreScale, coreScale, cx, cy)
        canvas.drawCircle(cx, cy, max(wf, hf) * 0.46f, galaxyCorePaint)
        canvas.restore()

        // Subtle electric cosmic illumination wash when lightning or burst fires
        val washAlpha = ((energy - 0.35f).coerceAtLeast(0f) * 62f + burst * 80f).toInt().coerceIn(0, 128)
        if (washAlpha > 2) {
            cosmicWashPaint.alpha = washAlpha
            canvas.save()
            canvas.translate(floatX * 0.5f, floatY * 0.5f)
            canvas.drawRect(-wf * 0.2f, -hf * 0.2f, wf * 1.2f, hf * 1.2f, cosmicWashPaint)
            canvas.restore()
        }

        // 2. Twinkling multi-depth parallax stars with telescope diffraction spikes
        for (i in 0 until activeStarCount) {
            val d = starDepth[i]
            val sx = starX[i] + parallaxX * (0.22f + d * 1.05f)
            val sy = starY[i] + parallaxY * (0.22f + d * 1.05f)
            val tw = 0.42f + 0.58f * sin(animTimeSec * starSpeed[i] + starPhase[i])
            val col = starColor[i]
            val a = ((65f + 190f * tw) * (0.50f + 0.50f * d)).toInt().coerceIn(18, 255)
            val r = starR[i] * (0.80f + 0.36f * tw)

            if (starHasFlare[i] && tw > 0.52f) {
                val flareLen = r * (3.8f + 3.2f * tw)
                starFlarePaint.color = Color.argb((a * 0.52f).toInt(), Color.red(col), Color.green(col), Color.blue(col))
                starFlarePaint.strokeWidth = max(0.75f, r * 0.40f)
                canvas.drawLine(sx - flareLen, sy, sx + flareLen, sy, starFlarePaint)
                canvas.drawLine(sx, sy - flareLen, sx, sy + flareLen, starFlarePaint)
                val diagLen = flareLen * 0.42f
                starFlarePaint.color = Color.argb((a * 0.28f).toInt(), Color.red(col), Color.green(col), Color.blue(col))
                canvas.drawLine(sx - diagLen, sy - diagLen, sx + diagLen, sy + diagLen, starFlarePaint)
                canvas.drawLine(sx - diagLen, sy + diagLen, sx + diagLen, sy - diagLen, starFlarePaint)
            }

            spaceStarPaint.color = Color.argb((a * 0.28f).toInt(), Color.red(col), Color.green(col), Color.blue(col))
            canvas.drawCircle(sx, sy, r * 2.5f, spaceStarPaint)

            spaceStarPaint.color = Color.argb(a, Color.red(col), Color.green(col), Color.blue(col))
            canvas.drawCircle(sx, sy, r, spaceStarPaint)
        }

        // 3. Shooting stars with luminous ultraviolet-white ion trails
        for (i in 0 until activeMeteorCount) {
            val m = meteors[i]
            if (!m.active) continue
            val elapsedSec = (now - m.birthMs) * 0.001f
            val prog = ((now - m.birthMs).toFloat() / m.lifeMs.toFloat()).coerceIn(0f, 1f)
            val env = sin(prog * PI.toFloat())
            val hx = m.startX + m.vx * elapsedSec
            val hy = m.startY + m.vy * elapsedSec
            val spd = hypot(m.vx, m.vy).coerceAtLeast(1f)
            val nx = m.vx / spd
            val ny = m.vy / spd
            val tail = m.length * (0.45f + 0.55f * env)

            // Outer violet-lavender ion glow trail
            meteorPaint.strokeWidth = 2.8f * density
            meteorPaint.color = Color.argb((env * 88f).toInt().coerceIn(0, 255), Color.red(themeMeteorOuter), Color.green(themeMeteorOuter), Color.blue(themeMeteorOuter))
            canvas.drawLine(hx, hy, hx - nx * tail, hy - ny * tail, meteorPaint)

            // Bright inner core trail + white-hot head
            meteorPaint.strokeWidth = 1.15f * density
            meteorPaint.color = Color.argb((env * 245f).toInt().coerceIn(0, 255), 248, 240, 255)
            canvas.drawLine(hx, hy, hx - nx * tail * 0.55f, hy - ny * tail * 0.55f, meteorPaint)
            spaceStarPaint.color = Color.argb((env * 255f).toInt().coerceIn(0, 255), 255, 255, 255)
            canvas.drawCircle(hx, hy, 1.8f * density, spaceStarPaint)
        }

        // 4. Mid-depth cosmic dust motes drifting behind the LLF-HS
        drawCosmicDustLayer(canvas, 0, activeFgDustStart, energy)
    }

    private fun drawCosmicDustLayer(canvas: Canvas, fromIdx: Int, toIdx: Int, energy: Float) {
        val boost = (0.75f + 0.35f * energy).coerceIn(0.7f, 1.35f)
        for (i in fromIdx until toIdx) {
            val d = dustDepth[i]
            val dx = dustX[i] + parallaxX * (0.4f + d * 1.1f)
            val dy = dustY[i] + parallaxY * (0.4f + d * 1.1f)
            val pulse = 0.5f + 0.5f * sin(animTimeSec * 1.4f + dustPhase[i])
            val col = dustColor[i]
            val a = ((28f + 56f * pulse) * boost).toInt().coerceIn(10, 145)
            val r = dustR[i]

            dustPaint.color = Color.argb((a * 0.32f).toInt(), Color.red(col), Color.green(col), Color.blue(col))
            canvas.drawCircle(dx, dy, r * 2.5f, dustPaint)

            dustPaint.color = Color.argb(a, Color.red(col), Color.green(col), Color.blue(col))
            canvas.drawCircle(dx, dy, r * 0.85f, dustPaint)
        }
    }

    private fun updateLegKinematics(dtMs: Long): Boolean {
        val h = (dtMs.coerceAtMost(32L) * 0.0005f) // 2 stable sub-steps
        var moving = false
        val t = animTimeSec
        for (l in 0 until LEG_COUNT) {
            var a = legAngle[l]
            var av = legAngVel[l]
            var f = legFlex[l]
            var fv = legFlexVel[l]

            // While held down, legs vibrate with subtle high-frequency bare-metal tension.
            if (charging) {
                av += (nextFloat() * 2f - 1f) * 3.4f
                fv += (nextFloat() * 2f - 1f) * 1.6f
            }

            for (sub in 0 until 2) {
                val aAcc = -SPRING_K_ANG * a - SPRING_DAMP * av
                av += aAcc * h
                a = (a + av * h).coerceIn(-0.56f, 0.56f)

                val fAcc = -SPRING_K_FLEX * f - SPRING_DAMP * fv
                fv += fAcc * h
                f = (f + fv * h).coerceIn(-0.26f, 0.34f)
            }

            if (abs(a) < 0.0015f && abs(av) < 0.01f && abs(f) < 0.0015f && abs(fv) < 0.01f) {
                a = 0f; av = 0f; f = 0f; fv = 0f
            } else {
                moving = true
            }
            legAngle[l] = a
            legAngVel[l] = av
            legFlex[l] = f
            legFlexVel[l] = fv

            // Weightless zero-gravity buoyancy undulation layered gently beneath spring reflexes
            val sideSign = if (l < 4) -1f else 1f
            val legIdxOnSide = l % 4
            val floatAng = sideSign * sin(t * 1.12f + legIdxOnSide * 0.92f) * 0.062f
            val floatFlex = cos(t * 0.88f + legIdxOnSide * 1.15f) * 0.048f

            val base = l * JOINTS_PER_LEG
            val rx = baseLegX[base]
            val ry = baseLegY[base]
            legX[base] = rx
            legY[base] = ry
            for (j in 1 until JOINTS_PER_LEG) {
                val dx = baseLegX[base + j] - rx
                val dy = baseLegY[base + j] - ry
                val jAng = (a + floatAng) * (0.55f + 0.32f * j)
                val ext = 1f + (f + floatFlex) * (0.28f * j)
                val c = cos(jAng)
                val s = sin(jAng)
                legX[base + j] = rx + (dx * c - dy * s) * ext
                legY[base + j] = ry + (dx * s + dy * c) * ext
            }
        }
        rebuildLegPaths()
        return moving
    }

    private fun kickAllLegs(strength: Float) {
        for (l in 0 until LEG_COUNT) {
            val side = if (l < 4) -1f else 1f
            val dir = if (l % 2 == 0) 1f else -1f
            legAngVel[l] += side * dir * nextRange(11f, 20f) * strength
            legFlexVel[l] += nextRange(5.5f, 10.5f) * strength
        }
    }

    private fun kickLegsFromTouch(tx: Float, ty: Float, power: Float, now: Long) {
        if (scale <= 0f) return
        var closestLeg = 0
        var closestDist = Float.MAX_VALUE
        for (l in 0 until LEG_COUNT) {
            val base = l * JOINTS_PER_LEG
            val mx = legX[base + 2]
            val my = legY[base + 2]
            val tipX = legX[base + 3]
            val tipY = legY[base + 3]
            val d = min(hypot(tx - mx, ty - my), hypot(tx - tipX, ty - tipY))
            if (d < closestDist) {
                closestDist = d
                closestLeg = l
            }
            // Falloff gives closest legs a razor-sharp reflex whip and neighboring legs a fast ripple.
            val prox = (1f - d / (scale * 2.0f)).coerceIn(0.18f, 1f)
            val rx = baseLegX[base]
            val ry = baseLegY[base]
            // Cross product picks direction away from touch for snappy insect recoil.
            val vx = tipX - rx
            val vy = tipY - ry
            val cross = vx * (ty - ry) - vy * (tx - rx)
            val awaySign = if (cross >= 0f) -1f else 1f
            legAngVel[l] = (legAngVel[l] + awaySign * prox * nextRange(18f, 28f) * power).coerceIn(-34f, 34f)
            legFlexVel[l] = (legFlexVel[l] + prox * nextRange(-9f, 11f) * power).coerceIn(-16f, 16f)
        }
        spawnTouchBolt(closestLeg, tx, ty, now, power)
    }

    private fun buildHemisphere(side: Float) {
        fun sx(v: Float) = cx + side * v * scale
        fun sy(v: Float) = cy + v * scale

        // Scalloped anatomical hemisphere contour with clean central fissure gap.
        brainOutlinePath.moveTo(sx(0.032f), sy(-0.34f))
        brainOutlinePath.cubicTo(sx(0.08f), sy(-0.47f), sx(0.24f), sy(-0.47f), sx(0.33f), sy(-0.36f))
        brainOutlinePath.cubicTo(sx(0.45f), sy(-0.26f), sx(0.48f), sy(-0.10f), sx(0.44f), sy(0.02f))
        brainOutlinePath.cubicTo(sx(0.49f), sy(0.14f), sx(0.45f), sy(0.32f), sx(0.33f), sy(0.41f))
        brainOutlinePath.cubicTo(sx(0.22f), sy(0.49f), sx(0.08f), sy(0.46f), sx(0.032f), sy(0.34f))
        brainOutlinePath.cubicTo(sx(0.024f), sy(0.14f), sx(0.024f), sy(-0.14f), sx(0.032f), sy(-0.34f))
        brainOutlinePath.close()

        // Intricate convoluted gyri/sulci folds mirrored symmetrically across both hemispheres.
        // 1. Frontal superior loop
        brainGyriPath.moveTo(sx(0.09f), sy(-0.36f))
        brainGyriPath.cubicTo(sx(0.24f), sy(-0.40f), sx(0.30f), sy(-0.28f), sx(0.19f), sy(-0.21f))
        brainGyriPath.cubicTo(sx(0.12f), sy(-0.17f), sx(0.07f), sy(-0.23f), sx(0.11f), sy(-0.28f))

        // 2. Upper-outer frontal-parietal sulcus
        brainGyriPath.moveTo(sx(0.35f), sy(-0.26f))
        brainGyriPath.cubicTo(sx(0.26f), sy(-0.22f), sx(0.24f), sy(-0.12f), sx(0.35f), sy(-0.08f))
        brainGyriPath.cubicTo(sx(0.42f), sy(-0.06f), sx(0.39f), sy(-0.17f), sx(0.31f), sy(-0.16f))

        // 3. Medial upper C-fold
        brainGyriPath.moveTo(sx(0.07f), sy(-0.13f))
        brainGyriPath.cubicTo(sx(0.21f), sy(-0.14f), sx(0.23f), sy(0.01f), sx(0.12f), sy(0.02f))
        brainGyriPath.cubicTo(sx(0.06f), sy(0.02f), sx(0.06f), sy(-0.06f), sx(0.13f), sy(-0.06f))

        // 4. Central winding lateral gyrus
        brainGyriPath.moveTo(sx(0.41f), sy(0.04f))
        brainGyriPath.cubicTo(sx(0.28f), sy(0.01f), sx(0.20f), sy(0.10f), sx(0.28f), sy(0.17f))
        brainGyriPath.cubicTo(sx(0.36f), sy(0.23f), sx(0.43f), sy(0.14f), sx(0.35f), sy(0.10f))

        // 5. Mid-lower inner gyrus
        brainGyriPath.moveTo(sx(0.07f), sy(0.10f))
        brainGyriPath.cubicTo(sx(0.20f), sy(0.09f), sx(0.24f), sy(0.23f), sx(0.13f), sy(0.25f))
        brainGyriPath.cubicTo(sx(0.07f), sy(0.26f), sx(0.06f), sy(0.18f), sx(0.14f), sy(0.17f))

        // 6. Temporal-occipital outer fold
        brainGyriPath.moveTo(sx(0.38f), sy(0.26f))
        brainGyriPath.cubicTo(sx(0.27f), sy(0.23f), sx(0.22f), sy(0.34f), sx(0.30f), sy(0.38f))

        // 7. Occipital base hook
        brainGyriPath.moveTo(sx(0.08f), sy(0.34f))
        brainGyriPath.cubicTo(sx(0.18f), sy(0.30f), sx(0.23f), sy(0.41f), sx(0.13f), sy(0.41f))
    }

    override fun onDraw(canvas: Canvas) {
        if (scale <= 0f) return
        if (milkyWayBitmap == null && viewW > 0 && viewH > 0) {
            rebuildMilkyWayBackdrop(viewW, viewH)
        }

        val now = SystemClock.uptimeMillis()
        val dt = if (lastFrameMs == 0L) 16L else (now - lastFrameMs).coerceAtMost(48L)
        lastFrameMs = now
        val dtSec = dt * 0.001f

        updateFloatingPose(dtSec)
        updateSpaceMotion(dtSec, now)
        updateLegKinematics(dt)

        val burstProg = if (burstStartMs == 0L) 1f else ((now - burstStartMs) / BURST_MS).coerceIn(0f, 1f)
        if (burstProg >= 1f) burstStartMs = 0L
        val burst = (1f - burstProg) * (1f - burstProg)

        charge += ((if (charging) 1f else 0f) - charge) * (dt / 75f).coerceAtMost(1f)

        val active = mode != Mode.OFF || burst > 0f || charging || charge > 0.01f
        val overdrive = (if (mode == Mode.LIVE) 1f else 0f) + burst * 1.4f + charge * 0.9f

        // Bare-metal high-speed lightning flash decay + rapid double-strike flicker.
        flashEnergy *= (1f - dt / 46f).coerceIn(0f, 1f)
        if (active) {
            if (doubleStrikeMs in 1L..now) {
                doubleStrikeMs = 0L
                flashEnergy = maxOf(flashEnergy, nextRange(0.75f, 1.0f))
                spawnBolt(now, 1.0f, forceHot = true)
                spawnBolt(now, 0.95f, forceHot = true)
            }
            if (now >= nextFlashMs) {
                val intervalMin = if (overdrive > 0.5f) 38f else 75f
                val intervalMax = if (overdrive > 0.5f) 115f else 220f
                nextFlashMs = now + nextRange(intervalMin, intervalMax).toLong()
                flashEnergy = maxOf(flashEnergy, nextRange(0.55f, 1.0f))
                if (nextFloat() < 0.45f) {
                    doubleStrikeMs = now + nextRange(24f, 52f).toLong()
                }
                spawnBolt(now, 0.95f + overdrive * 0.15f, forceHot = true)
            }
            if (now >= nextBoltSpawnMs) {
                val spawnGap = when {
                    overdrive > 0.7f -> nextRange(12f, 26f)
                    mode == Mode.LIVE -> nextRange(16f, 34f)
                    else -> nextRange(22f, 48f)
                }.toLong()
                nextBoltSpawnMs = now + spawnGap
                spawnBolt(now, 0.75f + overdrive * 0.2f)
                if (overdrive > 0.4f && nextFloat() < 0.65f) {
                    spawnBolt(now, 0.9f)
                }
            }
        }

        val dim = if (mode == Mode.OFF && burst <= 0f && !charging) 0.48f else 1f
        val energy = (0.35f + flashEnergy * 0.65f + burst * 0.55f + charge * 0.35f).coerceIn(0f, 1.4f)

        // 0. Immersive Milky Way background, twinkling parallax stars, meteors, and deep dust
        drawMilkyWayBackground(canvas, now, energy, burst)

        // Floating LLF-HS transform in zero-gravity space
        canvas.save()
        canvas.translate(cx + floatX, cy + floatY)
        canvas.rotate(floatRotDeg)
        canvas.scale(floatScale, floatScale)
        canvas.translate(-cx, -cy)

        // 1. Ambient electric halo behind brain & legs
        haloPaint.alpha = (255f * dim * (0.50f + 0.42f * energy)).toInt().coerceIn(0, 255)
        canvas.drawCircle(cx, cy, scale * (1.36f + 0.14f * flashEnergy + 0.18f * burst), haloPaint)

        // 2. Subtle electric plasma fill inside brain hemispheres
        brainFillPaint.alpha = (dim * (38f + 58f * flashEnergy + 72f * burst)).toInt().coerceIn(0, 225)
        canvas.drawPath(brainOutlinePath, brainFillPaint)

        // 3. Articulated Condylostylus legs (3 tapered stroke tiers with neon bloom + white-hot core)
        drawElectricPath(canvas, legsUpperPath, 3.2f, dim, energy)
        drawElectricPath(canvas, legsMidPath, 2.35f, dim, energy)
        drawElectricPath(canvas, legsTipPath, 1.45f, dim, energy)

        // 4. Anatomical brain outline + cortical gyri folds
        drawElectricPath(canvas, brainOutlinePath, 2.9f, dim, energy)
        drawElectricPath(canvas, brainGyriPath, 1.95f, dim, energy * 0.95f)

        // 5. Glowing articulation nodes on leg joints
        val jointR = (2.1f + 1.1f * flashEnergy + 1.3f * burst) * density
        jointGlowPaint.alpha = (dim * (150f + 105f * flashEnergy)).toInt().coerceIn(0, 255)
        jointCorePaint.alpha = (dim * (185f + 70f * flashEnergy)).toInt().coerceIn(0, 255)
        for (l in 0 until LEG_COUNT) {
            val base = l * JOINTS_PER_LEG
            for (j in 1..2) {
                val jx = legX[base + j]
                val jy = legY[base + j]
                canvas.drawCircle(jx, jy, jointR * 1.9f, jointGlowPaint)
                canvas.drawCircle(jx, jy, jointR * 0.72f, jointCorePaint)
            }
        }

        // 6. Active bare-metal lightning arcs crackling across brain, fissure, and all 8 legs
        for (i in 0 until BOLT_POOL_SIZE) {
            val b = bolts[i]
            if (b.birthMs == 0L) continue
            val age = now - b.birthMs
            if (age >= b.lifeMs) {
                b.birthMs = 0L
                continue
            }
            val t = age.toFloat() / b.lifeMs.toFloat()
            val flicker = if ((age / 14L) % 2L == 0L) 1f else 0.72f
            val alphaNorm = (1f - t * t) * b.intensity * flicker * dim
            val wBase = b.widthScale * density

            boltGlowPaint.strokeWidth = wBase * 6.2f
            boltGlowPaint.alpha = (135f * alphaNorm).toInt().coerceIn(0, 255)
            canvas.drawPath(b.path, boltGlowPaint)

            boltCyanPaint.strokeWidth = wBase * 2.5f
            boltCyanPaint.alpha = (235f * alphaNorm).toInt().coerceIn(0, 255)
            canvas.drawPath(b.path, boltCyanPaint)

            boltCorePaint.strokeWidth = wBase * (if (b.whiteHot) 1.35f else 0.95f)
            boltCorePaint.alpha = (255f * alphaNorm).toInt().coerceIn(0, 255)
            canvas.drawPath(b.path, boltCorePaint)
        }

        canvas.restore()

        // 7. Foreground stardust motes drifting in front of the floating LLF-HS for true depth
        drawCosmicDustLayer(canvas, activeFgDustStart, activeDustCount, energy)

        if (isAttachedToWindow && isWindowVisible) {
            postInvalidateOnAnimation()
        } else {
            lastFrameMs = 0L
        }
    }

    private fun drawElectricPath(canvas: Canvas, path: Path, baseWidthDp: Float, dim: Float, energy: Float) {
        val w = baseWidthDp * density

        glowOuterPaint.strokeWidth = w * (3.1f + 0.9f * flashEnergy)
        glowOuterPaint.alpha = (dim * (70f + 95f * energy)).toInt().coerceIn(0, 255)
        canvas.drawPath(path, glowOuterPaint)

        glowMidPaint.strokeWidth = w * 1.45f
        glowMidPaint.alpha = (dim * (165f + 90f * energy)).toInt().coerceIn(0, 255)
        canvas.drawPath(path, glowMidPaint)

        coreLinePaint.strokeWidth = w * (0.52f + 0.22f * flashEnergy)
        coreLinePaint.alpha = (dim * (185f + 70f * energy)).toInt().coerceIn(0, 255)
        canvas.drawPath(path, coreLinePaint)
    }

    private fun triggerSurge(now: Long, power: Float) {
        flashEnergy = maxOf(flashEnergy, power)
        doubleStrikeMs = now + nextRange(24f, 44f).toLong()
    }

    private fun spawnFullDischargeStorm(now: Long) {
        spawnFissureBolt(bolts[0], now, 1.0f, true)
        for (l in 0 until LEG_COUNT) {
            spawnLegBolt(bolts[1 + l], l, now, 1.0f, true)
        }
        for (i in (1 + LEG_COUNT) until BOLT_POOL_SIZE) {
            spawnCoronaBolt(bolts[i], now, 0.95f)
        }
    }

    private fun acquireBoltSlot(now: Long): Bolt {
        var slot = bolts[0]
        var oldestBirth = Long.MAX_VALUE
        for (i in 0 until BOLT_POOL_SIZE) {
            val b = bolts[i]
            if (b.birthMs == 0L || now - b.birthMs >= b.lifeMs) {
                return b
            }
            if (b.birthMs < oldestBirth) {
                oldestBirth = b.birthMs
                slot = b
            }
        }
        return slot
    }

    private fun spawnBolt(now: Long, power: Float, forceHot: Boolean = false) {
        val slot = acquireBoltSlot(now)
        val roll = nextFloat()
        when {
            roll < 0.28f -> spawnFissureBolt(slot, now, power, forceHot || roll < 0.14f)
            roll < 0.72f -> spawnLegBolt(slot, (nextRand() ushr 1) % LEG_COUNT, now, power, forceHot)
            else -> spawnCoronaBolt(slot, now, power)
        }
    }

    private fun spawnTouchBolt(legIdx: Int, tx: Float, ty: Float, now: Long, power: Float) {
        val bolt = acquireBoltSlot(now)
        bolt.path.rewind()
        bolt.birthMs = now
        bolt.lifeMs = nextRange(32f, 62f).toLong()
        bolt.intensity = power.coerceIn(0.75f, 1f)
        bolt.widthScale = 1.25f
        bolt.whiteHot = true

        val base = legIdx * JOINTS_PER_LEG
        appendJagged4(bolt.path, legX[base + 2], legY[base + 2], tx, ty, 0.085f * scale, true, addFork = true)
    }

    private fun spawnFissureBolt(bolt: Bolt, now: Long, power: Float, hot: Boolean) {
        bolt.path.rewind()
        bolt.birthMs = now
        bolt.lifeMs = nextRange(28f, 68f).toLong()
        bolt.intensity = power.coerceIn(0.6f, 1f)
        bolt.widthScale = if (hot) 1.35f else 1.05f
        bolt.whiteHot = hot

        if (nextFloat() < 0.55f) {
            val x0 = cx + nextRange(-0.08f, 0.08f) * scale
            val y0 = cy + nextRange(-0.48f, -0.32f) * scale
            val x1 = cx + nextRange(-0.08f, 0.08f) * scale
            val y1 = cy + nextRange(0.32f, 0.48f) * scale
            appendJagged8(bolt.path, x0, y0, x1, y1, 0.095f * scale, true, addFork = true)
        } else {
            val side = if (nextFloat() < 0.5f) -1f else 1f
            val x0 = cx + side * nextRange(0.02f, 0.40f) * scale
            val y0 = cy + nextRange(-0.36f, 0.34f) * scale
            val x1 = cx - side * nextRange(0.04f, 0.42f) * scale
            val y1 = cy + nextRange(-0.34f, 0.36f) * scale
            appendJagged8(bolt.path, x0, y0, x1, y1, 0.085f * scale, true, addFork = true)
        }
    }

    private fun spawnLegBolt(bolt: Bolt, legIdx: Int, now: Long, power: Float, hot: Boolean) {
        bolt.path.rewind()
        bolt.birthMs = now
        bolt.lifeMs = nextRange(26f, 64f).toLong()
        bolt.intensity = power.coerceIn(0.6f, 1f)
        bolt.widthScale = if (hot) 1.2f else 0.92f
        bolt.whiteHot = hot

        val jolt = if (hot) 4.8f else 2.4f
        legAngVel[legIdx] = (legAngVel[legIdx] + (nextFloat() * 2f - 1f) * jolt).coerceIn(-34f, 34f)
        legFlexVel[legIdx] = (legFlexVel[legIdx] + (nextFloat() * 2f - 1f) * (jolt * 0.45f)).coerceIn(-16f, 16f)

        val base = legIdx * JOINTS_PER_LEG
        val jitter = 0.055f * scale
        appendJagged4(bolt.path, legX[base], legY[base], legX[base + 1], legY[base + 1], jitter, true, addFork = false)
        appendJagged4(bolt.path, legX[base + 1], legY[base + 1], legX[base + 2], legY[base + 2], jitter, false, addFork = true)
        appendJagged4(bolt.path, legX[base + 2], legY[base + 2], legX[base + 3], legY[base + 3], jitter * 0.85f, false, addFork = nextFloat() < 0.4f)
    }

    private fun spawnCoronaBolt(bolt: Bolt, now: Long, power: Float) {
        bolt.path.rewind()
        bolt.birthMs = now
        bolt.lifeMs = nextRange(24f, 56f).toLong()
        bolt.intensity = (power * 0.9f).coerceIn(0.45f, 1f)
        bolt.widthScale = 0.82f
        bolt.whiteHot = false

        val legIdx = (nextRand() ushr 1) % LEG_COUNT
        val base = legIdx * JOINTS_PER_LEG
        val jIdx = 1 + ((nextRand() ushr 2) % 2)
        val sx = legX[base + jIdx]
        val sy = legY[base + jIdx]

        if (nextFloat() < 0.45f) {
            val side = if (legIdx < 4) -1f else 1f
            val bx = cx + side * nextRange(0.20f, 0.43f) * scale
            val by = cy + nextRange(-0.34f, 0.36f) * scale
            appendJagged4(bolt.path, bx, by, sx, sy, 0.075f * scale, true, addFork = true)
        } else {
            val dx = sx - cx
            val dy = sy - cy
            val len = hypot(dx, dy).coerceAtLeast(1f)
            val reach = nextRange(0.22f, 0.46f) * scale
            val ex = sx + (dx / len) * reach + nextRange(-0.22f, 0.22f) * scale
            val ey = sy + (dy / len) * reach + nextRange(-0.22f, 0.22f) * scale
            appendJagged4(bolt.path, sx, sy, ex, ey, 0.08f * scale, true, addFork = true)
        }
    }

    private fun appendJagged8(
        path: Path,
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
        jitter: Float,
        moveFirst: Boolean,
        addFork: Boolean
    ) {
        ptsX[0] = x0
        ptsY[0] = y0
        ptsX[8] = x1
        ptsY[8] = y1
        var step = 8
        var disp = jitter
        while (step >= 2) {
            val half = step ushr 1
            var i = 0
            while (i < 8) {
                displaceMid(i, i + step, i + half, disp)
                i += step
            }
            step = half
            disp *= 0.54f
        }
        if (moveFirst) path.moveTo(ptsX[0], ptsY[0]) else path.lineTo(ptsX[0], ptsY[0])
        for (i in 1..8) path.lineTo(ptsX[i], ptsY[i])
        if (addFork && nextFloat() < 0.7f) {
            val fi = 2 + ((nextRand() ushr 3) % 5)
            addForkBranch(path, ptsX[fi], ptsY[fi], jitter * 1.9f)
        }
    }

    private fun appendJagged4(
        path: Path,
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
        jitter: Float,
        moveFirst: Boolean,
        addFork: Boolean
    ) {
        ptsX[0] = x0
        ptsY[0] = y0
        ptsX[4] = x1
        ptsY[4] = y1
        displaceMid(0, 4, 2, jitter)
        displaceMid(0, 2, 1, jitter * 0.55f)
        displaceMid(2, 4, 3, jitter * 0.55f)
        if (moveFirst) path.moveTo(ptsX[0], ptsY[0]) else path.lineTo(ptsX[0], ptsY[0])
        for (i in 1..4) path.lineTo(ptsX[i], ptsY[i])
        if (addFork && nextFloat() < 0.6f) {
            addForkBranch(path, ptsX[2], ptsY[2], jitter * 2.1f)
        }
    }

    private fun displaceMid(a: Int, b: Int, mid: Int, disp: Float) {
        val ax = ptsX[a]
        val ay = ptsY[a]
        val bx = ptsX[b]
        val by = ptsY[b]
        val dx = bx - ax
        val dy = by - ay
        val len = hypot(dx, dy).coerceAtLeast(1f)
        val off = (nextFloat() * 2f - 1f) * disp
        ptsX[mid] = (ax + bx) * 0.5f + (-dy / len) * off
        ptsY[mid] = (ay + by) * 0.5f + (dx / len) * off
    }

    private fun addForkBranch(path: Path, fx: Float, fy: Float, reach: Float) {
        val m1x = fx + (nextFloat() * 2f - 1f) * reach * 0.7f
        val m1y = fy + (nextFloat() * 2f - 1f) * reach * 0.7f
        val e1x = m1x + (nextFloat() * 2f - 1f) * reach * 0.65f
        val e1y = m1y + (nextFloat() * 2f - 1f) * reach * 0.65f
        path.moveTo(fx, fy)
        path.lineTo(m1x, m1y)
        path.lineTo(e1x, e1y)
    }

    private fun toLocalOrbPoint(sx: Float, sy: Float) {
        val dx = sx - (cx + floatX)
        val dy = sy - (cy + floatY)
        val rad = (-floatRotDeg * PI / 180.0).toFloat()
        val c = cos(rad)
        val s = sin(rad)
        val invScale = 1f / floatScale.coerceAtLeast(0.5f)
        localPt[0] = cx + (dx * c - dy * s) * invScale
        localPt[1] = cy + (dx * s + dy * c) * invScale
    }

    private fun updatePanTarget(sx: Float, sy: Float) {
        val maxPan = min(viewW, viewH) * 0.095f
        if (viewW > 0 && viewH > 0) {
            targetPanX = ((sx - cx) / (viewW * 0.5f)).coerceIn(-1f, 1f) * -maxPan
            targetPanY = ((sy - cy) / (viewH * 0.5f)).coerceIn(-1f, 1f) * -maxPan
        }
    }

    private fun nextRand(): Int {
        var x = rngState
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        rngState = if (x == 0) 0x13579BDF else x
        return x
    }

    private fun nextFloat(): Float = (nextRand() ushr 8) * (1f / 16777216f)

    private fun nextRange(minV: Float, maxV: Float): Float = minV + nextFloat() * (maxV - minV)

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val now = SystemClock.uptimeMillis()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                toLocalOrbPoint(event.x, event.y)
                val lx = localPt[0]
                val ly = localPt[1]
                updatePanTarget(event.x, event.y)
                if (hypot(lx - cx, ly - cy) <= scale * 1.75f) {
                    charging = true
                    skyPanning = true
                    touchX = lx
                    touchY = ly
                    lastMoveKickX = lx
                    lastMoveKickY = ly
                    triggerSurge(now, 0.85f)
                    kickLegsFromTouch(lx, ly, 1.0f, now)
                    invalidate()
                } else {
                    charging = false
                    skyPanning = true
                    invalidate()
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (!charging && !skyPanning) return false
                updatePanTarget(event.x, event.y)
                if (charging) {
                    toLocalOrbPoint(event.x, event.y)
                    touchX = localPt[0]
                    touchY = localPt[1]
                    if (hypot(touchX - lastMoveKickX, touchY - lastMoveKickY) >= 12f * density) {
                        lastMoveKickX = touchX
                        lastMoveKickY = touchY
                        triggerSurge(now, 0.65f)
                        kickLegsFromTouch(touchX, touchY, 0.75f, now)
                        invalidate()
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                val wasCharging = charging
                charging = false
                skyPanning = false
                if (wasCharging) {
                    performClick()
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                charging = false
                skyPanning = false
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
        const val BURST_MS = 550f
        const val LEG_COUNT = 8
        const val JOINTS_PER_LEG = 4
        const val BOLT_POOL_SIZE = 18
        const val SPRING_K_ANG = 540f
        const val SPRING_K_FLEX = 640f
        const val SPRING_DAMP = 14f

        const val BACKDROP_OVERSCAN = 1.28f
        const val LIVE_STAR_COUNT = 200
        const val DUST_COUNT = 44
        const val FOREGROUND_DUST_START = 24
        const val METEOR_COUNT = 3

        // Normalized positive-side (x, y) joint coordinates for 4 articulated Condylostylus legs (mirrored left/right).
        val LEG_TEMPLATES = arrayOf(
            // Upper-forward leg reaching upward and flicking outward at tip
            floatArrayOf(0.36f, -0.18f, 0.54f, -0.30f, 0.43f, -0.74f, 0.67f, -1.04f),
            // Outer-mid leg sweeping wide downward
            floatArrayOf(0.42f, 0.10f, 0.63f, 0.00f, 0.82f, 0.48f, 1.12f, 0.74f),
            // Middle-lower leg sweeping steeply down-outward
            floatArrayOf(0.39f, 0.20f, 0.60f, 0.16f, 0.68f, 0.62f, 0.84f, 0.92f),
            // Inner-lower leg tucked beneath hemisphere
            floatArrayOf(0.31f, 0.31f, 0.49f, 0.36f, 0.37f, 0.72f, 0.54f, 1.02f)
        )
    }
}
