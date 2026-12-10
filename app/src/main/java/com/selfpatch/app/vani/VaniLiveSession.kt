package com.selfpatch.app.vani
import kotlinx.coroutines.Job

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.selfpatch.app.MyAccessibilityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Offline Local LLM voice session + Tier-1 fast-path + screen-aware tool loop.
 * Uses Android SpeechRecognizer (STT) + MediaPipe LlmInference (.task) + Android TextToSpeech (TTS).
 */
class VaniLiveSession private constructor(private val app: Context) {
    companion object {
        private const val PREFS = "vani_live_prefs"
        private const val KEY_MODEL = "local_llm_model_path"
        private const val DEFAULT_MODEL = "/sdcard/Download/model.task"
        private const val MAX_TOOL_STEPS = 4

        private val CONTROL_ONLY = setOf(
            "system_action", "call", "rename_skill", "save_skill",
            "task_start", "end_session", "device_state", "list_skills", "forget_skill",
        )
        private val SCREEN_SYSTEM_KEYS = setOf("camera", "open_settings", "show_alarms", "show_timers", "dark_mode")
        private val SCREEN_FREE_GLOBAL = setOf("lock_screen", "screen_off", "screenshot", "dismiss_shade")
        private val UI_WAKE_TOOLS = setOf(
            "launch_app", "open_url", "web_search", "tap_node", "tap_element", "tap_coordinates",
            "type_text", "select_text", "clipboard", "press_key", "hold_element", "wait_until",
            "scroll", "pinch", "drag", "drag_node", "read_screen", "ai_step", "run_skill", "repeat_task",
        )

        private const val SYSTEM_PROMPT = """You are Vani, an offline Android voice assistant inside EXT OS.
If the user asks for a phone action, reply ONLY with a single JSON object:
{"tool":"<name>","args":{...}}
Tools: launch_app(appName), tap_node(index), tap_element(query), tap_coordinates(xNorm,yNorm), type_text(text,field,submit), press_key(key), scroll(direction,untilText), system_action(key,value), global_action(action), open_settings(page), open_url(url), web_search(query), device_state(), call(number), read_screen(), run_skill(name), list_skills(), save_skill(name), end_session().
Otherwise reply in 1-2 short spoken sentences with no markdown."""

        @Volatile private var inst: VaniLiveSession? = null
        fun get(context: Context): VaniLiveSession =
            inst ?: synchronized(this) {
                inst ?: VaniLiveSession(context.applicationContext).also { inst = it }
            }
    }

    private data class ToolRes(val ok: Boolean, val note: String, val desc: String)

    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val overlay = OverlayManager.get(app)
    private val skills = SkillEngine(app)
    private val trace = SkillTrace(app)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val toolLock = Mutex()
    private val history = ArrayDeque<String>()

    @Volatile var active = false; private set
    @Volatile var micOn = false; private set
    @Volatile var state = "OFF"; private set
    @Volatile var lastStatus = "Idle"; private set
    @Volatile var lastError = ""; private set
    @Volatile var actionCount = 0; private set

    @Volatile private var ready = false
    @Volatile private var wantMic = true
    @Volatile private var epoch = 0
    @Volatile private var activeModel = DEFAULT_MODEL
    @Volatile private var pendingText: String? = null
    @Volatile private var onStateChange: (() -> Unit)? = null
    @Volatile private var llm: LlmInference? = null
    @Volatile private var ttsReady = false
    private var llmJob: Job? = null
    @Volatile private var partialHandled = false
    @Volatile private var isSpeaking = false
    @Volatile private var turnSeq: Int = 0
    @Volatile private var lastSpokenText: String = ""
    @Volatile private var lastSpokenEndMs: Long = 0L
    @Volatile private var currentSpeakingText: String = ""
    @Volatile private var isListening = false

    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var catalog = ""
    fun setListener(cb: (() -> Unit)?) { onStateChange = cb }

    // Compatibility stubs so existing UI/MainActivity hooks compile without changes
    fun localApiKey(): String = "LOCAL_OFFLINE"
    fun setLocalApiKey(key: String) { emitState() }

    fun configuredModel(): String = prefs.getString(KEY_MODEL, DEFAULT_MODEL).orEmpty().trim().ifBlank { DEFAULT_MODEL }

    fun setConfiguredModel(model: String) {
        prefs.edit().putString(KEY_MODEL, model.trim()).apply()
        emitState()
    }

