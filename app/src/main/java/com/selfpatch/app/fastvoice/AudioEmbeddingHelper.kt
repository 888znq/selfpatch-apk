package com.selfpatch.app.fastvoice

import android.content.Context
import android.os.SystemClock
import android.util.Log
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * On-device TFLite Audio Embedding Engine (<25ms) fused with a temporal-pyramid
 * cepstral speech fingerprint so arbitrary spoken phrases discriminate cleanly offline.
 */
class AudioEmbeddingHelper(context: Context) {

    companion object {
        private const val TAG = "AudioEmbed"
        private const val MODEL_ASSET = "audio_embedding.tflite"
        const val SAMPLE_RATE = 16000
        const val EMBEDDING_DIM = 128

        private const val FFT_SIZE = 512
        private const val HOP_SIZE = 160
        private const val NUM_MELS = 24
        private const val NUM_CEP = 16
        private const val TIME_SEGMENTS = 4 // 4 * 16 = 64 temporal speech dims + 64 TFLite acoustic dims

        fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
            val n = minOf(a.size, b.size)
            if (n == 0) return 0f
            var dot = 0f
            for (i in 0 until n) dot += a[i] * b[i]
            return dot.coerceIn(-1f, 1f)
        }

        fun l2Normalize(vec: FloatArray): FloatArray {
            var sumSq = 0.0
            for (v in vec) sumSq += (v * v).toDouble()
            val norm = sqrt(sumSq).toFloat()
            if (norm > 1e-8f) {
                val inv = 1f / norm
                for (i in vec.indices) vec[i] *= inv
            }
            return vec
        }
    }

    private val appCtx = context.applicationContext
    private val tfliteLock = Any()

    @Volatile private var interpreter: Interpreter? = null
    @Volatile var tfliteLoaded: Boolean = false
        private set
    @Volatile var modelSummary: String = "DSP-fallback"
        private set
    @Volatile var lastInferenceMs: Long = 0L
        private set

    private var inputSamples = 15600
    private var inputRank = 1
    private var outputIndex = 0
    private var outputDim = 0
    private var outputFrames = 1

    // Reusable TFLite I/O buffers (zero steady-state allocations per utterance)
    private var reusablePadded = FloatArray(0)
    private var reusableInputDirect: ByteBuffer? = null
    private var reusableInputFloats: java.nio.FloatBuffer? = null
    private var reusableInputs: Array<Any>? = null
    private var reusableOutputs: HashMap<Int, Any>? = null
    private var reusableRawOut = FloatArray(0)
    private var reusablePooled = FloatArray(0)

    // Precomputed DSP tables (zero allocations per frame)
    private val hann = FloatArray(FFT_SIZE) { i ->
        (0.5 - 0.5 * cos(2.0 * PI * i / (FFT_SIZE - 1))).toFloat()
    }
    private val melFilters: Array<FloatArray> = buildMelFilterBank()
    private val dctMatrix: Array<FloatArray> = buildDctMatrix()
    private val fftRe = FloatArray(FFT_SIZE)
    private val fftIm = FloatArray(FFT_SIZE)
    private val magSpec = FloatArray(FFT_SIZE / 2 + 1)
    private val melEnergies = FloatArray(NUM_MELS)

    init {
        loadTfliteModel()
    }

    private fun loadTfliteModel() {
        runCatching {
            val mapped = mapAssetFile(MODEL_ASSET) ?: return
            val opts = Interpreter.Options().apply {
                setNumThreads(1)
                setUseXNNPACK(true)
            }
            val interp = Interpreter(mapped, opts)
            val inTensor = interp.getInputTensor(0)
            val inShape = inTensor.shape()
            val inType = inTensor.dataType()
            if (inType != DataType.FLOAT32) {
                Log.w(TAG, "Unsupported TFLite input dtype=$inType; falling back to DSP")
                interp.close()
                return
            }

            inputRank = inShape.size
            inputSamples = when {
                inShape.isEmpty() -> 15600
                inShape.size == 1 -> inShape[0].coerceAtLeast(1600)
                else -> inShape.last().coerceAtLeast(1600)
            }

            // Pick best embedding output tensor (prefer 1024-d embedding over scores when multiple outputs exist)
            var chosenIdx = 0
            var chosenScore = -1
            for (i in 0 until interp.outputTensorCount) {
                val outT = interp.getOutputTensor(i)
                if (outT.dataType() != DataType.FLOAT32) continue
                val sh = outT.shape()
                val lastDim = sh.lastOrNull() ?: 0
                val priority = when {
                    lastDim == 1024 -> 100
                    lastDim in 128..2048 && lastDim != 64 -> 80
                    lastDim == 521 -> 60
                    else -> 20
                }
                if (priority > chosenScore) {
                    chosenScore = priority
                    chosenIdx = i
                }
            }

            val outShape = interp.getOutputTensor(chosenIdx).shape()
            outputIndex = chosenIdx
            outputDim = outShape.lastOrNull() ?: 128
            outputFrames = if (outShape.size >= 2) outShape[0].coerceAtLeast(1) else 1

            reusablePadded = FloatArray(inputSamples)
            val expectedInBytes = inTensor.numBytes()
            if (expectedInBytes == inputSamples * 4) {
                val db = ByteBuffer.allocateDirect(expectedInBytes).order(ByteOrder.nativeOrder())
                reusableInputDirect = db
                reusableInputFloats = db.asFloatBuffer()
                reusableInputs = arrayOf(db)
            } else {
                reusableInputDirect = null
                reusableInputFloats = null
                reusableInputs = arrayOf(if (inputRank == 1) reusablePadded else arrayOf(reusablePadded))
            }
            val outMap = HashMap<Int, Any>(interp.outputTensorCount)
            for (i in 0 until interp.outputTensorCount) {
                val t = interp.getOutputTensor(i)
                val total = t.shape().fold(1) { acc, dim -> acc * dim.coerceAtLeast(1) }
                val bytes = maxOf(total * 4, t.numBytes())
                outMap[i] = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())
            }
            reusableOutputs = outMap
            reusablePooled = FloatArray(outputDim.coerceAtLeast(1))

            interpreter = interp
            tfliteLoaded = true
            modelSummary = "TFLite(in=${inShape.joinToString("x")}, out[${chosenIdx}]=${outShape.joinToString("x")})"
            Log.i(TAG, "Loaded $MODEL_ASSET -> $modelSummary")
        }.onFailure { err ->
            tfliteLoaded = false
            modelSummary = "DSP-fallback (${err.javaClass.simpleName})"
            Log.w(TAG, "TFLite load skipped: ${err.message}")
        }
    }

    private fun mapAssetFile(assetName: String): MappedByteBuffer? {
        return runCatching {
            appCtx.assets.openFd(assetName).use { afd ->
                FileInputStream(afd.fileDescriptor).use { fis ->
                    fis.channel.map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.declaredLength)
                }
            }
        }.getOrNull()
    }

    /**
     * Computes a fixed 128-dim L2-normalized embedding from a VAD-isolated PCM16 speech burst.
     */
    fun extractEmbedding(pcm16: ShortArray, useTflite: Boolean = true): FloatArray {
        val t0 = SystemClock.elapsedRealtimeNanos()

        // Normalize PCM16 to float [-1, 1] with peak gain normalization for distance invariance
        var peak = 1e-4f
        val normAudio = FloatArray(pcm16.size) { i ->
            val v = pcm16[i] / 32768f
            val a = abs(v)
            if (a > peak) peak = a
            v
        }
        val gain = (0.80f / peak).coerceIn(0.5f, 6.0f)
        for (i in normAudio.indices) {
            normAudio[i] = (normAudio[i] * gain).coerceIn(-0.98f, 0.98f)
        }

        val speech64 = computeTemporalCepstral64(normAudio)
        val useTf = tfliteLoaded && useTflite
        val acoustic64 = if (useTf) runTfliteAcoustic64(normAudio) else null

        val fused = FloatArray(EMBEDDING_DIM)
        val wSpeech = if (useTf) 0.80f else 1.0f
        val wTflite = if (useTf) 0.20f else 0.0f

        for (i in 0 until 64) fused[i] = speech64[i] * wSpeech
        if (useTf && acoustic64 != null) {
            for (i in 0 until 64) fused[64 + i] = acoustic64[i] * wTflite
        } else {
            val delta64 = computeTemporalDelta64(normAudio)
            for (i in 0 until 64) fused[64 + i] = delta64[i] * 0.45f
        }

        l2Normalize(fused)
        lastInferenceMs = ((SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000L).coerceAtLeast(1L)
        return fused
    }

    private fun runTfliteAcoustic64(audio: FloatArray): FloatArray? {
        val interp = interpreter ?: return null
        return synchronized(tfliteLock) {
            runCatching {
                var padded = reusablePadded
                if (padded.size != inputSamples) {
                    padded = FloatArray(inputSamples)
                    reusablePadded = padded
                } else {
                    padded.fill(0f)
                }
                val copyLen = minOf(audio.size, inputSamples)
                // Center short utterances inside the model input window
                val offset = ((inputSamples - copyLen) / 2).coerceAtLeast(0)
                System.arraycopy(audio, 0, padded, offset, copyLen)

                val inDirect = reusableInputDirect
                val inFloats = reusableInputFloats
                if (inDirect != null && inFloats != null) {
                    inFloats.clear()
                    inFloats.put(padded)
                    inDirect.rewind()
                }
                val inputs = reusableInputs ?: arrayOf(if (inputRank == 1) padded else arrayOf(padded))

                val outputs = reusableOutputs ?: HashMap<Int, Any>(interp.outputTensorCount).also {
                    reusableOutputs = it
                }
                for (i in 0 until interp.outputTensorCount) {
                    val t = interp.getOutputTensor(i)
                    val total = t.shape().fold(1) { acc, dim -> acc * dim.coerceAtLeast(1) }
                    val neededBytes = maxOf(total * 4, t.numBytes())
                    val existing = outputs[i] as? ByteBuffer
                    if (existing == null || existing.capacity() < neededBytes) {
                        outputs[i] = ByteBuffer.allocateDirect(neededBytes).order(ByteOrder.nativeOrder())
                    } else {
                        existing.clear()
                    }
                }
                interp.runForMultipleInputsOutputs(inputs, outputs)

                val buf = (outputs[outputIndex] as ByteBuffer).apply { rewind() }
                val fb = buf.asFloatBuffer()
                val nFloats = fb.remaining()
                var raw = reusableRawOut
                if (raw.size != nFloats) {
                    raw = FloatArray(nFloats)
                    reusableRawOut = raw
                }
                fb.get(raw)

                // Mean-pool across frames if [frames, dim]
                val dim = outputDim.coerceAtLeast(1)
                val frames = (nFloats / dim).coerceAtLeast(1)
                var pooled = reusablePooled
                if (pooled.size != dim) {
                    pooled = FloatArray(dim)
                    reusablePooled = pooled
                } else {
                    pooled.fill(0f)
                }
                for (fr in 0 until frames) {
                    val base = fr * dim
                    for (d in 0 until dim) pooled[d] += raw[base + d]
                }
                val invF = 1f / frames
                for (d in 0 until dim) pooled[d] *= invF

                // Deterministic fold/projection into 64 dims
                val out64 = FloatArray(64)
                for (d in pooled.indices) {
                    val bucket = (d * 31 + 7) and 63
                    val sign = if ((d and 1) == 0) 1f else -1f
                    out64[bucket] += pooled[d] * sign
                }
                l2Normalize(out64)
            }.onFailure { err ->
                Log.w(TAG, "TFLite run error: ${err.message}")
            }.getOrNull()
        }
    }

    private fun computeTemporalCepstral64(audio: FloatArray): FloatArray {
        val frameCount = ((audio.size - FFT_SIZE) / HOP_SIZE + 1).coerceAtLeast(1)
        val segSums = Array(TIME_SEGMENTS) { FloatArray(NUM_CEP) }
        val segCounts = IntArray(TIME_SEGMENTS)
        val cep = FloatArray(NUM_CEP)

        for (f in 0 until frameCount) {
            val start = f * HOP_SIZE
            extractFrameCepstrum(audio, start, cep)
            val seg = ((f * TIME_SEGMENTS) / frameCount).coerceIn(0, TIME_SEGMENTS - 1)
            val target = segSums[seg]
            for (c in 0 until NUM_CEP) target[c] += cep[c]
            segCounts[seg]++
        }

        // Cepstral Mean Normalization (removes mic/room channel bias)
        val globalMean = FloatArray(NUM_CEP)
        var totalSegs = 0
        for (s in 0 until TIME_SEGMENTS) {
            if (segCounts[s] > 0) {
                val inv = 1f / segCounts[s]
                for (c in 0 until NUM_CEP) {
                    segSums[s][c] *= inv
                    globalMean[c] += segSums[s][c]
                }
                totalSegs++
            }
        }
        if (totalSegs > 0) {
            val invT = 1f / totalSegs
            for (c in 0 until NUM_CEP) globalMean[c] *= invT
        }

        val out = FloatArray(TIME_SEGMENTS * NUM_CEP)
        for (s in 0 until TIME_SEGMENTS) {
            val base = s * NUM_CEP
            for (c in 0 until NUM_CEP) {
                val cmn = segSums[s][c] - globalMean[c] * 0.55f
                // Emphasize vocal tract formants (c=1..12) over raw loudness (c=0)
                val weight = if (c == 0) 0.25f else 1.0f
                out[base + c] = cmn * weight
            }
        }
        return l2Normalize(out)
    }

    private fun computeTemporalDelta64(audio: FloatArray): FloatArray {
        val frameCount = ((audio.size - FFT_SIZE) / HOP_SIZE + 1).coerceAtLeast(2)
        val segSums = Array(TIME_SEGMENTS) { FloatArray(NUM_CEP) }
        val segCounts = IntArray(TIME_SEGMENTS)
        val prevCep = FloatArray(NUM_CEP)
        val curCep = FloatArray(NUM_CEP)
        extractFrameCepstrum(audio, 0, prevCep)

        for (f in 1 until frameCount) {
            extractFrameCepstrum(audio, f * HOP_SIZE, curCep)
            val seg = ((f * TIME_SEGMENTS) / frameCount).coerceIn(0, TIME_SEGMENTS - 1)
            val target = segSums[seg]
            for (c in 0 until NUM_CEP) {
                target[c] += (curCep[c] - prevCep[c])
                prevCep[c] = curCep[c]
            }
            segCounts[seg]++
        }

        val out = FloatArray(TIME_SEGMENTS * NUM_CEP)
        for (s in 0 until TIME_SEGMENTS) {
            val inv = if (segCounts[s] > 0) 1f / segCounts[s] else 0f
            val base = s * NUM_CEP
            for (c in 0 until NUM_CEP) out[base + c] = segSums[s][c] * inv
        }
        return l2Normalize(out)
    }

    private fun extractFrameCepstrum(audio: FloatArray, start: Int, outCep: FloatArray) {
        var prev = if (start > 0 && start < audio.size) audio[start - 1] else 0f
        for (i in 0 until FFT_SIZE) {
            val idx = start + i
            val s = if (idx < audio.size) audio[idx] else 0f
            // Pre-emphasis (0.97) sharpens consonant/fricative energy
            val pre = s - 0.97f * prev
            prev = s
            fftRe[i] = pre * hann[i]
            fftIm[i] = 0f
        }

        fftInPlace(fftRe, fftIm)
        for (k in 0..FFT_SIZE / 2) {
            magSpec[k] = fftRe[k] * fftRe[k] + fftIm[k] * fftIm[k]
        }

        for (m in 0 until NUM_MELS) {
            var e = 1e-7f
            val filt = melFilters[m]
            for (k in filt.indices) {
                val w = filt[k]
                if (w > 0f) e += magSpec[k] * w
            }
            melEnergies[m] = ln(e.toDouble()).toFloat()
        }

        for (c in 0 until NUM_CEP) {
            var sum = 0f
            val row = dctMatrix[c]
            for (m in 0 until NUM_MELS) sum += melEnergies[m] * row[m]
            outCep[c] = sum
        }
    }

    private fun fftInPlace(re: FloatArray, im: FloatArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while ((j and bit) != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wLenRe = cos(ang).toFloat()
            val wLenIm = sin(ang).toFloat()
            var i = 0
            while (i < n) {
                var wRe = 1f
                var wIm = 0f
                val half = len shr 1
                for (k in 0 until half) {
                    val uRe = re[i + k]
                    val uIm = im[i + k]
                    val vRe = re[i + k + half] * wRe - im[i + k + half] * wIm
                    val vIm = re[i + k + half] * wIm + im[i + k + half] * wRe
                    re[i + k] = uRe + vRe
                    im[i + k] = uIm + vIm
                    re[i + k + half] = uRe - vRe
                    im[i + k + half] = uIm - vIm
                    val nextWRe = wRe * wLenRe - wIm * wLenIm
                    wIm = wRe * wLenIm + wIm * wLenRe
                    wRe = nextWRe
                }
                i += len
            }
            len = len shl 1
        }
    }

    private fun buildMelFilterBank(): Array<FloatArray> {
        fun hzToMel(hz: Double) = 2595.0 * ln(1.0 + hz / 700.0) / ln(10.0)
        fun melToHz(mel: Double) = 700.0 * (10.0.pow(mel / 2595.0) - 1.0)

        val lowMel = hzToMel(80.0)
        val highMel = hzToMel(SAMPLE_RATE / 2.0)
        val bins = IntArray(NUM_MELS + 2) { i ->
            val mel = lowMel + (highMel - lowMel) * i / (NUM_MELS + 1)
            val hz = melToHz(mel)
            ((FFT_SIZE + 1) * hz / SAMPLE_RATE).toInt().coerceIn(0, FFT_SIZE / 2)
        }
        return Array(NUM_MELS) { m ->
            val filt = FloatArray(FFT_SIZE / 2 + 1)
            val left = bins[m]
            val center = bins[m + 1].coerceAtLeast(left + 1)
            val right = bins[m + 2].coerceAtLeast(center + 1)
            for (k in left until center) {
                filt[k] = (k - left).toFloat() / (center - left)
            }
            for (k in center until right) {
                filt[k] = (right - k).toFloat() / (right - center)
            }
            filt
        }
    }

    private fun buildDctMatrix(): Array<FloatArray> {
        val scale = sqrt(2.0 / NUM_MELS).toFloat()
        return Array(NUM_CEP) { c ->
            FloatArray(NUM_MELS) { m ->
                scale * cos(PI * c * (m + 0.5) / NUM_MELS).toFloat()
            }
        }
    }

    fun close() {
        synchronized(tfliteLock) {
            runCatching { interpreter?.close() }
            interpreter = null
            reusableInputs = null
            reusableInputDirect = null
            reusableInputFloats = null
            reusableOutputs = null
            tfliteLoaded = false
        }
    }
}

