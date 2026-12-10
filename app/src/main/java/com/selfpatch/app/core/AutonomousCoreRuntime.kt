package com.selfpatch.app.core

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.selfpatch.app.cerberus.CerberusGates
import com.selfpatch.app.cerberus.CerberusRoutineStore
import com.selfpatch.app.cerberus.CerberusVault
import com.selfpatch.app.cerberus.PermissionWatchdog
import com.selfpatch.app.cerberus.PrivacySafeZone
import com.selfpatch.app.condylostylus.CondylostylusActuator
import com.selfpatch.app.condylostylus.CondylostylusOpCodes
import com.selfpatch.app.eaglehawk.EaglehawkCore
import com.selfpatch.app.hephaestus.HephaestusAudioEngine
import com.selfpatch.app.hephaestus.HephaestusBrain
import com.selfpatch.app.hephaestus.HephaestusSpeaker
import com.selfpatch.app.odonata.OdonataHasher
import com.selfpatch.app.vani.SkillStore
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object AutonomousCoreRuntime {

    private const val TAG = "HephaestusVoice"
    private const val VAULT_OPCODE_KEY = "core_v1_opcode_hmac_hex"
    private const val FOLLOW_UP_WINDOW_MS = 14_000L

    // Matches optional greeting + wake word (handles Whisper phonetic variants & punctuation)
    private val WAKE_REGEX = Regex(
        """^(?:(?:hey|hi|high|hello|ok|okay|yo)\s+)?(?:core|cor|kor|jarvis|vani|bonnie|cerberus|hephaestus)\b[\s,.:;!?-]*""",
        RegexOption.IGNORE_CASE,
    )

    private val initialized = AtomicBoolean(false)
    private val voiceLoopRunning = AtomicBoolean(false)
    private val micQueue = ArrayBlockingQueue<ShortArray>(256)

    @Volatile private var appContext: Context? = null
    @Volatile private var cachedHmacKey: ByteArray? = null
    @Volatile private var audioEngine: HephaestusAudioEngine? = null
    @Volatile private var brain: HephaestusBrain? = null
    @Volatile private var voiceWorker: Thread? = null
    @Volatile private var wakeWordRequired: Boolean = false
    @Volatile private var followUpUntilMs: Long = 0L
    @Volatile private var lastReplyText: String = ""

    fun init(ctx: Context) {
        val appCtx = ctx.applicationContext
        appContext = appCtx
        if (!initialized.compareAndSet(false, true)) return

        PrivacySafeZone.init(appCtx)
        ensureOpcodeHmacKey(appCtx)
        CerberusRoutineStore.ensureSeeded(appCtx)
        CondylostylusActuator.warmUp(appCtx)
        HephaestusSpeaker.init(appCtx)
        com.selfpatch.app.hephaestus.PhoneCommandMapper.refreshIndex(appCtx, force = true)

        val ae = HephaestusAudioEngine(appCtx).also { it.initialize() }
        audioEngine = ae
        brain = HephaestusBrain(appCtx)
    }

    fun setWakeWordRequired(required: Boolean): Boolean {
        wakeWordRequired = required
        return wakeWordRequired
    }

    fun setVoiceLoopActive(ctx: Context, active: Boolean) {
        init(ctx)
        if (!active) {
            voiceLoopRunning.set(false)
            micQueue.clear()
            runCatching { voiceWorker?.interrupt() }
            voiceWorker = null
            return
        }
        ensureVoiceWorkerStarted()
    }

    fun feedMicFrame(ctx: Context, pcm16: ShortArray) {
        if (!initialized.get()) init(ctx)
        if (!voiceLoopRunning.get()) ensureVoiceWorkerStarted()
        if (HephaestusSpeaker.shouldMuteMic()) return
        if (!micQueue.offer(pcm16)) {
            micQueue.poll()
            micQueue.offer(pcm16)
        }
    }

    private fun ensureVoiceWorkerStarted() {
        if (!voiceLoopRunning.compareAndSet(false, true)) return
        voiceWorker = Thread({
            Log.i(TAG, "Hephaestus live voice loop started (wake='jarvis/vani/core', required=$wakeWordRequired)")
            while (voiceLoopRunning.get()) {
                val frame = try {
                    micQueue.poll(120L, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                } ?: continue

                if (HephaestusSpeaker.shouldMuteMic()) continue
                val ae = audioEngine ?: continue
                ae.isSpeechFrame(frame)
                val transcript = ae.pollTranscriptFromVad() ?: continue
                handleLiveTranscript(transcript)
            }
            Log.i(TAG, "Hephaestus live voice loop stopped")
        }, "HephaestusVoiceWorker").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY
            start()
        }
    }

    private fun handleLiveTranscript(rawTranscript: String) {
        val ctx = appContext ?: return
        val clean = rawTranscript.trim()
            .replace(Regex("""^[.,!?;:\-"\s]+|[.,!?;:\-"\s]+$"""), "")
            .trim()
        val low = clean.lowercase(Locale.US)
        Log.i(TAG, "Whisper heard: \"$clean\"")

        if (low.isEmpty() || low in setOf("on", "off", "of", "ah", "uh", "um", "hmm")) return

        val now = SystemClock.elapsedRealtime()
        val inFollowUp = now < followUpUntilMs
        val stripped = stripWakePrefix(clean)

        if (stripped != null) {
            if (stripped.isEmpty()) {
                Log.i(TAG, "Wake word matched -> speaking greeting + 10s window")
                speakAndExtendWindow("Listening.")
                return
            }
            processPrompt(ctx, stripped, speakReply = true)
            return
        }

        if (!wakeWordRequired || inFollowUp) {
            processPrompt(ctx, clean, speakReply = true)
        } else {
            Log.i(TAG, "Ignored (waiting for wake word 'jarvis'/'vani'/'core'): \"$clean\"")
        }
    }

    private fun stripWakePrefix(clean: String): String? {
        val m = WAKE_REGEX.find(clean) ?: return null
        return clean.substring(m.range.last + 1)
            .replace(Regex("""^[.,!?;:\-"\s]+|[.,!?;:\-"\s]+$"""), "")
            .trim()
    }

    private fun speakAndExtendWindow(reply: String) {
        lastReplyText = reply
        followUpUntilMs = SystemClock.elapsedRealtime() + FOLLOW_UP_WINDOW_MS
        HephaestusSpeaker.speak(reply, flush = true) {
            audioEngine?.resetVad()
            micQueue.clear()
            followUpUntilMs = SystemClock.elapsedRealtime() + FOLLOW_UP_WINDOW_MS
        }
    }

    private fun ensureOpcodeHmacKey(ctx: Context): ByteArray {
        cachedHmacKey?.let { return it }
        val vault = CerberusVault.get(ctx)
        val existing = vault.getSecret(VAULT_OPCODE_KEY)
        val raw = if (existing.length == 64) {
            existing.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        } else {
            ByteArray(32).also {
                SecureRandom().nextBytes(it)
                vault.putSecret(VAULT_OPCODE_KEY, OdonataHasher.toHex(it))
            }
        }
        cachedHmacKey = raw
        return raw
    }

    fun dispatchTier0Spell(ctx: Context, spell: String): String {
        init(ctx)
        val frame = EaglehawkCore.matchTier0Spell(spell) ?: return "NO_SPELL:$spell"
        val key = ensureOpcodeHmacKey(ctx)
        val signed = CondylostylusOpCodes.encodeSigned(frame, key)
        val rep = CondylostylusActuator.executeSync(ctx, signed, key)
        EaglehawkCore.recordActuation(rep.ok, rep.latencyUs, rep.result)
        return "${rep.result} (${rep.latencyUs}us)"
    }

    fun processPrompt(ctx: Context, prompt: String): String =
        processPrompt(ctx, prompt, speakReply = false)

    fun processPrompt(ctx: Context, prompt: String, speakReply: Boolean): String {
        init(ctx)
        val b = brain ?: HephaestusBrain(ctx.applicationContext).also { brain = it }
        val outcome = b.processInput(prompt)

        val key = ensureOpcodeHmacKey(ctx)
        val results = JSONArray()
        var totalUs = 0L
        for (frame in outcome.opcodeFrames) {
            val signed = CondylostylusOpCodes.encodeSigned(frame, key)
            val rep = CondylostylusActuator.executeSync(ctx, signed, key)
            EaglehawkCore.recordActuation(rep.ok, rep.latencyUs, rep.result)
            totalUs += rep.latencyUs
            results.put(rep.result)
        }

        Log.i(TAG, "Route=${outcome.route} | Opcodes=${outcome.opcodeFrames.size} (${totalUs}us) | Reply=${outcome.replyText}")
        if (speakReply && outcome.replyText.isNotBlank()) {
            speakAndExtendWindow(outcome.replyText)
        }

        return JSONObject().apply {
            put("route", outcome.route)
            put("reply", outcome.replyText)
            put("sensoryEventsRead", outcome.sensoryEventsRead)
            put("actuated", outcome.opcodeFrames.isNotEmpty())
            put("actuationResults", results)
            put("actuationLatencyUs", totalUs)
            put("spoke", speakReply)
        }.toString()
    }

    fun statusJson(ctx: Context): String {
        init(ctx)
        val score = CerberusGates.score(ctx)
        val audit = PermissionWatchdog.audit(ctx, notifyOnRevoke = false)
        return JSONObject().apply {
            put("runtime", "PROTOTYPE_V1_VOICE")
            put("wakeWordRequired", wakeWordRequired)
            put("wakeWord", "jarvis/core")
            put("voiceLoopRunning", voiceLoopRunning.get())
            put("speakerReady", HephaestusSpeaker.isReady())
            put("lastReply", lastReplyText)
            put("cerberus", JSONObject().apply {
                put("granted", score.first)
                put("total", score.second)
                put("criticalOk", audit.criticalOk)
                put("vaultKeyReady", cachedHmacKey != null)
                put("routinesCount", CerberusRoutineStore.count(ctx))
            })
            put("eaglehawk", JSONObject().apply {
                put("eventsPublished", EaglehawkCore.ring.totalPublished())
                put("tier0Spells", EaglehawkCore.spellCount())
            })
            put("hephaestus", (audioEngine?.statusJson() ?: JSONObject()).apply {
                put("savedSkillsCount", SkillStore.load(ctx).size)
            })
            put("condylostylus", JSONObject().apply {
                put("executions", CondylostylusActuator.totalExecutions.get())
                put("lastLatencyUs", CondylostylusActuator.lastLatencyUs)
                put("lastResult", CondylostylusActuator.lastResult)
            })
        }.toString()
    }
}