    fun toggle() { if (active) stop() else start() }

    fun setEnabled(on: Boolean) {
        if (on) { if (!active) start() } else { if (active) stop() }
    }

    fun stateJson(): String = JSONObject().apply {
        put("active", active)
        put("micOn", micOn)
        put("state", state)
        put("status", lastStatus)
        put("error", lastError)
        put("actionCount", actionCount)
        put("accessibilityRunning", MyAccessibilityService.instance != null)
        put("hasApiKey", true)
        put("model", activeModel)
    }.toString()

    private fun emitState() { onStateChange?.invoke() }

    private fun setState(newState: String, status: String? = null, err: String? = null) {
        state = newState
        if (status != null) lastStatus = status
        if (err != null) lastError = err
        emitState()
    }

    private fun resolveModelFile(): File? {
        val bundled = File(app.filesDir, "models/model.task")
        val candidates = listOf(
            File(configuredModel()),
            bundled,
            File(app.getExternalFilesDir(null), "models/model.task"),
            File("/sdcard/Download/model.task"),
        )
        candidates.firstOrNull { it.exists() && it.length() > 1024 }?.let { return it }

        // Auto-extract bundled APK asset (assets/models/model.task) on first launch
        return runCatching {
            bundled.parentFile?.mkdirs()
            val tmp = File(bundled.parentFile, "model.task.tmp")
            app.assets.open("models/model.task").use { input ->
                tmp.outputStream().use { output -> input.copyTo(output, bufferSize = 256 * 1024) }
            }
            if (bundled.exists()) bundled.delete()
            tmp.renameTo(bundled)
            bundled.takeIf { it.exists() && it.length() > 1024 }
        }.getOrNull()
    }

    fun sendText(raw: String) {
        val text = raw.trim()
        if (text.isEmpty()) return
        scope.launch {
            val norm = LocalControls.normalize(text)
            val svc = MyAccessibilityService.instance
            val ctrl = LocalControls.match(norm)
            if (ctrl != null && svc != null) {
                val note = withContext(Dispatchers.IO) {
                    runCatching { QuickCommandRunner.executeControl(app, svc.driver(), ctrl) }
                        .getOrElse { it.message ?: "Fast command failed" }
                }
                val out = ctrl.say.ifBlank { note }
                overlay.updateLive("Fast: $out")
                setState(if (active) "LISTENING" else "OFF", status = out)
                return@launch
            }
            if (!active) {
                pendingText = text
                start(mic = false)
                return@launch
            }
            if (!ready) {
                pendingText = text
                return@launch
            }
            handleTurn(text)
        }
    }

    fun start(mic: Boolean = true) {
        if (active) return
        if (mic && app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            setState("ERROR", status = "Mic permission missing", err = "Grant RECORD_AUDIO permission")
            return
        }
        if (MyAccessibilityService.instance == null) {
            setState("ERROR", status = "Accessibility OFF", err = "Enable EXT OS Accessibility Service first")
            return
        }

        active = true
        ready = false
        wantMic = mic
        micOn = false
        actionCount = 0
        lastError = ""
        history.clear()
        epoch++
        val token = epoch

        Log.i("VaniLocalLLM", "start() called, loading model..."); setState("CONNECTING", status = "Loading local LLM...", err = "")
        overlay.showLive { stop() }
        overlay.setLiveMode(OverlayManager.ORB_IDLE)
        overlay.updateLive("Loading local model...")
        runCatching { LiveService.start(app) }
        initTts()

        scope.launch {
            val modelFile = withContext(Dispatchers.IO) { resolveModelFile() }
            if (token != epoch || !active) return@launch
            if (modelFile == null) {
                finish("Local model missing. Push model.task to /sdcard/Download/model.task", isError = true)
                return@launch
            }
            activeModel = modelFile.name
            catalog = withContext(Dispatchers.IO) { runCatching { skills.catalog() }.getOrDefault("") }
            trace.clear()
            ScreenChange.reset()

            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    llm?.close()
                    val opts = LlmInference.LlmInferenceOptions.builder()
                        .setModelPath(modelFile.absolutePath)
                        .setMaxTokens(768)
                        .build()
                    llm = LlmInference.createFromOptions(app, opts)
                }
            }
            if (token != epoch || !active) return@launch
            if (loaded.isFailure) {
                Log.e("VaniLocalLLM", "LLM init failed", loaded.exceptionOrNull()); finish("LLM init failed: ${loaded.exceptionOrNull()?.message}", isError = true)
                return@launch
            }

