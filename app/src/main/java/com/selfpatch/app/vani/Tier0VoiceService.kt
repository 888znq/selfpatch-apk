package com.selfpatch.app.vani

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.PerformanceHintManager
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.selfpatch.app.MainActivity
import org.json.JSONObject
import org.tensorflow.lite.Interpreter
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class Tier0VoiceService : Service() {

    companion object {
        private const val TAG = "Tier0Voice"
        private const val CHANNEL_ID = "extos_tier0_voice"
        private const val NOTIF_ID = 7020
        private const val ACTION_STOP = "com.selfpatch.app.TIER0_VOICE_STOP"

        private const val SAMPLE_RATE = 16000
        private const val WIN_SAMPLES = 16000
        private const val CHUNK_SAMPLES = 320 // 20 ms
        private const val RING_SIZE = 32768
        private const val RING_MASK = 32767L

        private const val VAD_END_MS = 45L
        private const val MIN_WORD_MS = 100L
        private const val MAX_WORD_MS = 850L
        private const val FORCE_DROP_MS = 1800L
        private const val PRE_PAD_SAMPLES = 1280 // 80 ms before word onset
        private const val POST_PAD_SAMPLES = 800 // 50 ms after word end
        private const val TARGET_PEAK = 0.55f
        private const val MIN_WORD_PEAK = 0.032f

        private const val SCORE_MIN = 0.72f
        private const val FAST_ACCEPT = 0.74f
        private const val PAIR_MARGIN = 1.45f
        private const val OTHER_MARGIN = 1.10f
        private const val UNK_RATIO_MIN = 0.65f
        private const val SIL_MAX = 0.50f
        private const val SHIFT_SAMPLES = 1280 // +/- 80 ms fallback shift

        @Volatile var running: Boolean = false
            private set
        @Volatile var status: String = "off"
            private set
        @Volatile var lastCommand: String = ""
            private set
        @Volatile var lastExecMs: Long = -1L
            private set
        @Volatile var lastError: String = ""
            private set

        @Volatile private var listener: (() -> Unit)? = null

        fun setListener(cb: (() -> Unit)?) {
            listener = cb
        }

        private fun notifyState() {
            runCatching { listener?.invoke() }
        }

        fun stateJson(): String = JSONObject().apply {
            put("running", running)
            put("active", running)
            put("status", status)
            put("lastCommand", lastCommand)
            put("lastExecMs", lastExecMs)
            put("lastError", lastError)
        }.toString()

        fun start(ctx: Context): Boolean {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                lastError = "Microphone permission required"
                status = "err"
                notifyState()
                return false
            }
            val intent = Intent(ctx, Tier0VoiceService::class.java)
            val started = com.selfpatch.app.cerberus.CerberusFgsGuard.safeStartForegroundService(
                ctx,
                intent,
                "Tier0VoiceService",
            )
            if (!started) {
                lastError = com.selfpatch.app.cerberus.CerberusFgsGuard.lastBlockedReason.ifBlank { "FGS blocked by OS" }
                status = "err"
                notifyState()
            }
            return started
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, Tier0VoiceService::class.java))
        }
    }

    private val alive = AtomicBoolean(false)
    private var worker: Thread? = null
    private var micWorker: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var audioRecord: AudioRecord? = null

    private val torchExec = Executors.newSingleThreadExecutor { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            r.run()
        }, "Tier0Torch").apply { priority = Thread.MAX_PRIORITY }
    }
    private val uiExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Tier0Ui")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        SystemControl.warmUpFlash(applicationContext)
        com.selfpatch.app.core.AutonomousCoreRuntime.setVoiceLoopActive(applicationContext, true)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            lastError = "Microphone permission required"
            status = "err"
            running = false
            notifyState()
            stopSelf()
            return START_NOT_STICKY
        }

        val notif = buildNotification("Loading Speech Commands CNN...")
        if (!com.selfpatch.app.cerberus.CerberusFgsGuard.safePromoteToForeground(
                this,
                NOTIF_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        ) {
            lastError = com.selfpatch.app.cerberus.CerberusFgsGuard.lastBlockedReason.ifBlank { "FGS promote failed" }
            status = "err"
            running = false
            notifyState()
            stopSelf()
            return START_NOT_STICKY
        }

        if (alive.compareAndSet(false, true)) {
            acquireWakeLock()
            running = true
            status = "loading"
            lastError = ""
            notifyState()
            worker = Thread({ runAudioLoop() }, "Tier0VoiceCNN").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        alive.set(false)
        runCatching { audioRecord?.stop() }
        runCatching { worker?.interrupt() }
        runCatching { micWorker?.join(500) }
        runCatching { worker?.join(800) }
        micWorker = null
        worker = null
        runCatching { torchExec.shutdownNow() }
        runCatching { uiExec.shutdownNow() }
        releaseWakeLock()
        running = false
        if (status != "err") status = "off"
        notifyState()
        com.selfpatch.app.core.AutonomousCoreRuntime.setVoiceLoopActive(applicationContext, false)
        super.onDestroy()
    }

    private fun stageCnnAssets(): Pair<File, List<String>> {
        val dir = File(filesDir, "tier0_cnn").apply { mkdirs() }
        val modelFile = File(dir, "conv_actions_frozen.tflite")
        assets.open("tier0_cnn/conv_actions_frozen.tflite").use { inp ->
            val expected = inp.available().toLong()
            if (!modelFile.isFile || modelFile.length() == 0L || (expected > 0L && modelFile.length() != expected)) {
                modelFile.outputStream().use { out -> inp.copyTo(out) }
            }
        }
        val labels = assets.open("tier0_cnn/conv_actions_labels.txt").bufferedReader().use { r ->
            r.readLines().map { it.trim().lowercase(Locale.US) }.filter { it.isNotEmpty() }
        }
        return modelFile to labels
    }

    private fun runAudioLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        var tflite: Interpreter? = null
        var hintSession: PerformanceHintManager.Session? = null

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                hintSession = runCatching {
                    getSystemService(PerformanceHintManager::class.java)
                        ?.createHintSession(intArrayOf(Process.myTid()), 12_000_000L)
                }.getOrNull()
            }

            val tLoad = SystemClock.elapsedRealtime()
            val (modelFile, labels) = stageCnnAssets()
            val opts = Interpreter.Options().apply {
                setNumThreads(4)
                setUseXNNPACK(true)
            }
            val interp = Interpreter(modelFile, opts)
            tflite = interp

            val inCount = interp.inputTensorCount
            val in0Shape = interp.getInputTensor(0).shape().joinToString("x")
            val outShape = interp.getOutputTensor(0).shape()
            val numClasses = outShape.lastOrNull() ?: labels.size
            val idxOn = labels.indexOf("on")
            val idxOff = labels.indexOf("off")
            val idxSil = labels.indexOfFirst { it.contains("silence") }
            val idxUnk = labels.indexOfFirst { it.contains("unknown") }
            if (idxOn < 0 || idxOff < 0) {
                throw IllegalStateException("Labels missing on/off: $labels")
            }

            // Preallocate zero-copy direct buffers
            val audioBuf = ByteBuffer.allocateDirect(WIN_SAMPLES * 4).order(ByteOrder.nativeOrder())
            val srBuf = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
            srBuf.putInt(SAMPLE_RATE)
            srBuf.rewind()
            val outScores = Array(1) { FloatArray(numClasses) }
            val inputs2 = arrayOf<Any>(audioBuf, srBuf)
            val outputMap = hashMapOf<Int, Any>(0 to outScores)

            // Warm up TFLite kernels once so first spoken word has zero JIT spike
            audioBuf.rewind()
            for (i in 0 until WIN_SAMPLES) audioBuf.putFloat(0f)
            audioBuf.rewind()
            if (inCount >= 2) {
                srBuf.rewind()
                interp.runForMultipleInputsOutputs(inputs2, outputMap)
            } else {
                interp.run(audioBuf, outScores)
            }
            val loadMs = SystemClock.elapsedRealtime() - tLoad

            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(CHUNK_SAMPLES * 2)
            val bufBytes = maxOf(minBuf * 4, SAMPLE_RATE)

            val opened = openBestRecorder(bufBytes) ?: throw IllegalStateException("AudioRecord init failed")
            val initialRec = opened.first
            val srcName = opened.second
            audioRecord = initialRec
            initialRec.startRecording()

            val audioQueue = ArrayBlockingQueue<ShortArray>(64)
            val micResetFlag = AtomicBoolean(false)

            micWorker = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                var curRec = initialRec
                var zeroChunks = 0
                try {
                    while (alive.get()) {
                        val pcm = ShortArray(CHUNK_SAMPLES)
                        val n = curRec.read(pcm, 0, CHUNK_SAMPLES)
                        if (n <= 0) {
                            if (!alive.get()) break
                            Thread.sleep(5)
                            continue
                        }
                        var allZero = true
                        for (i in 0 until n) {
                            if (pcm[i].toInt() != 0) {
                                allZero = false
                                break
                            }
                        }
                        if (allZero) {
                            zeroChunks++
                            if (zeroChunks == 150) {
                                Log.w(TAG, "MIC_SILENCED (3s zero frames) - reopening AudioRecord")
                                runCatching { curRec.stop() }
                                runCatching { curRec.release() }
                                val reopened = openBestRecorder(bufBytes)
                                if (reopened != null) {
                                    curRec = reopened.first
                                    audioRecord = curRec
                                    curRec.startRecording()
                                    Log.i(TAG, "MIC_REOPENED src=${reopened.second}")
                                }
                                audioQueue.clear()
                                micResetFlag.set(true)
                                zeroChunks = 0
                            }
                            continue
                        }
                        zeroChunks = 0
                        val frame = if (n == CHUNK_SAMPLES) pcm else pcm.copyOf(n)
                    com.selfpatch.app.core.AutonomousCoreRuntime.feedMicFrame(applicationContext, frame)
                        if (!audioQueue.offer(frame)) {
                            audioQueue.poll()
                            audioQueue.offer(frame)
                        }
                    }
                } catch (_: InterruptedException) {
                } catch (e: Throwable) {
                    if (alive.get()) Log.e(TAG, "Mic reader error", e)
                } finally {
                    audioRecord = null
                    runCatching { curRec.stop() }
                    runCatching { curRec.release() }
                }
            }, "Tier0MicRead").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }

            Log.i(
                TAG,
                "CNN v1 ready in ${loadMs}ms (4T XNNPACK, vad=${VAD_END_MS}ms) | in0=[$in0Shape] inCnt=$inCount out=[${outShape.joinToString("x")}] | on=$idxOn off=$idxOff | src=$srcName",
            )
            status = "listening"
            updateNotification("Listening offline (CNN) - say 'on' / 'off'")
            notifyState()

            val ring = FloatArray(RING_SIZE)
            var totalSamples = 0L
            var noiseFloor = 0.008f
            var inSeg = false
            var tooLong = false
            var segStartSample = 0L
            var lastVoiceSample = 0L
            var lastVoiceWall = 0L
            var segPeak = 0f
            var lastHitTag = ""
            var lastHitAt = 0L

            val scratchSeg = FloatArray(WIN_SAMPLES)

            fun runPass(segLen: Int, shift: Int): FloatArray {
                audioBuf.rewind()
                val startOffset = ((WIN_SAMPLES - segLen) / 2 + shift).coerceIn(0, (WIN_SAMPLES - segLen).coerceAtLeast(0))
                var i = 0
                while (i < startOffset) {
                    audioBuf.putFloat(0f)
                    i++
                }
                var k = 0
                while (k < segLen && i < WIN_SAMPLES) {
                    audioBuf.putFloat(scratchSeg[k])
                    k++
                    i++
                }
                while (i < WIN_SAMPLES) {
                    audioBuf.putFloat(0f)
                    i++
                }
                audioBuf.rewind()
                if (inCount >= 2) {
                    srBuf.rewind()
                    interp.runForMultipleInputsOutputs(inputs2, outputMap)
                } else {
                    interp.run(audioBuf, outScores)
                }
                return outScores[0].copyOf()
            }

            fun pickDecision(scores: FloatArray): Triple<String, Float, String> {
                val pOn = scores[idxOn]
                val pOff = scores[idxOff]
                val pSil = if (idxSil >= 0) scores[idxSil] else 0f
                val pUnk = if (idxUnk >= 0) scores[idxUnk] else 0f
                var topIdx = 0
                var topVal = -1f
                var bestOtherCmd = 0f
                for (i in scores.indices) {
                    val v = scores[i]
                    if (v > topVal) {
                        topVal = v
                        topIdx = i
                    }
                    if (i != idxOn && i != idxOff && i != idxSil && i != idxUnk && v > bestOtherCmd) {
                        bestOtherCmd = v
                    }
                }
                val topLabel = labels.getOrElse(topIdx) { "c$topIdx" }
                val summary = String.format(
                    Locale.US,
                    "on=%.2f off=%.2f unk=%.2f sil=%.2f top=%s(%.2f)",
                    pOn, pOff, pUnk, pSil, topLabel, topVal,
                )
                if (pSil >= SIL_MAX) return Triple("", 0f, summary)
                if (pOn >= SCORE_MIN && pOn >= pOff * PAIR_MARGIN && pOn >= bestOtherCmd * OTHER_MARGIN && pOn >= pUnk * UNK_RATIO_MIN) {
                    return Triple("ON", pOn, summary)
                }
                if (pOff >= SCORE_MIN && pOff >= pOn * PAIR_MARGIN && pOff >= bestOtherCmd * OTHER_MARGIN && pOff >= pUnk * UNK_RATIO_MIN) {
                    return Triple("OFF", pOff, summary)
                }
                return Triple("", maxOf(pOn, pOff), summary)
            }

            while (alive.get()) {
                val pcm = try {
                    audioQueue.poll(100L, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                } ?: continue

                val now = SystemClock.elapsedRealtime()
                if (micResetFlag.getAndSet(false) || com.selfpatch.app.hephaestus.HephaestusSpeaker.shouldMuteMic()) {
                    inSeg = false
                    tooLong = false
                    continue
                }

                val n = pcm.size
                var peak = 0f
                for (i in 0 until n) {
                    val v = pcm[i] * (1.0f / 32768.0f)
                    ring[((totalSamples + i) and RING_MASK).toInt()] = v
                    val a = if (v < 0f) -v else v
                    if (a > peak) peak = a
                }
                totalSamples += n

                if (!inSeg) {
                    val startThresh = maxOf(0.022f, noiseFloor * 2.5f)
                    if (peak > startThresh) {
                        inSeg = true
                        tooLong = false
                        segStartSample = totalSamples - n
                        lastVoiceSample = totalSamples
                        lastVoiceWall = now
                        segPeak = peak
                    } else {
                        noiseFloor = (noiseFloor * 0.96f + peak * 0.04f).coerceIn(0.004f, 0.045f)
                    }
                    continue
                }

                val keepThresh = maxOf(0.008f, noiseFloor * 1.25f)
                if (peak > keepThresh) {
                    lastVoiceSample = totalSamples
                    lastVoiceWall = now
                    if (peak > segPeak) segPeak = peak
                }

                val activeMs = (lastVoiceSample - segStartSample) / 16L
                if (activeMs > MAX_WORD_MS) tooLong = true
                if (activeMs > FORCE_DROP_MS) {
                    inSeg = false
                    tooLong = false
                    noiseFloor = (noiseFloor * 0.6f + peak * 0.4f).coerceIn(0.004f, 0.05f)
                    Log.i(TAG, "CNN drop continuous ${activeMs}ms")
                    continue
                }

                if ((totalSamples - lastVoiceSample) >= VAD_END_MS * 16L) {
                    inSeg = false
                    val durMs = (lastVoiceSample - segStartSample) / 16L
                    if (tooLong || durMs < MIN_WORD_MS || segPeak < MIN_WORD_PEAK) {
                        if (tooLong) Log.i(TAG, "CNN long dur=${durMs}ms peak=${String.format(Locale.US, "%.3f", segPeak)} - ignored")
                        continue
                    }

                    val tInfer = SystemClock.elapsedRealtimeNanos()
                    val fromSample = maxOf(0L, segStartSample - PRE_PAD_SAMPLES)
                    val toSample = minOf(totalSamples, lastVoiceSample + POST_PAD_SAMPLES)
                    val rawLen = (toSample - fromSample).toInt().coerceIn(1, WIN_SAMPLES)
                    val scale = (TARGET_PEAK / segPeak.coerceAtLeast(0.015f)).coerceIn(0.55f, 6.0f)
                    for (i in 0 until rawLen) {
                        val s = ring[((fromSample + i) and RING_MASK).toInt()] * scale
                        scratchSeg[i] = s.coerceIn(-0.98f, 0.98f)
                    }

                    val s0 = runPass(rawLen, 0)
                    var (hit, conf, info) = pickDecision(s0)
                    var passes = 1

                    if (hit.isEmpty() || conf < FAST_ACCEPT) {
                        val sL = runPass(rawLen, -SHIFT_SAMPLES)
                        val sR = runPass(rawLen, SHIFT_SAMPLES)
                        passes = 3
                        val avg = FloatArray(numClasses) { idx -> (s0[idx] + sL[idx] + sR[idx]) / 3.0f }
                        val (hAvg, cAvg, iAvg) = pickDecision(avg)
                        if (hAvg.isNotEmpty() && (hit.isEmpty() || cAvg > conf)) {
                            hit = hAvg
                            conf = cAvg
                            info = iAvg
                        } else if (hit.isEmpty()) {
                            info = iAvg
                        }
                    }

                    val inferNs = SystemClock.elapsedRealtimeNanos() - tInfer
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && inferNs > 0L) {
                        runCatching { hintSession?.reportActualWorkDuration(inferNs) }
                    }
                    val inferUs = inferNs / 1000L
                    val lagMs = (SystemClock.elapsedRealtime() - lastVoiceWall).coerceAtLeast(0L)

                    Log.i(
                        TAG,
                        String.format(
                            Locale.US,
                            "CNN dur=%dms peak=%.3f cpu=%.1fms p%d | %s | hit=%s",
                            durMs,
                            segPeak,
                            inferUs / 1000.0,
                            passes,
                            info,
                            hit.ifEmpty { "none" },
                        ),
                    )

                    if (hit.isNotEmpty()) {
                        val nowAfter = SystemClock.elapsedRealtime()
                        val isDup = hit == lastHitTag && (nowAfter - lastHitAt) < 180L
                        if (!isDup) {
                            lastHitTag = hit
                            lastHitAt = nowAfter
                            dispatchKeywordAsync(hit, inferUs, lagMs, passes)
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Tier 0 CNN loop error", e)
            lastError = e.message ?: e.javaClass.simpleName
            status = "err"
            notifyState()
            stopSelf()
        } finally {
            alive.set(false)
            runCatching { audioRecord?.stop() }
            runCatching { micWorker?.join(500) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { hintSession?.close() }
            }
            runCatching { tflite?.close() }
        }
    }

    private fun openBestRecorder(bufBytes: Int): Pair<AudioRecord, String>? {
        openRecorder(MediaRecorder.AudioSource.VOICE_RECOGNITION, bufBytes)?.let { return it to "VOICE_RECOGNITION" }
        openRecorder(MediaRecorder.AudioSource.MIC, bufBytes)?.let { return it to "MIC" }
        return null
    }

    private fun openRecorder(source: Int, bufBytes: Int): AudioRecord? = runCatching {
        val r = AudioRecord(
            source,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufBytes,
        )
        if (r.state == AudioRecord.STATE_INITIALIZED) r else {
            r.release()
            null
        }
    }.getOrNull()

    private fun dispatchKeywordAsync(rawTag: String, decodeUs: Long, lagMs: Long, passes: Int) {
        val tag = rawTag.uppercase(Locale.US)
        val cpuStr = "${decodeUs / 1000}.${(decodeUs % 1000) / 100}ms"
        runCatching {
            torchExec.execute {
                val t0 = SystemClock.elapsedRealtime()
                val result = runCatching {
                    when (tag) {
                        "ON" -> com.selfpatch.app.core.AutonomousCoreRuntime.dispatchTier0Spell(applicationContext, "FLASH_ON")
                        "OFF" -> com.selfpatch.app.core.AutonomousCoreRuntime.dispatchTier0Spell(applicationContext, "FLASH_OFF")
                        else -> "Unknown: $tag"
                    }
                }.getOrElse { "ERR: ${it.message}" }
                val execMs = SystemClock.elapsedRealtime() - t0
                lastCommand = result
                lastExecMs = execMs
                Log.i(TAG, "TIER0 HIT [$tag] -> $result | lag=${lagMs}ms | cpu=$cpuStr | torch=${execMs}ms | p$passes")
                runCatching {
                    uiExec.execute {
                        vibrateTick()
                        updateNotification("Last: $result (lag ${lagMs}ms)")
                        notifyState()
                    }
                }
            }
        }
    }

    private fun vibrateTick() {
        runCatching {
            val v = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            } ?: return
            v.vibrate(VibrationEffect.createOneShot(18L, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    private fun acquireWakeLock() {
        runCatching {
            val pm = getSystemService(PowerManager::class.java) ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "extos:tier0_voice").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
            wakeLock = null
        }
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(CHANNEL_ID, "EXT OS Tier 0 Offline Voice", NotificationManager.IMPORTANCE_LOW).apply {
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(text: String): Notification {
        val openPi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopPi = PendingIntent.getService(
            this, 1, Intent(this, Tier0VoiceService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("EXT OS Tier 0 (Speech CNN)")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(0, "Stop", stopPi)
            .build()
    }

    private fun updateNotification(text: String) {
        runCatching {
            getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, buildNotification(text))
        }
    }
}