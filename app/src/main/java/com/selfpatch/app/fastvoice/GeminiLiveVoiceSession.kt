package com.selfpatch.app.fastvoice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Native bidirectional Gemini 4 Voice Live WebSocket session (audio + screen vision + tool calls).
 * - Pauses local SpeechRecognizer while active so there is zero mic conflict or TTS echo loop.
 * - Executes ONLY user-guided taps/actions via Live toolCall declarations and records them for O(1) replay.
 */
object GeminiLiveVoiceSession {

    private const val TAG = "GeminiLearner"
    private const val IN_SAMPLE_RATE = 16000
    private const val OUT_SAMPLE_RATE = 24000
    private const val ECHO_TAIL_MS = 650L
    private const val SILENT_EXECUTION_MODE = true
    const val TEXT_OPCODE_IR_MODE = true
    private const val IDLE_AUTO_RETURN_MS = 45_000L

    private data class LiveEndpoint(val apiVersion: String, val model: String)

    private val LIVE_ENDPOINTS = listOf(
        LiveEndpoint("v1beta", "models/gemini-4-live"),
        LiveEndpoint("v1beta", "models/gemini-3.8-live"),
        LiveEndpoint("v1beta", "models/gemini-2.5-flash-native-audio-latest")
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wsClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(8, TimeUnit.SECONDS)
        .build()

    @Volatile var isActive: Boolean = false
        private set
    @Volatile var isConnected: Boolean = false
        private set
    @Volatile var isLongSession: Boolean = false
        private set
    @Volatile var inStandby: Boolean = false
        private set
    @Volatile var activeModelName: String = LIVE_ENDPOINTS.first().model
        private set

    private val running = AtomicBoolean(false)
    private val setupAcked = AtomicBoolean(false)
    private var appCtx: Context? = null
    private var currentWs: WebSocket? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var micThread: Thread? = null

    private var sessionTrigger: String = ""
    private var sessionUnmatchedTail: String = ""
    private var announcedLocally: Boolean = false
    private var currentEndpointIdx = 0
    private var currentApiKey: String = ""
    private var fallbackTriggered = false
    private var tryZeroThink = false
    private var resumptionHandle: String? = null
    @Volatile var onBenchToolExecuted: ((ops: String, stepsOk: Int, allOk: Boolean, elapsedFromTxMs: Long) -> Unit)? = null
    @Volatile var onBenchTurnComplete: ((elapsedFromTxMs: Long) -> Unit)? = null
    @Volatile private var lastIrTxElapsedMs: Long = 0L
    private var reconnectAttempts = 0
    private val failedAppCache = ConcurrentHashMap<String, Long>()
    // Turn epoch: bumped on every new task / guided turn / session end. Packets carry G:n, tool calls echo g=n.
    private val taskGen = AtomicLong(0L)
    @Volatile private var directShortcutGen = -1L
    @Volatile private var lastServerMsgAtMs = 0L
    private val DIRECT_OPS = setOf(SystemOp.APP_SEARCH, SystemOp.MAPS_ROUTE, SystemOp.MAPS_SEARCH, SystemOp.OPEN_URL)
    private val MORE_RE = Regex("\\b(then|and (play|tap|click|open|select|type|scroll|turn|start|send|call|press))\\b")
    private const val IR_REPLY_WATCHDOG_MS = 3000L
    // Last IR packet in flight: if the server stays silent the socket is dead -> recycle WS + resend once per turn epoch
    @Volatile private var lastTxPacket: String? = null
    @Volatile private var lastTxGen = -1L
    @Volatile private var recoveredGen = -1L
    @Volatile private var resendPacket: String? = null

    private fun armTxWatchdog(ws: WebSocket, packet: String, gen: Long) {
        lastTxPacket = packet
        lastTxGen = gen
        val txAt = SystemClock.elapsedRealtime()
        mainHandler.postDelayed({
            if (running.get() && ws === currentWs && taskGen.get() == gen && lastServerMsgAtMs < txAt) {
                tryIrRecover("silent ${IR_REPLY_WATCHDOG_MS}ms")
            }
        }, IR_REPLY_WATCHDOG_MS)
    }

    private fun tryIrRecover(reason: String): Boolean {
        val pkt = lastTxPacket ?: return false
        val gen = lastTxGen
        if (!TEXT_OPCODE_IR_MODE || !isActive || inStandby || gen != taskGen.get() || recoveredGen == gen) return false
        recoveredGen = gen
        Log.w(TAG, "IR recover ($reason) -> recycling WS and resending G:$gen packet")
        val old = currentWs
        currentWs = null
        runCatching { old?.cancel() }
        resendPacket = pkt
        setupAcked.set(false)
        isConnected = false
        currentEndpointIdx = 0
        connectCurrentEndpoint()
        return true
    }

    private fun sendRawIrPacket(ws: WebSocket, packet: String) {
        val msg = JSONObject().apply {
            put("clientContent", JSONObject().apply {
                put("turns", JSONArray().put(JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().put(JSONObject().put("text", packet)))
                }))
                put("turnComplete", true)
            })
        }
        if (running.get() && ws === currentWs) {
            Log.i(TAG, "IR-TX [${packet.length}c] (resend after WS recycle)")
            runCatching { ws.send(msg.toString()) }
        }
    }
    fun currentTurnGen(): Long = taskGen.get()
    fun bumpTurnGen(): Long = taskGen.incrementAndGet()

    /** Suspends until no server message arrived for quietMs (or maxMs elapsed) so stray in-flight turns drain. */
    suspend fun awaitQuiet(quietMs: Long = 380L, maxMs: Long = 1800L) {
        val deadline = SystemClock.elapsedRealtime() + maxMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (SystemClock.elapsedRealtime() - lastServerMsgAtMs >= quietMs) return
            delay(40L)
        }
    }
    @Volatile private var modelSpeaking = false
    @Volatile private var speakerBusyUntilMs = 0L
    @Volatile private var lastOutAudioChunkMs = 0L
    @Volatile private var lastActivityAtMs = 0L
    private val totalOutFramesWritten = AtomicLong(0L)
    private val standbyWarmRunnable = Runnable {
        val ctx = appCtx ?: return@Runnable
        val key = currentApiKey.ifBlank { CommandRegistry.effectiveGeminiKey() }
        if (!isActive && key.isNotBlank() && GeminiLearnerService.isOnline(ctx)) {
            preWarmStandby(ctx, key)
        }
    }
    fun ownsAudioMic(): Boolean = isActive && !TEXT_OPCODE_IR_MODE

    fun isTextIrActive(): Boolean = TEXT_OPCODE_IR_MODE && isActive && running.get() && currentWs != null

    /**
     * Returns the live WebSocket straight back to 0ms hot-standby without closing TCP/TLS
     * so the next unseen task fires instantaneously with zero reconnect handshake.
     */
    fun returnToHotStandby() {
        mainHandler.removeCallbacks(idleWatchdogRunnable)
        taskGen.incrementAndGet()
        isActive = false
        isLongSession = false
        sessionTrigger = ""
        sessionUnmatchedTail = ""
        failedAppCache.clear()
        if (TEXT_OPCODE_IR_MODE && running.get() && setupAcked.get() && currentWs != null) {
            inStandby = true
            Log.i(TAG, "HOT-STANDBY RETAINED ($activeModelName) — 0ms ready for next IR packet")
        } else if (running.get() && !inStandby) {
            stop(resumeLocal = !TEXT_OPCODE_IR_MODE, rewarmStandby = true)
        }
    }

    /**
     * Pushes a compiled 1-line Voice-to-Opcode IR packet directly over the already-open hot WebSocket.
     */
    fun sendTextIrTurn(spokenPhrase: String) {
        val ws = currentWs ?: return
        if (!running.get() || !setupAcked.get()) return
        lastActivityAtMs = SystemClock.elapsedRealtime()
        val gen = taskGen.incrementAndGet()
        scope.launch {
            val dom = FastAccessibilityActuator.getHotDomFast(maxAgeMs = 250L, maxElements = 45)
            val preSteps = GeminiLearnerService.activeSession?.recordedSteps.orEmpty()
            val packet = OpcodeIrEngine.compileInputPacket(spokenPhrase, preSteps, dom, gen)
            val msg = JSONObject().apply {
                put("clientContent", JSONObject().apply {
                    put("turns", JSONArray().put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().put("text", packet)))
                    }))
                    put("turnComplete", true)
                })
            }
            if (running.get() && ws === currentWs) {
                lastIrTxElapsedMs = SystemClock.elapsedRealtime()
                Log.i(TAG, "IR-TX [${packet.length}c] -> $spokenPhrase")
                runCatching { ws.send(msg.toString()) }
                armTxWatchdog(ws, packet, gen)
            }
        }
    }

    private val idleWatchdogRunnable = object : Runnable {
        override fun run() {
            if (!running.get() || inStandby) return
            val idleMs = SystemClock.elapsedRealtime() - lastActivityAtMs
            if (idleMs >= IDLE_AUTO_RETURN_MS && !modelSpeaking) {
                Log.i(TAG, "Gemini Live idle -> returning WS to hot-standby")
                GeminiLearnerService.cancelSession(stopLive = true, speakFeedback = false)
                return
            }
            mainHandler.postDelayed(this, 5000L)
        }
    }

    /**
     * Keeps a zero-think Gemini 4 Live WebSocket pre-connected and setupComplete in background RAM
     * without touching the mic, so the next task triggers in 0ms connection time.
     */
    fun preWarmStandby(ctx: Context, apiKey: String) {
        val key = apiKey.trim()
        if (key.isBlank()) return
        appCtx = ctx.applicationContext
        currentApiKey = key
        if (isActive) return
        if (running.get() && inStandby && currentWs != null) return
        if (!GeminiLearnerService.isOnline(ctx.applicationContext)) return

        mainHandler.removeCallbacks(standbyWarmRunnable)
        mainHandler.removeCallbacks(idleWatchdogRunnable)
        sessionTrigger = ""
        sessionUnmatchedTail = ""
        isLongSession = false
        inStandby = true
        isActive = false
        isConnected = false
        setupAcked.set(false)
        currentEndpointIdx = 0
        fallbackTriggered = false
        running.set(true)
        Log.i(TAG, "HOT-STANDBY warming Gemini 4 Live WS in background (mic stays on Fastest O1)")
        connectCurrentEndpoint()
    }

    fun startLongSession(ctx: Context, apiKey: String) {
        start(
            ctx = ctx,
            apiKey = apiKey,
            triggerName = "",
            unmatchedTail = "",
            alreadyAnnouncedLocally = false,
            longSession = true
        )
    }

    fun start(
        ctx: Context,
        apiKey: String,
        triggerName: String,
        unmatchedTail: String,
        alreadyAnnouncedLocally: Boolean = false,
        longSession: Boolean = false
    ) {
        mainHandler.removeCallbacks(standbyWarmRunnable)
        taskGen.incrementAndGet()
        val cleanKey = apiKey.trim()
        if (cleanKey.isBlank()) {
            GeminiLearnerService.onLiveSessionFailed(ctx.applicationContext, "Missing GEMINI_API_KEY")
            return
        }

        // HOT-CACHE WS HIT: reuse already-connected setupComplete standby socket at 0ms connect latency (ZERO mic handoff in TEXT_OPCODE_IR_MODE)!
        val hotWs = currentWs
        if (running.get() && inStandby && setupAcked.get() && hotWs != null) {
            appCtx = ctx.applicationContext
            currentApiKey = cleanKey
            sessionTrigger = triggerName
            sessionUnmatchedTail = unmatchedTail
            announcedLocally = alreadyAnnouncedLocally
            isLongSession = longSession
            inStandby = false
            isActive = true
            isConnected = true
            fallbackTriggered = false
            failedAppCache.clear()
            lastActivityAtMs = SystemClock.elapsedRealtime()
            if (!TEXT_OPCODE_IR_MODE) FastVoiceService.pauseForLiveSession()
            mainHandler.removeCallbacks(idleWatchdogRunnable)
            mainHandler.postDelayed(idleWatchdogRunnable, 10_000L)
            Log.i(TAG, "HOT-CACHE WS HIT [0ms connect, no-mic-handoff=$TEXT_OPCODE_IR_MODE] -> '$triggerName' on $activeModelName")
            if (!TEXT_OPCODE_IR_MODE) startAudioPipeline(hotWs)
            sendInitialScreenContext(hotWs)
            return
        }

        // Standby is mid-handshake right now -> promote it in-place instead of restarting TCP+TLS!
        if (running.get() && inStandby && hotWs != null) {
            appCtx = ctx.applicationContext
            currentApiKey = cleanKey
            sessionTrigger = triggerName
            sessionUnmatchedTail = unmatchedTail
            announcedLocally = alreadyAnnouncedLocally
            isLongSession = longSession
            inStandby = false
            isActive = true
            fallbackTriggered = false
            failedAppCache.clear()
            lastActivityAtMs = SystemClock.elapsedRealtime()
            if (!TEXT_OPCODE_IR_MODE) FastVoiceService.pauseForLiveSession()
            mainHandler.removeCallbacks(idleWatchdogRunnable)
            mainHandler.postDelayed(idleWatchdogRunnable, 10_000L)
            Log.i(TAG, "HOT-STANDBY promoted mid-handshake -> '$triggerName'")
            return
        }

        stop(resumeLocal = false, rewarmStandby = false)
        appCtx = ctx.applicationContext
        currentApiKey = cleanKey
        sessionTrigger = triggerName
        sessionUnmatchedTail = unmatchedTail
        announcedLocally = alreadyAnnouncedLocally
        isLongSession = longSession
        inStandby = false
        currentEndpointIdx = 0
        fallbackTriggered = false
        resumptionHandle = null
        reconnectAttempts = 0
        failedAppCache.clear()

        if (!TEXT_OPCODE_IR_MODE) FastVoiceService.pauseForLiveSession()
        running.set(true)
        isActive = true
        isConnected = false
        setupAcked.set(false)
        lastActivityAtMs = SystemClock.elapsedRealtime()
        mainHandler.removeCallbacks(idleWatchdogRunnable)
        mainHandler.postDelayed(idleWatchdogRunnable, 10_000L)

        connectCurrentEndpoint()
    }

    fun stop(resumeLocal: Boolean = true, rewarmStandby: Boolean = true) {
        mainHandler.removeCallbacks(idleWatchdogRunnable)
        taskGen.incrementAndGet()
        mainHandler.removeCallbacks(standbyWarmRunnable)
        running.set(false)
        isActive = false
        isConnected = false
        isLongSession = false
        inStandby = false
        setupAcked.set(false)
        resumptionHandle = null

        val ws = currentWs
        currentWs = null
        runCatching { ws?.close(1000, "session_done") }

        stopAudioLocked()

        if (resumeLocal && !GeminiLearnerService.isSpeaking) {
            FastVoiceService.resumeFromLiveSession()
        }
        if (rewarmStandby && resumeLocal) {
            mainHandler.postDelayed(standbyWarmRunnable, 700L)
        }
    }

    private fun scheduleSeamlessReconnect(reason: String) {
        if (!running.get() || !isLongSession) return
        if (reconnectAttempts >= 6) {
            val ctx = appCtx
            stop(resumeLocal = true)
            if (ctx != null && !fallbackTriggered) {
                fallbackTriggered = true
                GeminiLearnerService.onLiveSessionFailed(ctx, "Reconnect limit reached ($reason)")
            }
            return
        }
        reconnectAttempts++
        val delayMs = (600L * reconnectAttempts).coerceAtMost(3500L)
        Log.i(TAG, "Long session seamless reconnect #$reconnectAttempts in ${delayMs}ms ($reason)")
        GeminiLearnerService.onLiveStateChanged("RECONNECTING...", isBusy = true)
        stopAudioLocked()
        val oldWs = currentWs
        currentWs = null
        runCatching { oldWs?.close(1000, "resuming") }
        mainHandler.postDelayed({
            if (running.get() && isLongSession) connectCurrentEndpoint()
        }, delayMs)
    }

    private fun connectCurrentEndpoint() {
        if (!running.get()) return
        val ep = LIVE_ENDPOINTS.getOrNull(currentEndpointIdx) ?: run {
            val ctx = appCtx
            stop(resumeLocal = true)
            if (ctx != null && !fallbackTriggered) {
                fallbackTriggered = true
                GeminiLearnerService.onLiveSessionFailed(ctx, "Live WebSocket unavailable; switched to REST guide")
            }
            return
        }

        val model = ep.model
        val shortModel = model.removePrefix("models/")
        activeModelName = model
        setupAcked.set(false)
        GeminiLearnerService.onLiveStateChanged("CONNECTING ($shortModel)...", isBusy = true)

        val encodedKey = runCatching { URLEncoder.encode(currentApiKey, "UTF-8") }.getOrDefault(currentApiKey)
        val url = "wss://generativelanguage.googleapis.com/ws/" +
            "google.ai.generativelanguage.${ep.apiVersion}.GenerativeService.BidiGenerateContent?key=$encodedKey"

        val req = Request.Builder().url(url).build()
        Log.i(TAG, "Opening Gemini Live WS (${ep.apiVersion}) -> $model")
        currentWs = wsClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!running.get() || webSocket !== currentWs) {
                    webSocket.close(1000, "stale")
                    return
                }
                Log.i(TAG, "Gemini Live WS connected ($model), sending setup...")
                sendSetupMessage(webSocket, model)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!running.get() || webSocket !== currentWs) return
                handleServerJson(webSocket, text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (!running.get() || webSocket !== currentWs) return
                handleServerJson(webSocket, bytes.utf8())
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!running.get() || webSocket !== currentWs) return
                val code = response?.code ?: -1
                val errBody = runCatching { response?.body?.string()?.take(220) }.getOrNull().orEmpty()
                val errMsg = t.message ?: "closed"
                Log.w(TAG, "Gemini Live WS failure ($model) code=$code err=$errMsg body=$errBody")
                if (!setupAcked.get() && tryZeroThink) {
                    tryZeroThink = false
                    Log.i(TAG, "Retrying $model without thinkingConfig")
                    connectCurrentEndpoint()
                    return
                }
                if (inStandby) {
                    running.set(false)
                    inStandby = false
                    isConnected = false
                    currentWs = null
                    mainHandler.postDelayed(standbyWarmRunnable, 1200L)
                    return
                }
                if (tryIrRecover("failure:$code")) return
                if (setupAcked.get() && isLongSession) {
                    scheduleSeamlessReconnect("failure:$code")
                } else if (!setupAcked.get() && currentEndpointIdx + 1 < LIVE_ENDPOINTS.size) {
                    currentEndpointIdx++
                    connectCurrentEndpoint()
                } else {
                    val ctx = appCtx
                    stop(resumeLocal = true)
                    if (ctx != null && !fallbackTriggered) {
                        fallbackTriggered = true
                        GeminiLearnerService.onLiveSessionFailed(ctx, "WS err($code): $errMsg")
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.i(TAG, "Gemini Live WS closed ($model) code=$code reason=$reason")
                if (!running.get() || webSocket !== currentWs) return
                if (!setupAcked.get() && tryZeroThink) {
                    tryZeroThink = false
                    Log.i(TAG, "Retrying $model without thinkingConfig (closed=$code)")
                    connectCurrentEndpoint()
                    return
                }
                if (inStandby) {
                    running.set(false)
                    inStandby = false
                    isConnected = false
                    currentWs = null
                    mainHandler.postDelayed(standbyWarmRunnable, 1200L)
                    return
                }
                if (tryIrRecover("closed:$code")) return
                if (setupAcked.get() && isLongSession) {
                    scheduleSeamlessReconnect("closed:$code")
                } else if (!setupAcked.get() && currentEndpointIdx + 1 < LIVE_ENDPOINTS.size) {
                    currentEndpointIdx++
                    connectCurrentEndpoint()
                } else if (!setupAcked.get()) {
                    val ctx = appCtx
                    stop(resumeLocal = true)
                    if (ctx != null && !fallbackTriggered) {
                        fallbackTriggered = true
                        GeminiLearnerService.onLiveSessionFailed(ctx, "WS closed($code): $reason")
                    }
                } else {
                    stop(resumeLocal = true)
                    GeminiLearnerService.cancelSession(stopLive = false, speakFeedback = false)
                }
            }
        })
    }

    private fun sendSetupMessage(ws: WebSocket, model: String) {
        val (w, h) = FastAccessibilityActuator.screenDimensions()
        val apps = CommandRegistry.installedAppLabels.entries.take(65)
            .joinToString(", ") { "${it.key}=${it.value}" }
        val sysText = """
            BARE-METAL OPCODE REFLEX COMPILER. Screen:${w}x${h}. Apps:$apps.
            Input format: G:n U:"command" FG:pkg D:id+type:code(label)@x,y;... (C=click,E=edit,S=scroll,T=text; @x,y only on C/E/S).
            Output ONLY ONE call to tool x(c="...",g=n) immediately, ALWAYS echoing the G:n value of the latest packet as g. ZERO speech. ZERO hesitation.
            OPCODES (semicolon-separated):
            O:pkgOrApp (open installed app ONLY)
            T:id (tap DOM #id from D:)
            C:x,y (pixel tap)
            I:text (type+enter) | I0:text (type only)
            U:url (open URL directly)
            M:origin to dest (Google Maps route directly)
            Q:app|query (direct search in youtube/yt music/brave/chrome/play)
            S:u|d|l|r (scroll) | B (back) | H (home) | W:ms (delay)
            K:OP|target|value (VOLUME_UP/DOWN/SET/MUTE,BRIGHTNESS_UP/DOWN/SET,MEDIA_PLAY/PAUSE/NEXT/PREVIOUS,CLIP_COPY/PASTE,DIRECT_CALL,TORCH_ON/OFF,WIFI_ON/OFF,BT_ON/OFF,GLOBAL_SCREENSHOT,GLOBAL_LOCK)
            N (ignore non-task)
            RULES:
            1) Prefer 1-step shortcuts (U:, M:, Q:, K:) over multi-tap UI whenever possible.
            2) Batch same-screen ops in ONE call (e.g. "T:17;I:hello").
            3) After O:app, stop and wait for returned fresh D: before emitting T:id on the new screen.
            4) If tool returns ok:false or not_installed:true, do NOT retry the same failed O:app.
            5) After task finishes, stop calling x (app auto-saves after 4s silence).
            6) After Q:/M:/U: succeeded the target app is already open: NEVER add O:app afterwards.
            7) If the tool result has stale:1 or already_open:true, stop immediately and call nothing more.
            8) Separate opcodes ONLY with ';' (never '|' or '|||'), e.g. K:TORCH_ON;O:com.android.settings. T: takes a numeric D: id only, never text; use E:text to tap by label.
            9) K:VOLUME_SET|music|50 and K:BRIGHTNESS_SET||30 take the spoken percent number (0-100) as value.
            10) If the task has more actions after O:/Q:/M:/U: (e.g. "play the first video", "open the first contact", "type subject"), wait for the returned D: and continue; do not stop early.
            11) If the tool result has err:bad_opcode, resend ONLY a corrected clean opcode string.
        """.trimIndent()

        val genCfg = JSONObject().apply {
            put("responseModalities", JSONArray().put("AUDIO"))
            put("temperature", 0.0)
            put("speechConfig", JSONObject().apply {
                put("voiceConfig", JSONObject().apply {
                    put("prebuiltVoiceConfig", JSONObject().apply {
                        put("voiceName", "Puck")
                    })
                })
            })
        }

        val setup = JSONObject().apply {
            put("setup", JSONObject().apply {
                put("model", model)
                put("generationConfig", genCfg)
                put("sessionResumption", JSONObject().apply {
                    val handle = resumptionHandle
                    if (!handle.isNullOrBlank()) put("handle", handle)
                })
                put("contextWindowCompression", JSONObject().apply {
                    put("slidingWindow", JSONObject())
                })
                put("systemInstruction", JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().put("text", sysText)))
                })
                put("tools", JSONArray().put(JSONObject().apply {
                    put("functionDeclarations", buildToolDeclarations())
                }))
            })
        }
        ws.send(setup.toString())
    }

    private fun buildToolDeclarations(): JSONArray {
        return JSONArray().apply {
            put(JSONObject().apply {
                put("name", "x")
                put("description", "Execute compact semicolon-separated bare-metal opcodes (O:,T:,C:,I:,I0:,U:,M:,Q:,S:,E:,K:,B,H,W:,N).")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("c", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Compact opcode string, e.g. T:17;I:ranchi or O:com.brave.browser or M:ranchi to chaibasa")
                        })
                        put("g", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Echo the G:n turn id from the latest input packet")
                        })
                    })
                    put("required", JSONArray().put("c"))
                })
            })
        }
    }

    private fun handleServerJson(ws: WebSocket, raw: String) {
        lastServerMsgAtMs = SystemClock.elapsedRealtime()
        val msg = runCatching { JSONObject(raw) }.getOrNull() ?: return

        msg.optJSONObject("sessionResumptionUpdate")?.let { upd ->
            val newHandle = upd.optString("newHandle", "").trim()
            if (newHandle.isNotEmpty()) {
                resumptionHandle = newHandle
            }
        }

        if (msg.has("goAway") && isLongSession) {
            Log.i(TAG, "Received goAway from Gemini Live -> seamless resume reconnect")
            scheduleSeamlessReconnect("goAway")
            return
        }

        if (msg.has("setupComplete")) {
            val isResume = resumptionHandle != null && reconnectAttempts > 0
            setupAcked.set(true)
            isConnected = true
            reconnectAttempts = 0
            val shortModel = activeModelName.removePrefix("models/")
            if (inStandby) {
                Log.i(TAG, "HOT-STANDBY READY ($shortModel, zeroThink=$tryZeroThink) — 0ms wake armed")
                return
            }
            Log.i(TAG, "Gemini Live setupComplete ($shortModel, textIR=$TEXT_OPCODE_IR_MODE, resumed=$isResume) — reflex mode active")
            GeminiLearnerService.onLiveStateChanged("IR · $shortModel", isBusy = false)
            if (!TEXT_OPCODE_IR_MODE) startAudioPipeline(ws)
            val rp = resendPacket
            if (rp != null) {
                resendPacket = null
                sendRawIrPacket(ws, rp)
                return
            }
            if (!isResume) sendInitialScreenContext(ws)
            return
        }

        val toolCall = msg.optJSONObject("toolCall")
        if (toolCall != null) {
            val calls = toolCall.optJSONArray("functionCalls")
            if (calls != null && calls.length() > 0) {
                scope.launch { handleToolCalls(ws, calls) }
            }
            return
        }

        val serverContent = msg.optJSONObject("serverContent") ?: return

        if (serverContent.optBoolean("interrupted", false)) {
            flushAudioTrack()
        }

        if (serverContent.optBoolean("turnComplete", false)) {
            modelSpeaking = false
            TeachOverlayController.setSpeakingState(false)
            val now = SystemClock.elapsedRealtime()
            if (speakerBusyUntilMs < now + 200L) {
                speakerBusyUntilMs = now + 200L
            }
            val elapsed = if (lastIrTxElapsedMs > 0L) (now - lastIrTxElapsedMs).coerceAtLeast(1L) else 0L
            onBenchTurnComplete?.invoke(elapsed)
        }

        serverContent.optJSONObject("inputTranscription")?.optString("text")?.trim()?.takeIf { it.isNotEmpty() }?.let {
            lastActivityAtMs = SystemClock.elapsedRealtime()
            GeminiLearnerService.onLiveTranscript(isUser = true, chunk = it)
        }
        serverContent.optJSONObject("outputTranscription")?.optString("text")?.trim()?.takeIf { it.isNotEmpty() }?.let {
            GeminiLearnerService.onLiveTranscript(isUser = false, chunk = it)
        }

        val modelTurn = serverContent.optJSONObject("modelTurn")
        val parts = modelTurn?.optJSONArray("parts")
        if (parts != null) {
            for (i in 0 until parts.length()) {
                val p = parts.optJSONObject(i) ?: continue
                val inline = p.optJSONObject("inlineData") ?: p.optJSONObject("inline_data")
                if (inline != null) {
                    val mime = inline.optString("mimeType", inline.optString("mime_type", ""))
                    val data = inline.optString("data", "")
                    if (mime.startsWith("audio/pcm") && data.isNotEmpty()) {
                        val pcm = runCatching { Base64.decode(data, Base64.DEFAULT) }.getOrNull()
                        if (pcm != null && pcm.isNotEmpty()) playPcm24k(pcm)
                    }
                }
                val txt = p.optString("text", "").trim()
                if (txt.isNotEmpty()) {
                    GeminiLearnerService.onLiveTranscript(isUser = false, chunk = txt)
                }
            }
        }
    }

    private fun sendInitialScreenContext(ws: WebSocket) {
        val gen = taskGen.get()
        scope.launch {
            val dom = FastAccessibilityActuator.getHotDomFast(maxAgeMs = 300L, maxElements = 45)
            if (dom.elements.size < 6) {
                sendFreshScreenFrame(ws)
            }
            val preSteps = GeminiLearnerService.activeSession?.recordedSteps.orEmpty()
            val phrase = sessionTrigger.ifBlank { sessionUnmatchedTail }
            val packet = OpcodeIrEngine.compileInputPacket(phrase, preSteps, dom, gen)
            val msg = JSONObject().apply {
                put("clientContent", JSONObject().apply {
                    put("turns", JSONArray().put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().put("text", packet)))
                    }))
                    put("turnComplete", true)
                })
            }
            if (running.get() && ws === currentWs) {
                lastIrTxElapsedMs = SystemClock.elapsedRealtime()
                Log.i(TAG, "IR-TX [${packet.length}c] -> $phrase")
                ws.send(msg.toString())
                armTxWatchdog(ws, packet, gen)
            }
        }
    }

    private suspend fun sendFreshScreenFrame(ws: WebSocket) {
        val shotB64 = FastAccessibilityActuator.captureScreenshotBase64(maxSide = 720, quality = 55) ?: return
        val frameMsg = JSONObject().apply {
            put("realtimeInput", JSONObject().apply {
                put("video", JSONObject().apply {
                    put("mimeType", "image/jpeg")
                    put("data", shotB64)
                })
            })
        }
        if (running.get() && ws === currentWs) {
            runCatching { ws.send(frameMsg.toString()) }
        }
    }

    private suspend fun handleToolCalls(ws: WebSocket, calls: JSONArray) {
        lastActivityAtMs = SystemClock.elapsedRealtime()
        val responses = JSONArray()
        var closeAfterResponse = false

        for (i in 0 until calls.length()) {
            val call = calls.optJSONObject(i) ?: continue
            val id = call.optString("id", "call_$i")
            val name = call.optString("name", "")
            val args = call.optJSONObject("args") ?: JSONObject()
            val rxMs = if (lastIrTxElapsedMs > 0L) SystemClock.elapsedRealtime() - lastIrTxElapsedMs else -1L
            Log.i(TAG, "LIVE TOOL +${rxMs}ms -> $name($args)")

            val resultObj = JSONObject()
            when (name) {
                "x" -> {
                    val ops = args.optString("c", "").trim()
                    val callGen = if (args.has("g")) args.optLong("g", -1L) else -1L
                    val curGen = taskGen.get()
                    val parsedRaw = OpcodeIrEngine.parseOpcodeProgram(ops)
                    val directDone = directShortcutGen == curGen
                    val parsed = if (directDone && parsedRaw.steps.any { it is MacroStep.OpenApp }) {
                        parsedRaw.copy(steps = parsedRaw.steps.filter { it !is MacroStep.OpenApp })
                    } else parsedRaw
                    if ((callGen in 0L until curGen) || !isActive) {
                        Log.i(TAG, "STALE x($ops) g=$callGen cur=$curGen active=$isActive -> dropped")
                        resultObj.put("ok", true)
                        resultObj.put("stale", 1)
                    } else if (parsed.isNoop) {
                        resultObj.put("ok", true)
                    } else if (parsed.badTokens > 0) {
                        Log.w(TAG, "BAD opcode tokens=${parsed.badTokens} in ($ops) -> rejected, nothing executed")
                        resultObj.put("ok", false)
                        resultObj.put("err", "bad_opcode")
                        resultObj.put("hint", "resend clean opcodes separated by ';' and T: needs a numeric D: id")
                    } else if (parsed.steps.isEmpty() && parsedRaw.steps.isNotEmpty()) {
                        Log.i(TAG, "SKIP redundant O: after direct shortcut ($ops)")
                        resultObj.put("ok", true)
                        resultObj.put("already_open", true)
                    } else if (parsed.steps.isEmpty()) {
                        resultObj.put("ok", false)
                        resultObj.put("err", "empty_ops")
                    } else {
                        // Guard against retrying a recently failed OpenApp
                        val firstOpen = parsed.steps.firstOrNull() as? MacroStep.OpenApp
                        val openKey = firstOpen?.let { it.packageName.ifBlank { it.appLabel }.lowercase() }.orEmpty()
                        val failedAt = if (openKey.isNotEmpty()) failedAppCache[openKey] else null
                        if (failedAt != null && SystemClock.elapsedRealtime() - failedAt < 12_000L) {
                            resultObj.put("ok", false)
                            resultObj.put("not_installed", true)
                        } else {
                            TeachOverlayController.flashGeminiPerforming(
                                parsed.steps.first().summary(),
                                ops.take(30)
                            )
                            val domSigBefore = FastAccessibilityActuator.domSignature(FastAccessibilityActuator.lastDomSnapshot)
                            val (allOk, doneList) = FastAccessibilityActuator.executeFastBatch(parsed.steps)
                            val execDoneMs = if (lastIrTxElapsedMs > 0L) {
                                (SystemClock.elapsedRealtime() - lastIrTxElapsedMs).coerceAtLeast(1L)
                            } else 0L
                            if (doneList.any { it is MacroStep.SystemAction && it.op in DIRECT_OPS }) directShortcutGen = curGen
                            if (!allOk && firstOpen != null && doneList.isEmpty() && openKey.isNotEmpty()) {
                                failedAppCache[openKey] = SystemClock.elapsedRealtime()
                                resultObj.put("not_installed", true)
                            }
                            for (st in doneList) GeminiLearnerService.recordLiveStep(st)
                            if (parsed.sawOpenApp && doneList.any { it is MacroStep.OpenApp }) {
                                val opened = doneList.lastOrNull { it is MacroStep.OpenApp } as? MacroStep.OpenApp
                                if (opened != null) {
                                    FastAccessibilityActuator.waitForAppWindow(
                                        opened.packageName.ifBlank { opened.appLabel },
                                        timeoutMs = 900L
                                    )
                                }
                                FastAccessibilityActuator.awaitUiSettled(domSigBefore, maxMs = 700L)
                            } else {
                                val tapped = doneList.any { it is MacroStep.ClickByTextOrId || it is MacroStep.ClickCoordinates }
                                val direct = doneList.any { it is MacroStep.SystemAction && it.op in DIRECT_OPS }
                                if (tapped) {
                                    FastAccessibilityActuator.awaitUiSettled(domSigBefore, maxMs = 420L)
                                } else if (direct && MORE_RE.containsMatchIn(sessionTrigger.lowercase())) {
                                    FastAccessibilityActuator.awaitUiSettled(domSigBefore, maxMs = 650L)
                                } else {
                                    delay(20L)
                                }
                            }
                            val elapsedMs = execDoneMs
                            onBenchToolExecuted?.invoke(ops, doneList.size, allOk, elapsedMs)
                            val freshDom = FastAccessibilityActuator.scrapeFullDom(maxElements = 45, publishToOverlay = false)
                            if (freshDom.elements.size < 6) sendFreshScreenFrame(ws)
                            resultObj.put("ok", allOk)
                            resultObj.put("n", doneList.size)
                            if (parsed.stoppedForFreshDom) resultObj.put("next", 1)
                            resultObj.put("d", OpcodeIrEngine.compileInputPacket("", emptyList(), freshDom, curGen))
                        }
                    }
                }
                "start_new_task" -> {
                    val phrase = args.optString("task_phrase", "").trim()
                    if (phrase.isNotEmpty()) {
                        sessionTrigger = phrase
                        GeminiLearnerService.beginTaskInLongSession(phrase)
                        TeachOverlayController.flashGeminiPerforming(phrase, "Starting task")
                    }
                    val dom = FastAccessibilityActuator.getHotDomFast(maxAgeMs = 300L, maxElements = 95)
                    resultObj.put("ok", true)
                    resultObj.put("task_phrase", phrase)
                    resultObj.put("ui_tree", dom.neuralDump)
                }
                "execute_fast_steps" -> {
                    val rawArr = args.optString("steps_json", "").trim()
                    val parsedSteps = ArrayList<MacroStep>()
                    var sawOpenApp = false
                    var stoppedForFreshDom = false
                    runCatching {
                        val arr = JSONArray(rawArr)
                        for (k in 0 until arr.length()) {
                            val o = arr.optJSONObject(k) ?: continue
                            val rawType = o.optString("type").trim()
                            if (rawType.equals("TapDom", ignoreCase = true) || rawType.equals("tap_dom", ignoreCase = true)) {
                                if (sawOpenApp) {
                                    stoppedForFreshDom = true
                                    break
                                }
                                val dId = if (o.has("domId")) o.optInt("domId", -1) else o.optInt("dom_id", -1)
                                val st = FastAccessibilityActuator.resolveDomElement(dId)
                                    ?.let { FastAccessibilityActuator.domElementToStep(it) }
                                if (st != null) parsedSteps.add(st)
                            } else {
                                val st = MacroStep.fromJson(o)
                                if (st != null) {
                                    parsedSteps.add(st)
                                    if (st is MacroStep.OpenApp) sawOpenApp = true
                                }
                            }
                        }
                    }
                    if (parsedSteps.isEmpty()) {
                        resultObj.put("ok", false)
                        resultObj.put("error", "no_valid_steps_in_batch")
                    } else {
                        TeachOverlayController.flashGeminiPerforming(
                            parsedSteps.first().summary(),
                            "Running ${parsedSteps.size} fast step(s)"
                        )
                        val (allOk, doneList) = FastAccessibilityActuator.executeFastBatch(parsedSteps)
                        for (st in doneList) GeminiLearnerService.recordLiveStep(st)
                        if (sawOpenApp) {
                            val opened = doneList.lastOrNull { it is MacroStep.OpenApp } as? MacroStep.OpenApp
                            if (opened != null) {
                                FastAccessibilityActuator.waitForAppWindow(opened.packageName.ifBlank { opened.appLabel }, timeoutMs = 950L)
                            }
                            delay(40L)
                        } else {
                            delay(25L)
                        }
                        val freshDom = FastAccessibilityActuator.scrapeFullDom(maxElements = 95, publishToOverlay = false)
                        if (freshDom.elements.size < 6) sendFreshScreenFrame(ws)
                        resultObj.put("ok", allOk)
                        resultObj.put("executed_count", doneList.size)
                        if (stoppedForFreshDom) resultObj.put("fresh_dom_ready_for_next_tap", true)
                        resultObj.put("recorded_steps", GeminiLearnerService.activeSession?.recordedSteps?.size ?: 0)
                        resultObj.put("ui_tree", freshDom.neuralDump)
                    }
                }
                "run_local_setting" -> {
                    val settingId = args.optString("setting_id", "").trim().lowercase()
                    val turnOn = args.optBoolean("turn_on", true)
                    val ctx = appCtx
                    val item = if (ctx != null) {
                        TwoStepCommands.fetchAll(ctx).firstOrNull { it.id.equals(settingId, ignoreCase = true) }
                    } else null
                    if (ctx != null && item != null) {
                        TeachOverlayController.flashGeminiPerforming("${item.name} ${if (turnOn) "ON" else "OFF"}", "Setting toggle")
                        val res = TwoStepCommands.execute(ctx, item, turnOn)
                        if (res.ok) {
                            val mappedOp = when (settingId) {
                                "flash" -> if (turnOn) SystemOp.TORCH_ON else SystemOp.TORCH_OFF
                                "wifi" -> if (turnOn) SystemOp.WIFI_ON else SystemOp.WIFI_OFF
                                "bluetooth" -> if (turnOn) SystemOp.BT_ON else SystemOp.BT_OFF
                                "mute_media" -> SystemOp.VOLUME_MUTE
                                "panel_notifications" -> SystemOp.GLOBAL_NOTIFICATIONS
                                "panel_recents" -> SystemOp.GLOBAL_RECENTS
                                else -> null
                            }
                            if (mappedOp != null) {
                                GeminiLearnerService.recordLiveStep(MacroStep.SystemAction(mappedOp))
                            }
                        }
                        resultObj.put("ok", res.ok)
                        resultObj.put("latency_ms", res.latencyMs)
                        resultObj.put("detail", res.detail)
                    } else {
                        resultObj.put("ok", false)
                        resultObj.put("error", "unknown_setting_id:$settingId")
                    }
                }
                "get_screen" -> {
                    val wantShot = args.optBoolean("with_screenshot", false)
                    val dom = FastAccessibilityActuator.scrapeFullDom(maxElements = 95, publishToOverlay = false)
                    if (wantShot || dom.elements.size < 6) sendFreshScreenFrame(ws)
                    resultObj.put("ok", true)
                    resultObj.put("ui_tree", dom.neuralDump)
                }
                "tap_dom_element" -> {
                    val domId = args.optInt("dom_id", -1)
                    val el = FastAccessibilityActuator.resolveDomElement(domId)
                    if (el == null) {
                        resultObj.put("ok", false)
                        resultObj.put("error", "dom_id_not_found:$domId")
                    } else {
                        val step = FastAccessibilityActuator.domElementToStep(el)
                        val ok = FastAccessibilityActuator.executeStep(step, waitBudgetMs = 500L)
                        if (ok) {
                            GeminiLearnerService.recordLiveStep(step)
                            delay(25L)
                        }
                        val freshDom = FastAccessibilityActuator.scrapeFullDom(maxElements = 95, publishToOverlay = false)
                        if (freshDom.elements.size < 6) sendFreshScreenFrame(ws)
                        resultObj.put("ok", ok)
                        resultObj.put("tapped_code", el.shortCode)
                        resultObj.put("recorded_steps", GeminiLearnerService.activeSession?.recordedSteps?.size ?: 0)
                        resultObj.put("ui_tree", freshDom.neuralDump)
                    }
                }
                "report_auto_result" -> {
                    val succeeded = args.optBoolean("succeeded", false)
                    val reason = args.optString("reason", "")
                    GeminiLearnerService.onAutoAttemptResult(succeeded, reason, fromLive = true)
                    resultObj.put("ok", true)
                    resultObj.put("stay_silent", true)
                }
                "open_app" -> {
                    val label = args.optString("app_name", "").trim()
                    val pkg = args.optString("package_name", "").trim()
                    val appKey = pkg.ifBlank { label }.lowercase()
                    val failedAt = failedAppCache[appKey]
                    val fgPkg = FastAccessibilityActuator.currentForegroundPackage().lowercase()
                    if (failedAt != null && SystemClock.elapsedRealtime() - failedAt < 12_000L) {
                        resultObj.put("ok", false)
                        resultObj.put("not_installed", true)
                        resultObj.put("do_not_retry", true)
                    } else if (pkg.isNotBlank() && fgPkg == pkg.lowercase()) {
                        val freshDom = FastAccessibilityActuator.getHotDomFast(maxAgeMs = 250L, maxElements = 95)
                        resultObj.put("ok", true)
                        resultObj.put("already_open", true)
                        resultObj.put("recorded_steps", GeminiLearnerService.activeSession?.recordedSteps?.size ?: 0)
                        resultObj.put("ui_tree", freshDom.neuralDump)
                    } else {
                        val step = MacroStep.OpenApp(packageName = pkg, appLabel = label)
                        TeachOverlayController.flashGeminiPerforming("Open ${label.ifBlank { pkg }}", "Launching app")
                        val ok = FastAccessibilityActuator.executeStep(step, waitBudgetMs = 900L)
                        if (ok) {
                            GeminiLearnerService.recordLiveStep(step)
                            FastAccessibilityActuator.waitForAppWindow(pkg.ifBlank { label }, timeoutMs = 900L)
                            delay(35L)
                            val freshDom = FastAccessibilityActuator.scrapeFullDom(maxElements = 95, publishToOverlay = false)
                            if (freshDom.elements.size < 6) sendFreshScreenFrame(ws)
                            resultObj.put("ok", true)
                            resultObj.put("recorded_steps", GeminiLearnerService.activeSession?.recordedSteps?.size ?: 0)
                            resultObj.put("ui_tree", freshDom.neuralDump)
                        } else {
                            if (appKey.isNotEmpty()) failedAppCache[appKey] = SystemClock.elapsedRealtime()
                            resultObj.put("ok", false)
                            resultObj.put("not_installed", true)
                            resultObj.put("do_not_retry", true)
                        }
                    }
                }
                "tap_element" -> {
                    val step = MacroStep.ClickByTextOrId(
                        text = args.optString("text", ""),
                        viewId = args.optString("view_id", ""),
                        fallbackX = args.optInt("fallback_x", -1),
                        fallbackY = args.optInt("fallback_y", -1)
                    )
                    val ok = FastAccessibilityActuator.executeStep(step, waitBudgetMs = 500L)
                    if (ok) {
                        GeminiLearnerService.recordLiveStep(step)
                        delay(25L)
                    }
                    val freshDom = FastAccessibilityActuator.scrapeFullDom(maxElements = 95, publishToOverlay = false)
                    if (freshDom.elements.size < 6) sendFreshScreenFrame(ws)
                    resultObj.put("ok", ok)
                    resultObj.put("recorded_steps", GeminiLearnerService.activeSession?.recordedSteps?.size ?: 0)
                    resultObj.put("ui_tree", freshDom.neuralDump)
                }
                "tap_coordinates" -> {
                    val x = args.optInt("x", -1)
                    val y = args.optInt("y", -1)
                    val step = MacroStep.ClickCoordinates(x, y)
                    val ok = x >= 0 && y >= 0 && FastAccessibilityActuator.executeStep(step)
                    if (ok) {
                        GeminiLearnerService.recordLiveStep(step)
                        delay(25L)
                    }
                    val freshDom = FastAccessibilityActuator.scrapeFullDom(maxElements = 95, publishToOverlay = false)
                    if (freshDom.elements.size < 6) sendFreshScreenFrame(ws)
                    resultObj.put("ok", ok)
                    resultObj.put("recorded_steps", GeminiLearnerService.activeSession?.recordedSteps?.size ?: 0)
                    resultObj.put("ui_tree", freshDom.neuralDump)
                }
                "type_text" -> {
                    val step = MacroStep.InputText(
                        text = args.optString("text", ""),
                        submit = args.optBoolean("submit", false)
                    )
                    TeachOverlayController.flashGeminiPerforming("Type \"${step.text.take(24)}\"", if (step.submit) "Input + Enter" else "Input text")
                    val ok = FastAccessibilityActuator.executeStep(step)
                    if (ok) {
                        GeminiLearnerService.recordLiveStep(step)
                        delay(30L)
                    }
                    val freshDom = FastAccessibilityActuator.scrapeFullDom(maxElements = 95, publishToOverlay = false)
                    resultObj.put("ok", ok)
                    resultObj.put("recorded_steps", GeminiLearnerService.activeSession?.recordedSteps?.size ?: 0)
                    resultObj.put("ui_tree", freshDom.neuralDump)
                }
                "scroll_screen" -> {
                    val step = MacroStep.Scroll(args.optString("direction", "down"))
                    TeachOverlayController.flashGeminiPerforming("Scroll ${step.direction}", "Swiping screen")
                    val ok = FastAccessibilityActuator.executeStep(step)
                    if (ok) {
                        GeminiLearnerService.recordLiveStep(step)
                        delay(45L)
                    }
                    val freshDom = FastAccessibilityActuator.scrapeFullDom(maxElements = 95, publishToOverlay = false)
                    resultObj.put("ok", ok)
                    resultObj.put("ui_tree", freshDom.neuralDump)
                }
                "system_action" -> {
                    val op = SystemOp.fromString(args.optString("op", ""))
                    if (op != null) {
                        val target = args.optString("target", "")
                        val value = args.optString("value", "")
                        val step = MacroStep.SystemAction(op, target, value)
                        TeachOverlayController.flashGeminiPerforming(op.label, target.ifBlank { value })
                        val ok = FastAccessibilityActuator.executeStep(step)
                        if (ok) GeminiLearnerService.recordLiveStep(step)
                        resultObj.put("ok", ok)
                        if (ok && (op == SystemOp.OPEN_URL || op == SystemOp.GLOBAL_QUICK_SETTINGS || op == SystemOp.GLOBAL_DISMISS_SHADE)) {
                            delay(220L)
                            val freshDom = FastAccessibilityActuator.scrapeFullDom(maxElements = 95, publishToOverlay = false)
                            resultObj.put("ui_tree", freshDom.neuralDump)
                        }
                    } else {
                        resultObj.put("ok", false)
                        resultObj.put("error", "unknown_op")
                    }
                }
                "go_back" -> {
                    TeachOverlayController.flashGeminiPerforming("Back", "Global action")
                    val ok = FastAccessibilityActuator.executeStep(MacroStep.Back)
                    if (ok) {
                        GeminiLearnerService.recordLiveStep(MacroStep.Back)
                        delay(180L)
                        sendFreshScreenFrame(ws)
                    }
                    resultObj.put("ok", ok)
                }
                "go_home" -> {
                    TeachOverlayController.flashGeminiPerforming("Home", "Global action")
                    val ok = FastAccessibilityActuator.executeStep(MacroStep.Home)
                    if (ok) GeminiLearnerService.recordLiveStep(MacroStep.Home)
                    resultObj.put("ok", ok)
                }
                "add_voice_aliases" -> {
                    val csv = args.optString("phrases_csv", "")
                    val phrases = csv.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                    GeminiLearnerService.addAliasesToActiveSession(phrases, speakFeedback = false)
                    resultObj.put("ok", true)
                    resultObj.put("aliases", GeminiLearnerService.activeSession?.aliases?.joinToString(", ").orEmpty())
                }
                "undo_last_step" -> {
                    GeminiLearnerService.undoLastStep(speakFeedback = false)
                    resultObj.put("ok", true)
                    resultObj.put("remaining_steps", GeminiLearnerService.activeSession?.recordedSteps?.size ?: 0)
                }
                "reset_current_steps" -> {
                    GeminiLearnerService.resetCurrentStepsInSession()
                    resultObj.put("ok", true)
                    resultObj.put("remaining_steps", 0)
                }
                "save_task" -> {
                    val overrideName = args.optString("primary_phrase", "").trim().ifBlank { null }
                    val extrasCsv = args.optString("extra_phrases_csv", "")
                    val extras = extrasCsv.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                    if (extras.isNotEmpty()) GeminiLearnerService.addAliasesToActiveSession(extras, speakFeedback = false)
                    val saved = GeminiLearnerService.confirmAndHotInject(
                        overrideTriggerName = overrideName,
                        stopLive = !isLongSession,
                        speakFeedback = false,
                        keepLongSessionOpen = isLongSession
                    )
                    resultObj.put("ok", saved != null)
                    if (saved != null) {
                        resultObj.put("saved_phrase", saved.triggerName)
                        resultObj.put("saved_to_fastest_mode", true)
                        resultObj.put("total_voice_phrases", saved.allPhrases().size)
                        resultObj.put("session_continues", isLongSession)
                        if (!isLongSession) closeAfterResponse = true
                    } else {
                        resultObj.put("error", "no_steps_recorded_yet")
                    }
                }
                "ignore_non_task" -> {
                    resultObj.put("ok", true)
                    resultObj.put("stay_silent", true)
                }
                "cancel_teach" -> {
                    resultObj.put("ok", true)
                    closeAfterResponse = true
                    GeminiLearnerService.cancelSession(stopLive = false, speakFeedback = false)
                }
                else -> {
                    resultObj.put("ok", false)
                    resultObj.put("error", "unknown_tool:$name")
                }
            }

            responses.put(JSONObject().apply {
                put("id", id)
                put("name", name)
                put("response", resultObj)
            })
        }

        val respMsg = JSONObject().apply {
            put("toolResponse", JSONObject().apply {
                put("functionResponses", responses)
            })
        }
        if (running.get() && ws === currentWs) {
            runCatching { ws.send(respMsg.toString()) }
        }

        if (closeAfterResponse) {
            delay(if (SILENT_EXECUTION_MODE) 120L else 1500L)
            stop(resumeLocal = true)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAudioPipeline(ws: WebSocket) {
        stopAudioLocked()
        if (!SILENT_EXECUTION_MODE) {
            val ctx = appCtx
            val am = ctx?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            var speakerOut: AudioDeviceInfo? = null
            if (am != null) {
                runCatching {
                    am.mode = AudioManager.MODE_NORMAL
                    speakerOut = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                        .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        val commSpeaker = am.availableCommunicationDevices
                            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                        if (commSpeaker != null) am.setCommunicationDevice(commSpeaker)
                    } else {
                        @Suppress("DEPRECATION")
                        am.isSpeakerphoneOn = true
                    }
                }.onFailure { Log.w(TAG, "Main speaker routing warning: ${it.message}") }
            }

            runCatching {
                val outMin = AudioTrack.getMinBufferSize(
                    OUT_SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(4800)

                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(OUT_SAMPLE_RATE)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(outMin * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && speakerOut != null) {
                    track.addOnRoutingChangedListener({ router ->
                        Log.i(TAG, "Live AudioTrack routed -> ${router?.routedDevice?.type}")
                    }, mainHandler)
                    track.setPreferredDevice(speakerOut)
                }
                track.play()
                audioTrack = track
            }.onFailure { Log.w(TAG, "AudioTrack init failed: ${it.message}") }
        }

        runCatching {
            val inMin = AudioRecord.getMinBufferSize(
                IN_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(3200)

            val rec = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                IN_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                inMin * 2
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                Log.w(TAG, "AudioRecord failed to initialize")
                return
            }
            if (AcousticEchoCanceler.isAvailable()) {
                aec = runCatching { AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } }.getOrNull()
            }
            if (NoiseSuppressor.isAvailable()) {
                ns = runCatching { NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true } }.getOrNull()
            }
            rec.startRecording()
            audioRecord = rec

            val t = Thread({
                val buf = ByteArray(3200)
                var wasGated = false
                while (running.get() && ws === currentWs) {
                    val read = runCatching { rec.read(buf, 0, buf.size) }.getOrDefault(-1)
                    if (read <= 0) break
                    // Continuously drain AudioRecord but drop outbound audio while main speaker is playing + room reverb tail
                    if (GeminiLearnerService.isSpeaking || isSpeakerOutputActive()) {
                        wasGated = true
                        continue
                    }
                    if (wasGated) {
                        wasGated = false
                        continue
                    }
                    val micLvl = pcm16PeakLevel(buf, read)
                    TeachOverlayController.pushAudioLevel(micLvl)
                    VoiceLevelBus.pushNormalizedLevel(micLvl)
                    val b64 = Base64.encodeToString(buf, 0, read, Base64.NO_WRAP)
                    val audioMsg = JSONObject().apply {
                        put("realtimeInput", JSONObject().apply {
                            put("audio", JSONObject().apply {
                                put("mimeType", "audio/pcm;rate=16000")
                                put("data", b64)
                            })
                        })
                    }
                    val ok = runCatching { ws.send(audioMsg.toString()) }.getOrDefault(false)
                    if (!ok) break
                }
            }, "GeminiLiveMic").apply {
                priority = Thread.MAX_PRIORITY
                isDaemon = true
                start()
            }
            micThread = t
        }.onFailure { Log.w(TAG, "AudioRecord start failed: ${it.message}") }
    }

    private fun isSpeakerOutputActive(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now < speakerBusyUntilMs + ECHO_TAIL_MS) return true
        if (modelSpeaking && now < lastOutAudioChunkMs + 1200L) return true
        val track = audioTrack
        if (track != null && now < lastOutAudioChunkMs + 10_000L) {
            val written = totalOutFramesWritten.get()
            val played = runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(0L)
            if (played > 0L && written > played + 480L) {
                speakerBusyUntilMs = maxOf(speakerBusyUntilMs, now + 120L)
                return true
            }
        }
        return false
    }

    private fun pcm16PeakLevel(pcm: ByteArray, len: Int): Float {
        var maxAmp = 0
        var i = 0
        val limit = len - 1
        while (i < limit) {
            val lo = pcm[i].toInt() and 0xFF
            val hi = pcm[i + 1].toInt()
            val sample = (hi shl 8) or lo
            val absSample = if (sample < 0) -sample else sample
            if (absSample > maxAmp) maxAmp = absSample
            i += 16
        }
        return (maxAmp / 12000f).coerceIn(0f, 1f)
    }

    private fun playPcm24k(pcm: ByteArray) {
        if (SILENT_EXECUTION_MODE) return
        val track = audioTrack ?: return
        val now = SystemClock.elapsedRealtime()
        val frames = (pcm.size / 2).toLong().coerceAtLeast(1L)
        val durationMs = ((frames * 1000L) / OUT_SAMPLE_RATE).coerceAtLeast(1L)
        modelSpeaking = true
        TeachOverlayController.setSpeakingState(true)
        val outLvl = pcm16PeakLevel(pcm, pcm.size)
        TeachOverlayController.pushAudioLevel(outLvl)
        VoiceLevelBus.pushNormalizedLevel(outLvl)
        lastOutAudioChunkMs = now
        speakerBusyUntilMs = maxOf(speakerBusyUntilMs, now) + durationMs
        totalOutFramesWritten.addAndGet(frames)
        runCatching { track.write(pcm, 0, pcm.size) }
    }

    private fun flushAudioTrack() {
        modelSpeaking = false
        TeachOverlayController.setSpeakingState(false)
        speakerBusyUntilMs = 0L
        lastOutAudioChunkMs = 0L
        totalOutFramesWritten.set(0L)
        val track = audioTrack ?: return
        runCatching {
            track.pause()
            track.flush()
            track.play()
        }
    }

    private fun stopAudioLocked() {
        modelSpeaking = false
        TeachOverlayController.setSpeakingState(false)
        speakerBusyUntilMs = 0L
        lastOutAudioChunkMs = 0L
        totalOutFramesWritten.set(0L)
        runCatching { aec?.release() }
        aec = null
        runCatching { ns?.release() }
        ns = null
        val rec = audioRecord
        audioRecord = null
        if (rec != null) {
            runCatching { rec.stop() }
            runCatching { rec.release() }
        }
        micThread = null
        val tr = audioTrack
        audioTrack = null
        if (tr != null) {
            runCatching { tr.pause() }
            runCatching { tr.flush() }
            runCatching { tr.stop() }
            runCatching { tr.release() }
        }
        val am = appCtx?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (am != null) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    am.clearCommunicationDevice()
                }
                am.mode = AudioManager.MODE_NORMAL
            }
        }
    }
}
