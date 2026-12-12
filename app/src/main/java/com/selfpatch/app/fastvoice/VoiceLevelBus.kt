package com.selfpatch.app.fastvoice

import android.os.SystemClock
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.sqrt

object VoiceLevelBus {

    @Volatile var level: Float = 0f
        private set
    @Volatile var beat: Float = 0f
        private set
    @Volatile var pitch: Float = 0.5f
        private set
    @Volatile var updatedAtMs: Long = 0L
        private set

    private var env = 0f
    private var slowEnv = 0f
    private var smoothedPitch = 0.5f

    fun pushFrame(frame: ShortArray, count: Int) {
        if (count <= 1) return
        var sum = 0.0
        for (i in 0 until count) {
            val s = frame[i].toInt()
            sum += s.toDouble() * s
        }
        val rms = sqrt(sum / count).toFloat() / 32768f
        val db = 20f * log10(rms + 1e-6f)
        val raw = ((db + 54f) / 40f).coerceIn(0f, 1f)
        if (raw > 0.3f) {
            val p = estimatePitchNorm(frame, count)
            if (p >= 0f) smoothedPitch += (p - smoothedPitch) * 0.25f
        }
        pitch = smoothedPitch
        publish(raw)
    }

    fun pushRmsDb(rmsdB: Float) {
        publish(((rmsdB + 2f) / 12f).coerceIn(0f, 1f))
    }

    fun pushNormalizedLevel(raw: Float) {
        publish(raw.coerceIn(0f, 1f))
    }

    private fun publish(raw: Float) {
        val gated = ((raw - 0.12f) / 0.88f).coerceAtLeast(0f)
        env += (gated - env) * 0.5f
        slowEnv += (env - slowEnv) * 0.05f
        val kick = ((env - slowEnv) * 3.5f).coerceIn(0f, 1f)
        beat = if (kick > beat) kick else beat * 0.84f
        level = gated
        updatedAtMs = SystemClock.uptimeMillis()
    }

    private fun estimatePitchNorm(frame: ShortArray, count: Int): Float {
        val minLag = 40
        val maxLag = 160
        val n = count - maxLag
        if (n < 80) return -1f
        var e0 = 0L
        for (i in 0 until n) {
            val s = frame[i].toInt()
            e0 += (s * s).toLong()
        }
        if (e0 <= 0L) return -1f
        var bestLag = 0
        var best = 0L
        for (lag in minLag..maxLag) {
            var c = 0L
            for (i in 0 until n) {
                c += (frame[i].toInt() * frame[i + lag].toInt()).toLong()
            }
            if (c > best) {
                best = c
                bestLag = lag
            }
        }
        if (bestLag == 0) return -1f
        if (best.toFloat() / e0.toFloat() < 0.4f) return -1f
        val f0 = AudioEmbeddingHelper.SAMPLE_RATE.toFloat() / bestLag
        val lo = ln(85f)
        val hi = ln(360f)
        return ((ln(f0) - lo) / (hi - lo)).coerceIn(0f, 1f)
    }
}
