package com.selfpatch.app.hephaestus

import android.content.Context
import android.content.res.AssetManager
import android.util.Log
import com.selfpatch.app.BuildConfig
import com.selfpatch.app.eaglehawk.EaglehawkCore
import com.selfpatch.app.eaglehawk.EaglehawkRingBuffer
import org.json.JSONObject
import java.io.File
import kotlin.math.abs

class HephaestusAudioEngine(private val ctx: Context) {

    companion object {
        private const val TAG = "HephaestusAudio"
        private const val SAMPLE_RATE = 16000
        private const val MIN_SEGMENT_SAMPLES = 3200    // 0.20s
        private const val MAX_SEGMENT_SAMPLES = 224000  // 14.0s
        private const val PAD_SAMPLES = 2400            // 150ms silence pad
        private const val TARGET_PEAK = 0.68f
        private const val MAX_GAIN = 5.5f
        private const val MIN_SPEECH_PEAK = 0.016f
        private const val PREFS_STAGE = "hephaestus_model_stage"

        private const val VAD_ASSET = "hephaestus/silero_vad.onnx"
        private const val PARAKEET_MODEL_ASSET = "hephaestus/parakeet/model.int8.onnx"
        private const val PARAKEET_TOKENS_ASSET = "hephaestus/parakeet/tokens.txt"
        private const val WHISPER_ENCODER_ASSET = "hephaestus/whisper/distil-encoder.int8.onnx"
        private const val WHISPER_DECODER_ASSET = "hephaestus/whisper/distil-decoder.int8.onnx"
        private const val WHISPER_TOKENS_ASSET = "hephaestus/whisper/tokens.txt"
    }

    @Volatile var sherpaRuntimePresent: Boolean = false
        private set
    @Volatile var sileroVadReady: Boolean = false
        private set
    @Volatile var whisperReady: Boolean = false
        private set
    @Volatile var asrEngineName: String = "none"
        private set
    @Volatile var vadMode: String = "adaptive-energy-fallback"
        private set
    @Volatile var lastTranscript: String = ""
        private set

    private val vadLock = Any()
    private var vadInstance: Any? = null
    private var recognizerInstance: Any? = null
    private var noiseFloor = 0.008f
    private var speechFrames = 0

    fun initialize() {
        val prefs = ctx.applicationContext.getSharedPreferences(PREFS_STAGE, Context.MODE_PRIVATE)
        val forceRestage = prefs.getInt("staged_ver", -1) != BuildConfig.VERSION_CODE

        val vadClass = findClass(
            "com.k2fsa.sherpa.onnx.Vad",
            "com.k2fsa.sherpa.onnx.VoiceActivityDetector",
        )
        sherpaRuntimePresent = vadClass != null

        val vadFile = stageAssetIfPresent(VAD_ASSET, forceRestage)
        if (vadClass != null && vadFile != null) {
            vadInstance = buildSileroVadReflective(vadClass, vadFile.absolutePath)
            if (vadInstance != null) {
                sileroVadReady = true
                vadMode = "silero-vad-onnx"
            }
        }
        if (!sileroVadReady) {
            vadMode = if (vadFile != null) "staged-awaiting-sherpa-aar" else "adaptive-energy-fallback"
        }

        val pkModel = stageAssetIfPresent(PARAKEET_MODEL_ASSET, forceRestage)
        val pkTok = stageAssetIfPresent(PARAKEET_TOKENS_ASSET, forceRestage)
        if (sherpaRuntimePresent && pkModel != null && pkTok != null) {
            recognizerInstance = buildParakeetCtcReflective(pkModel.absolutePath, pkTok.absolutePath)
            if (recognizerInstance != null) {
                whisperReady = true
                asrEngineName = "parakeet-110m-ctc-int8"
            }
        }

        if (recognizerInstance == null && sherpaRuntimePresent) {
            val enc = stageAssetIfPresent(WHISPER_ENCODER_ASSET, forceRestage)
            val dec = stageAssetIfPresent(WHISPER_DECODER_ASSET, forceRestage)
            val tok = stageAssetIfPresent(WHISPER_TOKENS_ASSET, forceRestage)
            if (enc != null && dec != null && tok != null) {
                recognizerInstance = buildWhisperRecognizerReflective(enc.absolutePath, dec.absolutePath, tok.absolutePath)
                if (recognizerInstance != null) {
                    whisperReady = true
                    asrEngineName = "whisper-int8"
                }
            }
        }

        if (forceRestage && (vadFile != null || pkModel != null)) {
            prefs.edit().putInt("staged_ver", BuildConfig.VERSION_CODE).apply()
        }

        val szMb = if (pkModel != null) String.format("%.1fMB", pkModel.length() / 1048576.0) else "fallback"
        Log.i(
            TAG,
            "Init: sherpa=$sherpaRuntimePresent sileroVad=$sileroVadReady ($vadMode) asr=$asrEngineName ($szMb) restaged=$forceRestage",
        )
    }

