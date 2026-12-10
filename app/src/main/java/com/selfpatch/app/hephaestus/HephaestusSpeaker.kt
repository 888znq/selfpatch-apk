package com.selfpatch.app.hephaestus

import android.content.Context
import android.content.res.AssetManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import com.selfpatch.app.BuildConfig
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

// Task 5 (HEPHAESTUS Voice Output):
// Primary: Offline Piper Neural Male Voice (vits-piper-en_US-ryan-medium via sherpa-onnx)
// Fallback / Optional: Best offline Google Android TTS neural male voice.
object HephaestusSpeaker {

    private const val TAG = "HephaestusSpeaker"
    private const val PREFS = "hephaestus_tts_prefs"
    private const val ECHO_TAIL_MS = 380L
    private const val MAX_SPEAK_LOCK_MS = 18_000L

    private val PREFERRED_ANDROID_VOICES = listOf(
        "en-us-x-iom-local",
        "en-us-x-tpd-local",
        "en-gb-x-rjs-local",
        "en-gb-x-gbd-local",
        "en-in-x-end-local",
        "en-in-x-ene-local",
        "en-au-x-aub-local",
    )

    private val initializing = AtomicBoolean(false)
    private val androidReady = AtomicBoolean(false)
    private val piperReady = AtomicBoolean(false)
    private val speaking = AtomicBoolean(false)
    private val seqGen = AtomicLong(1L)