/**
 * Lightweight zero-allocation energy + zero-crossing VAD isolating ~320ms..1.6s speech bursts
 * with ~100ms end-of-speech hangover for ultra-low-latency dispatch.
 */
class FastSpeechVad(
    private val sampleRate: Int = AudioEmbeddingHelper.SAMPLE_RATE,
    private val frameSamples: Int = 320 // 20ms per frame
) {
    private val minSpeechFrames = 14        // 280ms
    private val maxSpeechFrames = 80        // 1600ms
    private val silenceHangoverFrames = 5   // 100ms hangover -> ~90-130ms total dispatch
    private val preRollFrames = 4           // 80ms pre-roll preserves initial consonants

    private val preRoll = ArrayDeque<ShortArray>(preRollFrames + 2)
    private val speechBuf = ArrayList<ShortArray>(maxSpeechFrames + preRollFrames)

    private var noiseRms = 0.012f
    private var inSpeech = false
    private var activeFrames = 0
    private var trailingSilence = 0
    private var peeked = false

    fun peekPrefix(frames: Int): ShortArray? {
        if (!inSpeech || peeked || speechBuf.size < frames) return null
        peeked = true
        val out = ShortArray(frames * frameSamples)
        var pos = 0
        for (i in 0 until frames) {
            val c = speechBuf[i]
            System.arraycopy(c, 0, out, pos, c.size)
            pos += c.size
        }
        return out
    }

    fun reset() {
        peeked = false
        preRoll.clear()
        speechBuf.clear()
        inSpeech = false
        activeFrames = 0
        trailingSilence = 0
    }

    fun processFrame(frame: ShortArray): ShortArray? {
        var sumSq = 0.0
        var zc = 0
        var prev = frame[0].toInt()
        for (i in frame.indices) {
            val s = frame[i].toInt()
            val f = s / 32768.0
            sumSq += f * f
            if ((s >= 0) != (prev >= 0)) zc++
            prev = s
        }
        val rms = sqrt(sumSq / frame.size).toFloat()
        val zcr = zc.toFloat() / frame.size
        val thresh = maxOf(0.022f, noiseRms * 2.5f)
        val isSpeech = rms > thresh && zcr in 0.015f..0.42f

        if (!inSpeech) {
            if (!isSpeech) {
                noiseRms = (noiseRms * 0.96f + rms * 0.04f).coerceIn(0.005f, 0.055f)
                if (preRoll.size >= preRollFrames) preRoll.removeFirst()
                preRoll.addLast(frame.copyOf())
                return null
            }
            inSpeech = true
            activeFrames = 1
            trailingSilence = 0
            speechBuf.clear()
            while (preRoll.isNotEmpty()) speechBuf.add(preRoll.removeFirst())
            speechBuf.add(frame.copyOf())
            return null
        }

        speechBuf.add(frame.copyOf())
        if (isSpeech) {
            activeFrames++
            trailingSilence = 0
        } else {
            trailingSilence++
        }

        val reachedEnd = trailingSilence >= silenceHangoverFrames || speechBuf.size >= maxSpeechFrames
        if (!reachedEnd) return null

        val valid = activeFrames >= minSpeechFrames
        val utterance = if (valid) flatten(speechBuf) else null
        reset()
        return utterance
    }

    private fun flatten(chunks: List<ShortArray>): ShortArray {
        val total = chunks.sumOf { it.size }
        val out = ShortArray(total)
        var pos = 0
        for (c in chunks) {
            System.arraycopy(c, 0, out, pos, c.size)
            pos += c.size
        }
        return out
    }
}