package com.selfpatch.app.fastvoice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.NoiseSuppressor
import kotlin.math.sqrt
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

object WakeGate {

    private const val TAG = "AudioEmbed"
    private const val STORE = "wake_tnt2.bin"
    private const val PLAY_STORE = "wake_play2.bin"
    private const val FRAME = 320
    private const val THRESHOLD = 0.80f
    private const val PLAY_THRESHOLD = 0.75f
    private const val RING_FRAMES = 45
    private const val PREFIX_FRAMES = 14
    private const val MAX_ENROLL_SAMPLES = 19200

    @Volatile var isRunning: Boolean = false
        private set
    @Volatile var enrolling: Boolean = false
        private set
    @Volatile private var gen = 0
    @Volatile private var activeRecord: AudioRecord? = null
    @Volatile private var templates: List<FloatArray> = emptyList()
    @Volatile private var playTemplates: List<FloatArray> = emptyList()
    @Volatile private var loaded = false

    private fun load(ctx: Context) {
        if (loaded) return
        loaded = true
        playTemplates = readList(File(ctx.filesDir, PLAY_STORE))
        runCatching {
            val f = File(ctx.filesDir, STORE)
            if (!f.exists()) return
            DataInputStream(f.inputStream().buffered()).use { inp ->
                val n = inp.readInt()
                val d = inp.readInt()
                if (n !in 1..16 || d !in 1..1024) return
                val out = ArrayList<FloatArray>(n)
                for (i in 0 until n) out.add(FloatArray(d) { inp.readFloat() })
                templates = out
            }
        }.onFailure { Log.w(TAG, "WAKE load failed: ${it.message}") }
    }

    private fun save(ctx: Context, list: List<FloatArray>) {
        runCatching {
            DataOutputStream(File(ctx.filesDir, STORE).outputStream().buffered()).use { out ->
                out.writeInt(list.size)
                out.writeInt(list.firstOrNull()?.size ?: 0)
                for (v in list) for (f in v) out.writeFloat(f)
            }
        }.onFailure { Log.w(TAG, "WAKE save failed: ${it.message}") }
    }

    private fun readList(f: File): List<FloatArray> {
        return runCatching {
            if (!f.exists()) return emptyList()
            DataInputStream(f.inputStream().buffered()).use { inp ->
                val n = inp.readInt()
                val d = inp.readInt()
                if (n !in 1..16 || d !in 1..1024) return emptyList()
                val out = ArrayList<FloatArray>(n)
                for (i in 0 until n) out.add(FloatArray(d) { inp.readFloat() })
                out
            }
        }.getOrElse { emptyList() }
    }

    private fun savePlay(ctx: Context, list: List<FloatArray>) {
        runCatching {
            DataOutputStream(File(ctx.filesDir, PLAY_STORE).outputStream().buffered()).use { out ->
                out.writeInt(list.size)
                out.writeInt(list.firstOrNull()?.size ?: 0)
                for (v in list) for (f in v) out.writeFloat(f)
            }
        }.onFailure { Log.w(TAG, "WAKE play save failed: ${it.message}") }
    }

    fun ready(ctx: Context): Boolean {
        load(ctx.applicationContext)
        return playTemplates.isNotEmpty()
    }