    fun resetVad() {
        synchronized(vadLock) {
            val vad = vadInstance ?: return
            runCatching { vad.javaClass.getMethod("reset").invoke(vad) }
            speechFrames = 0
        }
    }

    fun isSpeechFrame(pcm16: ShortArray): Boolean {
        val vad = vadInstance
        if (sileroVadReady && vad != null) {
            val floats = FloatArray(pcm16.size) { i ->
                (pcm16[i] * (2.0f / 32768.0f)).coerceIn(-0.98f, 0.98f)
            }
            val detected = synchronized(vadLock) {
                runCatching {
                    vad.javaClass.getMethod("acceptWaveform", FloatArray::class.java).invoke(vad, floats)
                    vad.javaClass.getMethod("isSpeechDetected").invoke(vad) as? Boolean ?: false
                }.getOrNull()
            }
            if (detected != null) {
                emitVadTransition(detected, 1.0f)
                return detected
            }
        }

        var peak = 0f
        var zc = 0
        var prev = 0
        for (i in pcm16.indices) {
            val s = pcm16[i].toInt()
            val v = abs(s) * (1.0f / 32768.0f)
            if (v > peak) peak = v
            if ((s >= 0) != (prev >= 0)) zc++
            prev = s
        }
        val thresh = maxOf(0.020f, noiseFloor * 2.2f)
        val speech = peak > thresh && zc in 4..(pcm16.size / 2)
        emitVadTransition(speech, peak)
        if (!speech) {
            noiseFloor = (noiseFloor * 0.96f + peak * 0.04f).coerceIn(0.004f, 0.045f)
        }
        return speech
    }

    fun pollTranscriptFromVad(): String? {
        val vad = vadInstance ?: return null
        val rec = recognizerInstance ?: return null
        val rawSamples: FloatArray = synchronized(vadLock) {
            runCatching {
                val emptyMethod = vad.javaClass.getMethod("empty")
                if (emptyMethod.invoke(vad) as? Boolean != false) return@runCatching null
                val frontObj = vad.javaClass.getMethod("front").invoke(vad) ?: return@runCatching null
                vad.javaClass.getMethod("pop").invoke(vad)
                frontObj.javaClass.getMethod("getSamples").invoke(frontObj) as? FloatArray
            }.getOrNull()
        } ?: return null

        if (rawSamples.size < MIN_SEGMENT_SAMPLES || rawSamples.size > MAX_SEGMENT_SAMPLES) {
            return null
        }

        var peak = 0f
        for (s in rawSamples) {
            val a = abs(s)
            if (a > peak) peak = a
        }
        if (peak < MIN_SPEECH_PEAK) return null

        val gain = (TARGET_PEAK / peak).coerceIn(0.6f, MAX_GAIN)
        val padded = FloatArray(rawSamples.size + PAD_SAMPLES * 2)
        for (i in rawSamples.indices) {
            padded[PAD_SAMPLES + i] = (rawSamples[i] * gain).coerceIn(-0.98f, 0.98f)
        }
        return transcribeWindow(padded, SAMPLE_RATE, rec)
    }

