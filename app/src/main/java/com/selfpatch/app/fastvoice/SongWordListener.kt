package com.selfpatch.app.fastvoice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Process
import android.util.Log
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.net.URL
import java.util.zip.ZipFile

/** Offline word spotter used while a song plays: only "play", "stop", "pause". Takes no audio focus. */
object SongWordListener {

    private const val TAG = "FastVoice"
    private const val RATE = 16000
    private const val MODEL_DIR = "vosk-en-in"
    private const val MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-en-in-0.4.zip"
    private const val GRAMMAR = "[\"play\",\"stop\",\"pause\",\"[unk]\"]"
    private val WORDS = setOf("play", "stop", "pause")
    private val modelLock = Any()

    @Volatile private var gen = 0
    @Volatile private var record: AudioRecord? = null
    @Volatile private var downloading = false
    private var model: Model? = null

    /** One-time model download in the background. */
    @Synchronized
    fun prepare(ctx: Context) {
        val dir = File(ctx.filesDir, MODEL_DIR)
        if (dir.exists() || downloading) return
        downloading = true
        Thread({
            val tmp = File(ctx.filesDir, "$MODEL_DIR.tmp")
            val zipFile = File(ctx.cacheDir, "$MODEL_DIR.zip")
            runCatching {
                tmp.deleteRecursively()
                val conn = URL(MODEL_URL).openConnection().apply {
                    connectTimeout = 10_000
                    readTimeout = 30_000
                }
                conn.getInputStream().use { input -> zipFile.outputStream().use { input.copyTo(it) } }
                ZipFile(zipFile).use { zip ->
                    for (e in zip.entries()) {
                        val rel = e.name.substringAfter('/')
                        if (e.isDirectory || rel.isEmpty() || rel.contains("..")) continue
                        val out = File(tmp, rel)
                        out.parentFile?.mkdirs()
                        zip.getInputStream(e).use { input -> out.outputStream().use { input.copyTo(it) } }
                    }
                }
                check(tmp.renameTo(dir)) { "rename failed" }
                Log.i(TAG, "SONG-WORDS model ready")
            }.onFailure {
                Log.w(TAG, "SONG-WORDS model download failed: ${it.message}")
                tmp.deleteRecursively()
            }
            zipFile.delete()
            downloading = false
        }, "SongModelDownload").start()
    }

    /** Returns false when the model is not downloaded yet; the loop then waits for it. */
    @Synchronized
    fun start(ctx: Context, onWord: (String) -> Unit): Boolean {
        val appCtx = ctx.applicationContext
        val dir = File(appCtx.filesDir, MODEL_DIR)
        stop()
        val g = gen
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            while (g == gen) {
                var waitMs = 1000L
                if (dir.exists()) {
                    val word = runCatching { listen(dir, g) }
                        .onFailure { Log.w(TAG, "SONG-WORDS error: $it") }
                        .getOrNull()
                    if (word != null) {
                        onWord(word)
                        break
                    }
                } else {
                    prepare(appCtx)
                    waitMs = 5000L
                }
                if (g == gen) Thread.sleep(waitMs)
            }
        }, "SongWordLoop").start()
        return dir.exists()
    }

    @Synchronized
    fun stop() {
        gen++
        runCatching { record?.stop() }
    }

    @SuppressLint("MissingPermission")
    private fun listen(dir: File, g: Int): String? {
        val m = synchronized(modelLock) { model ?: Model(dir.absolutePath).also { model = it } }
        if (g != gen) return null
        var heard: String? = null
        Recognizer(m, RATE.toFloat(), GRAMMAR).use { rec ->
            val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val mic = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, RATE)
            )
            val aec = runCatching { AcousticEchoCanceler.create(mic.audioSessionId)?.apply { enabled = true } }.getOrNull()
            record = mic
            try {
                mic.startRecording()
                Log.i(TAG, "SONG-WORDS listening")
                val buf = ShortArray(RATE / 10)
                var lastText = ""
                var last = ""
                var streak = 0
                while (g == gen) {
                    val n = mic.read(buf, 0, buf.size)
                    if (n <= 0) {
                        Log.w(TAG, "SONG-WORDS mic read=$n")
                        break
                    }
                    val done = rec.acceptWaveForm(buf, n)
                    val json = JSONObject(if (done) rec.result else rec.partialResult)
                    val text = json.optString(if (done) "text" else "partial")
                    if (text.isNotBlank() && text != lastText) Log.i(TAG, "SONG-WORDS raw '$text'")
                    lastText = text
                    // Music can decode as [unk] around the command, so scan every token; stop/pause beat play
                    val tokens = text.split(' ')
                    val word = tokens.firstOrNull { it == "stop" || it == "pause" }
                        ?: tokens.firstOrNull { it in WORDS }
                        ?: ""
                    streak = if (word == last) streak + 1 else 0
                    last = word
                    if (g == gen && word in WORDS && (done || streak >= 2)) {
                        Log.i(TAG, "SONG-WORDS heard '$word'")
                        heard = word
                        break
                    }
                }
            } finally {
                runCatching { mic.stop() }
                runCatching { mic.release() }
                runCatching { aec?.release() }
                if (record === mic) record = null
            }
        }
        return heard
    }
}