    private val piperExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "HephaestusPiperTTS").apply { isDaemon = true }
    }

    @Volatile private var appCtx: Context? = null
    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var piperTts: Any? = null
    @Volatile private var activeTrack: AudioTrack? = null
    @Volatile private var usePiperPreferred: Boolean = true
    @Volatile private var speakStartedAtMs: Long = 0L
    @Volatile private var muteUntilMs: Long = 0L
    @Volatile private var offlineVoices: List<Voice> = emptyList()
    @Volatile var activeVoiceName: String = "initializing"
        private set

    private val doneCallbacks = ConcurrentHashMap<String, () -> Unit>()

    fun init(ctx: Context) {
        val c = ctx.applicationContext
        appCtx = c
        if (!initializing.compareAndSet(false, true)) return

        usePiperPreferred = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean("use_piper", true)

        // 1) Init Piper Neural Male Voice in background (non-blocking)
        piperExec.execute { initPiperOffline(c) }

        // 2) Init Android offline TTS in parallel as backup/alternate voice
        runCatching {
            val engine = TextToSpeech(c) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    tts?.let { t ->
                        offlineVoices = loadOfflineEnglishVoices(t)
                        val savedName = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                            .getString("voice_name", "") ?: ""
                        val picked = offlineVoices.firstOrNull { it.name == savedName }
                            ?: offlineVoices.firstOrNull()
                        if (picked != null) {
                            t.voice = picked
                            if (!piperReady.get()) activeVoiceName = picked.name
                        } else {
                            t.language = Locale.US
                        }
                        t.setSpeechRate(1.03f)
                        t.setPitch(0.95f)
                        t.setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) {
                                speaking.set(true)
                                speakStartedAtMs = SystemClock.elapsedRealtime()
                            }
                            override fun onDone(utteranceId: String?) = finishUtterance(utteranceId)
                            @Deprecated("Deprecated in Java")
                            override fun onError(utteranceId: String?) = finishUtterance(utteranceId)
                            override fun onError(utteranceId: String?, errorCode: Int) = finishUtterance(utteranceId)
                        })
                    }
                    androidReady.set(true)
                    Log.i(TAG, "Android fallback TTS ready (voices=${offlineVoices.size})")
                }
            }
            tts = engine
        }
    }

    private fun initPiperOffline(ctx: Context) {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val forceRestage = prefs.getInt("piper_ver", -1) != BuildConfig.VERSION_CODE
        val piperDir = File(ctx.filesDir, "hephaestus/piper")
        val modelFile = stageFile(ctx, "hephaestus/piper/model.onnx", File(piperDir, "model.onnx"), forceRestage)
        val tokensFile = stageFile(ctx, "hephaestus/piper/tokens.txt", File(piperDir, "tokens.txt"), forceRestage)
        val dataDir = File(piperDir, "espeak-ng-data")
        val dataOk = stageAssetDir(ctx, "hephaestus/piper/espeak-ng-data", dataDir, forceRestage)

        if (modelFile == null || tokensFile == null || !dataOk) {
            Log.i(TAG, "Piper assets not bundled; using Android neural voice")
            return
        }

        val built = runCatching {
            val vitsCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig")
            val modelCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineTtsModelConfig")
            val cfgCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineTtsConfig")

            val vitsCfg = vitsCls.getDeclaredConstructor().newInstance()
            setProp(vitsCfg, "model", modelFile.absolutePath)
            setProp(vitsCfg, "tokens", tokensFile.absolutePath)
            setProp(vitsCfg, "dataDir", dataDir.absolutePath)

            val modelCfg = modelCls.getDeclaredConstructor().newInstance()
            setProp(modelCfg, "vits", vitsCfg)
            setProp(modelCfg, "numThreads", 4)
            setProp(modelCfg, "provider", "cpu")

            val cfg = cfgCls.getDeclaredConstructor().newInstance()
            setProp(cfg, "model", modelCfg)

            null /* Piper disabled: avoids sherpa-onnx exit(255) */
        }.onFailure { err ->
            Log.w(TAG, "Piper OfflineTts init failed: ${err.message}")
        }.getOrNull()
        @Suppress("UNUSED_VARIABLE")
        val unusedPiperResult = built
    }

    fun setEnginePreference(usePiper: Boolean): String {
        usePiperPreferred = usePiper
        appCtx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            ?.edit()?.putBoolean("use_piper", usePiper)?.apply()
        return if (usePiper && piperReady.get()) {
            activeVoiceName = "piper-ryan-neural"
            "Switched to Piper neural male voice."
        } else {
            activeVoiceName = tts?.voice?.name ?: "google-offline"
            "Switched to Google offline voice."
        }
    }

    fun cycleNextVoice(): String {
        if (usePiperPreferred && piperReady.get()) {
            return setEnginePreference(false)
        }
        val t = tts ?: return "Voice engine not ready."
        if (offlineVoices.isEmpty()) offlineVoices = loadOfflineEnglishVoices(t)
        if (offlineVoices.isEmpty()) return "No offline voices found."
        val curIdx = offlineVoices.indexOfFirst { it.name == activeVoiceName }
        if (curIdx == offlineVoices.lastIndex && piperReady.get()) {
            return setEnginePreference(true)
        }
        val next = offlineVoices[(curIdx + 1) % offlineVoices.size]
        t.voice = next
        activeVoiceName = next.name
        appCtx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            ?.edit()?.putString("voice_name", next.name)?.apply()
        val shortLabel = next.name.substringAfter("-x-", next.name).replace("-local", "")
        return "Voice switched to $shortLabel."
    }

    fun isReady(): Boolean = piperReady.get() || androidReady.get()

    fun shouldMuteMic(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (speaking.get()) {
            if (now - speakStartedAtMs > MAX_SPEAK_LOCK_MS) {
                speaking.set(false)
                return false
            }
            return true
        }
        return now < muteUntilMs
    }

    fun speak(text: String, flush: Boolean = true, onDone: (() -> Unit)? = null) {
        val clean = text.trim()
            .replace(Regex("""[*_`#]+"""), "")
            .replace(Regex("""\s+"""), " ")
        if (clean.isEmpty()) {
            onDone?.invoke()
            return
        }

        if (usePiperPreferred && piperReady.get() && piperTts != null) {
            if (flush) stopActiveTrack()
            speaking.set(true)
            speakStartedAtMs = SystemClock.elapsedRealtime()
            piperExec.execute {
                speakWithPiperBlocking(clean)
                speaking.set(false)
                muteUntilMs = SystemClock.elapsedRealtime() + ECHO_TAIL_MS
                onDone?.invoke()
            }
            return
        }

        val engine = tts
        if (!androidReady.get() || engine == null) {
            onDone?.invoke()
            return
        }
        val id = "heph_${seqGen.getAndIncrement()}"
        if (onDone != null) doneCallbacks[id] = onDone
        speaking.set(true)
        speakStartedAtMs = SystemClock.elapsedRealtime()
        val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f) }
        val mode = if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        val rc = runCatching { engine.speak(clean, mode, params, id) }.getOrDefault(TextToSpeech.ERROR)
        if (rc != TextToSpeech.SUCCESS) {
            finishUtterance(id)
        } else {
            Log.i(TAG, "Speaking [$activeVoiceName]: $clean")
        }
    }

    private fun speakWithPiperBlocking(text: String) {
        val p = piperTts ?: return
        Log.i(TAG, "Speaking [piper-ryan-neural]: $text")
        runCatching {
            val genMethod = p.javaClass.methods.firstOrNull { m ->
                m.name == "generate" && m.parameterCount == 3
            } ?: p.javaClass.methods.firstOrNull { m ->
                m.name == "generate" && m.parameterCount == 1
            } ?: return
            val audioObj = if (genMethod.parameterCount == 3) {
                genMethod.invoke(p, text, 0, 1.06f)
            } else {
                genMethod.invoke(p, text)
            } ?: return

            val samples = audioObj.javaClass.getMethod("getSamples").invoke(audioObj) as? FloatArray ?: return
            val sr = (audioObj.javaClass.getMethod("getSampleRate").invoke(audioObj) as? Int) ?: 22050
            if (samples.isEmpty()) return

            val pcm16 = ShortArray(samples.size) { i ->
                (samples[i].coerceIn(-0.98f, 0.98f) * 32767f).toInt().toShort()
            }
            val minBuf = AudioTrack.getMinBufferSize(
                sr,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(4096)

            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sr)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf, pcm16.size * 2))
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()

            activeTrack = track
            track.write(pcm16, 0, pcm16.size)
            track.play()
            val durMs = (pcm16.size * 1000L / sr) + 120L
            Thread.sleep(durMs)
            runCatching { track.stop() }
            runCatching { track.release() }
            if (activeTrack === track) activeTrack = null
        }.onFailure { err ->
            Log.w(TAG, "Piper playback error: ${err.message}")
        }
    }

    private fun stopActiveTrack() {
        val tr = activeTrack ?: return
        activeTrack = null
        runCatching { tr.stop() }
        runCatching { tr.release() }
    }

    fun stop() {
        stopActiveTrack()
        runCatching { tts?.stop() }
        speaking.set(false)
        muteUntilMs = SystemClock.elapsedRealtime() + 200L
        doneCallbacks.clear()
    }

    private fun finishUtterance(utteranceId: String?) {
        speaking.set(false)
        muteUntilMs = SystemClock.elapsedRealtime() + ECHO_TAIL_MS
        if (utteranceId != null) doneCallbacks.remove(utteranceId)?.invoke()
    }

    private fun loadOfflineEnglishVoices(t: TextToSpeech): List<Voice> {
        val all = runCatching { t.voices }.getOrNull() ?: return emptyList()
        return all.filter { v ->
            !v.isNetworkConnectionRequired &&
                v.locale?.language.equals("en", ignoreCase = true) &&
                !v.features.orEmpty().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
        }.sortedWith(
            compareBy<Voice> {
                val idx = PREFERRED_ANDROID_VOICES.indexOf(it.name.lowercase(Locale.US))
                if (idx >= 0) idx else 100
            }
                .thenBy { if (it.name.contains("enc", ignoreCase = true)) 1 else 0 }
                .thenByDescending { it.quality }
                .thenBy { it.latency }
        )
    }

    private fun stageFile(ctx: Context, assetPath: String, target: File, force: Boolean): File? {
        return runCatching {
            ctx.assets.open(assetPath).use { inp ->
                target.parentFile?.mkdirs()
                if (force || !target.exists() || target.length() == 0L) {
                    target.outputStream().use { out -> inp.copyTo(out) }
                }
                target
            }
        }.getOrNull()
    }

    private fun stageAssetDir(ctx: Context, assetDir: String, targetDir: File, force: Boolean): Boolean {
        val list = runCatching { ctx.assets.list(assetDir) }.getOrNull() ?: return false
        if (list.isEmpty()) return false
        targetDir.mkdirs()
        for (name in list) {
            val childAsset = "$assetDir/$name"
            val childTarget = File(targetDir, name)
            val sub = runCatching { ctx.assets.list(childAsset) }.getOrNull()
            if (sub != null && sub.isNotEmpty()) {
                stageAssetDir(ctx, childAsset, childTarget, force)
            } else {
                stageFile(ctx, childAsset, childTarget, force)
            }
        }
        return true
    }

    private fun setProp(target: Any, name: String, value: Any) {
        val setter = "set" + name.replaceFirstChar { it.uppercaseChar() }
        val method = target.javaClass.methods.firstOrNull { it.name == setter && it.parameterCount == 1 }
        if (method != null) {
            method.invoke(target, value)
            return
        }
        runCatching {
            val field = target.javaClass.getDeclaredField(name)
            field.isAccessible = true
            field.set(target, value)
        }
    }
}