package com.selfpatch.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/** Bare-metal electric LLF-HS visual: clean anatomical brain + reflex-animated Condylostylus legs with lightning flashes. */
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

    private val density = resources.displayMetrics.density

    private val electricBlue = Color.parseColor("#008CFF")
    private val electricCyan = Color.parseColor("#38ECFF")
    private val electricCore = Color.parseColor("#E8FDFF")

    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val brainFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#1177DD")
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

    private var cx = 0f
    private var cy = 0f
    private var scale = 0f
    private var lastFrameMs = 0L
    private var nextBoltSpawnMs = 0L
    private var nextFlashMs = 0L
    private var doubleStrikeMs = 0L
    private var flashEnergy = 0f
    private var charge = 0f
    private var charging = false
    private var touchX = 0f
    private var touchY = 0f
    private var lastMoveKickX = 0f
    private var lastMoveKickY = 0f
    private var burstStartMs = 0L
    private var rngState = 0x5E1F9A7C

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

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        cx = w * 0.5f
        cy = h * 0.5f
        scale = min(w, h) * 0.36f
        if (scale <= 0f) return

        haloPaint.shader = RadialGradient(
            cx, cy, scale * 1.45f,
            intArrayOf(0x702CE8FF, 0x33008CFF, 0x100044AA, 0x00000432),
            floatArrayOf(0f, 0.36f, 0.72f, 1f),
            Shader.TileMode.CLAMP
        )

        rebuildAnatomyPaths()
        val now = SystemClock.uptimeMillis()
        for (i in 0 until 6) spawnBolt(now, 0.85f)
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

    private fun updateLegKinematics(dtMs: Long): Boolean {
        val h = (dtMs.coerceAtMost(32L) * 0.0005f) // 2 stable sub-steps
        var moving = false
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

            val base = l * JOINTS_PER_LEG
            val rx = baseLegX[base]
            val ry = baseLegY[base]
            legX[base] = rx
            legY[base] = ry
            for (j in 1 until JOINTS_PER_LEG) {
                val dx = baseLegX[base + j] - rx
                val dy = baseLegY[base + j] - ry
                val jAng = a * (0.55f + 0.32f * j)
                val ext = 1f + f * (0.28f * j)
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
        val now = SystemClock.uptimeMillis()
        val dt = if (lastFrameMs == 0L) 16L else (now - lastFrameMs).coerceAtMost(48L)
        lastFrameMs = now

        val legsMoving = updateLegKinematics(dt)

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

        val dim = if (mode == Mode.OFF && burst <= 0f && !charging) 0.38f else 1f
        val energy = (0.35f + flashEnergy * 0.65f + burst * 0.55f + charge * 0.35f).coerceIn(0f, 1.4f)

        // 1. Ambient electric halo behind brain & legs
        haloPaint.alpha = (255f * dim * (0.48f + 0.42f * energy)).toInt().coerceIn(0, 255)
        canvas.drawCircle(cx, cy, scale * (1.28f + 0.14f * flashEnergy + 0.16f * burst), haloPaint)

        // 2. Subtle electric plasma fill inside brain hemispheres
        brainFillPaint.alpha = (dim * (34f + 56f * flashEnergy + 70f * burst)).toInt().coerceIn(0, 220)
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
        var anyAlive = false
        for (i in 0 until BOLT_POOL_SIZE) {
            val b = bolts[i]
            if (b.birthMs == 0L) continue
            val age = now - b.birthMs
            if (age >= b.lifeMs) {
                b.birthMs = 0L
                continue
            }
            anyAlive = true
            val t = age.toFloat() / b.lifeMs.toFloat()
            // Sharp electrical strobe envelope: instant white peak, jagged flicker, fast decay.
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

        if (active || anyAlive || legsMoving) {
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
        // Blast lightning simultaneously down the central fissure and every leg.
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
            // Vertical central fissure crackle
            val x0 = cx + nextRange(-0.08f, 0.08f) * scale
            val y0 = cy + nextRange(-0.48f, -0.32f) * scale
            val x1 = cx + nextRange(-0.08f, 0.08f) * scale
            val y1 = cy + nextRange(0.32f, 0.48f) * scale
            appendJagged8(bolt.path, x0, y0, x1, y1, 0.095f * scale, true, addFork = true)
        } else {
            // Cross-hemisphere cortical lightning arc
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

        // Subtle electric voltage twitch on the struck leg.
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
            // Arc snapping between brain perimeter and leg knee
            val side = if (legIdx < 4) -1f else 1f
            val bx = cx + side * nextRange(0.20f, 0.43f) * scale
            val by = cy + nextRange(-0.34f, 0.36f) * scale
            appendJagged4(bolt.path, bx, by, sx, sy, 0.075f * scale, true, addFork = true)
        } else {
            // Wild corona discharge tendril snapping outward into space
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
                if (hypot(event.x - cx, event.y - cy) > scale * 1.65f) return false
                charging = true
                touchX = event.x
                touchY = event.y
                lastMoveKickX = touchX
                lastMoveKickY = touchY
                triggerSurge(now, 0.85f)
                kickLegsFromTouch(touchX, touchY, 1.0f, now)
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                if (!charging) return false
                touchX = event.x
                touchY = event.y
                if (hypot(touchX - lastMoveKickX, touchY - lastMoveKickY) >= 12f * density) {
                    lastMoveKickX = touchX
                    lastMoveKickY = touchY
                    triggerSurge(now, 0.65f)
                    kickLegsFromTouch(touchX, touchY, 0.75f, now)
                    invalidate()
                }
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
        const val BURST_MS = 550f
        const val LEG_COUNT = 8
        const val JOINTS_PER_LEG = 4
        const val BOLT_POOL_SIZE = 18
        const val SPRING_K_ANG = 540f
        const val SPRING_K_FLEX = 640f
        const val SPRING_DAMP = 14f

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
