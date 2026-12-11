package com.selfpatch.app.fastvoice

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Internet-ONLY Zero-Shot Onboarding & Learning Path.
 * Never invoked during offline fast-path matches. Holds unknown utterance PCM + embedding,
 * streams Accessibility node tree + on-demand screenshot to Gemini, executes/records steps,
 * and hot-injects confirmed commands directly into the live RAM Hot Cache + local storage.
 */
object GeminiLearnerService {

    private const val TAG = "GeminiLearner"
    private val MODELS = listOf("gemini-2.5-flash", "gemini-2.0-flash", "gemini-flash-latest")
    private const val COOLDOWN_MS = 5000L

    data class LearningSession(
        val triggerName: String,
        val bufferedVectors: MutableList<FloatArray>,
        val recordedSteps: MutableList<MacroStep>,
        var candidateDirect: ActionSpec.DirectSystemAction?,
        var geminiPrompt: String,
        val rawPcm: ShortArray
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val busy = AtomicBoolean(false)
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    @Volatile private var lastTriggerAtMs = 0L
    @Volatile var activeSession: LearningSession? = null
        private set
    @Volatile var lastStatus: String = "idle (offline-first)"
        private set
    @Volatile var onSessionUpdated: ((LearningSession?, String) -> Unit)? = null

    fun isOnline(ctx: Context): Boolean {
        return runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }.getOrDefault(false)
    }

    /**
     * Called ONLY on unknown speech utterances that miss Hot Cache and __negative_noise__.
     * Completely silent no-op when offline or when learner is disabled.
     */
    fun onUnknownUtterance(ctx: Context, pcm16: ShortArray, embedding: FloatArray) {
        val appCtx = ctx.applicationContext
        val cfg = CommandRegistry.snapshot().config
        if (!cfg.learnerEnabled) return

        val key = CommandRegistry.effectiveGeminiKey()
        if (key.isBlank()) {
            lastStatus = "unknown utterance ignored (no GEMINI_API_KEY)"
            return
        }
        if (!isOnline(appCtx)) {
            lastStatus = "offline (unknown utterance ignored)"
            return
        }

        val now = System.currentTimeMillis()
        if (now - lastTriggerAtMs < COOLDOWN_MS) return
        if (!busy.compareAndSet(false, true)) return
        lastTriggerAtMs = now

        scope.launch {
            try {
                val curSession = activeSession
                if (curSession != null) {
                    // User is already in an active teaching session: treat speech as voice guidance or confirmation
                    processGuidedVoiceTurn(appCtx, key, curSession, pcm16)
                } else {
                    analyzeNewUnknownUtterance(appCtx, key, pcm16, embedding)
                }
            } catch (err: Throwable) {
                lastStatus = "learner err: ${err.message}"
                Log.w(TAG, lastStatus)
                onSessionUpdated?.invoke(activeSession, lastStatus)
            } finally {
                busy.set(false)
            }
        }
    }

    fun submitTextGuidance(ctx: Context, guidance: String) {
        val appCtx = ctx.applicationContext
        val session = activeSession ?: return
        val key = CommandRegistry.effectiveGeminiKey()
        if (key.isBlank() || !isOnline(appCtx)) {
            lastStatus = "offline or missing GEMINI_API_KEY"
            onSessionUpdated?.invoke(session, lastStatus)
            return
        }
        if (!busy.compareAndSet(false, true)) return

        scope.launch {
            try {
                val low = guidance.trim().lowercase()
                if (low.contains("save") || low == "confirm" || low == "done") {
                    confirmAndHotInject(session.triggerName)
                    return@launch
                }
                runGuidedTurn(appCtx, key, session, guidanceText = guidance, guidanceWavB64 = null)
            } catch (err: Throwable) {
                lastStatus = "guidance err: ${err.message}"
                onSessionUpdated?.invoke(activeSession, lastStatus)
            } finally {
                busy.set(false)
            }
        }
    }

    fun confirmAndHotInject(overrideTriggerName: String? = null): CommandRecord? {
        val s = activeSession ?: return null
        val trigger = (overrideTriggerName ?: s.triggerName).trim()
        if (trigger.isEmpty()) return null

        val spec: ActionSpec = s.candidateDirect
            ?: if (s.recordedSteps.isNotEmpty()) ActionSpec.RecordedMacroAction(s.recordedSteps.toList())
            else return null

        val saved = CommandRegistry.upsertCommand(
            triggerName = trigger,
            action = spec,
            initialVectors = s.bufferedVectors.toList()
        )
        activeSession = null
        lastStatus = "Saved '${saved.triggerName}' to Hot Cache (now 100% offline)"
        Log.i(TAG, lastStatus)
        onSessionUpdated?.invoke(null, lastStatus)
        return saved
    }

