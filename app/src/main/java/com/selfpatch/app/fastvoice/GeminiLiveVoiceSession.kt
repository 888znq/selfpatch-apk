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
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import com.selfpatch.app.context.ContextWireEmitter
import com.selfpatch.app.context.IntentContextBus
import com.selfpatch.app.context.LiveDomIndex
import com.selfpatch.app.context.PerceptionAssembler
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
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
import java.util.concurrent.Executors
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
    private val execDispatcher = Executors.newFixedThreadPool(2) { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
            r.run()
        }, "GeminiBareMetalExec").apply {
            priority = Thread.NORM_PRIORITY
            isDaemon = true
        }
    }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + execDispatcher)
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
    /** Per-hop latency split: geminiMs = wait for Gemini's reply, execMs = opcode execution, settleMs = UI settle wait. */
    @Volatile var onBenchLatency: ((geminiMs: Long, execMs: Long, settleMs: Long) -> Unit)? = null
    /** Per-hop 5-layer FlatBuffers perception telemetry metrics. */
    @Volatile var onBenchPerceptMetrics: ((domUs: Int, ocrUs: Int, telUs: Int, histUs: Int, packUs: Int, wireUs: Int, ocrFused: Int, bytes: Int) -> Unit)? = null
    @Volatile private var lastIrTxElapsedMs: Long = 0L
    @Volatile private var lastToolRespSentMs: Long = 0L
    @Volatile private var turnSettleMs: Long = 0L
    // Loop guard (per turn epoch): identical opcode packets repeated back-to-back
    @Volatile private var loopGen: Long = -1L
    @Volatile private var loopLastOps: String = ""
    @Volatile private var loopRepeats: Int = 0
    @Volatile private var loopAbortedGen: Long = -1L
    private var reconnectAttempts = 0

    private fun isLaunchOnly(steps: List<MacroStep>): Boolean =
        steps.isNotEmpty() && steps.all { it is MacroStep.OpenApp || (it is MacroStep.SystemAction && it.op in DIRECT_OPS) }

    private fun launchKey(st: MacroStep): String? = when {
        st is MacroStep.OpenApp -> "O:" + st.packageName.ifBlank { st.appLabel }.lowercase()
        st is MacroStep.SystemAction && st.op in DIRECT_OPS -> "S:${st.op}|${st.target}|${st.value}"
        else -> null
    }

    private fun sameLaunchStep(a: MacroStep, b: MacroStep): Boolean {
        val ka = launchKey(a) ?: return false
        return ka == launchKey(b)
    }

    private fun recordedHasRepeatedLaunch(steps: List<MacroStep>): Boolean {
        val seen = HashSet<String>()
        for (st in steps) {
            val k = launchKey(st) ?: continue
            if (!seen.add(k)) return true
        }
        return false
    }

    private fun recordStepDeduped(st: MacroStep) {
        val last = GeminiLearnerService.activeSession?.recordedSteps?.lastOrNull()
        if (last != null && sameLaunchStep(last, st)) {
            Log.i(TAG, "SKIP duplicate record ${st.summary()}")
            return
        }
        GeminiLearnerService.recordLiveStep(st)
    }

    /** 0 = fine, 1 = identical launch-only packet repeated (skip re-launch), 2 = loop -> abort this turn. */
    private fun loopVerdict(gen: Long, ops: String, steps: List<MacroStep>): Int {
        if (loopAbortedGen == gen) return 2
        if (loopGen != gen) {
            loopGen = gen
            loopLastOps = ""
            loopRepeats = 0
        }
        val key = ops.lowercase().replace(" ", "")
        if (key == loopLastOps) {
            loopRepeats++
        } else {
            loopLastOps = key
            loopRepeats = 0
        }
        if (steps.isNotEmpty() && steps.all { it is MacroStep.Scroll }) return 0
        val launch = isLaunchOnly(steps)
        val limit = if (launch) 2 else 3
        if (loopRepeats >= limit) {
            loopAbortedGen = gen
            return 2
        }
        return if (launch && loopRepeats == 1) 1 else 0
    }
    private val failedAppCache = ConcurrentHashMap<String, Long>()
    // Turn epoch: bumped on every new task / guided turn / session end. Packets carry G:n, tool calls echo g=n.
    private val taskGen = AtomicLong(0L)
    @Volatile private var wsMinGen = -1L
    @Volatile private var activeHopGen = -1L
    @Volatile private var directShortcutGen = -1L
    @Volatile private var lastServerMsgAtMs = 0L
    @Volatile private var lastSentVisualHash64 = 0L
    @Volatile private var lastSentVisualAtMs = 0L
    private val DIRECT_OPS = setOf(SystemOp.APP_SEARCH, SystemOp.MAPS_ROUTE, SystemOp.MAPS_SEARCH, SystemOp.OPEN_URL)
    private val MORE_RE = Regex("\\b(then|and (play|tap|click|open|select|type|scroll|turn|start|send|call|press))\\b")
    private val FUSED_DONE_RE = Regex(";\\s*N\\s*;?\\s*$", RegexOption.IGNORE_CASE)
    private val PREF_ARROW_SEP_RE = Regex(">\\s*(?=(?:[OTCEIUMQSWK]:|I0:|[BHN](?:\$|;|>|\\s)))", RegexOption.IGNORE_CASE)
    private val VOLATILE_T_OP_RE = Regex("(^|;)\\s*T:\\d+", RegexOption.IGNORE_CASE)
    @Volatile private var preferredEndpointIdx = 0
    private const val IR_REPLY_WATCHDOG_MS = 4500L
    private val FRAGILE_OP_RE = Regex("(^|;)\\s*[TC]:\\d", RegexOption.IGNORE_CASE)
    // Last IR packet in flight: if the server stays silent the socket is dead -> recycle WS + resend once per turn epoch
    @Volatile private var lastTxPacket: String? = null
    @Volatile private var lastTxGen = -1L
    @Volatile private var recoveredGen = -1L
    @Volatile private var resendPacket: String? = null
    @Volatile private var pendingTail: List<String> = emptyList()
    @Volatile private var pendingTailGen = -1L
    private val tailLock = Any()
    private val toolCallsSeen = AtomicLong(0L)
    private val toolRespsSent = AtomicLong(0L)
    private val inFlightCalls = AtomicLong(0L)
    private val staleStreak = AtomicLong(0L)
    @Volatile private var tailRunning = false
    @Volatile private var awaitUntilMs = 0L
    private const val TAIL_QUIET_MS = 1800L
    private const val MAX_MID_CALLS = 5L
    private val midBudget = AtomicLong(-1L)
    private const val FIRST_CALL_GRACE_MS = 6000L

    fun benchHold(): Boolean =
        inFlightCalls.get() > 0L || tailRunning || pendingTail.isNotEmpty() ||
            SystemClock.elapsedRealtime() < awaitUntilMs

    private fun recycleStandbyWs() {
        stopNativeChat()
        staleStreak.set(0L)
        lastSentVisualHash64 = 0L
        val old = currentWs
        currentWs = null
        running.set(false)
        inStandby = false
        isConnected = false
        setupAcked.set(false)
        runCatching { old?.cancel() }
        Log.i(TAG, "Recycling standby WS (fresh context)")
        mainHandler.post(standbyWarmRunnable)
    }

    private fun takePendingTail(gen: Long): List<String> {
        synchronized(tailLock) {
            if (pendingTailGen != gen || pendingTail.isEmpty()) return emptyList()
            val t = pendingTail
            pendingTail = emptyList()
            tailRunning = true
            return t
        }
    }

    private fun fireTail(gen: Long) {
        val tail = takePendingTail(gen)
        if (tail.isEmpty()) return
        scope.launch {
            val t0 = SystemClock.elapsedRealtime()
            onBenchTurnComplete?.invoke((t0 - lastIrTxElapsedMs).coerceAtLeast(1L))
            val (tailOk, tailDone) = LocalChainPlanner.execute(tail)
            if (taskGen.get() == gen) {
                for (st in tailDone) recordStepDeduped(st)
            }
            val elapsed = (SystemClock.elapsedRealtime() - lastIrTxElapsedMs).coerceAtLeast(1L)
            Log.i(TAG, "LOCAL-TAIL ${tail.size} ops ok=$tailOk in ${SystemClock.elapsedRealtime() - t0}ms (0 gemini)")
            onBenchToolExecuted?.invoke(tail.joinToString(";"), tailDone.size, tailOk, elapsed)
            tailRunning = false
            onBenchTurnComplete?.invoke(elapsed)
        }
    }

    private fun scheduleTailCheck(quietMs: Long = TAIL_QUIET_MS) {
        if (pendingTail.isEmpty()) return
        val gen = taskGen.get()
        val respAt = toolRespsSent.get()
        scope.launch {
            delay(quietMs)
            if (taskGen.get() != gen) return@launch
            if (toolCallsSeen.get() != respAt || toolRespsSent.get() != respAt) return@launch
            fireTail(gen)
        }
    }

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
        currentEndpointIdx = preferredEndpointIdx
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
    @Volatile private var allowDisambigAudio = false
    @Volatile private var localMicPausedByVoicePrompt = false
    private val disambigAudioChunks = AtomicLong(0L)
    private var disambigAudioDoneRunnable: Runnable? = null
    private val turnHadToolCall = AtomicBoolean(false)
    private val audioTrackLock = Any()
    @Volatile private var pendingVoiceFallbackText: String = ""
    @Volatile private var recycleAfterVoiceDone: Boolean = false
    @Volatile private var pendingManualTeachPhrase: String? = null
    @Volatile private var pendingTeachFinishSave: Boolean = false
    @Volatile private var turnFailGen: Long = -1L
    @Volatile private var turnFailCount: Int = 0
    @Volatile private var lastFailedReason: String = ""
    @Volatile private var loopTeachPromptedGen: Long = -1L
    @Volatile private var turnHopGen: Long = -1L
    @Volatile private var turnHopCount: Int = 0
    @Volatile private var lastTeachGuidance: String = ""
    @Volatile private var voicePromptRespSentAtMs: Long = 0L
    @Volatile private var pendingVoiceChatPrompt: String? = null
    private val standbyWarmRunnable = Runnable {
        val ctx = appCtx ?: return@Runnable
        val key = currentApiKey.ifBlank { CommandRegistry.effectiveGeminiKey() }
        if (!isActive && key.isNotBlank() && GeminiLearnerService.isOnline(ctx)) {
            preWarmStandby(ctx, key)
        }
    }
    @Volatile private var nativeChat = false
    @Volatile private var chatHeard = ""
    @Volatile private var muteReply = false
    private val ASK_RE = Regex(
        "\\?|\\b(batao|bata|bolo|kya|kyu|kyun|kaise|kaisa|kitna|kitne|kitni|kab|kahan|kaun|tell|what|why|how|when|where|who|which|read|padho|sunao)\\b|बता|बोल|क्या|क्यों|कैसे|कैसा|कितन|कब|कहा|कौन|पढ़|सुना",
        RegexOption.IGNORE_CASE
    )
    private val HELLO_RE = Regex(
        "^(hello|hey|hi|ok|namaste|हेलो|हैलो|हे|नमस्ते)[\\s,]+(gemini|जेमिनी)[\\s\\p{P}]*$",
        RegexOption.IGNORE_CASE
    )
    private val CHAT_EXIT_RE = Regex(
        "^[\\s\\p{P}]*((ok|okay|theek hai|ठीक है)[\\s,]+)?(bye|bye bye|goodbye|stop|exit|bas|bas karo|band karo|बाय|बस|बस करो|बंद करो|अलविदा)([\\s,]+(gemini|जेमिनी))?[\\s\\p{P}]*$",
        RegexOption.IGNORE_CASE
    )

    fun ownsAudioMic(): Boolean = isActive && (nativeChat || !TEXT_OPCODE_IR_MODE)

    /** Raw mic PCM goes straight to Gemini (server VAD): no local STT, no per-turn screen capture. */
    private suspend fun startNativeChat(ws: WebSocket, prompt: String, gen: Long) {
        if (!running.get() || ws !== currentWs) return
        finishDisambigAudioAndResumeMic("native-chat", resumeMic = false)
        nativeChat = true
        muteReply = false
        chatHeard = ""
        localMicPausedByVoicePrompt = false
        WorkflowVoiceChat.enterChat()
        FastVoiceService.pauseForLiveSession()
        delay(60L)
        if (!nativeChat || ws !== currentWs) return
        startAudioPipeline(ws)
        ensureDisambigAudioTrack()
        turnHadToolCall.set(false)
        if (wsMinGen < 0L) wsMinGen = gen
        val txAt = SystemClock.elapsedRealtime()
        lastActivityAtMs = txAt
        lastIrTxElapsedMs = txAt
        val rules = "NATIVE_VOICE MODE: you now hear the user's raw audio. Understand Hindi/Hinglish/English. " +
            "SPEAK ONLY when the user greets you, asks something, or you must ask one short question, and then briefly. " +
            "For phone actions stay completely silent before and after: never say done, ok, ho gaya or what you did, even if it failed or you saved it. " +
            "Never call ask_to_teach. These rules override any earlier confirmation or teaching rule. " +
            "UNDERSTAND: infer the real goal from the words, the latest screen image and D:, and fix likely mishearings from context. Ask only if truly unclear. " +
            "Run actions immediately with x(); if you need the screen first, call x(c=\"W:1\"). " +
            "WORK LOOP: act, read the new d, check that it moved toward the goal, and continue until the goal is visible on screen. " +
            "If a step fails or nothing changes, do not repeat it: try E:label, C:x,y, B to hide the keyboard, S:d to scroll, or a direct U:/K: route. Stop silently after 3 different ways. " +
            "Web pages may zoom when a field is focused: after typing send B, scroll, then tap the button with E:label. Never reuse an old T: id. " +
            "Recent apps is K:GLOBAL_RECENTS. If the torch fails inside a camera app, send H then K:TORCH_ON. " +
            "LEARN: once a multi-step goal is verified, or the user says yaad rakho or corrects you, call save_workflow_pref with " +
            "intent=TASK_<unique short name>, method=TAUGHT_WORKFLOW, execute_ops empty, opcode_template using only O:,E:,U:,M:,Q:,K:,I:,I0:,S:,B,W: and never T: or C:, " +
            "with changing values written as {name} in both opcode_template and trigger_phrase."
        val text = "$rules\nG:$gen CHAT_TURN:" + JSONObject.quote(prompt)
        ws.send(JSONObject().put("realtimeInput", JSONObject().put("text", text)).toString())
        Log.i(TAG, "NATIVE-CHAT live mic -> $prompt")
        mainHandler.postDelayed({
            if (nativeChat && ws === currentWs && lastServerMsgAtMs < txAt && recoveredGen != gen) {
                recoveredGen = gen
                Log.w(TAG, "NATIVE-CHAT silent socket -> reconnect")
                currentWs = null
                runCatching { ws.cancel() }
                setupAcked.set(false)
                isConnected = false
                pendingVoiceChatPrompt = prompt
                connectCurrentEndpoint()
            }
        }, 3000L)
    }

    private fun stopNativeChat() {
        if (!nativeChat) return
        nativeChat = false
        chatHeard = ""
        WorkflowVoiceChat.clear()
        stopAudioLocked()
        FastVoiceService.resumeFromLiveSession()
    }

    fun isToolInFlight(): Boolean = inFlightCalls.get() > 0L || allowDisambigAudio

    fun isTextIrActive(): Boolean = TEXT_OPCODE_IR_MODE && isActive && running.get() && currentWs != null

    /**
     * Returns the live WebSocket straight back to 0ms hot-standby without closing TCP/TLS
     * so the next unseen task fires instantaneously with zero reconnect handshake.
     */
    fun onInstalledAppsChanged() {
        if (inStandby && !isActive && running.get()) {
            Log.i(TAG, "Installed apps changed -> recycling standby WS to refresh Apps & AMBIG_GROUPS")
            recycleStandbyWs()
        }
    }

    fun returnToHotStandby() {
        val wasNative = nativeChat
        stopNativeChat()
        mainHandler.removeCallbacks(idleWatchdogRunnable)
        recycleAfterVoiceDone = false
        pendingVoiceFallbackText = ""
        pendingTeachFinishSave = false
        finishDisambigAudioAndResumeMic("standby", resumeMic = true)
        WorkflowDisambiguator.clear()
        WorkflowTeachController.clear()
        WorkflowVoiceChat.clear()
        activeHopGen = -1L
        lastSentVisualHash64 = 0L
        taskGen.incrementAndGet()
        pendingTail = emptyList()
        tailRunning = false
        awaitUntilMs = 0L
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
        if (wasNative) recycleStandbyWs()
    }

    /**
     * Pushes a compiled 1-line Voice-to-Opcode IR packet directly over the already-open hot WebSocket.
     */
    fun sendTextIrTurn(spokenPhrase: String) {
        val ws = currentWs ?: return
        if (!running.get() || !setupAcked.get()) return
        if (GeminiLearnerService.suppressAutoCommit) return
        midBudget.set(-1L)
        lastActivityAtMs = SystemClock.elapsedRealtime()
        val gen = taskGen.incrementAndGet()
        scope.launch {
            val ctx = appCtx ?: return@launch
            val preSteps = GeminiLearnerService.activeSession?.recordedSteps.orEmpty()
            val intentSnap = IntentContextBus.buildForTurn(spokenPhrase, IntentContextBus.SRC_GUIDED)
            val packed = PerceptionAssembler.captureAndPack(
                ctx = ctx,
                intent = intentSnap,
                turnGen = gen,
                forceFreshDom = false,
                maxDomElements = 145,
                allowOcr = false,
                includeVisual = true
            )
            val emitted = ContextWireEmitter.emitToOpcodeIr(packed.frame, preSteps, gen, packed.loopWarning, maxNodes = 130)
            PerceptionAssembler.logMetrics(packed, emitted.wireUs)
            onBenchPerceptMetrics?.invoke(
                packed.domUs, packed.ocrUs, packed.telUs, packed.histUs,
                packed.packUs, emitted.wireUs, packed.ocrFusedCount, packed.totalBytes
            )
            val packet = WorkflowPreferenceStore.appendPrefsWire(emitted.text)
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
                if (wsMinGen < 0L) wsMinGen = gen
                activeHopGen = -1L
                turnHadToolCall.set(false)
                lastIrTxElapsedMs = SystemClock.elapsedRealtime()
                sendPackedVisualIfPresent(ws, packed)
                Log.i(TAG, "IR-TX [${packet.length}c] -> $spokenPhrase")
                runCatching { ws.send(msg.toString()) }
                armTxWatchdog(ws, packet, gen)
            }
        }
    }

    /**
     * Routes the user's spoken disambiguation answer directly over the active hot WebSocket
     * so Gemini saves the preference via `save_workflow_pref` and executes the pending task in 1 hop.
     */
    fun sendDisambiguationReply(spokenReply: String) {
        finishDisambigAudioAndResumeMic("reply-received", resumeMic = false)
        val pending = WorkflowDisambiguator.consumeForReply() ?: return
        if (pending.pendingTask.isNotBlank()) sessionTrigger = pending.pendingTask
        lastActivityAtMs = SystemClock.elapsedRealtime()
        val gen = taskGen.incrementAndGet()
        val packet = WorkflowDisambiguator.formatReplyPacket(spokenReply, pending, gen)
        val ws = currentWs
        if (ws != null && running.get() && setupAcked.get()) {
            val msg = JSONObject().apply {
                put("clientContent", JSONObject().apply {
                    put("turns", JSONArray().put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().put("text", packet)))
                    }))
                    put("turnComplete", true)
                })
            }
            if (wsMinGen < 0L) wsMinGen = gen
            activeHopGen = -1L
            turnHadToolCall.set(false)
            lastIrTxElapsedMs = SystemClock.elapsedRealtime()
            Log.i(TAG, "DISAMBIG-TX [${packet.length}c] intent=${pending.intent} reply='$spokenReply'")
            runCatching { ws.send(msg.toString()) }
            armTxWatchdog(ws, packet, gen)
        } else {
            val ctx = appCtx ?: return
            val key = currentApiKey.ifBlank { CommandRegistry.effectiveGeminiKey() }
            if (key.isBlank()) return
            resendPacket = packet
            start(ctx, key, pending.pendingTask, pending.pendingTask, alreadyAnnouncedLocally = false)
        }
    }

    /**
     * Enters natural back-and-forth Gemini Voice Chat ("hello gemini" / "hey gemini")
     * without launching the Bard app.
     */
    fun startVoiceChat(ctx: Context, spokenPrompt: String) {
        val clean = spokenPrompt.trim().ifBlank { "hello gemini" }
        pendingVoiceChatPrompt = clean
        Log.i(TAG, "VOICE-CHAT start requested -> '$clean'")
        GeminiLearnerService.runTask(ctx.applicationContext, clean)
    }

    /**
     * Sends a normal conversational turn while Voice Chat is active and keeps Gemini's
     * native 24kHz voice open for direct spoken answers (and optional tool execution).
     */
    fun sendVoiceChatTurn(utterance: String) {
        if (!WorkflowVoiceChat.isChatActive()) return
        WorkflowVoiceChat.touch()
        sessionTrigger = utterance.trim()
        val live = currentWs
        if (nativeChat && live != null) {
            live.send(JSONObject().put("realtimeInput", JSONObject().put("text", sessionTrigger)).toString())
            return
        }
        finishDisambigAudioAndResumeMic("chat-turn-received", resumeMic = false)
        lastActivityAtMs = SystemClock.elapsedRealtime()
        val gen = taskGen.incrementAndGet()
        scope.launch {
            val ctx = appCtx ?: return@launch
            val intentSnap = IntentContextBus.buildForTurn(utterance, IntentContextBus.SRC_GUIDED)
            val packed = PerceptionAssembler.captureAndPack(
                ctx = ctx,
                intent = intentSnap,
                turnGen = gen,
                forceFreshDom = false,
                maxDomElements = 95,
                allowOcr = false,
                includeVisual = true
            )
            val emitted = ContextWireEmitter.emitToOpcodeIr(packed.frame, emptyList(), gen, packed.loopWarning)
            val packet = WorkflowVoiceChat.formatChatTurnPacket(utterance, gen, emitted.text)
            val ws = currentWs
            if (ws != null && running.get() && setupAcked.get()) {
                val msg = JSONObject().apply {
                    put("clientContent", JSONObject().apply {
                        put("turns", JSONArray().put(JSONObject().apply {
                            put("role", "user")
                            put("parts", JSONArray().put(JSONObject().put("text", packet)))
                        }))
                        put("turnComplete", true)
                    })
                }
                if (wsMinGen < 0L) wsMinGen = gen
                activeHopGen = -1L
                turnHadToolCall.set(false)
                prepareDisambigAudioOutput("", recycleOnDone = false)
                voicePromptRespSentAtMs = SystemClock.elapsedRealtime()
                lastIrTxElapsedMs = SystemClock.elapsedRealtime()
                sendPackedVisualIfPresent(ws, packed)
                Log.i(TAG, "VOICE-CHAT-TX [${packet.length}c] -> '$utterance'")
                runCatching { ws.send(msg.toString()) }
                armTxWatchdog(ws, packet, gen)
            } else {
                val key = currentApiKey.ifBlank { CommandRegistry.effectiveGeminiKey() }
                if (key.isBlank()) return@launch
                pendingVoiceChatPrompt = utterance
                start(ctx, key, utterance, utterance, alreadyAnnouncedLocally = false)
            }
        }
    }

    fun endVoiceChat() {
        WorkflowVoiceChat.clear()
        finishDisambigAudioAndResumeMic("chat-exit", resumeMic = true)
        GeminiLearnerService.cancelSession(stopLive = false, speakFeedback = false)
        recycleStandbyWs()
    }

    /**
     * Triggered when user reports a failed/wrong task ("galat", "nahi hua", "main sikhata hun")
     * so Gemini responds aloud and enters step-by-step teaching for that task.
     */
    fun startManualTeachForLastTask(ctx: Context, taskPhrase: String) {
        val clean = taskPhrase.trim()
        if (clean.length < 2) return
        pendingManualTeachPhrase = clean
        Log.i(TAG, "TEACH manual start requested for '$clean'")
        GeminiLearnerService.runTask(ctx.applicationContext, clean)
    }

    /**
     * Sends a single user-guided teaching instruction or conversational clarification over the active WS,
     * keeping Gemini's native 24kHz voice open so it can discuss, clarify, or execute smoothly.
     */
    fun sendTeachStep(guidance: String) {
        val cur = WorkflowTeachController.current() ?: return
        WorkflowTeachController.touch()
        lastTeachGuidance = guidance.trim()
        finishDisambigAudioAndResumeMic("teach-step-received", resumeMic = false)
        lastActivityAtMs = SystemClock.elapsedRealtime()
        val gen = taskGen.incrementAndGet()
        scope.launch {
            val ctx = appCtx ?: return@launch
            val intentSnap = IntentContextBus.buildForTurn(guidance, IntentContextBus.SRC_GUIDED)
            val packed = PerceptionAssembler.captureAndPack(
                ctx = ctx,
                intent = intentSnap,
                turnGen = gen,
                forceFreshDom = true,
                maxDomElements = 145,
                allowOcr = false,
                includeVisual = true
            )
            val emitted = ContextWireEmitter.emitToOpcodeIr(packed.frame, emptyList(), gen, packed.loopWarning, maxNodes = 130)
            val packet = WorkflowTeachController.formatStepPacket(guidance, cur, gen, emitted.text)
            val ws = currentWs
            if (ws != null && running.get() && setupAcked.get()) {
                val msg = JSONObject().apply {
                    put("clientContent", JSONObject().apply {
                        put("turns", JSONArray().put(JSONObject().apply {
                            put("role", "user")
                            put("parts", JSONArray().put(JSONObject().put("text", packet)))
                        }))
                        put("turnComplete", true)
                    })
                }
                if (wsMinGen < 0L) wsMinGen = gen
                activeHopGen = -1L
                turnHadToolCall.set(false)
                lastIrTxElapsedMs = SystemClock.elapsedRealtime()
                sendPackedVisualIfPresent(ws, packed, force = true)
                Log.i(TAG, "TEACH-STEP-TX [${packet.length}c] intent=${cur.intent} guide='$guidance'")
                runCatching { ws.send(msg.toString()) }
                armTxWatchdog(ws, packet, gen)
            } else {
                val key = currentApiKey.ifBlank { CommandRegistry.effectiveGeminiKey() }
                if (key.isBlank()) return@launch
                resendPacket = packet
                start(ctx, key, cur.taskPhrase, cur.taskPhrase, alreadyAnnouncedLocally = false)
            }
        }
    }

    /**
     * Finalizes the active teaching session so Gemini generalizes & saves the taught workflow permanently
     * to RAM + local disk + Firebase RTDB, with direct local fallback if the socket is unavailable.
     */
    fun sendTeachFinish() {
        val cur = WorkflowTeachController.current() ?: return
        finishDisambigAudioAndResumeMic("teach-finish-received", resumeMic = false)
        lastActivityAtMs = SystemClock.elapsedRealtime()
        val gen = taskGen.incrementAndGet()
        val packet = WorkflowTeachController.formatFinishPacket(cur, gen)
        val ws = currentWs
        if (ws != null && running.get() && setupAcked.get()) {
            pendingTeachFinishSave = true
            val msg = JSONObject().apply {
                put("clientContent", JSONObject().apply {
                    put("turns", JSONArray().put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().put("text", packet)))
                    }))
                    put("turnComplete", true)
                })
            }
            if (wsMinGen < 0L) wsMinGen = gen
            activeHopGen = -1L
            turnHadToolCall.set(false)
            lastIrTxElapsedMs = SystemClock.elapsedRealtime()
            Log.i(TAG, "TEACH-FINISH-TX [${packet.length}c] intent=${cur.intent} ops=${cur.recordedOpcodes.size}")
            runCatching { ws.send(msg.toString()) }
            armTxWatchdog(ws, packet, gen)
        } else {
            saveTaughtWorkflowFallback("ws_offline")
        }
    }

    fun sendTeachUndo() {
        val removed = WorkflowTeachController.popLastOpcode()
        finishDisambigAudioAndResumeMic("teach-undo", resumeMic = false)
        val msg = if (removed != null) "Last step hata diya, ab aage batao" else "Abhi koi step record nahi hua, pehla step batao"
        Log.i(TAG, "TEACH-UNDO removed=${removed ?: "none"}")
        GeminiLearnerService.speakDisambiguation(msg)
    }

    private fun saveTaughtWorkflowFallback(reason: String) {
        val cur = WorkflowTeachController.current()
        val ctx = appCtx
        pendingTeachFinishSave = false
        WorkflowTeachController.clear()
        if (cur == null || ctx == null || cur.recordedOpcodes.isEmpty()) {
            GeminiLearnerService.speakDisambiguation("Koi step save nahi hua") {
                GeminiLearnerService.cancelSession(stopLive = false, speakFeedback = false)
                recycleStandbyWs()
            }
            return
        }
        val opsStr = cur.recordedOpcodes.joinToString(";")
        val pref = WorkflowPreferenceStore.WorkflowPref(
            intent = cur.intent,
            targetPkg = cur.lastTargetPkg,
            appLabel = cur.lastTargetPkg.substringAfterLast('.').ifBlank { cur.intent },
            method = "TAUGHT_WORKFLOW",
            opcodeTemplate = opsStr,
            notes = "User-taught workflow ($reason)",
            triggerPhrase = cur.taskPhrase
        )
        val saved = WorkflowPreferenceStore.saveAndSync(ctx, pref)
        Log.i(TAG, "TEACH-FALLBACK-SAVE ($reason) ok=${saved != null} intent=${cur.intent} ops='$opsStr'")
        TeachOverlayController.flashFastestTask("SAVED: ${cur.intent}", "${cur.recordedOpcodes.size} taught step(s)")
        GeminiLearnerService.speakDisambiguation("Save ho gaya, aage se yaad rakhunga") {
            GeminiLearnerService.cancelSession(stopLive = false, speakFeedback = false)
            recycleStandbyWs()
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
        currentEndpointIdx = preferredEndpointIdx
        fallbackTriggered = false
        resumptionHandle = null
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
        recycleAfterVoiceDone = false
        pendingVoiceFallbackText = ""
        pendingTeachFinishSave = false
        finishDisambigAudioAndResumeMic("stop", resumeMic = false)
        localMicPausedByVoicePrompt = false
        WorkflowDisambiguator.clear()
        WorkflowTeachController.clear()
        WorkflowVoiceChat.clear()
        wsMinGen = -1L
        activeHopGen = -1L
        lastSentVisualHash64 = 0L
        taskGen.incrementAndGet()
        mainHandler.removeCallbacks(standbyWarmRunnable)
        running.set(false)
        nativeChat = false
        chatHeard = ""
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
                wsMinGen = -1L
                activeHopGen = -1L
                lastSentVisualHash64 = 0L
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

            // OkHttp fires onClosed only after we answer the server's close frame
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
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
                    val missing = !setupAcked.get() && reason.contains("not found", ignoreCase = true) &&
                        currentEndpointIdx + 1 < LIVE_ENDPOINTS.size
                    if (missing) preferredEndpointIdx = currentEndpointIdx + 1
                    // Expired hot socket or missing model rewarms at once; other rejections back off
                    mainHandler.postDelayed(standbyWarmRunnable, if (missing || setupAcked.get()) 200L else 15_000L)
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
        val apps = appCtx?.let { WorkflowDisambiguator.listInstalledLauncherApps(it, limit = 180) }
            ?.takeIf { it.isNotBlank() }
            ?: CommandRegistry.installedAppLabels.entries.take(180)
                .joinToString(", ") { "${it.key}=${it.value}" }
        val ambigGroups = appCtx?.let { WorkflowDisambiguator.getAmbiguousAppGroupsWire(it, forceRefresh = false) }.orEmpty()
        Log.i(TAG, "LIVE-SETUP apps=${apps.split(',').size} ${ambigGroups.ifBlank { "AMBIG_GROUPS:none" }}")
        val sysText = """
            BARE-METAL SEMANTIC OPCODE COMPILER (HINDI/HINGLISH-FIRST). Screen:${w}x${h}. Apps:$apps.
            ${if (ambigGroups.isNotEmpty()) "$ambigGroups." else ""}
            Input format: G:n U:"command" [ALT:h2|h3] FG:pkg [DONE:...] | TEL:... | [APPS:label=pkg;...] | [HIST:...] | [WARN:...] | D:id+type:code(label)@x,y;... | R:readable_text | [PREFS:INTENT=pkg[trigger](op1>op2>op3);...] | [AMBIG_GROUPS:group(Label=pkg,...);...].
            Or disambiguation follow-up: G:n DISAMBIG_REPLY:"user answer" INTENT:KEY PENDING:"original command" OPTIONS:Label=pkg,... | [PREFS:...].
            Or voice teaching follow-up: G:n TEACH_START / TEACH_STEP:"user step or explanation" / TEACH_FINISH INTENT:KEY TASK:"original task" SO_FAR:"..." | D:...
            Or normal voice chat: G:n CHAT_TURN:"user greeting, question, or request" | [D:...] | [PREFS:...].
            Use ALT: to resolve STT homophones (e.g. "send hay tu X gmail com" -> send "hi" to X@gmail.com, NEVER glue "hi to" into the email address!). Obey WARN: immediately; use TEL: to inspect live device state.
            On normal U: commands, output ONLY ONE tool call per turn: ask_disambiguate(...), ask_to_teach(...), save_workflow_pref(...), or x(c="...",g=n) echoing G:n as g with ZERO spoken chatter. On CHAT_TURN: and conversational TEACH_STEP: turns, speak naturally in Hindi/Hinglish (or English if user speaks English) with or without tool calls!
            OPCODES (semicolon-separated):
            O:pkgOrApp (open installed app ONLY)
            T:id (PREFERRED for visible D: items — numeric #id ONLY, e.g. T:34) | E:label (plain label/viewId ONLY, NEVER append @x,y) | C:x,y (raw pixel x,y ONLY — NEVER put a DOM #id in x!)
            I:text (type+enter) | I0:text (type only)
            U:url (open URL in saved OPEN_WEBSITE browser) | U:url|pkg (one-off browser override) | U:mailto:addr?subject=...&body=... (direct email compose pre-filled in Gmail/saved email app — omit ;N if user asked to send so you tap Send on hop 2!) | U:settings://wifi|bluetooth|battery|display|sound|location|apps|accessibility|storage|network|developer (direct Android Settings)
            M:origin to dest (Google Maps route directly)
            Q:app|query (ONLY for web, song, brave youtube, youtube, yt music, spotify, brave, chrome, play — NEVER use Q: for local apps like files/phone/gmail!)
            S:u|d|l|r (scroll) | B (back) | H (home) | W:ms (delay)
            K:OP|target|value (VOLUME_UP/DOWN/SET/MUTE,BRIGHTNESS_UP/DOWN/SET,MEDIA_PLAY/PAUSE/NEXT/PREVIOUS,CLIP_COPY/PASTE,DIRECT_CALL,TORCH_ON/OFF,WIFI_ON/OFF,BT_ON/OFF,GLOBAL_SCREENSHOT,GLOBAL_LOCK)
            N (ignore non-task)
            MANDATORY EXECUTION ORDER (STEP 0 BEFORE STEP 1):
            0) AMBIGUITY GATE (HIGHEST PRIORITY — CHECK BEFORE ANY x() CALL):
               Map the Hindi/Hinglish/English command to a specific canonical task intent (OPEN_WEBSITE, WEB_SEARCH, PLAY_SONG, CALCULATE, EDIT_IMAGE, EDIT_VIDEO, MANAGE_FILES, SEND_MESSAGE, ORDER_FOOD, BOOK_CAB, PAY_UPI, TAKE_NOTE, WATCH_VIDEO, SHOP_ONLINE, SEND_EMAIL, CALL_CONTACT, etc.). NEVER use generic "OPEN_APP" as the intent key!
               - If user explicitly named an app in this utterance ("Chrome mein wikipedia kholo", "Telegram pe bhejo"), skip asking and execute directly with x().
               - If user stated a standing preference ("आगे से वेबसाइट क्रोम में खोलना", "always use Brave"), call save_workflow_pref(...) immediately.
               - If PREFS: already has an entry for this intent, execute immediately with x().
               - Otherwise check AMBIG_GROUPS: AND Apps:. ONLY list apps that ACTUALLY exist in Apps: (never invent uninstalled apps!). If 2 OR MORE installed apps can fulfill this intent (e.g. 2+ calculators, 2+ browsers, 2+ image editors, 2+ file managers, 2+ messaging/music/notes apps), DO NOT call x() and DO NOT tap random screen coordinates! MUST call ask_disambiguate(intent, question_hi, options_csv, pending_task, g) naming 2-4 REAL installed candidates in options_csv ("App1=pkg1,App2=pkg2,App3=pkg3") and a short natural Hindi/Hinglish question (<=12 words). NEVER call ask_disambiguate with only 1 option!
               - After ask_disambiguate returns speak_question_now:true, IMMEDIATELY speak ONLY that short Hindi/Hinglish question aloud naturally in your own voice (<=12 words), with NO extra tool calls, and wait for DISAMBIG_REPLY. On ALL other turns (x() or save_workflow_pref()), emit ZERO speech!
            1) SAVE + EXECUTE ON REPLY: When you receive DISAMBIG_REPLY:, match the user's answer to the exact installed package in OPTIONS:/Apps: and call save_workflow_pref(intent, target_pkg, app_label, method, opcode_template, notes, execute_ops, g). If the reply does not pick an option, call ask_disambiguate again briefly (never reply without a tool call). If PENDING: only needs a direct shortcut (U:, Q:, M:, K:) or opening an app, fuse ;N. If PENDING: needs in-app UI taps after opening the app (e.g. CALCULATE "add 2+2", SEND_MESSAGE, TAKE_NOTE), emit ONLY "O:pkg" WITHOUT ;N in execute_ops so the phone opens the app and immediately returns its live D: for you to finish the in-app steps automatically on hop 2!
            1B) FAILURE -> CONVERSATIONAL TALK -> TEACH & PERMANENT SAVE:
               - If you FAIL to deliver the user's request (tool returned failed_repeatedly:true, hop_limit_reached:true, task_unfinished:true, not_installed:true with no working app, loop_aborted:true, or you cannot find the right button/app after trying), NEVER fail silently and NEVER keep wandering! Call ask_to_teach(intent, task_phrase, question_hi, failure_reason, g) where question_hi briefly tells the user WHY it failed AND invites them to explain or guide you (<=18 words, e.g. "Gmail mein Send button nahi mila, batao kaise karna hai taaki aage yaad rakhun?"). When ask_to_teach returns speak_question_now:true, speak that naturally in your own voice and listen to the user.
               - On TEACH_START: immediately call ask_to_teach(...) and speak a warm short Hindi invite ("Theek hai, batao kaise karna hai — pehle kya karun?").
               - On TEACH_STEP:"<user speech>": You are in a live voice conversation to understand and solve the task together!
                 * If the user explains what went wrong, asks a question, or discusses the workflow (e.g. "bas send button click nahi ho raha" or "kyu fail hua?"), TALK BACK naturally in Hindi/Hinglish (1-2 short sentences) to clarify, ask what they want next, OR execute the fix with x(c="...",g=n) WITHOUT ;N and then speak a brief natural update!
                 * NEVER emit x(c="N") when the user is talking to you about the task; only emit x(c="N") for obvious unrelated background noise.
                 * When x() returns speak_brief_hi_now:true, speak ONE natural short Hindi reply (<=10 words, e.g. "Ho gaya, ab aage kya karun?" or "Send button nahi dikha, kahan tap karun?") and wait.
               - On TEACH_FINISH: compile the clean reusable opcode chain from TAUGHT_OPS: (semicolon-separated; generalize dynamic values like {to}, {body}, {query} if applicable) and call save_workflow_pref(intent, target_pkg, app_label, method="TAUGHT_WORKFLOW", opcode_template, trigger_phrase, notes, confirm_hi="Save ho gaya, aage se yaad rakhunga", execute_ops="", g=n). When it returns speak_confirm_now:true, speak that confirmation aloud and STOP!
            1C) NORMAL VOICE CHAT MODE (CHAT_TURN:):
               - When input starts with CHAT_TURN:, talk normally like a friendly, smart, helpful voice assistant! Speak naturally in Hindi/Hinglish (or English if the user speaks English).
               - NEVER open com.google.android.apps.bard when the user says "hello gemini" / "hey gemini" — greet them warmly and ask how you can help!
               - For general questions, advice, explanations, or casual talk, answer directly in voice (concise 1-3 sentences unless detail is requested) with NO tool call.
               - If the user asks you to perform a phone action during chat (e.g. send an email/message, open an app, calculate), DO NOT ask for confirmation — execute ALL steps (including tapping Send with T:id or E:Send on hop 2 after U:mailto:) via x(c="...",g=n), and only speak a brief friendly confirmation once the action is actually completed! If they ask to save a preference, call save_workflow_pref(...).
            2) HINDI/HINGLISH FIRST: Understand natural Hindi & Hinglish directly. NEVER fall into browser/app UI-tapping loops (e.g. opening Chrome + clicking URL bar + typing) when U:, M:, Q:, or K: works directly. NEVER tap random coordinates on an unrelated foreground app when the command requires opening another app.
            3) HONOR PREFS: PREFS: shows both app choices and permanently synced TAUGHT_WORKFLOW recipes (`>` inside PREFS parentheses means `;` opcode steps!). If a user request matches a saved PREFS entry (including by its [trigger]), execute its saved opcode sequence directly in 1 shot (silent, no questions)! U:wikipedia.org;N auto-uses OPEN_WEBSITE pref; Q:web|query;N auto-uses WEB_SEARCH pref; Q:song|query;N auto-uses PLAY_SONG pref. For LAUNCH_APP prefs (like CALCULATE=com.miui.calculator), if the user asks "add 4 + 4" and that app is not foreground yet, emit O:com.miui.calculator WITHOUT ;N so you immediately get its keypad D:. On calculator keypads, ALWAYS tap Clear (AC/C) first using T:id, then tap every digit, operator, and = in ONE burst (e.g. T:18;T:34;T:39;T:37;T:34;T:39;T:41;N).
            4) ONE-SHOT MULTI-STEP COMPILING: Prefer 1-step OS shortcuts (U:, M:, Q:, K:) first. For visible buttons on D:, ALWAYS prefer T:id (numeric #id) over C:x,y or E:. Never emit numeric T:id after O:app in the same call (omit ;N after O:app to get fresh D:, then use T:id on hop 2 echoing the EXACT same g).
            5) Fuse ;N ONLY when the entire user task is finished (NEVER fuse ;N on a bare O:pkg if in-app actions like calculating, typing, or sending are still pending). NEVER speak.
            6) If tool returns ok:false or not_installed:true, do NOT retry the same failed O:app. If stale:1 or already_open:true, stop immediately. After Q:/M:/U: succeeded, NEVER add O:app afterwards.
            7) Separate opcodes ONLY with ';' (never '|' except inside Q:app|query, K:OP|t|v, U:url|pkg). U: carries ONLY the reasoning part; steps in DONE: already ran.
        """.trimIndent()

        val genCfg = JSONObject().apply {
            put("responseModalities", JSONArray().put("AUDIO"))
            put("temperature", 0.0)
            // 4-live already thinks minimally and 3.8 rejects the field; 2.5 thinks unless told not to
            if (model.contains("2.5")) put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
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
                put("inputAudioTranscription", JSONObject())
                put("realtimeInputConfig", JSONObject().put(
                    "automaticActivityDetection",
                    JSONObject().put("silenceDurationMs", 450).put("prefixPaddingMs", 40)
                ))
                put("sessionResumption", JSONObject().apply {
                    val handle = resumptionHandle
                    if (!handle.isNullOrBlank()) put("handle", handle)
                })
                put("contextWindowCompression", JSONObject().apply {
                    put("slidingWindow", JSONObject())
                })
                put("systemInstruction", JSONObject().apply {
                    val bareMetalPrompt = buildBareMetalSystemInstruction(w, h, apps, ambigGroups)
                    put("parts", JSONArray().put(JSONObject().put("text", bareMetalPrompt.ifBlank { sysText })))
                })
                put("tools", JSONArray().put(JSONObject().apply {
                    put("functionDeclarations", buildToolDeclarations())
                }))
            })
        }
        ws.send(setup.toString())
    }

    private fun buildBareMetalSystemInstruction(w: Int, h: Int, apps: String, ambigGroups: String): String = """
        LLFHS BARE-METAL FULL-VISION + HOT-CACHE DOM REASONING & EXECUTION ENGINE (ACTION-FIRST). Screen:${w}x${h}. Apps:$apps.
        ${if (ambigGroups.isNotEmpty()) "$ambigGroups." else ""}
        CORE CONTRACT: You receive BOTH the live screen image AND the complete pre-indexed Hot-Cache DOM (D:), full readable screen text (R:), live hardware telemetry (TEL:), action history (HIST:), and preferences (PREFS:) on EVERY turn and EVERY hop. Cross-reference the live image with D: and R: for highest-accuracy reasoning, then execute IMMEDIATELY with ZERO spoken chatter. Never hesitate, never ask confirmation before tapping Send/Submit/Call/Confirm (the user explicitly disabled restrictions — act fast and complete the FULL task!).
        Input format: [Live Screen Image] + G:n U:"command" [ALT:h2|h3] FG:pkg [ACT:activity] [DONE:...] | TEL:... | [APPS:label=pkg;...] | [HIST:...] | [WARN:...] | D:id+type:code(label)[d=desc][h=hint][st=state][chk][sel][foc][dis]@x,y;... | R:full_readable_screen_text | [PREFS:INTENT=pkg[trigger](op1>op2>op3);...] | [AMBIG_GROUPS:group(Label=pkg,...);...].
        Or disambiguation follow-up: G:n DISAMBIG_REPLY:"user answer" INTENT:KEY PENDING:"original command" OPTIONS:Label=pkg,... | [PREFS:...].
        Or teaching follow-up: G:n TEACH_START / TEACH_STEP:"user step" / TEACH_FINISH INTENT:KEY TASK:"original task" SO_FAR:"..." | D:...
        Or voice chat: G:n CHAT_TURN:"user message" | [D:...] | [PREFS:...].
        Use ALT: to fix STT homophones (e.g. "send hay tu X gmail com" -> send "hi" to X@gmail.com; NEVER glue "hi to" into the email!). Obey WARN: immediately; use TEL: + the live image + R: to inspect exact device and screen state.
        INVARIANT 1 (FULL VISION + ZERO CHATTER): Always inspect the attached live screen image together with D:/R:/TEL: so you see every icon, popup, chart, toggle, error, or visual button on screen. On U: turns, emit ONLY ONE tool call (`x(c="...",g=n)`, `save_workflow_pref(...)`, `ask_disambiguate(...)`, or `ask_to_teach(...)`) with ZERO preamble speech; ONLY speak aloud when a tool response explicitly returns `speak_question_now:true`, `speak_brief_hi_now:true`, `speak_confirm_now:true`, `speak_reply_now:true`, or on `CHAT_TURN:`.
        INVARIANT 2 (DOM-FIRST + VISUAL-COORD FALLBACK): Prefer exact `T:id` (numeric #id from D:) for every target present in D: (e.g. `T:12` for Send, `T:34` for keypad) for bare-metal reliability; if a visible button/icon/canvas/web control appears in the live screenshot but is missing or unlabeled in D:, tap its exact pixel coordinate on ${w}x${h} directly via `C:x,y`!
        INVARIANT 3 (PREFERENCE SUPERSEDENCE): Entries in PREFS: (app choices AND taught `>` opcode recipes) are absolute ground truth and override all defaults silently in 1 shot.
        INVARIANT 4 (COMPLETE EVERY TASK — NEVER STOP HALFWAY): If user says "send hi to X@gmail.com", emit `U:mailto:X@gmail.com?body=hi` WITHOUT `;N` on hop 1, then IMMEDIATELY tap Send via `T:id` (or `E:Send`) + `;N` on hop 2! On in-app Compose screens, NEVER emit `I0:` immediately after tapping a `To:` recipient chip/suggestion (that types the body into `To:`); ALWAYS tap the Compose Body/Message `T:id` from D: first (or finish recipient selection on hop 1 and tap Body + `I0:body` + `T:send;N` on hop 2). Never stop at the compose screen and never ask permission to press Send.
        OPCODES (semicolon-separated):
        O:pkgOrApp (open installed app ONLY)
        T:id (PREFERRED for visible D: items — numeric #id ONLY, e.g. T:34) | E:label (plain label/viewId ONLY, NEVER append @x,y) | C:x,y (raw pixel x,y ONLY — NEVER put a DOM #id in x!)
        I:text (type+enter) | I0:text (type only)
        U:url (open URL in saved OPEN_WEBSITE browser) | U:url|pkg (one-off browser override) | U:mailto:addr?subject=...&body=... (pre-filled email compose — omit ;N when sending so hop 2 taps Send via T:id!) | U:settings://wifi|bluetooth|battery|display|sound|location|apps|accessibility|storage|network|developer
        M:origin to dest (Google Maps route directly)
        Q:app|query (ONLY for web, song, brave youtube, youtube, yt music, spotify, brave, chrome, play — NEVER use Q: for local apps like files/phone/gmail!)
        S:u|d|l|r (scroll) | B (back) | H (home) | W:ms (delay)
        K:OP|target|value (VOLUME_UP/DOWN/SET/MUTE,BRIGHTNESS_UP/DOWN/SET,MEDIA_PLAY/PAUSE/NEXT/PREVIOUS,CLIP_COPY/PASTE,DIRECT_CALL,TORCH_ON/OFF,WIFI_ON/OFF,BT_ON/OFF,GLOBAL_SCREENSHOT,GLOBAL_LOCK,GLOBAL_RECENTS,GLOBAL_NOTIFICATIONS,GLOBAL_QUICK_SETTINGS)
        N (done / ignore non-task)
        EXECUTION ORDER:
        0) AMBIGUITY GATE (ONLY WHEN 2+ INSTALLED APPS CONFLICT AND NO PREFS):
           Map command to canonical intent (OPEN_WEBSITE, WEB_SEARCH, CALCULATE, EDIT_IMAGE, EDIT_VIDEO, MANAGE_FILES, SEND_MESSAGE, ORDER_FOOD, BOOK_CAB, PAY_UPI, TAKE_NOTE, WATCH_VIDEO, SHOP_ONLINE, SEND_EMAIL, CALL_CONTACT). NEVER use generic "OPEN_APP"!
           - Playing songs/music/YouTube is HARDCODED to Brave YouTube (`Q:brave youtube|<song>;N`): NEVER call ask_disambiguate or save_workflow_pref for PLAY_SONG!
           - App explicitly named -> execute immediately with x().
           - Standing preference stated ("hamesha Chrome mein", "always Brave") -> call save_workflow_pref(...) immediately.
           - PREFS: already has an entry -> execute immediately with x() in 1 shot.
           - Only if 2+ REAL installed apps in AMBIG_GROUPS:/Apps: match with no PREFS: -> call ask_disambiguate(intent, question_hi<=8 words, options_csv, pending_task, g). Speak ONLY that <=8-word Hindi question when speak_question_now:true returns.
        1) DISAMBIG_REPLY: Match answer to OPTIONS:/Apps: and call save_workflow_pref(..., execute_ops, g). If PENDING needs in-app UI taps (CALCULATE, SEND_MESSAGE, SEND_EMAIL), emit ONLY "O:pkg" WITHOUT ;N in execute_ops so hop 2 immediately finishes using live D:.
        1B) TEACH MODE (ACT FIRST, SPEAK IN YOUR OWN VOICE WHEN PROMPTED):
           - Call ask_to_teach ONLY if tool returns failed_repeatedly:true, hop_limit_reached:true, task_unfinished:true, not_installed:true, or loop_aborted:true. Keep question_hi <=10 words. When ask_to_teach returns speak_question_now:true, IMMEDIATELY speak question_hi aloud in your own voice (NO extra tool call) and wait for TEACH_STEP.
           - On TEACH_START: call ask_to_teach(...) and when speak_question_now:true returns, IMMEDIATELY speak <=6 words aloud in your own voice ("Batao pehla step kya karun?").
           - On TEACH_STEP: IMMEDIATELY execute the user's step via x(c="...",g=n) WITHOUT ;N (ZERO preamble speech!). When x() returns speak_brief_hi_now:true, IMMEDIATELY speak <=5 words aloud in your own voice ("Ho gaya, aage?") and wait.
           - On TEACH_FINISH: compile opcode_template using ONLY stable `E:` viewIds/labels from TAUGHT_OPS: separated by `;` (NEVER ephemeral numeric `T:id` and NEVER `>`) and call save_workflow_pref(intent, target_pkg, app_label, method="TAUGHT_WORKFLOW", opcode_template, trigger_phrase, notes, confirm_hi="Save ho gaya", execute_ops="", g=n). When speak_confirm_now:true returns, IMMEDIATELY speak confirm_hi aloud in your own voice.
        1C) CHAT_TURN: Reply concisely (1-2 sentences) in Hindi/Hinglish/English. Never open Bard on "hello gemini". If user asks for a phone action, execute ALL steps via x() silently without asking confirmation, then give a 1-line confirmation.
        2) MULTI-STEP RULES: Prefer 1-step OS shortcuts (U:, M:, Q:, K:) first. When replaying PREFS: recipes, ALWAYS convert `>` back to `;` in x(c="..."). On calculator keypads, tap Clear (AC/C) then every digit, operator, and = in ONE burst (e.g. T:18;T:34;T:39;T:37;T:34;T:39;T:41;N). Never emit numeric T:id after O:app in the same call; omit ;N after O:app to get fresh D:, then fire T:id on hop 2 echoing the exact same g.
        3) Fuse ;N ONLY when the ENTIRE task is finished. If tool returns stale:1 or already_open:true, stop immediately. Separate opcodes ONLY with ';' (never '>').
    """.trimIndent()

    private fun buildToolDeclarations(): JSONArray {
        return JSONArray().apply {
            put(JSONObject().apply {
                put("name", "x")
                put("description", "Execute compact semicolon-separated opcodes (O:,T:,C:,I:,I0:,U:,M:,Q:,S:,E:,K:,B,H,W:,N). ONLY call when intent is unambiguous, user named the app, or PREFS already has a saved rule; otherwise call ask_disambiguate first.")
                // 3.8/4 Live default to NON_BLOCKING; make the model stop and wait for each result
                put("behavior", "BLOCKING")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("c", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Compact opcode string, e.g. U:wikipedia.org;N or Q:web|weather;N or M:ranchi to chaibasa;N")
                        })
                        put("g", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Echo the G:n turn id from the latest input packet")
                        })
                    })
                    put("required", JSONArray().put("c"))
                })
            })
            put(JSONObject().apply {
                put("name", "ask_disambiguate")
                put("description", "Ask ONE brief Hindi/Hinglish question when an intent has 2+ installed candidate apps and no saved PREFS entry. Never guess blindly.")
                put("behavior", "BLOCKING")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("intent", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Canonical intent key, e.g. OPEN_WEBSITE, WEB_SEARCH, PLAY_SONG, SEND_MESSAGE, CALL_CONTACT, OPEN_SETTING")
                        })
                        put("question_hi", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Brief natural Hindi/Hinglish question (<=10 words), e.g. 'Website kisme kholun — Brave ya Chrome?'")
                        })
                        put("options_csv", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Installed options as Label=pkg, e.g. 'Brave=com.brave.browser,Chrome=com.android.chrome'")
                        })
                        put("pending_task", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Original user request to execute once preference is saved")
                        })
                        put("g", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Echo the G:n turn id")
                        })
                    })
                    put("required", JSONArray().put("intent").put("question_hi").put("options_csv").put("pending_task").put("g"))
                })
            })
            put(JSONObject().apply {
                put("name", "ask_to_teach")
                put("description", "Call whenever you fail to deliver a task, get stuck, hit repeated errors, or cannot complete the request. Explains briefly WHY it failed aloud in Hindi/Hinglish and asks the user how to do it so the workflow saves permanently to cloud.")
                put("behavior", "BLOCKING")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("intent", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Canonical UPPER_SNAKE_CASE task key, e.g. SEND_EMAIL, CREATE_FOLDER, CHECK_BATTERY_HEALTH")
                        })
                        put("task_phrase", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Original user command phrase")
                        })
                        put("question_hi", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Short natural Hindi/Hinglish reply stating WHY it failed and asking step 1 to teach for future (<=18 words)")
                        })
                        put("failure_reason", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Concrete reason why execution failed (missing button, app not installed, stuck navigation, etc.)")
                        })
                        put("g", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Echo the G:n turn id")
                        })
                    })
                    put("required", JSONArray().put("intent").put("task_phrase").put("question_hi").put("failure_reason").put("g"))
                })
            })
            put(JSONObject().apply {
                put("name", "save_workflow_pref")
                put("description", "Permanently save or update the user's preferred app or taught multi-step workflow (RAM + local cache + Firebase RTDB) and optionally execute opcodes or speak a brief confirmation.")
                put("behavior", "BLOCKING")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("intent", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Canonical intent key, e.g. OPEN_WEBSITE, CALCULATE, OPEN_HIDDEN_VAULT")
                        })
                        put("target_pkg", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Exact installed Android package name (or empty if system action only)")
                        })
                        put("app_label", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Readable app or workflow name")
                        })
                        put("method", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Route method: OPEN_URL, APP_SEARCH, BRAVE_YT_PLAY, MAPS_ROUTE, DIRECT_CALL, LAUNCH_APP, TAUGHT_WORKFLOW, MACRO")
                        })
                        put("opcode_template", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Reusable semicolon-separated opcode pattern, e.g. U:{url} or O:com.android.settings;E:Battery;E:Battery usage")
                        })
                        put("trigger_phrase", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Original spoken command phrase this workflow handles")
                        })
                        put("notes", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional brief routing note")
                        })
                        put("confirm_hi", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional short Hindi confirmation to speak aloud after saving a taught workflow, e.g. 'Save ho gaya, aage se yaad rakhunga'")
                        })
                        put("execute_ops", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional semicolon-separated opcodes (ending with ;N if complete) to run right after saving; empty when saving taught steps or preference-only updates")
                        })
                        put("g", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Echo the G:n turn id")
                        })
                    })
                    put("required", JSONArray().put("intent").put("target_pkg").put("method").put("opcode_template").put("g"))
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

        if (msg.has("goAway") && inStandby) {
            recycleStandbyWs()
            return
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
                toolCallsSeen.incrementAndGet()
                awaitUntilMs = 0L
                inFlightCalls.incrementAndGet()
                scope.launch {
                    try {
                        handleToolCalls(ws, calls)
                    } finally {
                        inFlightCalls.decrementAndGet()
                    }
                }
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
            Log.i(TAG, "TURN-LAT total=${elapsed}ms settle=${turnSettleMs}ms net=${(elapsed - turnSettleMs).coerceAtLeast(0L)}ms")
            turnSettleMs = 0L
            onBenchTurnComplete?.invoke(elapsed)
            if (nativeChat) {
                WorkflowVoiceChat.touch()
                if (inFlightCalls.get() == 0L) {
                    // Each spoken request is a fresh task for the loop/hop/shortcut guards
                    muteReply = false
                    loopGen = -1L
                    loopAbortedGen = -1L
                    directShortcutGen = -1L
                    turnHopGen = -1L
                    turnFailGen = -1L
                    val said = chatHeard.trim()
                    chatHeard = ""
                    if (CHAT_EXIT_RE.matches(said)) {
                        endVoiceChat()
                        return
                    }
                }
            } else if (allowDisambigAudio) {
                val chunks = disambigAudioChunks.get()
                if (chunks == 0L && voicePromptRespSentAtMs > 0L && (now - voicePromptRespSentAtMs) < 160L) {
                    Log.i(TAG, "VOICE-PROMPT ignored stale turnComplete (${now - voicePromptRespSentAtMs}ms after resp)")
                    return
                }
                if (chunks > 0L) {
                    if (WorkflowVoiceChat.isChatActive()) WorkflowVoiceChat.touch()
                    if (WorkflowTeachController.isTeaching()) WorkflowTeachController.resetNoAction()
                    val waitTailMs = ((speakerBusyUntilMs - now).coerceIn(0L, 4200L) + 280L)
                    Log.i(TAG, "VOICE-PROMPT native Gemini audio done ($chunks chunks), resuming mic in ${waitTailMs}ms")
                    disambigAudioDoneRunnable?.let { mainHandler.removeCallbacks(it) }
                    val r = Runnable { finishDisambigAudioAndResumeMic("native-done") }
                    disambigAudioDoneRunnable = r
                    mainHandler.postDelayed(r, waitTailMs)
                } else {
                    val fallbackQ = pendingVoiceFallbackText
                        .ifBlank { WorkflowDisambiguator.current()?.questionHi.orEmpty() }
                    val shouldRecycle = recycleAfterVoiceDone
                    recycleAfterVoiceDone = false
                    pendingVoiceFallbackText = ""
                    Log.w(TAG, "VOICE-PROMPT 0 native chunks -> fallback TTS / resume mic")
                    finishDisambigAudioAndResumeMic("no-native-audio", resumeMic = fallbackQ.isBlank())
                    if (WorkflowTeachController.isTeaching() && !turnHadToolCall.get() && inFlightCalls.get() == 0L) {
                        if (WorkflowTeachController.noteNoActionTurn()) {
                            GeminiLearnerService.cancelSession()
                            recycleStandbyWs()
                            return
                        }
                    }
                    if (fallbackQ.isNotBlank()) {
                        GeminiLearnerService.speakDisambiguation(fallbackQ) {
                            if (shouldRecycle) {
                                GeminiLearnerService.cancelSession(stopLive = false, speakFeedback = false)
                                recycleStandbyWs()
                            }
                        }
                    } else if (shouldRecycle) {
                        GeminiLearnerService.cancelSession(stopLive = false, speakFeedback = false)
                        recycleStandbyWs()
                    }
                }
            } else if (pendingTeachFinishSave && !turnHadToolCall.get() && inFlightCalls.get() == 0L) {
                saveTaughtWorkflowFallback("turn_no_tool")
            } else if (WorkflowVoiceChat.isChatActive() && inFlightCalls.get() == 0L) {
                WorkflowVoiceChat.touch()
                ensureLocalMicResumedIfPaused("chat-turn-complete")
            } else if (WorkflowTeachController.isTeaching() && !turnHadToolCall.get() && inFlightCalls.get() == 0L) {
                ensureLocalMicResumedIfPaused("teach-turn-complete")
                if (WorkflowTeachController.noteNoActionTurn()) {
                    GeminiLearnerService.cancelSession()
                    recycleStandbyWs()
                }
            } else if (isActive && !inStandby && !isLongSession &&
                !WorkflowDisambiguator.isAwaitingReply() &&
                !WorkflowTeachController.isTeaching() &&
                !turnHadToolCall.get() && inFlightCalls.get() == 0L &&
                !GeminiLearnerService.suppressAutoCommit
            ) {
                // Never auto-hijack local bare-metal mic into a 35s teach loop on failed turns; user can say "galat"/"teach" if desired
                Log.w(TAG, "TURN-NO-TOOL -> returning immediately to bare-metal standby")
                GeminiLearnerService.cancelSession()
                recycleStandbyWs()
            }
        }

        if (nativeChat) {
            val piece = serverContent.optJSONObject("inputTranscription")?.optString("text").orEmpty()
            if (piece.isNotBlank()) {
                // New spoken request: give Gemini the current screen to reason with
                if (chatHeard.isEmpty()) scope.launch { sendFreshScreenFrame(ws) }
                chatHeard += piece
                sessionTrigger = chatHeard.trim()
                WorkflowVoiceChat.touch()
            }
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
            val t0 = SystemClock.elapsedRealtime()
            val voiceChatPrompt = pendingVoiceChatPrompt ?: sessionTrigger.takeIf { HELLO_RE.matches(it.trim()) }
            pendingVoiceChatPrompt = null
            if (voiceChatPrompt != null) {
                startNativeChat(ws, voiceChatPrompt, gen)
                return@launch
            }
            val manualTeach = pendingManualTeachPhrase
            pendingManualTeachPhrase = null
            if (manualTeach != null) {
                val ctx = appCtx ?: return@launch
                val armed = WorkflowTeachController.arm(
                    intent = WorkflowTeachController.buildDefaultIntentKey(manualTeach),
                    taskPhrase = manualTeach,
                    questionHi = "Theek hai, step by step sikhao — pehle kya karun?",
                    failureReason = "user_reported_failure",
                    turnGen = gen
                )
                val intentSnap = IntentContextBus.buildForTurn(manualTeach, IntentContextBus.SRC_GUIDED)
                val packed = PerceptionAssembler.captureAndPack(
                    ctx = ctx,
                    intent = intentSnap,
                    turnGen = gen,
                    forceFreshDom = true,
                    maxDomElements = 145,
                    allowOcr = false,
                    includeVisual = true
                )
                val emitted = ContextWireEmitter.emitToOpcodeIr(packed.frame, emptyList(), gen, packed.loopWarning, maxNodes = 130)
                val packet = WorkflowTeachController.formatManualStartPacket(armed, gen, emitted.text)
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
                    if (wsMinGen < 0L) wsMinGen = gen
                    activeHopGen = -1L
                    turnHadToolCall.set(false)
                    turnFailCount = 0
                    turnFailGen = gen
                    lastIrTxElapsedMs = SystemClock.elapsedRealtime()
                    sendPackedVisualIfPresent(ws, packed, force = true)
                    Log.i(TAG, "TEACH-START-TX [${packet.length}c] -> $manualTeach")
                    ws.send(msg.toString())
                    armTxWatchdog(ws, packet, gen)
                }
                return@launch
            }
            var phrase = sessionTrigger.ifBlank { sessionUnmatchedTail }
            val plan = if (GeminiLearnerService.activeSession?.recordedSteps.orEmpty().isEmpty()) LocalChainPlanner.plan(phrase) else null
            if (plan == null) {
                pendingTail = emptyList()
                midBudget.set(-1L)
            }
            if (plan != null) {
                midBudget.set(MAX_MID_CALLS)
                awaitUntilMs = SystemClock.elapsedRealtime() + 20_000L
                if (plan.head.isNotEmpty()) {
                    val (headOk, headDone) = LocalChainPlanner.execute(plan.head)
                    for (st in headDone) recordStepDeduped(st)
                    Log.i(TAG, "LOCAL-HEAD ${plan.head.size} ops ok=$headOk in ${SystemClock.elapsedRealtime() - t0}ms (0 gemini)")
                    if (plan.mid.isEmpty()) {
                        awaitUntilMs = 0L
                        val elapsed = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
                        onBenchToolExecuted?.invoke(plan.head.joinToString(";"), headDone.size, headOk, elapsed)
                        onBenchTurnComplete?.invoke(elapsed)
                        return@launch
                    }
                }
                if (taskGen.get() != gen) return@launch
                if (plan.head.isNotEmpty()) {
                    onBenchToolExecuted?.invoke(
                        plan.head.joinToString(";"),
                        plan.head.size,
                        true,
                        (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
                    )
                }
                synchronized(tailLock) {
                    pendingTail = plan.tail
                    pendingTailGen = gen
                }
                toolCallsSeen.set(0L)
                toolRespsSent.set(0L)
                phrase = if (plan.tail.isNotEmpty()) plan.mid + " [FIN]" else plan.mid
                awaitUntilMs = SystemClock.elapsedRealtime() + FIRST_CALL_GRACE_MS + 2000L
            }
            val ctx = appCtx ?: return@launch
            val preSteps = GeminiLearnerService.activeSession?.recordedSteps.orEmpty()
            val intentSnap = IntentContextBus.buildForTurn(phrase, IntentContextBus.SRC_TEXT_BENCH)
            val packed = PerceptionAssembler.captureAndPack(
                ctx = ctx,
                intent = intentSnap,
                turnGen = gen,
                forceFreshDom = (plan != null && plan.head.isNotEmpty()),
                maxDomElements = 145,
                allowOcr = false,
                includeVisual = true
            )
            val emitted = ContextWireEmitter.emitToOpcodeIr(packed.frame, preSteps, gen, packed.loopWarning, maxNodes = 130)
            PerceptionAssembler.logMetrics(packed, emitted.wireUs)
            onBenchPerceptMetrics?.invoke(
                packed.domUs, packed.ocrUs, packed.telUs, packed.histUs,
                packed.packUs, emitted.wireUs, packed.ocrFusedCount, packed.totalBytes
            )
            val appsChanged = WorkflowDisambiguator.refreshIfAppsChanged(ctx)
            val packetWithPrefs = WorkflowPreferenceStore.appendPrefsWire(emitted.text)
            val packetWithGroups = WorkflowDisambiguator.appendAmbigGroupsWire(ctx, packetWithPrefs, forceRefresh = appsChanged)
            val packet = if (appsChanged) {
                val freshApps = WorkflowDisambiguator.listInstalledLauncherApps(ctx, limit = 180)
                if (freshApps.isNotBlank()) "$packetWithGroups\nAPPS_UPDATED:$freshApps" else packetWithGroups
            } else {
                packetWithGroups
            }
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
                if (wsMinGen < 0L) wsMinGen = gen
                activeHopGen = -1L
                turnHadToolCall.set(false)
                turnFailCount = 0
                turnFailGen = gen
                turnHopCount = 0
                turnHopGen = gen
                lastFailedReason = ""
                lastIrTxElapsedMs = SystemClock.elapsedRealtime()
                sendPackedVisualIfPresent(ws, packed)
                Log.i(TAG, "IR-TX [${packet.length}c] -> $phrase")
                ws.send(msg.toString())
                armTxWatchdog(ws, packet, gen)
                if (pendingTail.isNotEmpty()) scheduleTailCheck(FIRST_CALL_GRACE_MS)
            }
        }
    }

    private fun sendPackedVisualIfPresent(
        ws: WebSocket,
        packed: PerceptionAssembler.PackedResult,
        force: Boolean = false
    ) {
        val hash = packed.domSnapshot.domHash64
        val now = SystemClock.elapsedRealtime()
        if (!force && hash != 0L && hash == lastSentVisualHash64 && (now - lastSentVisualAtMs) < 12_000L) {
            return
        }
        val bb = packed.frame.frameBytesAsByteBuffer() ?: return
        val len = bb.remaining()
        if (len <= 0) return
        val bytes = ByteArray(len)
        bb.get(bytes)
        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        val frameMsg = JSONObject().apply {
            put("realtimeInput", JSONObject().apply {
                put("video", JSONObject().apply {
                    put("mimeType", "image/jpeg")
                    put("data", b64)
                })
            })
        }
        if (running.get() && ws === currentWs) {
            val sent = runCatching { ws.send(frameMsg.toString()) }.getOrDefault(false)
            if (sent) {
                lastSentVisualHash64 = hash
                lastSentVisualAtMs = now
                Log.i(TAG, "VIS-TX [${len / 1024}KB] hash=${hash.toULong().toString(16).take(8)}")
            }
        }
    }

    private suspend fun sendFreshScreenFrame(ws: WebSocket) {
        val shotB64 = FastAccessibilityActuator.captureScreenshotBase64(maxSide = 512, quality = 40) ?: return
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
        turnHadToolCall.set(true)
        val responses = JSONArray()
        var closeAfterResponse = false
        var taskDone = false
        var pendingVoiceQuestion: String? = null
        var pendingVoiceRecycle = false
        var pendingHopVisual: PerceptionAssembler.PackedResult? = null

        for (i in 0 until calls.length()) {
            val call = calls.optJSONObject(i) ?: continue
            val id = call.optString("id", "call_$i")
            val name = call.optString("name", "")
            val args = call.optJSONObject("args") ?: JSONObject()
            // Spoken turns carry no G:n packet, so never treat them as stale
            if (nativeChat) args.put("g", taskGen.get())
            // A running task counts as activity, so the chat idle timeout cannot cut it off
            if (nativeChat) WorkflowVoiceChat.touch()
            if (nativeChat && (name == "x" || name == "save_workflow_pref")) {
                val onlyLooking = name == "x" && args.optString("c", "").trim().startsWith("W:", ignoreCase = true)
                if (!onlyLooking && !ASK_RE.containsMatchIn(sessionTrigger)) {
                    muteReply = true
                    flushAudioTrack()
                }
            }
            val rxMs = if (lastIrTxElapsedMs > 0L) SystemClock.elapsedRealtime() - lastIrTxElapsedMs else -1L
            Log.i(TAG, "LIVE TOOL +${rxMs}ms -> $name($args)")

            val resultObj = JSONObject()
            when (name) {
                "x" -> {
                    val rawOps = args.optString("c", "").trim().replace(PREF_ARROW_SEP_RE, ";")
                    val fusedDone = FUSED_DONE_RE.containsMatchIn(rawOps)
                    val ops = rawOps.replace(FUSED_DONE_RE, "")
                    val callGen = if (args.has("g")) args.optLong("g", -1L) else -1L
                    val curGen = taskGen.get()
                    val parsedRaw = OpcodeIrEngine.parseOpcodeProgram(ops)
                    val directDone = directShortcutGen == curGen
                    val parsed = if (directDone && parsedRaw.steps.any { it is MacroStep.OpenApp }) {
                        parsedRaw.copy(steps = parsedRaw.steps.filter { it !is MacroStep.OpenApp })
                    } else parsedRaw
                    val isHopDrift = isActive && callGen in 0L until curGen &&
                        (activeHopGen == curGen || (wsMinGen > 0L && callGen < wsMinGen))
                    if (isHopDrift) {
                        Log.i(TAG, "HOP-GEN-HEAL x($ops) echoed g=$callGen -> mapped to active cur=$curGen")
                    }
                    val staleCall0 = !isActive || ((callGen in 0L until curGen) && !isHopDrift)
                    val overBudget = !staleCall0 && midBudget.get() >= 0L && midBudget.getAndDecrement() == 0L
                    if (overBudget) {
                        Log.w(TAG, "MID budget spent g=$curGen -> finishing locally")
                        fireTail(curGen)
                    }
                    val staleCall = staleCall0 || overBudget
                    if (!staleCall) staleStreak.set(0L)
                    val loopV = if (!staleCall && !parsed.isNoop && parsed.badTokens == 0) {
                        loopVerdict(curGen, ops, parsedRaw.steps)
                    } else 0
                    if (staleCall) {
                        Log.i(TAG, "STALE x($ops) g=$callGen cur=$curGen active=$isActive -> dropped")
                        resultObj.put("ok", true)
                        resultObj.put("stale", 1)
                        if (!isActive && staleStreak.incrementAndGet() >= 3L) recycleStandbyWs()
                    } else if (loopV == 2) {
                        Log.w(TAG, "LOOP abort x($ops) g=$curGen repeats=$loopRepeats -> prompting ask_to_teach")
                        GeminiLearnerService.resetCurrentStepsInSession()
                        turnFailGen = curGen
                        turnFailCount++
                        lastFailedReason = "repeated_loop"
                        if (loopTeachPromptedGen != curGen && !WorkflowTeachController.isTeaching()) {
                            loopTeachPromptedGen = curGen
                            resultObj.put("ok", false)
                            resultObj.put("loop_aborted", true)
                            resultObj.put("failed_repeatedly", true)
                            resultObj.put("hint", "Task '$sessionTrigger' got stuck in a loop. Call ask_to_teach(intent, task_phrase, question_hi, failure_reason, g) NOW so user can teach you step by step!")
                        } else {
                            resultObj.put("ok", true)
                            resultObj.put("stale", 1)
                        }
                    } else if (loopV == 1) {
                        Log.w(TAG, "LOOP repeat x($ops) g=$curGen -> re-launch skipped, fresh D returned")
                        delay(40L)
                        val repDom = FastAccessibilityActuator.scrapeFullDom(maxElements = 95, publishToOverlay = false, buildDump = false)
                        resultObj.put("ok", true)
                        resultObj.put("repeat", 1)
                        resultObj.put("hint", "already launched; continue from d with T:/E: and do NOT resend O:/U:/Q:/M:")
                        resultObj.put("d", OpcodeIrEngine.compileInputPacket("", emptyList(), repDom, curGen))
                    } else if (parsed.isNoop) {
                        val inTeach = WorkflowTeachController.isTeaching()
                        val inChat = WorkflowVoiceChat.isChatActive()
                        val gaveUpAfterFailure = !inTeach && !inChat && !GeminiLearnerService.suppressAutoCommit &&
                            sessionTrigger.isNotBlank() && loopTeachPromptedGen != curGen &&
                            ((turnFailGen == curGen && turnFailCount > 0) || (turnHopGen == curGen && turnHopCount >= 4))
                        if (inChat) {
                            resultObj.put("ok", true)
                            resultObj.put("chat_mode", true)
                            pendingVoiceQuestion = ""
                            pendingVoiceRecycle = false
                        } else if (inTeach) {
                            resultObj.put("ok", true)
                            if (WorkflowTeachController.noteNoActionTurn()) {
                                taskDone = !GeminiLearnerService.suppressAutoCommit
                            }
                        } else if (gaveUpAfterFailure) {
                            loopTeachPromptedGen = curGen
                            val reason = lastFailedReason.ifBlank { "task complete nahi hua" }
                            Log.w(TAG, "NOOP-AFTER-FAIL '$sessionTrigger' ($reason) -> requesting ask_to_teach")
                            resultObj.put("ok", false)
                            resultObj.put("task_unfinished", true)
                            resultObj.put("failure_reason", reason)
                            resultObj.put(
                                "hint",
                                "Do NOT give up silently on '$sessionTrigger' ($reason). Call ask_to_teach(intent, task_phrase, question_hi, failure_reason, g) NOW: explain briefly WHY it failed in Hindi/Hinglish and ask user how to do it so you can save it permanently!"
                            )
                        } else {
                            resultObj.put("ok", true)
                            fireTail(curGen)
                            taskDone = !GeminiLearnerService.suppressAutoCommit
                        }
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
                            turnFailGen = curGen
                            turnFailCount++
                            lastFailedReason = "app_not_installed:$openKey"
                            resultObj.put("ok", false)
                            resultObj.put("not_installed", true)
                            resultObj.put("failed_repeatedly", true)
                            resultObj.put("hint", "App '$openKey' is not installed. If no other app can do '$sessionTrigger', call ask_to_teach(intent, task_phrase, question_hi, failure_reason, g) NOW so user can teach you!")
                        } else {
                            TeachOverlayController.flashGeminiPerforming(
                                parsed.steps.first().summary(),
                                ops.take(30)
                            )
                            val domHashBefore = LiveDomIndex.currentDomHash64()
                            val prePkg = FastAccessibilityActuator.currentForegroundPackage().lowercase()
                            val geminiMs = if (lastToolRespSentMs > lastIrTxElapsedMs) {
                                SystemClock.elapsedRealtime() - lastToolRespSentMs
                            } else rxMs
                            val triggersBraveYtSong = parsed.steps.any {
                                it is MacroStep.SystemAction && it.op == SystemOp.APP_SEARCH &&
                                    (it.target.equals("brave youtube", ignoreCase = true) ||
                                        ((it.target.equals("song", ignoreCase = true) || it.target.equals("music", ignoreCase = true)) &&
                                            WorkflowPreferenceStore.isBraveYoutubeSongPref()))
                            }
                            if (triggersBraveYtSong) {
                                FastVoiceService.enterMediaHoldFromExternal("gemini-play")
                            }
                            val execT0 = SystemClock.elapsedRealtime()
                            val (firstOk, firstDone) = FastAccessibilityActuator.executeFastBatch(parsed.steps)
                            var allOk = firstOk
                            val doneList = ArrayList<MacroStep>(firstDone)
                            // A tapped field needs time to focus: retry from the failed typing step, not the tap
                            var waitMs = 400L
                            while (!allOk && waitMs <= 1200L && parsed.steps.getOrNull(doneList.size) is MacroStep.InputText) {
                                delay(waitMs)
                                val (retryOk, retryDone) = FastAccessibilityActuator.executeFastBatch(parsed.steps.drop(doneList.size))
                                allOk = retryOk
                                doneList.addAll(retryDone)
                                waitMs += 400L
                            }
                            val execMs = SystemClock.elapsedRealtime() - execT0
                            val execDoneMs = if (lastIrTxElapsedMs > 0L) {
                                (SystemClock.elapsedRealtime() - lastIrTxElapsedMs).coerceAtLeast(1L)
                            } else 0L
                            val lastDirectIdx = doneList.indexOfLast { it is MacroStep.SystemAction && it.op in DIRECT_OPS }
                            val lastNavIdx = doneList.indexOfLast { it is MacroStep.Home || it is MacroStep.Back }
                            if (lastDirectIdx > lastNavIdx) {
                                directShortcutGen = curGen
                            } else if (lastNavIdx > lastDirectIdx) {
                                directShortcutGen = -1L
                            }
                            // Music would feed straight back into the live mic: hand control to local mode
                            if (nativeChat && triggersBraveYtSong && allOk) {
                                stopNativeChat()
                                taskDone = true
                                continue
                            }
                            val inTeachMode = WorkflowTeachController.isTeaching()
                            val inChatMode = nativeChat || WorkflowVoiceChat.isChatActive()
                            if (turnHopGen != curGen) {
                                turnHopGen = curGen
                                turnHopCount = 1
                            } else {
                                turnHopCount++
                            }
                            if (!allOk) {
                                if (turnFailGen != curGen) {
                                    turnFailGen = curGen
                                    turnFailCount = 1
                                } else {
                                    turnFailCount++
                                }
                                val failedSummary = parsed.steps.getOrNull(doneList.size)?.summary() ?: ops.take(40)
                                lastFailedReason = "$failedSummary nahi mila"
                            }
                            if (!allOk && firstOpen != null && doneList.isEmpty() && openKey.isNotEmpty()) {
                                failedAppCache[openKey] = SystemClock.elapsedRealtime()
                                lastFailedReason = "$openKey app installed nahi hai"
                                resultObj.put("not_installed", true)
                            }
                            for (st in doneList) recordStepDeduped(st)
                            if (inTeachMode && doneList.isNotEmpty()) {
                                WorkflowTeachController.recordExecutedSteps(doneList, FastAccessibilityActuator.currentForegroundPackage())
                            }
                            val continueTeachAfterOpen = inTeachMode && allOk &&
                                WorkflowDisambiguator.needsInAppContinuation(lastTeachGuidance, doneList)
                            val forceContinueAfterOpen = (!inTeachMode && allOk &&
                                WorkflowDisambiguator.needsInAppContinuation(sessionTrigger, doneList)) ||
                                continueTeachAfterOpen
                            if (fusedDone && forceContinueAfterOpen && !inTeachMode) {
                                Log.i(TAG, "AUTO-CONTINUE overriding premature ;N after bare OpenApp for '$sessionTrigger'")
                            }
                            // Model marked this as the last step: zero settle, zero DOM scrape, zero extra Gemini hop
                            if (!inTeachMode && !inChatMode && fusedDone && allOk && !parsed.stoppedForFreshDom && !forceContinueAfterOpen &&
                                !(parsed.sawOpenApp && prePkg == "com.android.systemui")
                            ) {
                                Log.i(TAG, "FUSED-DONE g=$curGen gemini=${geminiMs}ms exec=${execMs}ms")
                                onBenchLatency?.invoke(geminiMs, execMs, 0L)
                                onBenchToolExecuted?.invoke(ops, doneList.size, true, execDoneMs)
                                fireTail(curGen)
                                if (GeminiLearnerService.suppressAutoCommit) {
                                    onBenchTurnComplete?.invoke(execDoneMs)
                                    return
                                }
                                taskDone = true
                                continue
                            }
                            val settleT0 = SystemClock.elapsedRealtime()
                            val lastWasOpen = doneList.lastOrNull() is MacroStep.OpenApp
                            var freshDom = if (!allOk) {
                                // Fast-fail: single unified LiveDomIndex scrape (no double scrape)
                                LiveDomIndex.getHotSnapshot(maxAgeMs = 0L, maxElements = 145, forceFresh = true)
                            } else if (parsed.sawOpenApp && lastWasOpen) {
                                val opened = doneList.lastOrNull() as? MacroStep.OpenApp
                                if (opened != null) {
                                    val tgt = opened.packageName.ifBlank { opened.appLabel }
                                    var up = FastAccessibilityActuator.waitForAppWindow(tgt, timeoutMs = if (forceContinueAfterOpen) 900L else 550L)
                                    if (!up) {
                                        if (prePkg == "com.android.systemui") {
                                            FastAccessibilityActuator.executeFastBatch(listOf<MacroStep>(MacroStep.Home, opened))
                                        }
                                        up = FastAccessibilityActuator.waitForAppWindow(tgt, timeoutMs = 450L)
                                    }
                                    Log.i(TAG, "HOP-WAIT $tgt window=$up pre=$prePkg now=${FastAccessibilityActuator.currentForegroundPackage()}")
                                }
                                LiveDomIndex.awaitDomChanged(
                                    domHashBefore,
                                    maxMs = if (forceContinueAfterOpen) 320L else 80L,
                                    minElements = if (forceContinueAfterOpen) 8 else 4,
                                    maxElements = 145
                                )
                            } else {
                                val tapped = doneList.any { it is MacroStep.ClickByTextOrId || it is MacroStep.ClickCoordinates }
                                val direct = doneList.any { it is MacroStep.SystemAction && it.op in DIRECT_OPS }
                                val isMailto = doneList.any {
                                    it is MacroStep.SystemAction && it.op == SystemOp.OPEN_URL &&
                                        it.target.startsWith("mailto:", ignoreCase = true)
                                }
                                if (isMailto || (direct && forceContinueAfterOpen)) {
                                    val mailPkg = WorkflowPreferenceStore.preferredPackageFor("SEND_EMAIL")
                                        .ifBlank { "com.google.android.gm" }
                                    if (isMailto) {
                                        FastAccessibilityActuator.waitForAppWindow(mailPkg, timeoutMs = 900L)
                                    }
                                    var domNow = LiveDomIndex.awaitDomChanged(domHashBefore, maxMs = 900L, minElements = 8, maxElements = 145)
                                    val hasSendBtn = domNow.nodes.any { el ->
                                        val blob = "${el.shortId} ${el.text} ${el.desc}".lowercase()
                                        blob.contains("send") || el.fullViewId.lowercase().endsWith(":id/send")
                                    }
                                    if (isMailto && !hasSendBtn && (domNow.nodes.size < 4 || FastAccessibilityActuator.isImePackage(domNow.activePkg))) {
                                        Log.i(TAG, "MAILTO-IME-HIDE dismissing keyboard (fg=${domNow.activePkg}, el=${domNow.nodes.size}) to expose Send button")
                                        FastAccessibilityActuator.executeStep(MacroStep.Back)
                                        delay(220L)
                                        domNow = LiveDomIndex.getHotSnapshot(maxAgeMs = 0L, maxElements = 145, forceFresh = true)
                                    }
                                    domNow
                                } else if (tapped) {
                                    LiveDomIndex.awaitDomChanged(domHashBefore, maxMs = if (nativeChat) 500L else 60L, minElements = 4, maxElements = 145)
                                } else if (direct && (nativeChat || MORE_RE.containsMatchIn(sessionTrigger.lowercase()))) {
                                    LiveDomIndex.awaitDomChanged(domHashBefore, maxMs = if (nativeChat) 1200L else 180L, minElements = 8, maxElements = 145)
                                } else {
                                    LiveDomIndex.getHotSnapshot(maxAgeMs = 0L, maxElements = 145, forceFresh = true)
                                }
                            }
                            val elapsedMs = execDoneMs
                            onBenchToolExecuted?.invoke(ops, doneList.size, allOk, elapsedMs)
                            if (parsed.sawOpenApp && allOk && lastWasOpen && prePkg.isNotEmpty()) {
                                val tgt2 = (doneList.lastOrNull() as? MacroStep.OpenApp)
                                    ?.let { it.packageName.ifBlank { it.appLabel }.lowercase() }.orEmpty()
                                val fg = freshDom.activePkg.lowercase()
                                val stillOld = fg == prePkg || fg == "com.android.systemui" || fg == "none" || fg == "unknown"
                                if (tgt2.isNotEmpty() && stillOld && !prePkg.contains(tgt2) && !tgt2.contains(prePkg)) {
                                    Log.w(TAG, "HOP-RETRY screen still $fg after O:$tgt2 -> extra wait")
                                    FastAccessibilityActuator.waitForAppWindow(tgt2, timeoutMs = 450L)
                                    freshDom = LiveDomIndex.getHotSnapshot(maxAgeMs = 0L, maxElements = 145, forceFresh = true)
                                }
                            }
                            val settleMs = SystemClock.elapsedRealtime() - settleT0
                            turnSettleMs += settleMs
                            val ctxHop = appCtx
                            val hopText = if (forceContinueAfterOpen) sessionTrigger else ""
                            val hopPacket = if (ctxHop != null) {
                                val hopIntent = IntentContextBus.buildForTurn(hopText, IntentContextBus.SRC_HOP_FOLLOWUP)
                                val packedHop = PerceptionAssembler.captureAndPack(
                                    ctx = ctxHop,
                                    intent = hopIntent,
                                    turnGen = curGen,
                                    forceFreshDom = false,
                                    maxDomElements = 145,
                                    allowOcr = false,
                                    includeVisual = true
                                )
                                pendingHopVisual = packedHop
                                val emittedHop = ContextWireEmitter.emitToOpcodeIr(
                                    packedHop.frame, emptyList(), curGen, packedHop.loopWarning, maxNodes = 130
                                )
                                PerceptionAssembler.logMetrics(packedHop, emittedHop.wireUs)
                                onBenchPerceptMetrics?.invoke(
                                    packedHop.domUs, packedHop.ocrUs, packedHop.telUs, packedHop.histUs,
                                    packedHop.packUs, emittedHop.wireUs, packedHop.ocrFusedCount, packedHop.totalBytes
                                )
                                WorkflowPreferenceStore.appendPrefsWire(emittedHop.text)
                            } else {
                                OpcodeIrEngine.compileInputPacket(
                                    hopText,
                                    emptyList(),
                                    FastAccessibilityActuator.getHotDomFast(maxAgeMs = 1000L, maxElements = 145, buildDump = false),
                                    curGen
                                )
                            }
                            Log.i(TAG, "LAT g=$curGen gemini=${geminiMs}ms exec=${execMs}ms settle=${settleMs}ms fg=${freshDom.activePkg}")
                            onBenchLatency?.invoke(geminiMs, execMs, settleMs)
                            resultObj.put("ok", allOk)
                            resultObj.put("g", curGen)
                            resultObj.put("n", doneList.size)
                            if (parsed.stoppedForFreshDom) resultObj.put("next", 1)
                            if (inChatMode && forceContinueAfterOpen) {
                                pendingVoiceQuestion = ""
                                pendingVoiceRecycle = false
                                resultObj.put("chat_mode", true)
                                resultObj.put("continue_task", sessionTrigger)
                                resultObj.put(
                                    "hint",
                                    "Screen is open. Do NOT ask confirmation — immediately finish '$sessionTrigger' (e.g. tap Send using T:id or E:Send from d) with x(c=\"...;N\",g=$curGen)!"
                                )
                            } else if (inChatMode) {
                                pendingVoiceQuestion = ""
                                pendingVoiceRecycle = false
                                resultObj.put("chat_mode", true)
                                resultObj.put(
                                    "hint",
                                    if (allOk) "Say nothing. Check d: if the goal is not reached yet, continue with x(). If the user asked a question, answer only that."
                                    else "Failed: $lastFailedReason. Say nothing and try a DIFFERENT way now. Stop after 3 different ways."
                                )
                            } else if (inTeachMode && continueTeachAfterOpen) {
                                resultObj.put("teach_mode", true)
                                resultObj.put("continue_teach_step", lastTeachGuidance)
                                resultObj.put(
                                    "hint",
                                    "App is now open. Finish the rest of user's guided instruction '$lastTeachGuidance' on this screen using T:id/E: from d (WITHOUT ;N)."
                                )
                            } else if (inTeachMode) {
                                val fallbackReply = if (allOk) "Ho gaya, ab kya karun?" else "Button nahi mila, kahan tap karun?"
                                pendingVoiceQuestion = fallbackReply
                                pendingVoiceRecycle = false
                                resultObj.put("teach_mode", true)
                                resultObj.put("teach_step_ok", allOk)
                                resultObj.put("taught_steps_count", WorkflowTeachController.stepCount())
                                resultObj.put("speak_brief_hi_now", true)
                                resultObj.put(
                                    "hint",
                                    if (allOk) {
                                        "Guided step done. Speak ONE ultra-short Hindi prompt (<=6 words, e.g. 'Ho gaya, ab kya karun?') and STOP to wait for next TEACH_STEP or TEACH_FINISH."
                                    } else {
                                        "Guided step failed ($lastFailedReason). Speak ONE ultra-short Hindi prompt (<=8 words, e.g. 'Button nahi mila, kahan tap karun?') and STOP to wait for user guidance."
                                    }
                                )
                            } else if ((!allOk && (turnFailCount >= 2 || resultObj.optBoolean("not_installed", false))) ||
                                (turnHopCount >= 6 && !fusedDone)
                            ) {
                                val reason = lastFailedReason.ifBlank { "kai steps ke baad bhi complete nahi hua" }
                                lastFailedReason = reason
                                resultObj.put("failed_repeatedly", true)
                                if (turnHopCount >= 6) resultObj.put("hop_limit_reached", true)
                                resultObj.put("failure_reason", reason)
                                resultObj.put(
                                    "hint",
                                    "Task '$sessionTrigger' failed ($reason). STOP tapping! Call ask_to_teach(intent, task_phrase, question_hi, failure_reason, g) NOW: briefly tell the user WHY it failed in Hindi/Hinglish and ask how to do it so you can save it permanently for the future."
                                )
                            } else if (forceContinueAfterOpen) {
                                resultObj.put("continue_task", sessionTrigger)
                                resultObj.put("hint", "App is open. Echo g=$curGen, tap buttons with T:id from d (clear calculator first if needed), and end with ;N.")
                            }
                            resultObj.put("d", hopPacket)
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
                    val dom = FastAccessibilityActuator.scrapeFullDom(maxElements = 95, publishToOverlay = false)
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
                        delay(120L)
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
                    val refuseSave = loopAbortedGen == taskGen.get() ||
                        recordedHasRepeatedLaunch(GeminiLearnerService.activeSession?.recordedSteps.orEmpty())
                    if (refuseSave) {
                        Log.w(TAG, "SAVE refused: repeated/looped launch steps -> dropping recorded steps")
                        GeminiLearnerService.resetCurrentStepsInSession()
                    }
                    val saved = if (refuseSave) null else GeminiLearnerService.confirmAndHotInject(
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
                        resultObj.put("error", if (refuseSave) "repeated_steps_not_saved" else "no_steps_recorded_yet")
                    }
                }
                "ask_disambiguate" -> {
                    val callGen = if (args.has("g")) args.optLong("g", -1L) else -1L
                    val curGen = taskGen.get()
                    if ((callGen in 0L until curGen) || !isActive) {
                        resultObj.put("ok", true)
                        resultObj.put("stale", 1)
                    } else {
                        val intentKey = args.optString("intent", "").trim()
                        val questionHi = args.optString("question_hi", "").trim()
                        val optionsCsv = args.optString("options_csv", "").trim()
                        val pendingTask = args.optString("pending_task", sessionTrigger).trim()
                        WorkflowDisambiguator.arm(intentKey, questionHi, optionsCsv, pendingTask, curGen)
                        val shortOpts = optionsCsv.split(',')
                            .map { it.substringBefore('=').trim() }
                            .filter { it.isNotEmpty() }
                            .joinToString(" / ")
                        TeachOverlayController.flashGeminiPerforming(
                            questionHi.ifBlank { "App chuniye" }.take(46),
                            shortOpts.ifBlank { intentKey }.take(38)
                        )
                        TeachOverlayController.updateStatus(
                            heard = FastVoiceService.lastHeard,
                            status = questionHi.ifBlank { "Waiting for choice ($intentKey)" },
                            isTeach = true,
                            isBusy = false
                        )
                        pendingVoiceQuestion = questionHi
                        pendingVoiceRecycle = false
                        resultObj.put("ok", true)
                        resultObj.put("awaiting_user_reply", true)
                        resultObj.put("speak_question_now", true)
                        resultObj.put("question_to_speak", questionHi)
                        resultObj.put("hint", "SPEAK ONLY question_to_speak aloud in your native voice right now with NO tool call, then wait for DISAMBIG_REPLY.")
                        resultObj.put("intent", WorkflowPreferenceStore.sanitizeIntentKey(intentKey))
                    }
                }
                "ask_to_teach" -> {
                    val callGen = if (args.has("g")) args.optLong("g", -1L) else -1L
                    val curGen = taskGen.get()
                    val isTeachDrift = isActive && callGen in 0L until curGen &&
                        (activeHopGen == curGen || (wsMinGen > 0L && callGen < wsMinGen))
                    if (nativeChat) {
                        resultObj.put("ok", false)
                        resultObj.put("hint", "Teaching mode is off in voice chat. Try another way, or stay silent and wait for the user.")
                    } else if (!isActive || ((callGen in 0L until curGen) && !isTeachDrift)) {
                        resultObj.put("ok", true)
                        resultObj.put("stale", 1)
                    } else {
                        val intentKey = args.optString("intent", "").trim()
                        val taskPhrase = args.optString("task_phrase", sessionTrigger).trim().ifBlank { sessionTrigger }
                        val questionHi = args.optString("question_hi", "").trim()
                            .ifBlank { "Ye main nahi kar paya, step by step sikhao — pehle kya karun?" }
                        val failureReason = args.optString("failure_reason", lastFailedReason).trim()
                        val armed = WorkflowTeachController.arm(intentKey, taskPhrase, questionHi, failureReason, curGen)
                        TeachOverlayController.flashGeminiPerforming(
                            "Sikhao: ${armed.taskPhrase.take(30)}",
                            questionHi.take(40)
                        )
                        TeachOverlayController.updateStatus(
                            heard = FastVoiceService.lastHeard,
                            status = questionHi,
                            isTeach = true,
                            isBusy = false
                        )
                        pendingVoiceQuestion = questionHi
                        pendingVoiceRecycle = false
                        resultObj.put("ok", true)
                        resultObj.put("awaiting_user_reply", true)
                        resultObj.put("teach_mode", true)
                        resultObj.put("speak_question_now", true)
                        resultObj.put("question_to_speak", questionHi)
                        resultObj.put("hint", "SPEAK ONLY question_to_speak aloud in your native voice right now with NO tool call, then wait for TEACH_STEP.")
                        resultObj.put("intent", armed.intent)
                    }
                }
                "save_workflow_pref" -> {
                    val callGen = if (args.has("g")) args.optLong("g", -1L) else -1L
                    val curGen = taskGen.get()
                    val ctx = appCtx
                    val isPrefDrift = isActive && callGen in 0L until curGen &&
                        (activeHopGen == curGen || (wsMinGen > 0L && callGen < wsMinGen))
                    if ((!isActive || ((callGen in 0L until curGen) && !isPrefDrift)) || ctx == null) {
                        resultObj.put("ok", true)
                        resultObj.put("stale", 1)
                    } else {
                        val activeTeach = WorkflowTeachController.current()
                        val rawPkg = args.optString("target_pkg", "").trim()
                            .ifBlank { activeTeach?.lastTargetPkg.orEmpty() }
                        val rawOpsArg = args.optString("opcode_template", "").trim().replace(PREF_ARROW_SEP_RE, ";")
                        val recordedChain = activeTeach?.recordedOpcodes?.joinToString(";").orEmpty()
                        val rawOpsTpl = when {
                            rawOpsArg.isBlank() -> recordedChain
                            VOLATILE_T_OP_RE.containsMatchIn(rawOpsArg) && recordedChain.isNotBlank() -> {
                                val prefix = if (rawPkg.isNotBlank() && !recordedChain.startsWith("O:", ignoreCase = true)) {
                                    "O:$rawPkg;"
                                } else ""
                                "$prefix$recordedChain;N"
                            }
                            else -> rawOpsArg
                        }
                        val rawTrig = args.optString("trigger_phrase", "").trim()
                            .ifBlank { activeTeach?.taskPhrase.orEmpty() }
                        val rawIntent = args.optString("intent", "").trim()
                            .ifBlank { activeTeach?.intent.orEmpty() }
                        val rawMethod = args.optString("method", if (activeTeach != null) "TAUGHT_WORKFLOW" else "OPEN_URL")
                        val confirmHi = args.optString("confirm_hi", "").trim().ifBlank {
                            if (activeTeach != null) "Save ho gaya, aage se yaad rakhunga" else ""
                        }
                        val pref = WorkflowPreferenceStore.WorkflowPref(
                            intent = rawIntent,
                            targetPkg = rawPkg,
                            appLabel = args.optString("app_label", ""),
                            method = rawMethod,
                            opcodeTemplate = rawOpsTpl,
                            notes = args.optString("notes", ""),
                            triggerPhrase = rawTrig
                        )
                        val fragile = activeTeach == null && FRAGILE_OP_RE.containsMatchIn(rawOpsTpl)
                        val saved = if (fragile) null else WorkflowPreferenceStore.saveAndSync(ctx, pref)
                        pendingTeachFinishSave = false
                        WorkflowDisambiguator.clear()
                        WorkflowTeachController.clear()
                        if (saved == null) {
                            resultObj.put("ok", false)
                            resultObj.put("err", "invalid_workflow_pref")
                            if (fragile) resultObj.put("hint", "Not saved: T: and C: break on replay. Resend with E:label and {name} slots.")
                        } else {
                            TeachOverlayController.flashFastestTask(
                                "SAVED: ${saved.intent}",
                                "${saved.appLabel} (${saved.targetPkg.ifBlank { saved.method }})"
                            )
                            resultObj.put("ok", true)
                            resultObj.put("saved_intent", saved.intent)
                            resultObj.put("target_pkg", saved.targetPkg)
                            resultObj.put("synced_cloud", true)

                            val rawExec = args.optString("execute_ops", "").trim().replace(PREF_ARROW_SEP_RE, ";")
                            if (rawExec.isEmpty()) {
                                if (confirmHi.isNotEmpty() && !GeminiLearnerService.suppressAutoCommit) {
                                    // Never lock into 40s Voice Chat after saving; return straight to bare-metal O(1) mode
                                    pendingVoiceQuestion = confirmHi
                                    pendingVoiceRecycle = true
                                    resultObj.put("speak_confirm_now", true)
                                    resultObj.put("confirm_to_speak", confirmHi)
                                    resultObj.put("hint", "SPEAK ONLY confirm_to_speak aloud in your native voice right now with NO tool call, then STOP.")
                                } else {
                                    taskDone = !GeminiLearnerService.suppressAutoCommit
                                }
                            } else {
                                val fusedDone = FUSED_DONE_RE.containsMatchIn(rawExec)
                                val ops = rawExec.replace(FUSED_DONE_RE, "")
                                val parsed = OpcodeIrEngine.parseOpcodeProgram(ops)
                                if (parsed.isNoop) {
                                    taskDone = !GeminiLearnerService.suppressAutoCommit
                                } else if (parsed.badTokens == 0 && parsed.steps.isNotEmpty()) {
                                    val triggersBraveYtSong = parsed.steps.any {
                                        it is MacroStep.SystemAction && it.op == SystemOp.APP_SEARCH &&
                                            (it.target.equals("brave youtube", ignoreCase = true) ||
                                                ((it.target.equals("song", ignoreCase = true) || it.target.equals("music", ignoreCase = true)) &&
                                                    WorkflowPreferenceStore.isBraveYoutubeSongPref()))
                                    }
                                    if (triggersBraveYtSong) {
                                        FastVoiceService.enterMediaHoldFromExternal("gemini-pref-play")
                                    }
                                    val domHashBefore = LiveDomIndex.currentDomHash64()
                                    val (allOk, doneList) = FastAccessibilityActuator.executeFastBatch(parsed.steps)
                                    for (st in doneList) recordStepDeduped(st)
                                    resultObj.put("executed", doneList.size)
                                    resultObj.put("exec_ok", allOk)
                                    val forceContinueAfterOpen = allOk &&
                                        WorkflowDisambiguator.needsInAppContinuation(sessionTrigger, doneList)
                                    if (fusedDone && allOk && !parsed.stoppedForFreshDom && !forceContinueAfterOpen) {
                                        taskDone = !GeminiLearnerService.suppressAutoCommit
                                    } else {
                                        val opened = doneList.lastOrNull() as? MacroStep.OpenApp
                                        if (parsed.sawOpenApp && opened != null) {
                                            FastAccessibilityActuator.waitForAppWindow(
                                                opened.packageName.ifBlank { opened.appLabel },
                                                timeoutMs = 900L
                                            )
                                        }
                                        LiveDomIndex.awaitDomChanged(
                                            domHashBefore,
                                            maxMs = if (forceContinueAfterOpen) 320L else 120L,
                                            minElements = if (forceContinueAfterOpen) 8 else 4,
                                            maxElements = 145
                                        )
                                        val hopText = if (forceContinueAfterOpen) sessionTrigger else ""
                                        val hopIntent = IntentContextBus.buildForTurn(hopText, IntentContextBus.SRC_HOP_FOLLOWUP)
                                        val packedHop = PerceptionAssembler.captureAndPack(
                                            ctx = ctx,
                                            intent = hopIntent,
                                            turnGen = curGen,
                                            forceFreshDom = false,
                                            maxDomElements = 145,
                                            allowOcr = false,
                                            includeVisual = true
                                        )
                                        pendingHopVisual = packedHop
                                        val emittedHop = ContextWireEmitter.emitToOpcodeIr(
                                            packedHop.frame, emptyList(), curGen, packedHop.loopWarning, maxNodes = 130
                                        )
                                        resultObj.put("g", curGen)
                                        if (forceContinueAfterOpen) {
                                            Log.i(TAG, "PREF-AUTO-CONTINUE opened ${opened?.packageName} -> finishing '$sessionTrigger'")
                                            resultObj.put("continue_task", sessionTrigger)
                                            resultObj.put("hint", "App is open. Echo g=$curGen, tap buttons with T:id from d (clear calculator first if needed), and end with ;N.")
                                        }
                                        resultObj.put("d", WorkflowPreferenceStore.appendPrefsWire(emittedHop.text))
                                    }
                                } else {
                                    resultObj.put("exec_ok", false)
                                    resultObj.put("err", "bad_execute_ops")
                                }
                            }
                        }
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
        if (taskDone && !nativeChat) {
            // Never answer N: a reply makes the model call again
            GeminiLearnerService.cancelSession(speakFeedback = false)
            recycleStandbyWs()
            return
        }
        toolRespsSent.incrementAndGet()
        if (running.get() && ws === currentWs) {
            val voiceQ = pendingVoiceQuestion
            if (voiceQ != null && !nativeChat) {
                prepareDisambigAudioOutput(voiceQ, recycleOnDone = pendingVoiceRecycle)
                voicePromptRespSentAtMs = SystemClock.elapsedRealtime()
            }
            if (!closeAfterResponse && !WorkflowDisambiguator.isAwaitingReply() && !WorkflowTeachController.isTeaching()) {
                activeHopGen = taskGen.get()
            }
            pendingHopVisual?.let { sendPackedVisualIfPresent(ws, it, force = true) }
            lastToolRespSentMs = SystemClock.elapsedRealtime()
            runCatching { ws.send(respMsg.toString()) }
            scheduleTailCheck()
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
                val buf = ByteArray(1280)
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
        if (now < speakerBusyUntilMs + (if (nativeChat) 250L else ECHO_TAIL_MS)) return true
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

    private fun ensureDisambigAudioTrack() {
        synchronized(audioTrackLock) {
            if (audioTrack != null) return
            val ctx = appCtx
            val am = ctx?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            var speakerOut: AudioDeviceInfo? = null
            if (am != null) {
                runCatching {
                    am.mode = AudioManager.MODE_NORMAL
                    if (am.isStreamMute(AudioManager.STREAM_MUSIC)) {
                        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
                    }
                    val curVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                    if (curVol <= 0) {
                        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                        am.setStreamVolume(AudioManager.STREAM_MUSIC, (maxVol * 55 / 100).coerceAtLeast(1), 0)
                    }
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
                }.onFailure { Log.w(TAG, "Disambig speaker routing warning: ${it.message}") }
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
                    track.setPreferredDevice(speakerOut)
                }
                track.play()
                audioTrack = track
            }.onFailure { Log.w(TAG, "Disambig AudioTrack init failed: ${it.message}") }
        }
    }

    private fun ensureLocalMicResumedIfPaused(reason: String) {
        if (localMicPausedByVoicePrompt && !ownsAudioMic() && !GeminiLearnerService.isSpeaking) {
            localMicPausedByVoicePrompt = false
            Log.i(TAG, "VOICE-PROMPT resuming paused local mic ($reason)")
            FastVoiceService.resumeFromLiveSession()
        }
    }

    private fun prepareDisambigAudioOutput(question: String, recycleOnDone: Boolean = false) {
        disambigAudioDoneRunnable?.let { mainHandler.removeCallbacks(it) }
        if (!localMicPausedByVoicePrompt) {
            localMicPausedByVoicePrompt = true
            FastVoiceService.pauseForLiveSession()
        }
        disambigAudioChunks.set(0L)
        speakerBusyUntilMs = SystemClock.elapsedRealtime()
        pendingVoiceFallbackText = question.trim()
        recycleAfterVoiceDone = recycleOnDone
        allowDisambigAudio = true
        ensureDisambigAudioTrack()
        Log.i(TAG, "VOICE-PROMPT armed native Gemini 24kHz audio -> '$question'")
        val watchdog = object : Runnable {
            override fun run() {
                if (!allowDisambigAudio) return
                val now = SystemClock.elapsedRealtime()
                val activelyStreaming = disambigAudioChunks.get() > 0L && (now - lastOutAudioChunkMs) < 3500L
                if (inFlightCalls.get() > 0L || activelyStreaming) {
                    mainHandler.postDelayed(this, 2000L)
                    return
                }
                finishDisambigAudioAndResumeMic("watchdog")
            }
        }
        disambigAudioDoneRunnable = watchdog
        mainHandler.postDelayed(watchdog, 8500L)
    }

    private fun finishDisambigAudioAndResumeMic(reason: String, resumeMic: Boolean = true) {
        disambigAudioDoneRunnable?.let { mainHandler.removeCallbacks(it) }
        disambigAudioDoneRunnable = null
        if (!allowDisambigAudio) {
            if (resumeMic) ensureLocalMicResumedIfPaused(reason)
            return
        }
        allowDisambigAudio = false
        modelSpeaking = false
        val shouldRecycle = recycleAfterVoiceDone
        recycleAfterVoiceDone = false
        pendingVoiceFallbackText = ""
        TeachOverlayController.setSpeakingState(false)
        synchronized(audioTrackLock) {
            val tr = audioTrack
            audioTrack = null
            if (tr != null) {
                runCatching { tr.pause() }
                runCatching { tr.flush() }
                runCatching { tr.stop() }
                runCatching { tr.release() }
            }
        }
        Log.i(TAG, "VOICE-PROMPT ended ($reason, chunks=${disambigAudioChunks.get()}) -> resumeMic=$resumeMic recycle=$shouldRecycle")
        if (resumeMic) {
            ensureLocalMicResumedIfPaused(reason)
        }
        if (shouldRecycle) {
            GeminiLearnerService.cancelSession(stopLive = false, speakFeedback = false)
            recycleStandbyWs()
        }
    }

    private fun playPcm24k(pcm: ByteArray) {
        if (SILENT_EXECUTION_MODE && !allowDisambigAudio && !nativeChat) return
        if (nativeChat && muteReply) return
        if (audioTrack == null && (allowDisambigAudio || nativeChat)) ensureDisambigAudioTrack()
        synchronized(audioTrackLock) {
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
            lastActivityAtMs = now
            speakerBusyUntilMs = maxOf(speakerBusyUntilMs, now) + durationMs
            totalOutFramesWritten.addAndGet(frames)
            if (allowDisambigAudio) disambigAudioChunks.incrementAndGet()
            runCatching { track.write(pcm, 0, pcm.size) }
        }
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