            ready = true
            Log.i("VaniLocalLLM", "Local LLM ready: $activeModel"); setState("LISTENING", status = "Local LLM ready")
            overlay.setLiveMode(OverlayManager.ORB_LISTENING)
            overlay.updateLive("Local ready - speak now")

            val p = pendingText
            if (p != null) {
                pendingText = null
                handleTurn(p)
            } else if (wantMic) {
                startListening()
            }
        }
    }

    fun stop() { scope.launch { finish(null, isError = false) } }

    private fun initTts() {
        tts?.shutdown()
        ttsReady = false
        tts = TextToSpeech(app) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.getDefault()
                ttsReady = true
            }
        }
    }

    private fun echoNormalize(s: String): String = s.lowercase(Locale.US)
        .replace("p.m.", "pm").replace("a.m.", "am")
        .replace("p. m.", "pm").replace("a. m.", "am")
        .replace(Regex("[^a-z0-9\\s]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun isOneEditAway(a: String, b: String): Boolean {
        if (a == b) return true
        if (kotlin.math.abs(a.length - b.length) > 1) return false
        var i = 0; var j = 0; var diffs = 0
        while (i < a.length && j < b.length) {
            if (a[i] == b[j]) { i++; j++ } else {
                if (++diffs > 1) return false
                when {
                    a.length > b.length -> i++
                    b.length > a.length -> j++
                    else -> { i++; j++ }
                }
            }
        }
        return diffs + (a.length - i) + (b.length - j) <= 1
    }

    private fun activeSpokenForEcho(isFinal: Boolean): String {
        if (isSpeaking) return currentSpeakingText
        val windowMs = if (isFinal) 2200L else 1100L
        return if (System.currentTimeMillis() - lastSpokenEndMs < windowMs) lastSpokenText else ""
    }

    private fun spokenTokenSet(spokenNorm: String): Set<String> {
        val out = HashSet<String>()
        val words = spokenNorm.split(" ").filter { it.isNotEmpty() }
        out.addAll(words)
        val digitsOnly = spokenNorm.filter { it.isDigit() }
        if (digitsOnly.length >= 2) {
            out.add(digitsOnly)
            for (k in 0..digitsOnly.length - 2) out.add(digitsOnly.substring(k, k + 2))
        }
        return out
    }

    private fun isEchoWord(w: String, spokenSet: Set<String>, spokenHasDigits: Boolean): Boolean {
        if (w in spokenSet) return true
        if (spokenHasDigits && (w.all { it.isDigit() } || w == "am" || w == "pm" || w == "p" || w == "m")) return true
        if (w in setOf("on", "off", "up", "no", "go", "tv")) return false
        if (w.length >= 3 && spokenSet.any { it.length >= 3 && (it.startsWith(w) || w.startsWith(it)) }) return true
        if (w.length >= 2 && spokenSet.any { it.length >= 2 && isOneEditAway(w, it) }) return true
        return false
    }

    private fun isSelfEcho(heardRaw: String, isFinal: Boolean = false): Boolean {
        val heard = echoNormalize(heardRaw)
        if (heard.isEmpty()) return false
        val activeSpoken = activeSpokenForEcho(isFinal)
        if (activeSpoken.isEmpty()) return false
        val normSpoken = echoNormalize(activeSpoken)
        if (normSpoken.isEmpty()) return false
        if (normSpoken.contains(heard)) return true
        val spokenHasDigits = normSpoken.any { it.isDigit() }
        if (spokenHasDigits && heard.matches(Regex("^[0-9\\s]+(?:am|pm)?$"))) return true
        val spokenSet = spokenTokenSet(normSpoken)
        val heardWords = heard.split(" ").filter { it.isNotEmpty() }
        if (heardWords.isEmpty()) return false
        val matched = heardWords.count { isEchoWord(it, spokenSet, spokenHasDigits) }
        return matched == heardWords.size || (heardWords.size >= 3 && matched * 10 >= heardWords.size * 6)
    }

    private fun stripEchoPrefix(heardRaw: String, isFinal: Boolean = false): String {
        val activeSpoken = activeSpokenForEcho(isFinal)
        if (activeSpoken.isEmpty()) return heardRaw
        val normSpoken = echoNormalize(activeSpoken)
        val spokenHasDigits = normSpoken.any { it.isDigit() }
        val spokenSet = spokenTokenSet(normSpoken)
        val words = echoNormalize(heardRaw).split(" ").filter { it.isNotEmpty() }
        var idx = 0
        while (idx < words.size && isEchoWord(words[idx], spokenSet, spokenHasDigits)) {
            idx++
        }
        return if (idx in 1 until words.size) words.drop(idx).joinToString(" ") else heardRaw
    }

    private fun rescueFastCommand(norm: String): String = norm
        .replace(Regex("\\b(clash|flush|flesh|plush|splash)\\s+(on|off|of)\\b")) {
            val state = if (it.groupValues[2] == "on") "on" else "off"
            "flash $state"
        }
        .replace(Regex("\\bflash\\s+of\\b"), "flash off")
        .replace(Regex("\\boff\\s+(the\\s+)?flash(light)?\\b"), "flash off")
        .replace(Regex("\\bon\\s+(the\\s+)?flash(light)?\\b"), "flash on")
        .trim()
    private fun speak(text: String, onDone: () -> Unit = {}) {
        val clean = text.trim()
        if (!ttsReady || clean.isEmpty()) {
            onDone()
            return
        }
        overlay.setLiveMode(OverlayManager.ORB_SPEAKING)
        overlay.updateLive("Vani: ${clean.take(110)}")
        setState("SPEAKING", status = clean.take(80))
        val uttId = "vani_${System.currentTimeMillis()}"
        isSpeaking = true
        currentSpeakingText = clean
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) {
                if (utteranceId != uttId) return
                lastSpokenText = currentSpeakingText
                lastSpokenEndMs = System.currentTimeMillis()
                isSpeaking = false
                currentSpeakingText = ""
                mainHandler.post {
                    onDone()
                    if (active && ready && wantMic && !isListening) {
                        partialHandled = false
                        startListening()
                    }
                }
            }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                if (utteranceId != uttId) return
                isSpeaking = false
                currentSpeakingText = ""
                mainHandler.post {
                    onDone()
                    if (active && ready && wantMic && !isListening) {
                        partialHandled = false
                        startListening()
                    }
                }
            }
        })
        Log.i("VaniLocalLLM", "TTS speak: $clean")
        tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, uttId)
        mainHandler.postDelayed({
            if (active && ready && wantMic && isSpeaking && !isListening) {
                partialHandled = false
                startListening()
            }
        }, 120)
    }

    private fun startListening() {
        if (isListening || !active || !ready || !wantMic) return
        isListening = true
        mainHandler.post {
            if (!active || !ready || !wantMic) {
                isListening = false
                return@post
            }
            if (recognizer == null) {
                recognizer = SpeechRecognizer.createSpeechRecognizer(app).apply {
                    setRecognitionListener(object : RecognitionListener {
                        override fun onReadyForSpeech(params: Bundle?) {
                            micOn = true
                            if (!isSpeaking) {
                                overlay.setLiveMode(OverlayManager.ORB_LISTENING)
                                setState("LISTENING", status = "Listening...")
                            }
                        }
                        override fun onBeginningOfSpeech() {}
                        override fun onRmsChanged(rmsdB: Float) {
                            val lvl = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                            overlay.pushLiveLevel(lvl)
                        }
                        override fun onBufferReceived(buffer: ByteArray?) {}
                        override fun onEndOfSpeech() {
                            micOn = false
                            emitState()
                        }
                        override fun onError(error: Int) {
                            isListening = false
                            micOn = false
                            if (error == SpeechRecognizer.ERROR_CLIENT || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                                runCatching { recognizer?.destroy() }
                                recognizer = null
                            }
                            if (partialHandled) return
                            Log.w("VaniLocalLLM", "SpeechRecognizer error=$error")
                            emitState()
                            val delayMs = if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) 60L else 400L
                            if (active && wantMic) mainHandler.postDelayed({ startListening() }, delayMs)
                        }
                        override fun onResults(results: Bundle?) {
                            isListening = false
                            micOn = false
                            if (partialHandled) return
                            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                ?.firstOrNull()?.trim().orEmpty()
                            val rawNorm = LocalControls.normalize(text)
                            if (text.isEmpty() || isSelfEcho(text, isFinal = true)) {
                                if (text.isNotEmpty()) Log.i("VaniLocalLLM", "Echo ignored (final): '$text'")
                                if (active && wantMic) mainHandler.postDelayed({ startListening() }, 50)
                                return
                            }
                            val stripped = rescueFastCommand(LocalControls.normalize(stripEchoPrefix(text, isFinal = true)))
                            if (stripped.isEmpty() || echoNormalize(stripped).matches(Regex("^[0-9\\s]+(?:am|pm)?$"))) {
                                Log.i("VaniLocalLLM", "Noise ignored (final): '$text'")
                                if (active && wantMic) mainHandler.postDelayed({ startListening() }, 50)
                                return
                            }
                            Log.i("VaniLocalLLM", if (stripped != rawNorm) "STT heard: $stripped (from '$text')" else "STT heard: $text")
                            turnSeq++
                            llmJob?.cancel()
                            llmJob = scope.launch { handleTurn(stripped) }
                        }
                        override fun onPartialResults(partialResults: Bundle?) {
                            if (!active || !ready || partialHandled) return
                            val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                            if (text.isEmpty()) return

                            if (isSelfEcho(text, isFinal = false)) return

                            val cleaned = rescueFastCommand(LocalControls.normalize(stripEchoPrefix(text, isFinal = false)))
                            if (cleaned.isEmpty()) return

                            if (isSpeaking) {
                                Log.i("VaniLocalLLM", "Barge-in cut: '$cleaned'")
                                lastSpokenText = currentSpeakingText
                                lastSpokenEndMs = System.currentTimeMillis()
                                runCatching { tts?.stop() }
                                isSpeaking = false
                                currentSpeakingText = ""
                            }

                            turnSeq++
                            llmJob?.cancel()

                            if (cleaned == "stop" || cleaned == "chup" || cleaned == "quiet" || cleaned == "shant") {
                                partialHandled = true
                                overlay.updateLive("Stopped.")
                                runCatching { recognizer?.cancel() }
                                isListening = false
                                mainHandler.postDelayed({ if (active && wantMic) { partialHandled = false; startListening() } }, 120)
                                return
                            }

                            if (MyAccessibilityService.instance == null) return
                            val isFastClose = cleaned.contains("off karo") || cleaned.contains("band karo") || cleaned.startsWith("close ")
                            if (LocalControls.match(cleaned) != null || isFastClose) {
                                partialHandled = true
                                Log.i("VaniLocalLLM", "Partial fast-path hit: $cleaned")
                                runCatching { recognizer?.cancel() }
                                isListening = false
                                llmJob = scope.launch { handleTurn(cleaned) }
                            }
                        }
                        override fun onEvent(eventType: Int, params: Bundle?) {}
                    })
                }
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
            }
            partialHandled = false; Log.i("VaniLocalLLM", "STT listening..."); runCatching { recognizer?.startListening(intent) }
        }
    }
    private suspend fun handleTurn(userText: String) {
        if (!active || !ready) return
        val norm = rescueFastCommand(LocalControls.normalize(userText))
        val svc = MyAccessibilityService.instance
        val ctrl = LocalControls.match(norm)
        if (ctrl != null && svc != null) {
            val note = withContext(Dispatchers.IO) {
                runCatching { QuickCommandRunner.executeControl(app, svc.driver(), ctrl) }
                    .getOrElse { it.message ?: "Fast command failed" }
            }
            val out = ctrl.say.ifBlank { note }
            if (norm.contains("battery") || norm.contains("time") || norm.contains("date")) { speak(out) { if (active && wantMic) startListening() } } else { overlay.updateLive(out); mainHandler.postDelayed({ if (active && wantMic) startListening() }, 120) }
            return
        }

                // Instant close-app fast-path ("camera off karo", "band karo", "close app")
        if (norm.contains("off karo") || norm.contains("band karo") || norm.startsWith("close ")) {
            if (svc != null) {
                svc.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
                Log.i("VaniLocalLLM", "Fast-path close (HOME): $norm")
                overlay.updateLive("Closed."); mainHandler.postDelayed({ if (active && wantMic) startListening() }, 120)
                return
            }
        }

        // Instant app-launch fast-path (English + Hinglish: "camera on karo", "calculator", "open youtube")
        val appCandidate = norm
            .replace(Regex("\\b(open|launch|start|kholo|khol|chalu karo|chalu|on karo|on|karo|app)\\b"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (appCandidate.length >= 3) {
            val pm = app.packageManager
            val mainIntent = android.content.Intent(android.content.Intent.ACTION_MAIN, null)
                .addCategory(android.content.Intent.CATEGORY_LAUNCHER)
            val appMatch = runCatching {
                pm.queryIntentActivities(mainIntent, 0).firstOrNull { ri ->
                    val lbl = ri.loadLabel(pm).toString().lowercase(Locale.US).trim()
                    lbl == appCandidate || lbl.startsWith("$appCandidate ") || appCandidate == lbl.substringBefore(" ")
                }
            }.getOrNull()
            if (appMatch != null) {
                val pkg = appMatch.activityInfo.packageName
                val launch = pm.getLaunchIntentForPackage(pkg)?.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                if (launch != null) {
                    app.startActivity(launch)
                    val lbl = appMatch.loadLabel(pm).toString()
                    Log.i("VaniLocalLLM", "Fast-path app launch: $lbl ($pkg)")
                    overlay.updateLive("Opening $lbl"); mainHandler.postDelayed({ if (active && wantMic) startListening() }, 120)
                    return
                }
            }
        }

        val mySeq = turnSeq
        // Keep mic armed while LLM thinks so fast-path commands can barge in anytime
        mainHandler.postDelayed({
            if (active && ready && wantMic && !isListening) {
                partialHandled = false
                startListening()
            }
        }, 150)

        toolLock.withLock {
            if (!active || mySeq != turnSeq) return@withLock
            trace.close()
            trace.hint = userText
            overlay.setLiveMode(OverlayManager.ORB_WORKING)
            overlay.updateLive("You: ${userText.take(100)}")
            setState("WORKING", status = "Thinking...")

            history.addLast("User: $userText")
            while (history.size > 4) history.removeFirst()

            var step = 0
            var extraContext = ""
            while (active && mySeq == turnSeq && step < MAX_TOOL_STEPS) {
                step++
                val prompt = buildString {
                    append(SYSTEM_PROMPT)
                    if (catalog.isNotBlank()) append("\nSaved skills:\n$catalog")
                    append("\n\n")
                    history.forEach { append(it).append('\n') }
                    if (extraContext.isNotBlank()) append(extraContext).append('\n')
                    append("Assistant:")
                }

                val raw = withContext(Dispatchers.IO) {
                    runCatching { llm?.generateResponse(prompt)?.trim().orEmpty() }
                        .getOrElse { "Error: ${it.message}" }
                }
                if (!active || mySeq != turnSeq) return@withLock

                val toolObj = extractJsonObject(raw)
                val toolName = toolObj?.optString("tool", "").orEmpty()
                if (toolObj != null && toolName.isNotBlank()) {
                    val args = toolObj.optJSONObject("args") ?: JSONObject()
                    overlay.updateLive("> $toolName")
                    setState("WORKING", status = toolName)
                    val res = execTool(toolName, args)
                    if (toolName != "read_screen" && toolName != "ai_step") actionCount++
                    overlay.updateLive((if (res.ok) "OK: " else "ERR: ") + res.desc, isError = !res.ok)
                    if (toolName == "end_session") return@withLock

                    val screen = if (needsScreen(toolName, args)) {
                        runCatching { MyAccessibilityService.instance?.driver()?.snapshot().orEmpty() }.getOrDefault("")
                    } else ""
                    extraContext = "Tool($toolName) -> ok=${res.ok}, result=${res.note}" +
                        if (screen.isNotBlank()) "\nScreen:\n${screen.take(600)}" else ""
                    continue
                }

                val reply = when {
                    raw.isBlank() -> "Done."
                    raw.contains("{") && raw.contains("\"tool\"") -> {
                        Log.w("VaniLocalLLM", "Dropped malformed JSON: $raw")
                        "Sorry, try saying that again."
                    }
                    else -> raw
                }
                history.addLast("Assistant: $reply")
                speak(reply) { if (active && wantMic) startListening() }
                return@withLock
            }
            if (active && mySeq == turnSeq) {
                speak("Done.") { if (active && wantMic) startListening() }
            }
        }
    }
    private fun extractJsonObject(text: String): JSONObject? {
        val s = text.indexOf('{')
        val e = text.lastIndexOf('}')
        if (s == -1 || e <= s) return null
        return runCatching { JSONObject(text.substring(s, e + 1)) }.getOrNull()
    }

    // ---------- Tool Execution ----------
    private fun optStr(o: JSONObject, k: String): String = if (o.has(k) && !o.isNull(k)) o.optString(k, "") else ""
    private fun optNum(o: JSONObject, k: String): Double? {
        if (!o.has(k) || o.isNull(k)) return null
        val d = o.optDouble(k, Double.NaN)
        return if (d.isNaN()) o.optString(k, "").toDoubleOrNull() else d
    }
    private fun optBool(o: JSONObject, k: String): Boolean {
        if (!o.has(k) || o.isNull(k)) return false
        val raw = o.opt(k)
        return if (raw is Boolean) raw else raw?.toString().equals("true", true)
    }
    private fun parseKv(s: String): Map<String, String> = s.split(';', '|').mapNotNull {
        val i = it.indexOf('=')
        if (i <= 0) null else it.substring(0, i).trim() to it.substring(i + 1).trim()
    }.toMap()

    private fun needsScreen(name: String, a: JSONObject): Boolean = when (name) {
        "system_action" -> optStr(a, "key").trim().lowercase(Locale.US) in SCREEN_SYSTEM_KEYS
        "global_action" -> optStr(a, "action").trim().lowercase(Locale.US).replace(' ', '_') !in SCREEN_FREE_GLOBAL
        else -> name !in CONTROL_ONLY
    }

    private suspend fun ensureAwake(svc: MyAccessibilityService, drv: ScreenDriver): String? {
        val pm = app.getSystemService(PowerManager::class.java)
        val km = app.getSystemService(KeyguardManager::class.java)
        if (!pm.isInteractive) {
            runCatching { SystemControl.run(svc, drv, "wake_screen", "") }
            delay(650)
        }
        if (km.isKeyguardLocked) {
            if (km.isKeyguardSecure) return "Phone is locked with PIN/pattern."
            runCatching {
                val (w, h) = drv.screenSize()
                drv.swipeBy(w / 2, (h * 0.85).toInt(), w / 2, (h * 0.2).toInt(), 300)
            }
            delay(450)
        }
        return null
    }

    private suspend fun execTool(name: String, a: JSONObject): ToolRes {
        val svc = MyAccessibilityService.instance ?: return ToolRes(false, "Accessibility service is off.", name)
        val drv = svc.driver()
        val ex = StepExecutor(drv, failOnNoEffect = false)
        var desc = name

        suspend fun act(step: Step): String {
            val note = ex.runStep(step)
            if (!note.contains("did not visibly change")) trace.add(step, drv.currentPackage())
            return note
        }
        fun posTarget(idx: Int): Target {
            val e = ScreenIndex.get(idx) ?: throw StepFailure("No element #$idx. Call read_screen first.")
            return Target(relX = e.target.relX, relY = e.target.relY)
        }
        fun queryTarget(q: String): Target? = if (q.isBlank()) null else Target(text = q, contentDesc = q)

        if (name in UI_WAKE_TOOLS) {
            ensureAwake(svc, drv)?.let { return ToolRes(false, it, name) }
        }

        return try {
            val note = when (name) {
                "launch_app" -> {
                    val q = optStr(a, "appName").ifBlank { optStr(a, "packageName") }
                    desc = "Open $q"
                    val pkg = AppResolver.resolve(app, q) ?: throw StepFailure("No app matches \"$q\".")
                    act(Step(StepType.LAUNCH, value = pkg, timeoutMs = 8000, retries = 0))
                }
                "read_screen", "ai_step" -> { desc = "Read screen"; "Screen attached." }
                "tap_node" -> {
                    val i = optNum(a, "index")?.toInt() ?: throw StepFailure("tap_node needs index")
                    desc = "Tap #$i"
                    act(Step(StepType.TAP, posTarget(i), timeoutMs = 3000, retries = 0))
                }
                "tap_element" -> {
                    val q = optStr(a, "query")
                    desc = "Tap \"$q\""
                    act(Step(StepType.TAP, Target(text = q, contentDesc = q), timeoutMs = 6000, retries = 0))
                }
                "tap_coordinates" -> {
                    val x = (optNum(a, "xNorm") ?: 0.5).coerceIn(0.0, 1.0)
                    val y = (optNum(a, "yNorm") ?: 0.5).coerceIn(0.0, 1.0)
                    desc = String.format(Locale.US, "Tap (%.2f, %.2f)", x, y)
                    act(Step(StepType.TAP, Target(relX = x.toFloat(), relY = y.toFloat()), timeoutMs = 3000, retries = 0))
                }
                "type_text" -> {
                    val t = optStr(a, "text")
                    desc = "Type (${t.length} chars)"
                    val target = optNum(a, "index")?.let { posTarget(it.toInt()) } ?: queryTarget(optStr(a, "field"))
                    var r = act(Step(StepType.SET_TEXT, target, value = t, timeoutMs = 5000, retries = 0))
                    if (optBool(a, "submit")) r += "; " + act(Step(StepType.SUBMIT, timeoutMs = 3000, retries = 0))
                    r
                }
                "press_key" -> {
                    val k = optStr(a, "key").uppercase(Locale.US)
                    desc = "Press $k"
                    when (k) {
                        "ENTER", "SEARCH" -> act(Step(StepType.SUBMIT, timeoutMs = 3000, retries = 0))
                        "BACK" -> act(Step(StepType.BACK, timeoutMs = 2000, retries = 0))
                        "HOME" -> act(Step(StepType.GLOBAL, value = "home", retries = 0))
                        "RECENTS" -> act(Step(StepType.GLOBAL, value = "recents", retries = 0))
                        else -> throw StepFailure("Unknown key $k")
                    }
                }
                "scroll" -> {
                    val dir = optStr(a, "direction").lowercase(Locale.US).ifBlank { "down" }
                    val until = optStr(a, "untilText")
                    desc = "Scroll $dir"
                    act(Step(StepType.SCROLL, if (until.isNotBlank()) Target(text = until) else null, value = dir, timeoutMs = 3000, retries = 0))
                }
                "open_url" -> {
                    val u = optStr(a, "url"); desc = "Open $u"
                    act(Step(StepType.OPEN_URL, value = u, retries = 0))
                }
                "web_search" -> {
                    val q = optStr(a, "query"); desc = "Search \"$q\""
                    act(Step(StepType.WEB_SEARCH, value = q, retries = 0))
                }
                "global_action" -> {
                    val ga = optStr(a, "action"); desc = "System: $ga"
                    act(Step(StepType.GLOBAL, value = ga, retries = 0))
                }
                "system_action" -> {
                    val k = optStr(a, "key"); val v = optStr(a, "value"); desc = "Setting: $k=$v"
                    act(Step(StepType.SYSTEM, value = "$k=$v", retries = 0))
                }
                "open_settings" -> {
                    val p = optStr(a, "page"); desc = "Settings: $p"
                    act(Step(StepType.SYSTEM, value = "open_settings=$p", retries = 0))
                }
                "device_state" -> { desc = "Device state"; drv.deviceInfo() }
                "call" -> {
                    val num = optStr(a, "number"); desc = "Call $num"
                    SystemControl.call(svc, num)
                }
                "list_skills" -> { desc = "List skills"; skills.catalog().ifBlank { "No saved skills yet." } }
                "run_skill" -> {
                    val q = optStr(a, "name"); desc = "Skill: $q"
                    val def = skills.find(q) ?: throw StepFailure("No saved skill matches \"$q\".")
                    val r = skills.run(def, parseKv(optStr(a, "inputs")), drv) { overlay.updateLive(it) }
                    if (!r.ok) throw StepFailure(r.note)
                    r.note
                }
                "save_skill" -> {
                    val nm = optStr(a, "name"); desc = "Save skill"
                    skills.save(nm, emptyList(), emptyMap(), trace)
                }
                "end_session" -> {
                    desc = "End session"
                    scope.launch { delay(800); finish(null, isError = false) }
                    "Ending session."
                }
                else -> throw StepFailure("Unknown tool $name")
            }
            ToolRes(!note.contains("NOT confirmed"), note, desc)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolRes(false, e.message ?: "Tool failed", desc)
        }
    }

    private fun finish(reason: String?, isError: Boolean) {
        if (!active && !isError) return
        active = false
        ready = false
        pendingText = null
        micOn = false
        epoch++
        mainHandler.post {
            runCatching { recognizer?.stopListening(); recognizer?.destroy() }
            isListening = false; recognizer = null
            runCatching { tts?.stop(); tts?.shutdown() }
            tts = null
            ttsReady = false
        }
        runCatching { llm?.close() }
        llm = null
        trace.clear()
        LiveService.stop(app)
        if (isError && !reason.isNullOrBlank()) {
            overlay.setLiveMode(OverlayManager.ORB_ERROR)
            overlay.updateLive(reason.take(110), isError = true)
            setState("ERROR", status = reason.take(80), err = reason)
            scope.launch { delay(2400); if (!active) overlay.hideLive() }
        } else {
            overlay.hideLive()
            setState("OFF", status = "Off", err = "")
        }
    }
}