    @Synchronized
    fun start(ctx: Context, onWake: () -> Unit) {
        if (isRunning || enrolling) return
        val app = ctx.applicationContext
        if (!ready(app)) return
        isRunning = true
        val g = ++gen
        Thread({
            var heard = false
            val prefixCb: (AudioEmbeddingHelper, ShortArray) -> Boolean = { emb, p ->
                val pv = emb.extractEmbedding(p, false)
                var pb = -1f
                for (t in playTemplates) {
                    val s = AudioEmbeddingHelper.cosineSimilarity(pv, t)
                    if (s > pb) pb = s
                }
                if (pb >= 0.65f) Log.i(TAG, "WAKE play score=${"%.3f".format(pb)}")
                val hit = pb >= PLAY_THRESHOLD
                if (hit) heard = true
                hit
            }
            pump(app, g, { x -> isRunning && x == gen }, prefixCb) { _, _ -> false }
            if (g == gen && isRunning) {
                isRunning = false
                if (heard) onWake()
            }
        }, "WakeGateLoop").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
        }.start()
    }

    @Synchronized
    fun stop() {
        isRunning = false
        enrolling = false
        gen++
        runCatching { activeRecord?.stop() }
    }

    @Synchronized
    fun enroll(ctx: Context, count: Int, play: Boolean = false, onDone: (Boolean) -> Unit) {
        if (isRunning || enrolling) {
            onDone(false)
            return
        }
        val app = ctx.applicationContext
        enrolling = true
        val g = ++gen
        Thread({
            val got = ArrayList<FloatArray>()
            val t0 = SystemClock.elapsedRealtime()
            pump(app, g, { x -> enrolling && x == gen && SystemClock.elapsedRealtime() - t0 < 25_000L }) { emb, utt ->
                if (utt.size <= MAX_ENROLL_SAMPLES * (if (play) 2 else 1)) {
                    val src = if (play && utt.size > PREFIX_FRAMES * FRAME) utt.copyOf(PREFIX_FRAMES * FRAME) else utt
                    got.add(emb.extractEmbedding(src, false))
                    Log.i(TAG, "WAKE enroll${if (play) " play" else ""} ${got.size}/$count")
                }
                got.size >= count
            }
            var ok = false
            if (g == gen && got.size >= count) {
                if (play) {
                    playTemplates = got.toList()
                    savePlay(app, playTemplates)
                } else {
                    templates = got.toList()
                    save(app, templates)
                }
                ok = true
            }
            if (g == gen) enrolling = false
            onDone(ok)
        }, "WakeEnrollLoop").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
        }.start()
    }

    private fun attachFx(rec: AudioRecord): List<AudioEffect> {
        val out = ArrayList<AudioEffect>(2)
        val sid = rec.audioSessionId
        runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                val e = AcousticEchoCanceler.create(sid)
                if (e != null) {
                    e.enabled = true
                    out.add(e)
                }
            }
            Unit
        }
        runCatching {
            if (NoiseSuppressor.isAvailable()) {
                val e = NoiseSuppressor.create(sid)
                if (e != null) {
                    e.enabled = true
                    out.add(e)
                }
            }
            Unit
        }
        Log.i(TAG, "WAKE fx attached=${out.size}")
        return out
    }

    @SuppressLint("MissingPermission")
    private fun pump(
        ctx: Context,
        g: Int,
        alive: (Int) -> Boolean,
        onPrefix: ((AudioEmbeddingHelper, ShortArray) -> Boolean)? = null,
        onUtt: (AudioEmbeddingHelper, ShortArray) -> Boolean
    ) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val emb = AudioEmbeddingHelper(ctx)
        val vad = FastSpeechVad()
        val frame = ShortArray(FRAME)
        val ring = ShortArray(RING_FRAMES * FRAME)
        var filled = 0
        var sinceEval = 0
        var streak = 0
        Log.i(TAG, "WAKE listening sliding=${!enrolling} tnt=${templates.size} play=${playTemplates.size}")
        try {
            while (alive(g)) {
                if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    Log.w(TAG, "WAKE: RECORD_AUDIO missing")
                    return
                }
                val minBuf = AudioRecord.getMinBufferSize(
                    AudioEmbeddingHelper.SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                val rec = runCatching {
                    AudioRecord(
                        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                        AudioEmbeddingHelper.SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        maxOf(minBuf, FRAME * 2 * 16)
                    )
                }.getOrNull()
                if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
                    rec?.release()
                    SystemClock.sleep(300L)
                    continue
                }
                activeRecord = rec
                val fx = attachFx(rec)
                vad.reset()
                filled = 0
                sinceEval = 0
                streak = 0
                var done = false
                try {
                    rec.startRecording()
                    while (alive(g) && !done) {
                        var n = 0
                        while (n < FRAME) {
                            val r = rec.read(frame, n, FRAME - n)
                            if (r <= 0) throw IllegalStateException("read=$r")
                            n += r
                        }
                        if (!enrolling) {
                            System.arraycopy(ring, FRAME, ring, 0, ring.size - FRAME)
                            System.arraycopy(frame, 0, ring, ring.size - FRAME, FRAME)
                            if (filled < RING_FRAMES) filled++
                            sinceEval++
                            if (filled >= RING_FRAMES && sinceEval >= 3) {
                                sinceEval = 0
                                var sq = 0.0
                                for (i in ring.size - 30 * FRAME until ring.size) {
                                    val s = ring[i] / 32768.0
                                    sq += s * s
                                }
                                var hit = false
                                if (sqrt(sq / (30 * FRAME)) > 0.008) {
                                    if (onPrefix != null && onPrefix(emb, ring.copyOfRange(ring.size - PREFIX_FRAMES * FRAME, ring.size))) hit = true
                                    if (!hit && onUtt(emb, ring.copyOfRange(ring.size - 30 * FRAME, ring.size))) hit = true
                                    if (!hit && onUtt(emb, ring.copyOfRange(0, ring.size))) hit = true
                                }
                                streak = if (hit) streak + 1 else 0
                                if (streak >= 1) done = true
                            }
                            continue
                        }
                        val utt = vad.processFrame(frame) ?: continue
                        done = onUtt(emb, utt)
                    }
                } catch (t: Throwable) {
                    if (alive(g)) Log.w(TAG, "WAKE mic loop error: ${t.message}")
                } finally {
                    runCatching { rec.stop() }
                    runCatching { rec.release() }
                    fx.forEach { runCatching { it.release() } }
                    if (activeRecord === rec) activeRecord = null
                }
                if (done) break
                if (alive(g)) SystemClock.sleep(300L)
            }
        } finally {
            emb.close()
        }
    }
}