    fun transcribeWindow(
        samples: FloatArray,
        sampleRate: Int = SAMPLE_RATE,
        recOverride: Any? = null,
    ): String? {
        val rec = recOverride ?: recognizerInstance ?: return null
        if (samples.isEmpty()) return null
        return runCatching {
            val stream = rec.javaClass.getMethod("createStream").invoke(rec) ?: return@runCatching null
            try {
                stream.javaClass.getMethod(
                    "acceptWaveform",
                    FloatArray::class.java,
                    Int::class.javaPrimitiveType,
                ).invoke(stream, samples, sampleRate)
                rec.javaClass.getMethod("decode", stream.javaClass).invoke(rec, stream)
                val res = rec.javaClass.getMethod("getResult", stream.javaClass).invoke(rec, stream)
                val rawText = (res?.javaClass?.getMethod("getText")?.invoke(res) as? String).orEmpty()
                val text = sanitizeTranscript(rawText)
                if (text.isNotEmpty()) {
                    lastTranscript = text
                    EaglehawkCore.ingestVoiceTranscript(text)
                }
                text.ifEmpty { null }
            } finally {
                runCatching { stream.javaClass.getMethod("release").invoke(stream) }
            }
        }.onFailure { err ->
            Log.w(TAG, "ASR decode failed: ${err.message}")
        }.getOrNull()
    }

