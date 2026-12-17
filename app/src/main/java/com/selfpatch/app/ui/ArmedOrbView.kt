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

    private val electricBlue = Color.parseColor("#00C853")
    private val electricCyan = Color.parseColor("#39FF88")
    private val electricCore = Color.parseColor("#EAFFF2")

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
        color = Color.parseColor("#0FA84E")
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
        if (viewW > 0 && viewH > 0 && milkyWayBitmap == null) {
            rebuildMilkyWayBackdrop(viewW, viewH)
        }
        postInvalidateOnAnimation()
    }

    override fun onDetachedFromWindow() {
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

        haloPaint.shader = RadialGradient(
            cx, cy, scale * 1.6f,
            intArrayOf(
                Color.argb(118, 57, 255, 136),
                Color.argb(58, 0, 200, 83),
                Color.argb(20, 20, 140, 80),
                Color.argb(0, 2, 22, 10)
            ),
            floatArrayOf(0f, 0.34f, 0.68f, 1f),
            Shader.TileMode.CLAMP
        )

        cosmicWashPaint.shader = RadialGradient(
            cx, cy, max(w, h) * 0.55f,
            intArrayOf(
                Color.argb(90, 214, 70, 255),
                Color.argb(38, 150, 40, 200),
                Color.argb(0, 14, 2, 18)
            ),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        )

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
        val bw = (w * 0.78f * BACKDROP_OVERSCAN).toInt().coerceIn(320, 1080)
        val bh = (bw * aspect).toInt().coerceIn(320, 2200)
        milkyWayW = bw
        milkyWayH = bh

        val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val wf = bw.toFloat()
        val hf = bh.toFloat()
        val minDim = min(wf, hf)
        val diag = hypot(wf, hf)

        // Deterministic PRNG for a curated, consistent Milky Way structure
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

        // 1. Deep cosmos void gradient
        p.shader = LinearGradient(
            0f, 0f, wf, hf,
            intArrayOf(
                Color.rgb(14, 2, 18),
                Color.rgb(32, 6, 38),
                Color.rgb(22, 4, 28),
                Color.rgb(9, 1, 12)
            ),
            floatArrayOf(0f, 0.38f, 0.68f, 1f),
            Shader.TileMode.CLAMP
        )
        c.drawRect(0f, 0f, wf, hf, p)

        // Galactic plane diagonal sweeping from bottom-left to top-right
        val ax0 = wf * 0.04f
        val ay0 = hf * 0.94f
        val ax1 = wf * 0.96f
        val ay1 = hf * 0.06f
        val gdx = ax1 - ax0
        val gdy = ay1 - ay0
        val gLen = hypot(gdx, gdy).coerceAtLeast(1f)
        val ux = gdx / gLen
        val uy = gdy / gLen
        val px = -uy
        val py = ux
        val midX = wf * 0.51f
        val midY = hf * 0.52f

        fun drawNebulaPuff(x: Float, y: Float, rad: Float, innerCol: Int, midCol: Int) {
            if (rad <= 1f) return
            p.shader = RadialGradient(
                x, y, rad,
                intArrayOf(innerCol, midCol, Color.argb(0, Color.red(midCol), Color.green(midCol), Color.blue(midCol))),
                floatArrayOf(0f, 0.46f, 1f),
                Shader.TileMode.CLAMP
            )
            c.drawCircle(x, y, rad, p)
        }

        // 2. Wide outer indigo & cosmic violet Milky Way arm glow
        for (i in 0 until 32) {
            val t = rr(-0.62f, 0.62f)
            val perp = rGauss() * minDim * 0.28f
            val x = midX + ux * t * diag + px * perp
            val y = midY + uy * t * diag + py * perp
            val rad = minDim * rr(0.32f, 0.62f)
            val coreProx = (1f - abs(t) * 1.25f).coerceIn(0.2f, 1f)
            val a1 = (rr(26f, 52f) * coreProx).toInt().coerceIn(8, 70)
            val a2 = (a1 * 0.45f).toInt()
            when (i % 3) {
                0 -> drawNebulaPuff(x, y, rad, Color.argb(a1, 118, 24, 128), Color.argb(a2, 70, 14, 78))
                1 -> drawNebulaPuff(x, y, rad, Color.argb(a1, 150, 26, 104), Color.argb(a2, 86, 14, 62))
                else -> drawNebulaPuff(x, y, rad, Color.argb(a1, 92, 30, 140), Color.argb(a2, 48, 14, 80))
            }
        }

        // 3. Mid-band ionized teal, cyan, sapphire & rose nebulae
        for (i in 0 until 26) {
            val t = rr(-0.52f, 0.52f)
            val perp = rGauss() * minDim * 0.16f
            val x = midX + ux * t * diag + px * perp
            val y = midY + uy * t * diag + py * perp
            val rad = minDim * rr(0.16f, 0.36f)
            val coreProx = (1f - abs(t) * 1.35f).coerceIn(0.25f, 1f)
            val a1 = (rr(28f, 58f) * coreProx).toInt().coerceIn(10, 82)
            val a2 = (a1 * 0.42f).toInt()
            when (i % 4) {
                0 -> drawNebulaPuff(x, y, rad, Color.argb(a1, 222, 48, 170), Color.argb(a2, 132, 20, 100))
                1 -> drawNebulaPuff(x, y, rad, Color.argb(a1, 166, 66, 222), Color.argb(a2, 92, 28, 138))
                2 -> drawNebulaPuff(x, y, rad, Color.argb(a1, 190, 80, 232), Color.argb(a2, 100, 36, 134))
                else -> drawNebulaPuff(x, y, rad, Color.argb(a1, 196, 118, 142), Color.argb(a2, 92, 46, 86))
            }
        }

        // 4. Luminous Milky Way core bulge & star clouds (warm gold, peach-rose, starlight cream)
        drawNebulaPuff(
            midX - ux * diag * 0.04f,
            midY - uy * diag * 0.04f,
            minDim * 0.50f,
            Color.argb(88, 224, 168, 122),
            Color.argb(42, 118, 72, 136)
        )
        drawNebulaPuff(
            midX + ux * diag * 0.03f,
            midY + uy * diag * 0.03f,
            minDim * 0.30f,
            Color.argb(92, 255, 232, 188),
            Color.argb(38, 196, 136, 110)
        )
        for (i in 0 until 20) {
            val t = rr(-0.44f, 0.44f)
            val sideOff = (if (i % 2 == 0) 1f else -1f) * rr(0.03f, 0.11f) * minDim
            val x = midX + ux * t * diag + px * sideOff
            val y = midY + uy * t * diag + py * sideOff
            val rad = minDim * rr(0.09f, 0.22f)
            val coreProx = (1f - abs(t) * 1.5f).coerceIn(0.25f, 1f)
            val a1 = (rr(34f, 70f) * coreProx).toInt().coerceIn(12, 85)
            val a2 = (a1 * 0.35f).toInt()
            if (i % 3 == 0) {
                drawNebulaPuff(x, y, rad, Color.argb(a1, 255, 228, 182), Color.argb(a2, 168, 118, 108))
            } else {
                drawNebulaPuff(x, y, rad, Color.argb(a1, 255, 170, 232), Color.argb(a2, 164, 64, 150))
            }
        }

        // 5. The Great Rift: dark cosmic dust lanes carving realistic depth down the galactic spine
        for (i in 0 until 28) {
            val t = -0.50f + (i / 27f) * 1.0f + rr(-0.025f, 0.025f)
            val waveOff = sin(t * 9.5f) * minDim * 0.038f + rr(-0.025f, 0.025f) * minDim
            val x = midX + ux * t * diag + px * waveOff
            val y = midY + uy * t * diag + py * waveOff
            val rad = minDim * rr(0.065f, 0.145f)
            val a1 = rr(125f, 188f).toInt()
            val a2 = (a1 * 0.48f).toInt()
            drawNebulaPuff(x, y, rad, Color.argb(a1, 2, 3, 12), Color.argb(a2, 4, 5, 18))
        }

        // 6. Dense background star dust (560 stars concentrated in the Milky Way river)
        p.shader = null
        val starPalette = intArrayOf(
            Color.rgb(255, 255, 255),
            Color.rgb(206, 232, 255),
            Color.rgb(156, 206, 255),
            Color.rgb(255, 234, 194),
            Color.rgb(255, 204, 152),
            Color.rgb(226, 200, 255)
        )
        for (i in 0 until 560) {
            val inBand = i < 420
            val sx: Float
            val sy: Float
            if (inBand) {
                val t = rr(-0.62f, 0.62f)
                val perp = rGauss() * minDim * rr(0.11f, 0.34f)
                sx = midX + ux * t * diag + px * perp
                sy = midY + uy * t * diag + py * perp
            } else {
                sx = rf() * wf
                sy = rf() * hf
            }
            if (sx < 0f || sx > wf || sy < 0f || sy > hf) continue
            val col = starPalette[i % starPalette.size]
            val bright = rf()
            val radius = when {
                bright > 0.96f -> rr(1.3f, 2.2f)
                bright > 0.78f -> rr(0.8f, 1.35f)
                else -> rr(0.45f, 0.85f)
            } * (bw / 720f).coerceIn(0.75f, 1.4f)

            val alpha = when {
                bright > 0.94f -> rr(195f, 250f)
                bright > 0.65f -> rr(110f, 185f)
                else -> rr(55f, 115f)
            }.toInt()

            if (bright > 0.92f) {
                p.color = Color.argb((alpha * 0.28f).toInt(), Color.red(col), Color.green(col), Color.blue(col))
                c.drawCircle(sx, sy, radius * 3.1f, p)
            }
            p.color = Color.argb(alpha, Color.red(col), Color.green(col), Color.blue(col))
            c.drawCircle(sx, sy, radius, p)
        }

        // 7. Subtle cosmic vignette to frame the Milky Way depth
        p.shader = RadialGradient(
            wf * 0.5f, hf * 0.5f, diag * 0.62f,
            intArrayOf(Color.argb(0, 0, 0, 0), Color.argb(40, 1, 2, 10), Color.argb(135, 1, 2, 9)),
            floatArrayOf(0.45f, 0.80f, 1f),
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
            Color.rgb(184, 232, 255),
            Color.rgb(138, 210, 255),
            Color.rgb(255, 236, 198),
            Color.rgb(220, 196, 255),
            Color.rgb(112, 242, 255)
        )
        for (i in 0 until LIVE_STAR_COUNT) {
            starX[i] = nextFloat() * wf
            starY[i] = nextFloat() * hf
            val depth = nextRange(0.22f, 1.0f)
            starDepth[i] = depth
            starR[i] = (0.65f + depth * depth * 1.45f) * density
            starColor[i] = palette[i % palette.size]
            starPhase[i] = nextRange(0f, (2.0 * PI).toFloat())
            starSpeed[i] = nextRange(1.1f, 3.6f)
            starHasFlare[i] = depth > 0.84f && (i % 3 == 0)
        }

        val dustPalette = intArrayOf(
            Color.rgb(92, 224, 255),
            Color.rgb(174, 152, 255),
            Color.rgb(255, 222, 178),
            Color.rgb(132, 248, 255)
        )
        for (i in 0 until DUST_COUNT) {
            dustX[i] = nextFloat() * wf
            dustY[i] = nextFloat() * hf
            val depth = if (i < FOREGROUND_DUST_START) nextRange(0.25f, 0.65f) else nextRange(0.75f, 1.25f)
            dustDepth[i] = depth
            dustR[i] = nextRange(1.0f, 2.6f) * depth * density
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
        for (i in 0 until LIVE_STAR_COUNT) {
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

        for (i in 0 until DUST_COUNT) {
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
        for (i in 0 until METEOR_COUNT) {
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

        // 1. Pre-rendered Milky Way galactic river with smooth cosmic drift & parallax
        val bmp = milkyWayBitmap
        if (bmp != null && !bmp.isRecycled) {
            val extraW = wf * (BACKDROP_OVERSCAN - 1f) * 0.5f
            val extraH = hf * (BACKDROP_OVERSCAN - 1f) * 0.5f
            val driftX = (sin(animTimeSec * 0.11f) * extraW * 0.35f + parallaxX * 0.45f)
                .coerceIn(-extraW * 0.92f, extraW * 0.92f)
            val driftY = (cos(animTimeSec * 0.09f) * extraH * 0.35f + parallaxY * 0.45f)
                .coerceIn(-extraH * 0.92f, extraH * 0.92f)
            bgDestRect.set(-extraW + driftX, -extraH + driftY, wf + extraW + driftX, hf + extraH + driftY)
            canvas.drawBitmap(bmp, null, bgDestRect, bgBitmapPaint)
        } else {
            canvas.drawColor(Color.rgb(2, 3, 14))
        }

        // Subtle electric cosmic illumination wash when lightning or burst fires
        val washAlpha = ((energy - 0.35f).coerceAtLeast(0f) * 58f + burst * 75f).toInt().coerceIn(0, 120)
        if (washAlpha > 2) {
            cosmicWashPaint.alpha = washAlpha
            canvas.save()
            canvas.translate(floatX * 0.5f, floatY * 0.5f)
            canvas.drawRect(-wf * 0.2f, -hf * 0.2f, wf * 1.2f, hf * 1.2f, cosmicWashPaint)
            canvas.restore()
        }

        // 2. Twinkling multi-depth parallax stars
        for (i in 0 until LIVE_STAR_COUNT) {
            val d = starDepth[i]
            val sx = starX[i] + parallaxX * (0.25f + d * 0.85f)
            val sy = starY[i] + parallaxY * (0.25f + d * 0.85f)
            val tw = 0.45f + 0.55f * sin(animTimeSec * starSpeed[i] + starPhase[i])
            val col = starColor[i]
            val a = ((70f + 185f * tw) * (0.55f + 0.45f * d)).toInt().coerceIn(20, 255)
            val r = starR[i] * (0.82f + 0.32f * tw)

            if (starHasFlare[i] && tw > 0.55f) {
                val flareLen = r * (3.6f + 2.8f * tw)
                starFlarePaint.color = Color.argb((a * 0.48f).toInt(), Color.red(col), Color.green(col), Color.blue(col))
                starFlarePaint.strokeWidth = max(0.8f, r * 0.42f)
                canvas.drawLine(sx - flareLen, sy, sx + flareLen, sy, starFlarePaint)
                canvas.drawLine(sx, sy - flareLen, sx, sy + flareLen, starFlarePaint)
            }

            spaceStarPaint.color = Color.argb((a * 0.26f).toInt(), Color.red(col), Color.green(col), Color.blue(col))
            canvas.drawCircle(sx, sy, r * 2.3f, spaceStarPaint)

            spaceStarPaint.color = Color.argb(a, Color.red(col), Color.green(col), Color.blue(col))
            canvas.drawCircle(sx, sy, r, spaceStarPaint)
        }

        // 3. Shooting stars
        for (i in 0 until METEOR_COUNT) {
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

            // Outer soft cyan trail
            meteorPaint.strokeWidth = 2.4f * density
            meteorPaint.color = Color.argb((env * 75f).toInt().coerceIn(0, 255), 110, 224, 255)
            canvas.drawLine(hx, hy, hx - nx * tail, hy - ny * tail, meteorPaint)

            // Bright inner trail + white-hot head
            meteorPaint.strokeWidth = 1.15f * density
            meteorPaint.color = Color.argb((env * 235f).toInt().coerceIn(0, 255), 245, 252, 255)
            canvas.drawLine(hx, hy, hx - nx * tail * 0.52f, hy - ny * tail * 0.52f, meteorPaint)
        }

        // 4. Mid-depth cosmic dust motes drifting behind the LLF-HS
        drawCosmicDustLayer(canvas, 0, FOREGROUND_DUST_START, energy)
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
        drawCosmicDustLayer(canvas, FOREGROUND_DUST_START, DUST_COUNT, energy)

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
        val maxPan = min(viewW, viewH) * 0.065f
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

        const val BACKDROP_OVERSCAN = 1.18f
        const val LIVE_STAR_COUNT = 110
        const val DUST_COUNT = 28
        const val FOREGROUND_DUST_START = 16
        const val METEOR_COUNT = 2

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
