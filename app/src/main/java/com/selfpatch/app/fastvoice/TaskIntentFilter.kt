package com.selfpatch.app.fastvoice

import android.content.Context
import java.util.Locale

/**
 * High-precision local task-intent gate.
 * Ensures ambient chatter, TV audio, and casual talk are silently ignored while real phone
 * commands (English, Hindi, or Hinglish) auto-route immediately to Gemini 4 Live.
 */
object TaskIntentFilter {

    private val ACTION_VERBS = setOf(
        // English imperatives & UI actions
        "open", "close", "launch", "start", "stop", "exit", "kill",
        "click", "tap", "press", "touch", "select", "choose", "pick",
        "scroll", "swipe", "slide", "drag", "type", "write", "enter", "input",
        "search", "find", "lookup", "browse", "google", "play", "pause", "resume",
        "next", "previous", "skip", "forward", "rewind",
        "send", "call", "dial", "ring", "message", "text", "sms", "mail", "email", "compose", "reply",
        "take", "capture", "shoot", "snap", "record", "selfie", "photo", "picture", "pic", "video",
        "turn", "switch", "enable", "disable", "toggle", "set", "change", "adjust",
        "increase", "decrease", "raise", "lower", "mute", "unmute", "lock", "unlock",
        "screenshot", "share", "copy", "paste", "delete", "remove", "clear", "clean",
        "back", "home", "recent", "recents", "refresh", "reload", "download", "install", "update",
        "check", "show", "read", "book", "order", "navigate", "route", "add", "create", "make",
        "post", "upload", "like", "subscribe", "follow", "save", "schedule", "remind",
        // Direct device toggles
        "flash", "flashlight", "torch", "wifi", "bluetooth", "hotspot", "location", "gps",
        "airplane", "dnd", "silent", "vibrate", "volume", "brightness",
        // Hinglish (Latin) strict action imperatives only (no standalone nouns like gana/photo)
        "kholo", "khol", "kholna", "band", "chalu", "karo", "kardo", "karna",
        "dabao", "daba", "bajao", "baja", "chalao", "chala", "bhejo", "bhej",
        "likho", "likh", "dhundo", "dhund", "khojo", "dikhao", "dikha",
        "kheencho", "khicho", "khinch", "lagao", "hatao",
        "badhao", "ghatao", "roko", "sev",
        // Hindi (Devanagari) strict action imperatives only
        "खोलो", "खोल", "बंद", "चालू", "करो", "करना", "दबाओ", "बजाओ", "चलाओ",
        "भेजो", "लिखो", "ढूंढो", "खोजो", "दिखाओ", "खींचो",
        "कॉल", "मैसेज", "सर्च", "क्लिक", "टैप", "स्क्रॉल", "बैक", "होम",
        "सेव", "लगाओ", "हटाओ", "बढ़ाओ", "रोको"
    )

    private val CORRECTION_MARKERS = listOf(
        "wrong", "not right", "did wrong", "failed", "didn t work", "didnt work",
        "fix it", "fix this", "redo", "try again", "teach again", "guide you",
        "galat", "sahi nahi", "nahi hua", "thik nahi", "dobara", "dubara", "phir se",
        "गलत", "सही नहीं", "नहीं हुआ", "ठीक नहीं", "दोबारा", "फिर से"
    )

    private val COMMON_APP_WORDS = setOf(
        "camera", "gmail", "mail", "brave", "chrome", "browser", "youtube", "yt",
        "whatsapp", "instagram", "insta", "telegram", "maps", "spotify", "photos",
        "gallery", "calendar", "clock", "alarm", "calculator", "contacts", "phone",
        "messages", "notes", "files", "play", "store", "settings", "swiggy", "zomato",
        "paytm", "phonepe", "gpay", "uber", "ola", "amazon", "flipkart", "netflix",
        "hotstar", "jiocinema", "twitter", "linkedin", "reddit", "discord", "drive",
        "docs", "sheets", "meet", "zoom", "quotex", "olymp", "pocket"
    )

    fun isCorrectionPhrase(raw: String): Boolean {
        val norm = TwoStepVoiceMatcher.normalizeSpoken(raw)
        if (norm.length < 4 || norm.length > 65) return false
        return CORRECTION_MARKERS.any { norm.contains(it) }
    }

    /**
     * Strict task-intent filter:
     * - Rejects empty/single-word chatter and long conversational rambles (>11 words).
     * - Accepts ONLY phrases with a clear phone action verb OR an installed app / system target.
     */
    fun isLikelyTask(ctx: Context, raw: String): Boolean {
        val norm = TwoStepVoiceMatcher.normalizeSpoken(raw)
        if (norm.length < 4) return false
        val words = norm.split(' ').filter { it.isNotEmpty() }
        if (words.size < 2 || words.size > 11) return false

        var hasVerb = false
        var hasAppOrTarget = false

        val installedLabels = CommandRegistry.installedAppLabels.keys
        for (w in words) {
            if (ACTION_VERBS.contains(w)) hasVerb = true
            if (COMMON_APP_WORDS.contains(w)) hasAppOrTarget = true
        }
        if (!hasAppOrTarget && installedLabels.isNotEmpty()) {
            for (w in words) {
                if (w.length >= 4 && installedLabels.any { it == w || it.startsWith("$w ") || it.endsWith(" $w") }) {
                    hasAppOrTarget = true
                    break
                }
            }
        }

        // Strong rule: require an action verb, OR an explicit app name + at least one companion word
        if (hasVerb) return true
        if (hasAppOrTarget && words.size in 2..6) return true
        return false
    }
}