    fun cancelSession() {
        activeSession = null
        lastStatus = "learning session closed"
        onSessionUpdated?.invoke(null, lastStatus)
    }

    private suspend fun analyzeNewUnknownUtterance(
        ctx: Context,
        apiKey: String,
        pcm16: ShortArray,
        embedding: FloatArray
    ) {
        val wavB64 = Base64.encodeToString(encodeWav16kMono(pcm16), Base64.NO_WRAP)
        val uiTree = FastAccessibilityActuator.dumpCompactUiTree()
        val shotB64 = FastAccessibilityActuator.captureScreenshotBase64()
        val apps = CommandRegistry.installedAppLabels.keys.take(45).joinToString(", ")

        val instruction = """
            You are an Android voice-macro Zero-Shot Learner.
            Listen to the attached audio clip.
            1) If it is background noise, cough, TV, or unclear chatter, return {"ignore": true}.
            2) Otherwise transcribe the exact spoken trigger phrase into "triggerName" (lowercase, short).
            3) Check if it maps cleanly to a DirectSystemAction op in [TORCH_ON, TORCH_OFF, TORCH_TOGGLE, WIFI_ON, WIFI_OFF, BT_ON, BT_OFF, BRIGHTNESS_UP, BRIGHTNESS_DOWN, BRIGHTNESS_SET, VOLUME_UP, VOLUME_DOWN, VOLUME_MUTE, LAUNCH_APP, DIRECT_CALL, GLOBAL_HOME, GLOBAL_BACK, GLOBAL_RECENTS, GLOBAL_NOTIFICATIONS, GLOBAL_SCREENSHOT, GLOBAL_LOCK] OR a macro step list using current screen context.
            4) If ambiguous or multi-step user guidance is needed, set "needGuidance": true and write a short question in "prompt".
            Installed apps: $apps
            Current screen UI tree:
            $uiTree
            Reply STRICT JSON ONLY:
            {
              "ignore": false,
              "triggerName": "string",
              "needGuidance": false,
              "prompt": "string",
              "direct": {"op": "TORCH_ON", "target": "", "value": ""},
              "steps": [
                {"type": "OpenApp", "packageName": "", "appLabel": ""},
                {"type": "ClickByTextOrId", "text": "", "viewId": ""},
                {"type": "InputText", "text": "", "submit": false},
                {"type": "Scroll", "direction": "down"},
                {"type": "WaitForNode", "query": "", "timeoutMs": 2500},
                {"type": "Back"},
                {"type": "Home"}
              ]
            }
        """.trimIndent()

        val resp = callGeminiMultimodal(apiKey, instruction, wavB64, shotB64) ?: return
        if (resp.optBoolean("ignore", false)) {
            lastStatus = "ignored non-command utterance"
            return
        }

        val trigger = resp.optString("triggerName").trim().lowercase()
        if (trigger.isEmpty()) return

        val session = LearningSession(
            triggerName = trigger,
            bufferedVectors = mutableListOf(embedding.copyOf()),
            recordedSteps = mutableListOf(),
            candidateDirect = null,
            geminiPrompt = resp.optString("prompt", "Phrase '$trigger' is not saved yet. What should it do?"),
            rawPcm = pcm16.copyOf()
        )

        applyGeminiActionProposal(ctx, session, resp)
        activeSession = session
        lastStatus = "Learning '$trigger': ${session.geminiPrompt}"
        Log.i(TAG, lastStatus)
        onSessionUpdated?.invoke(session, lastStatus)
    }

    private suspend fun processGuidedVoiceTurn(
        ctx: Context,
        apiKey: String,
        session: LearningSession,
        pcm16: ShortArray
    ) {
        val wavB64 = Base64.encodeToString(encodeWav16kMono(pcm16), Base64.NO_WRAP)
        runGuidedTurn(ctx, apiKey, session, guidanceText = null, guidanceWavB64 = wavB64)
    }