    private fun sanitizeTranscript(raw: String): String {
        val noTags = raw
            .replace(Regex("""\[[^\]]*]"""), " ")
            .replace(Regex("""\([^)]*\)"""), " ")
            .replace(Regex("""\*[^*]*\*"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
        val low = noTags.lowercase()
        if (low in setOf("you", "thank you", "thanks", "thanks for watching", "bye", "subtitles", "static", "music", "blank")) {
            return ""
        }
        val lettersOnly = noTags.replace(Regex("""[^\p{L}\p{N}]"""), "")
        return if (lettersOnly.length < 2) "" else noTags
    }

    fun statusJson(): JSONObject = JSONObject().apply {
        put("sherpaRuntimePresent", sherpaRuntimePresent)
        put("sileroVadReady", sileroVadReady)
        put("vadMode", vadMode)
        put("whisperReady", whisperReady)
        put("asrEngine", asrEngineName)
        put("lastTranscript", lastTranscript)
    }

    private fun emitVadTransition(speech: Boolean, peak: Float) {
        if (speech) {
            speechFrames++
            if (speechFrames == 1) {
                EaglehawkCore.ring.publish(EaglehawkRingBuffer.EV_VOICE_VAD, 0, "vad=onset peak=$peak")
            }
        } else {
            if (speechFrames > 0) {
                EaglehawkCore.ring.publish(EaglehawkRingBuffer.EV_VOICE_VAD, 0, "vad=end frames=$speechFrames")
            }
            speechFrames = 0
        }
    }

    private fun buildSileroVadReflective(vadClass: Class<*>, modelPath: String): Any? {
        return runCatching {
            val sileroCfgCls = Class.forName("com.k2fsa.sherpa.onnx.SileroVadModelConfig")
            val vadCfgCls = Class.forName("com.k2fsa.sherpa.onnx.VadModelConfig")

            val sileroCfg = sileroCfgCls.getDeclaredConstructor().newInstance()
            setFieldOrProp(sileroCfg, "model", modelPath)
            setFieldOrProp(sileroCfg, "threshold", 0.34f)
            setFieldOrProp(sileroCfg, "minSilenceDuration", 0.50f)
            setFieldOrProp(sileroCfg, "minSpeechDuration", 0.14f)
            setFieldOrProp(sileroCfg, "windowSize", 512)

            val vadCfg = vadCfgCls.getDeclaredConstructor().newInstance()
            setFieldOrProp(vadCfg, "sileroVadModelConfig", sileroCfg)
            setFieldOrProp(vadCfg, "sampleRate", SAMPLE_RATE)
            setFieldOrProp(vadCfg, "numThreads", 2)
            setFieldOrProp(vadCfg, "provider", "cpu")

            vadClass.getConstructor(AssetManager::class.java, vadCfgCls).newInstance(null, vadCfg)
        }.onFailure { err ->
            Log.w(TAG, "Silero VAD init fallback: ${err.message}")
        }.getOrNull()
    }

    private fun buildParakeetCtcReflective(modelPath: String, tokensPath: String): Any? {
        return runCatching {
            val nemoCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineNemoEncDecCtcModelConfig")
            val modelCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineModelConfig")
            val recCfgCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineRecognizerConfig")
            val recCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineRecognizer")

            val nemoCfg = nemoCls.getDeclaredConstructor().newInstance()
            setFieldOrProp(nemoCfg, "model", modelPath)

            val modelCfg = modelCls.getDeclaredConstructor().newInstance()
            setFieldOrProp(modelCfg, "nemo", nemoCfg)
            setFieldOrProp(modelCfg, "tokens", tokensPath)
            setFieldOrProp(modelCfg, "numThreads", 4)
            setFieldOrProp(modelCfg, "provider", "cpu")

            val recCfg = recCfgCls.getDeclaredConstructor().newInstance()
            setFieldOrProp(recCfg, "modelConfig", modelCfg)

            recCls.getConstructor(AssetManager::class.java, recCfgCls).newInstance(null, recCfg)
        }.onFailure { err ->
            Log.w(TAG, "Parakeet CTC init failed, trying fallback: ${err.message}")
        }.getOrNull()
    }

    private fun buildWhisperRecognizerReflective(
        encoderPath: String,
        decoderPath: String,
        tokensPath: String,
    ): Any? {
        return runCatching {
            val whisperCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig")
            val modelCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineModelConfig")
            val recCfgCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineRecognizerConfig")
            val recCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineRecognizer")

            val whisperCfg = whisperCls.getDeclaredConstructor().newInstance()
            setFieldOrProp(whisperCfg, "encoder", encoderPath)
            setFieldOrProp(whisperCfg, "decoder", decoderPath)
            setFieldOrProp(whisperCfg, "language", "")
            setFieldOrProp(whisperCfg, "task", "transcribe")
            setFieldOrProp(whisperCfg, "tailPaddings", 1000)

            val modelCfg = modelCls.getDeclaredConstructor().newInstance()
            setFieldOrProp(modelCfg, "whisper", whisperCfg)
            setFieldOrProp(modelCfg, "tokens", tokensPath)
            setFieldOrProp(modelCfg, "numThreads", 4)
            setFieldOrProp(modelCfg, "provider", "cpu")

            val recCfg = recCfgCls.getDeclaredConstructor().newInstance()
            setFieldOrProp(recCfg, "modelConfig", modelCfg)

            recCls.getConstructor(AssetManager::class.java, recCfgCls).newInstance(null, recCfg)
        }.onFailure { err ->
            Log.w(TAG, "Whisper fallback failed: ${err.message}")
        }.getOrNull()
    }

    private fun setFieldOrProp(target: Any, name: String, value: Any) {
        val setter = "set" + name.replaceFirstChar { it.uppercaseChar() }
        val method = target.javaClass.methods.firstOrNull { m ->
            m.name == setter && m.parameterCount == 1
        }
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

    private fun findClass(vararg names: String): Class<*>? {
        for (n in names) {
            val hit = runCatching { Class.forName(n) }.getOrNull()
            if (hit != null) return hit
        }
        return null
    }

    private fun stageAssetIfPresent(assetPath: String, force: Boolean): File? {
        return runCatching {
            ctx.assets.open(assetPath).use { inp ->
                val target = File(ctx.filesDir, assetPath)
                target.parentFile?.mkdirs()
                if (force || !target.exists() || target.length() == 0L) {
                    val tmp = File(target.parentFile, target.name + ".tmp")
                    tmp.outputStream().use { out -> inp.copyTo(out) }
                    if (target.exists()) target.delete()
                    if (!tmp.renameTo(target)) tmp.copyTo(target, overwrite = true)
                }
                target
            }
        }.getOrNull()
    }
}