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

/**
 * Tier-0 CNN fast path: AudioRecord -> FastSpeechVad -> AudioEmbeddingHelper -> CommandRegistry.match -> CommandRouter.dispatch.
 * Single-responsibility mic loop at URGENT_AUDIO priority; zero UI work, ~90-130ms utterance-to-dispatch.
 */
class Tier0CnnListener(context: Context) {

    companion object {
        private const val TAG = "AudioEmbed"
        private const val FRAME_SAMPLES = 320 // 20ms @16kHz, must match FastSpeechVad default
    }

    private val appCtx = context.applicationContext

    @Volatile var isRunning: Boolean = false
        private set
    @Volatile private var gen = 0
    @Volatile private var activeRecord: AudioRecord? = null

    @Synchronized
    fun start() {
        if (isRunning) return
        isRunning = true
        val g = ++gen
        Thread({ loop(g) }, "Tier0CnnLoop").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
        }.start()
    }

    @Synchronized
    fun stop() {
        isRunning = false
        gen++
        runCatching { activeRecord?.stop() }
    }

    private fun alive(g: Int): Boolean = isRunning && g == gen

    @SuppressLint("MissingPermission")
    private fun loop(g: Int) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val emb = AudioEmbeddingHelper(appCtx)
        val vad = FastSpeechVad()
        val frame = ShortArray(FRAME_SAMPLES)
        // Warm JIT + XNNPACK so the first real utterance is already hot
        runCatching { emb.extractEmbedding(ShortArray(FRAME_SAMPLES * 14)) }
        Log.i(TAG, "Tier-0 CNN armed -> ${emb.modelSummary} (warm=${emb.lastInferenceMs}ms)")

        while (alive(g)) {
            if (ContextCompat.checkSelfPermission(appCtx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                Log.w(TAG, "Tier-0 CNN: RECORD_AUDIO missing")
                if (g == gen) isRunning = false
                break
            }
            val minBuf = AudioRecord.getMinBufferSize(
                AudioEmbeddingHelper.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val rec = runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    AudioEmbeddingHelper.SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf, FRAME_SAMPLES * 2 * 16)
                )
            }.getOrNull()
            if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
                rec?.release()
                SystemClock.sleep(500L)
                continue
            }

            activeRecord = rec
            vad.reset()
            try {
                rec.startRecording()
                while (alive(g)) {
                    var n = 0
                    while (n < FRAME_SAMPLES) {
                        val r = rec.read(frame, n, FRAME_SAMPLES - n)
                        if (r <= 0) throw IllegalStateException("read=$r")
                        n += r
                    }
                    VoiceLevelBus.pushFrame(frame, FRAME_SAMPLES)
                    val utt = vad.processFrame(frame) ?: continue
                    onUtterance(emb, utt)
                }
            } catch (t: Throwable) {
                if (alive(g)) Log.w(TAG, "Tier-0 CNN mic loop error: ${t.message}")
            } finally {
                runCatching { rec.stop() }
                runCatching { rec.release() }
                if (activeRecord === rec) activeRecord = null
            }
            if (alive(g)) SystemClock.sleep(300L)
        }
        emb.close()
        Log.i(TAG, "Tier-0 CNN loop exited")
    }

    private fun onUtterance(emb: AudioEmbeddingHelper, utt: ShortArray) {
        val endNs = SystemClock.elapsedRealtimeNanos()
        val vec = emb.extractEmbedding(utt)
        when (val m = CommandRegistry.match(vec)) {
            is CommandRegistry.MatchResult.Hit -> {
                Log.i(TAG, "CNN HIT '${m.record.triggerName}' score=${"%.3f".format(m.score)} embed=${emb.lastInferenceMs}ms")
                CommandRouter.dispatch(appCtx, m, vec, endNs)
            }
            is CommandRegistry.MatchResult.NoiseSuppressed ->
                Log.d(TAG, "CNN noise-suppressed (${"%.3f".format(m.noiseScore)})")
            is CommandRegistry.MatchResult.Unknown ->
                Log.d(TAG, "CNN unknown cmd=${"%.3f".format(m.bestCmdScore)} noise=${"%.3f".format(m.bestNoiseScore)}")
        }
    }
}