    private suspend fun runGuidedTurn(
        ctx: Context,
        apiKey: String,
        session: LearningSession,
        guidanceText: String?,
        guidanceWavB64: String?
    ) {
        val uiTree = FastAccessibilityActuator.dumpCompactUiTree()
        val shotB64 = FastAccessibilityActuator.captureScreenshotBase64()
        val existingSteps = session.recordedSteps.joinToString(" -> ") { it.summary() }.ifBlank { "none" }

        val instruction = """
            You are guiding the user to teach voice command "${session.triggerName}".
            Recorded steps so far: $existingSteps
            User guidance text: ${guidanceText ?: "(see attached audio)"}
            If the user says to save/confirm/finish (e.g. "save this to fast commands", "done", "save"), return {"confirmSave": true}.
            If the user says cancel/stop, return {"cancel": true}.
            Otherwise return the next direct action or macro steps to execute and record on this screen.
            Current screen UI tree:
            $uiTree
            Reply STRICT JSON ONLY:
            {
              "confirmSave": false,
              "cancel": false,
              "prompt": "short next-step confirmation",
              "direct": null,
              "steps": []
            }
        """.trimIndent()

        val resp = callGeminiMultimodal(apiKey, instruction, guidanceWavB64, shotB64) ?: return
        if (resp.optBoolean("cancel", false)) {
            cancelSession()
            return
        }
        if (resp.optBoolean("confirmSave", false)) {
            confirmAndHotInject(session.triggerName)
            return
        }

        applyGeminiActionProposal(ctx, session, resp)
        session.geminiPrompt = resp.optString("prompt", "Step executed. Guide next step or say 'save this to fast commands'.")
        lastStatus = "Teaching '${session.triggerName}': ${session.recordedSteps.size} step(s)"
        onSessionUpdated?.invoke(session, lastStatus)
    }

    private suspend fun applyGeminiActionProposal(ctx: Context, session: LearningSession, resp: JSONObject) {
        val directObj = resp.optJSONObject("direct")
        if (directObj != null) {
            val op = SystemOp.fromString(directObj.optString("op"))
            if (op != null) {
                val direct = ActionSpec.DirectSystemAction(
                    op = op,
                    target = directObj.optString("target"),
                    value = directObj.optString("value")
                )
                session.candidateDirect = direct
                CommandRouter.executeDirectSystem(ctx, direct)
                return
            }
        }
        val stepsArr = resp.optJSONArray("steps") ?: return
        for (i in 0 until stepsArr.length()) {
            val stObj = stepsArr.optJSONObject(i) ?: continue
            val step = MacroStep.fromJson(stObj) ?: continue
            val ok = runCatching { FastAccessibilityActuator.executeStep(step) }.getOrDefault(false)
            if (ok) session.recordedSteps.add(step)
        }
    }

    private fun callGeminiMultimodal(
        apiKey: String,
        promptText: String,
        wavB64: String?,
        jpegB64: String?
    ): JSONObject? {
        val parts = JSONArray().apply {
            put(JSONObject().put("text", promptText))
            if (!wavB64.isNullOrBlank()) {
                put(JSONObject().put("inline_data", JSONObject().apply {
                    put("mime_type", "audio/wav")
                    put("data", wavB64)
                }))
            }
            if (!jpegB64.isNullOrBlank()) {
                put(JSONObject().put("inline_data", JSONObject().apply {
                    put("mime_type", "image/jpeg")
                    put("data", jpegB64)
                }))
            }
        }
        val payload = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            put("generationConfig", JSONObject().apply {
                put("responseMimeType", "application/json")
                put("temperature", 0.2)
            })
        }

        val mediaType = "application/json; charset=utf-8".toMediaType()
        for (model in MODELS) {
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
            val req = Request.Builder()
                .url(url)
                .header("x-goog-api-key", apiKey)
                .post(payload.toString().toRequestBody(mediaType))
                .build()
            val parsed = runCatching {
                client.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) {
                        Log.w(TAG, "Gemini $model HTTP ${res.code}")
                        return@use null
                    }
                    val bodyStr = res.body?.string().orEmpty()
                    val text = JSONObject(bodyStr)
                        .optJSONArray("candidates")?.optJSONObject(0)
                        ?.optJSONObject("content")?.optJSONArray("parts")
                        ?.optJSONObject(0)?.optString("text", "").orEmpty()
                        .replace("```json", "")
                        .replace("```", "")
                        .trim()
                    if (text.startsWith("{")) JSONObject(text) else null
                }
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    private fun encodeWav16kMono(pcm16: ShortArray): ByteArray {
        val dataSize = pcm16.size * 2
        val totalSize = 36 + dataSize
        val out = ByteArrayOutputStream(44 + dataSize)
        fun writeAscii(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
        fun writeIntLE(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 24) and 0xFF)
        }
        fun writeShortLE(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
        }
        writeAscii("RIFF"); writeIntLE(totalSize); writeAscii("WAVE")
        writeAscii("fmt "); writeIntLE(16); writeShortLE(1); writeShortLE(1)
        writeIntLE(AudioEmbeddingHelper.SAMPLE_RATE)
        writeIntLE(AudioEmbeddingHelper.SAMPLE_RATE * 2)
        writeShortLE(2); writeShortLE(16)
        writeAscii("data"); writeIntLE(dataSize)
        for (s in pcm16) writeShortLE(s.toInt())
        return out.toByteArray()
    }
}