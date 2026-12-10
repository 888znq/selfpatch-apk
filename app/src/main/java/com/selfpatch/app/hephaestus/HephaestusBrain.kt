package com.selfpatch.app.hephaestus

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import com.selfpatch.app.cerberus.CerberusRoutineStore
import com.selfpatch.app.condylostylus.CondylostylusOpCodes
import com.selfpatch.app.core.AutonomousCoreRuntime
import com.selfpatch.app.eaglehawk.EaglehawkCore
import com.selfpatch.app.vani.QuickCommandRunner
import com.selfpatch.app.vani.VaniLiveSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class HephaestusBrain(private val ctx: Context) {

    data class ReasoningOutcome(
        val route: String,
        val replyText: String,
        val opcodeFrames: List<CondylostylusOpCodes.Frame>,
        val sensoryEventsRead: Int,
    )

    private val history = ArrayDeque<Pair<String, String>>(16)

    fun processInput(utterance: String): ReasoningOutcome {
        val clean = utterance.trim().replace(Regex("""[.,!?*]+$"""), "").trim()
        if (clean.isEmpty()) {
            return ReasoningOutcome("empty", "Listening.", emptyList(), 0)
        }
        val norm = normalizePhoneticAliases(clean)
        EaglehawkCore.ingestVoiceTranscript(norm)
        val sensorySnapshot = EaglehawkCore.buildBoundedSensoryContext(8)
        val eventCount = EaglehawkCore.ring.snapshotRecent(8).size

        // 1) Preloaded & encrypted Cerberus routines
        CerberusRoutineStore.matchAndBuild(ctx, norm)?.let { match ->
            recordTurn(norm, match.reply)
            return ReasoningOutcome("cerberus-routine:${match.name}", match.reply, match.frames, eventCount)
        }

        // 2) Eaglehawk Tier-0 binary spells
        matchSpellNatural(norm)?.let { (spellLabel, frame) ->
            val spoken = describeSpell(spellLabel)
            recordTurn(norm, spoken)
            return ReasoningOutcome("tier0-spell", spoken, listOf(frame), eventCount)
        }

        // 3) Local utility, talk-mode & voice controls
        compileLocalAssistantCommand(norm)?.let { (reply, frames) ->
            recordTurn(norm, reply)
            return ReasoningOutcome("local-assistant", reply, frames, eventCount)
        }

        // 4) Full Phone Mapper: EVERY installed app + EVERY Android setting + misspellings
        PhoneCommandMapper.resolveAndBuild(ctx, norm)?.let { hit ->
            recordTurn(norm, hit.reply)
            return ReasoningOutcome(hit.route, hit.reply, hit.frames, eventCount)
        }

        // 5) Saved SkillStore multi-step skills & Vani LocalControls
        val quickRaw = runCatching {
            runBlocking(Dispatchers.IO) { QuickCommandRunner.run(ctx, norm) }
        }.getOrNull()
        if (quickRaw != null) {
            val qObj = runCatching { JSONObject(quickRaw) }.getOrNull()
            if (qObj != null && qObj.optBoolean("ok", false)) {
                val tier = qObj.optString("tier", "skill")
                val note = qObj.optString("note", "Done.").ifBlank { "Done." }
                recordTurn(norm, note)
                return ReasoningOutcome("vani-$tier", note, emptyList(), eventCount)
            }
        }

        // 6) Talk-With-Me Conversational Brain (Local SLM -> Gemini Flash via existing Vani key -> Local fallback)
        queryLocalSlm(norm, sensorySnapshot)?.let { reply ->
            recordTurn(norm, reply)
            return ReasoningOutcome("talk-local-slm", reply, emptyList(), eventCount)
        }

        queryGeminiConversational(norm, sensorySnapshot)?.let { reply ->
            recordTurn(norm, reply)
            return ReasoningOutcome("talk-gemini", reply, emptyList(), eventCount)
        }

        val fallback = "I heard you say $norm. I am offline for chat right now, but I can still open any app or setting."
        recordTurn(norm, fallback)
        return ReasoningOutcome("talk-offline", fallback, emptyList(), eventCount)
    }

    private fun queryLocalSlm(userPrompt: String, sensoryContext: String): String? {
        return runCatching {
            val url = URL("http://127.0.0.1:8080/v1/chat/completions")
            val messages = JSONArray().apply {
                put(JSONObject().put("role", "system").put(
                    "content",
                    "You are Hephaestus, a warm, witty, direct voice assistant. Reply in 1 to 2 natural spoken sentences with no markdown.\n$sensoryContext"
                ))
                synchronized(history) {
                    history.takeLast(6).forEach { (u, a) ->
                        put(JSONObject().put("role", "user").put("content", u))
                        put(JSONObject().put("role", "assistant").put("content", a))
                    }
                }
                put(JSONObject().put("role", "user").put("content", userPrompt))
            }
            val body = JSONObject().apply {
                put("model", "local-slm-q4")
                put("messages", messages)
                put("temperature", 0.5)
                put("max_tokens", 80)
            }
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 350
                readTimeout = 8000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode !in 200..299) {
                conn.disconnect()
                return null
            }
            val resp = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            conn.disconnect()
            JSONObject(resp).optJSONArray("choices")?.optJSONObject(0)
                ?.optJSONObject("message")?.optString("content", "")?.trim()?.ifBlank { null }
        }.getOrNull()
    }

    private fun queryGeminiConversational(userPrompt: String, sensoryContext: String): String? {
        val apiKey = runCatching { VaniLiveSession.get(ctx).localApiKey().trim() }.getOrDefault("")
        if (apiKey.isEmpty()) return null

        return runCatching {
            val url = URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$apiKey")
            val contents = JSONArray()
            synchronized(history) {
                history.takeLast(8).forEach { (u, a) ->
                    contents.put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", u))))
                    contents.put(JSONObject().put("role", "model").put("parts", JSONArray().put(JSONObject().put("text", a))))
                }
            }
            contents.put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", userPrompt))))

            val body = JSONObject().apply {
                put("system_instruction", JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put(
                        "text",
                        "You are Hephaestus, a warm, grounded, slightly witty voice companion talking aloud with the user. " +
                            "Match the user language (Hindi/Hinglish or English) and Match the user language (Hindi/Hinglish or English) and keep every reply to 1 to 2 natural spoken sentences. No markdown, no bullet points, no emojis. " +
                            "Device sensory context:\n$sensoryContext"
                    ))
                ))
                put("contents", contents)
                put("generationConfig", JSONObject().apply {
                    put("temperature", 0.65)
                    put("maxOutputTokens", 90)
                })
            }

            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 2500
                readTimeout = 6000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode !in 200..299) {
                conn.disconnect()
                return null
            }
            val resp = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            conn.disconnect()
            JSONObject(resp)
                .optJSONArray("candidates")?.optJSONObject(0)
                ?.optJSONObject("content")?.optJSONArray("parts")?.optJSONObject(0)
                ?.optString("text", "")?.trim()?.ifBlank { null }
        }.getOrNull()
    }

    private fun normalizePhoneticAliases(raw: String): String {
        val low = raw.lowercase(Locale.US).trim()
        return when {
            low in setOf("plus of", "plus off", "less of", "less off", "slash off", "flush off", "flash of", "that's off", "thats off") -> "flash off"
            low in setOf("plus on", "less on", "slash on", "flush on", "that's on", "thats on") -> "flash on"
            low in setOf("loadout", "lock out", "lockout", "log down", "lock town") -> "lockdown"
            low in setOf("work mode at tip", "work mode active", "work more") -> "work mode"
            low.contains("फ्लैश ऑन") || low.contains("टॉर्च ऑन") || low.contains("लाइट ऑन") || low.contains("flash chalu") -> "flash on"
            low.contains("फ्लैश ऑफ") || low.contains("टॉर्च ऑफ") || low.contains("लाइट बंद") || low.contains("flash band") -> "flash off"
            low.contains("वाईफाई ऑन") || low.contains("वाई-फाई ऑन") || low.contains("wifi chalu") -> "wifi on"
            low.contains("वाईफाई ऑफ") || low.contains("वाई-फाई ऑफ") || low.contains("wifi band") -> "wifi off"
            low.contains("डार्क मोड") -> "dark mode on"
            low.contains("कैमरा") -> "camera"
            low.contains("बैटरी") -> "battery"
            low.contains("समय") || low.contains("टाइम") || low.contains("कितने बजे") -> "time"
            low.contains("लॉकडाउन") -> "lockdown"
            low.contains("वर्क मोड") -> "work mode"
            low.contains("cerebras") || low.contains("cerebral") || low.contains("celebrus") ||
                low.contains("serberus") || low.contains("service status") -> "cerberus status"
            else -> raw
        }
    }

    private fun matchSpellNatural(raw: String): Pair<String, CondylostylusOpCodes.Frame>? {
        EaglehawkCore.matchTier0Spell(raw)?.let { return raw to it }
        val low = raw.lowercase(Locale.US)
        val wantOff = low.contains("turn off") || low.contains("switch off") ||
            low.contains("disable") || low.contains("deactivate") ||
            low.endsWith(" off") || low.endsWith(" of")
        val wantOn = low.contains("turn on") || low.contains("switch on") ||
            low.contains("enable") || low.contains("activate") ||
            low.contains("active") || low.endsWith(" on")
        val suffix = when {
            wantOff -> " off"
            wantOn -> " on"
            else -> ""
        }
        val target = when {
            low.contains("flash") || low.contains("torch") -> "flash$suffix"
            (low.contains("wifi") || low.contains("wi-fi") || low.contains("waifai")) && suffix.isNotEmpty() -> "wifi$suffix"
            (low.contains("bluetooth") || low.contains("blutooth")) && suffix.isNotEmpty() -> "bluetooth$suffix"
            (low.contains("airplane") || low.contains("aeroplane") || low.contains("flight mode")) && suffix.isNotEmpty() -> "airplane$suffix"
            (low.contains("mobile data") || low == "data on" || low == "data off") && suffix.isNotEmpty() -> "data$suffix"
            (low.contains("dark mode") || low.contains("dark theme") || low.contains("night mode")) && suffix.isNotEmpty() -> "dark mode$suffix"
            low.contains("screenshot") || low.contains("screen shot") -> "screenshot"
            low == "go home" || low == "home screen" || low == "home" -> "home"
            low == "go back" || low == "back" -> "back"
            low == "recent apps" || low == "recents" -> "recents"
            else -> ""
        }
        if (target.isEmpty()) return null
        return EaglehawkCore.matchTier0Spell(target)?.let { target to it }
    }

    private fun describeSpell(label: String): String = when (label.lowercase(Locale.US)) {
        "flash on", "flash_on", "on" -> "Flash on."
        "flash off", "flash_off", "off" -> "Flash off."
        "wifi on" -> "Wi-Fi on."
        "wifi off" -> "Wi-Fi off."
        "bluetooth on" -> "Bluetooth on."
        "bluetooth off" -> "Bluetooth off."
        "airplane on" -> "Airplane mode on."
        "airplane off" -> "Airplane mode off."
        "data on" -> "Mobile data on."
        "data off" -> "Mobile data off."
        "dark mode on" -> "Dark mode on."
        "dark mode off" -> "Dark mode off."
        "home" -> "Home."
        "back" -> "Back."
        "recents" -> "Recent apps."
        "screenshot" -> "Screenshot taken."
        else -> "Done."
    }

    private fun compileLocalAssistantCommand(raw: String): Pair<String, List<CondylostylusOpCodes.Frame>>? {
        val s = raw.lowercase(Locale.US)

        if (s.contains("use piper") || s.contains("piper voice")) {
            return HephaestusSpeaker.setEnginePreference(true) to emptyList()
        }
        if (s.contains("use google") || s.contains("google voice")) {
            return HephaestusSpeaker.setEnginePreference(false) to emptyList()
        }
        if (s.contains("change voice") || s.contains("next voice") || s.contains("switch voice")) {
            return HephaestusSpeaker.cycleNextVoice() to emptyList()
        }
        if (s.contains("talk with me") || s.contains("wake word off") || s.contains("continuous mode")) {
            AutonomousCoreRuntime.setWakeWordRequired(false)
            return "Talk mode is on. I am listening to everything you say." to emptyList()
        }
        if (s.contains("stop talking") || s.contains("wake word on") || s == "sleep" || s == "standby") {
            AutonomousCoreRuntime.setWakeWordRequired(true)
            return "Standby mode on. Say Core whenever you need me." to emptyList()
        }
        if (s.contains("how many apps") || s.contains("refresh apps")) {
            val count = PhoneCommandMapper.refreshIndex(ctx, force = true)
            return "$count apps mapped and ready." to emptyList()
        }
        if (s.contains("what time") || s == "time") {
            val now = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())
            return "It is $now." to emptyList()
        }
        if (s.contains("what date") || s.contains("today's date") || s == "date") {
            val today = SimpleDateFormat("EEEE, d MMMM", Locale.getDefault()).format(Date())
            return "Today is $today." to emptyList()
        }
        if (s == "battery" || s.contains("battery level") || s.contains("battery percent")) {
            val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val lvl = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val chg = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            val pct = if (lvl >= 0 && scale > 0) (lvl * 100 / scale) else -1
            val msg = if (pct >= 0) "Battery is $pct percent${if (chg) ", charging" else ""}." else "Battery unavailable."
            return msg to emptyList()
        }

        val tapMatch = Regex("""^tap\s+(\d+)\s+(\d+)$""").find(s)
        if (tapMatch != null) {
            return "Tapped." to listOf(
                CondylostylusOpCodes.Frame(CondylostylusOpCodes.OP_A11Y_TAP, 0, arg1 = tapMatch.groupValues[1].toInt(), arg2 = tapMatch.groupValues[2].toInt())
            )
        }
        val swipeMatch = Regex("""^(?:swipe|scroll)\s+(up|down|left|right)$""").find(s)
        if (swipeMatch != null) {
            val dir = swipeMatch.groupValues[1]
            return "Swiped $dir." to listOf(
                CondylostylusOpCodes.Frame(CondylostylusOpCodes.OP_A11Y_SWIPE, 0, payload = dir)
            )
        }
        if (s.startsWith("sh ")) {
            val cmd = raw.removePrefix("sh ").removePrefix("SH ").trim()
            if (cmd.isNotEmpty()) {
                return "Running shell." to listOf(
                    CondylostylusOpCodes.Frame(CondylostylusOpCodes.OP_SHIZUKU_SHELL, 0, payload = cmd)
                )
            }
        }
        if (s == "lock screen" || s == "screen off") {
            return "Locking." to listOf(
                CondylostylusOpCodes.Frame(CondylostylusOpCodes.OP_GLOBAL_ACTION, 0, arg1 = AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
            )
        }
        return null
    }

    private fun recordTurn(user: String, assistant: String) {
        synchronized(history) {
            history.addLast(user to assistant)
            while (history.size > 12) history.removeFirst()
        }
    }
}