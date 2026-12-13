package com.selfpatch.app.fastvoice

import android.util.Log
import java.util.Locale

object LocalChainPlanner {

    private const val TAG = "CommandRouter"

    data class Plan(val head: List<String>, val mid: String, val tail: List<String>)

    private val SPLIT_RE = Regex(
        "\\s*,\\s*|\\s+(?:and\\s+|aur\\s+)?(?:then|phir|fir|uske\\s+baad)\\s+|\\s+(?:and|aur)\\s+" +
            "(?=(?:set|turn|switch|enable|disable|toggle|go|take|press|hit|open|launch|search|route|navigate|" +
            "directions|tap|click|scroll|swipe|mute|unmute|lock|pause|resume|skip|next|previous|stop|close|" +
            "dismiss|copy|paste|cut|select|clear|backspace|call|dial|increase|decrease|raise|lower|visit|" +
            "wait|play\\s+(?:the\\s+)?(?:first|second|third|music|song|track|pause)|" +
            "(?:volume|brightness)\\s+(?:to\\s+|up|down|max|min|full|half))\\b)",
        RegexOption.IGNORE_CASE
    )
    private val CONDITIONAL_RE = Regex("\\b(if|otherwise|else|unless|whether)\\b")
    private val TOGGLE_A_RE = Regex("^(?:turn|switch)\\s+(on|off)\\s+(?:the\\s+)?(torch|flashlight|flash light|flash|wifi|wi-fi|bluetooth)$")
    private val TOGGLE_B_RE = Regex("^(?:(?:turn|switch)\\s+)?(?:the\\s+)?(torch|flashlight|flash light|flash|wifi|wi-fi|bluetooth)\\s+(on|off)$")
    private val TOGGLE_C_RE = Regex("^(enable|disable|toggle)\\s+(?:the\\s+)?(torch|flashlight|flash light|flash|wifi|wi-fi|bluetooth)$")
    private val VOLUME_SET_RE = Regex("^(?:set\\s+)?(?:the\\s+)?(?:media\\s+)?volume\\s+(?:to\\s+)?([a-z0-9 ]+?)(?:\\s*(?:percent|%))?$")
    private val BRIGHT_SET_RE = Regex("^(?:set\\s+)?(?:the\\s+)?(?:screen\\s+)?brightness\\s+(?:to\\s+)?([a-z0-9 ]+?)(?:\\s*(?:percent|%))?$")
    private val SEARCH_ON_RE = Regex("^search\\s+(?:for\\s+)?(.+?)\\s+(?:on|in)\\s+(youtube music|yt music|youtube|yt|chrome|brave|play store|playstore|maps|google maps)$")
    private val BARE_SEARCH_RE = Regex("^search\\s+(?:for\\s+)?(.+)$")
    private val ROUTE_FROM_RE = Regex("^(?:open\\s+(?:google\\s+)?maps\\s+(?:and\\s+)?)?(?:route|navigate|directions)\\s+from\\s+(.+?)\\s+to\\s+(.+)$")
    private val ROUTE_TO_RE = Regex("^(?:open\\s+(?:google\\s+)?maps\\s+(?:and\\s+)?)?(?:route|navigate|directions)\\s+to\\s+(.+)$")
    private val URL_RE = Regex("^(?:go\\s+to|open|visit|browse)\\s+((?:https?://)?[a-z0-9-]+(?:\\.[a-z0-9-]+)+(?:/\\S*)?)$")
    private val CALL_RE = Regex("^(?:call|dial)\\s+([+0-9][0-9\\s-]{4,16})$")
    private val SCROLL_RE = Regex("^(scroll|swipe)\\s+(up|down|left|right)$")
    private val WAIT_RE = Regex("^wait\\s+(\\d{1,4})\\s*(ms|milliseconds?|s|sec|secs|seconds?)?$")
    private val OPEN_RE = Regex("^open\\s+(?:the\\s+)?([a-z0-9 .]+?)(?:\\s+app)?$")
    private val OPEN_PREFIX_RE = Regex("^open\\s+(?:the\\s+)?(.+)$")
    private val IN_APP_OPEN_RE = Regex("^open\\s+(?:the\\s+)?([a-z0-9][a-z0-9 &_-]{1,28}?)(?:\\s+(?:tab|folder|category|section|page))?$")
    private val IN_APP_TAP_RE = Regex("^(?:tap|click|press)\\s+(?:on\\s+)?(?:the\\s+)?([a-z0-9][a-z0-9 &_-]{0,28})$")

    // HARD RULE: "play <song>" = YouTube in Brave -> search -> play first result (no relaunch if Brave already open)
    private val PLAY_SONG_RE = Regex("^play\\s+(?:the\\s+)?(?:(?:song|track|video)\\s+)?(.+?)(?:\\s+(?:on|in)\\s+(?:brave\\s+)?(?:youtube|yt|brave))?$")
    private val PLAY_NON_SONG_FIRST = setOf("first", "second", "third", "last", "next", "previous", "it", "that", "this", "pause", "resume", "again", "random")
    private val PLAY_NON_SONG_WHOLE = setOf("music", "song", "track", "video", "playback", "some music", "something")

    private val APP_ALIASES = mapOf(
        "yt" to "youtube",
        "yt music" to "youtube music",
        "playstore" to "play store",
        "google maps" to "maps",
        "calc" to "calculator"
    )
    private val PREFIX_SYSTEM_OPS = listOf(
        "open quick settings" to "K:GLOBAL_QUICK_SETTINGS",
        "open notifications" to "K:GLOBAL_NOTIFICATIONS",
        "open notification shade" to "K:GLOBAL_NOTIFICATIONS",
        "open recents" to "K:GLOBAL_RECENTS",
        "go home" to "H",
        "go back" to "B",
        "take a screenshot" to "K:GLOBAL_SCREENSHOT",
        "take screenshot" to "K:GLOBAL_SCREENSHOT"
    )
    private val DYNAMIC_TAP_WORDS = setOf(
        "first", "second", "third", "last", "random", "video", "contact", "picture", "photo",
        "result", "answer", "amount", "total", "percentage", "percent", "it", "that", "this",
        "them", "dark", "light", "theme", "mode", "wifi", "bluetooth", "torch", "flash",
        "flashlight", "volume", "brightness", "settings", "button", "link", "song", "track"
    )
    private val NUMBER_WORDS = mapOf(
        "zero" to 0, "min" to 10, "minimum" to 10, "five" to 5, "ten" to 10,
        "fifteen" to 15, "twenty" to 20, "twenty five" to 25, "thirty" to 30,
        "thirty five" to 35, "forty" to 40, "forty five" to 45, "fifty" to 50,
        "half" to 50, "sixty" to 60, "seventy" to 70, "seventy five" to 75,
        "eighty" to 80, "ninety" to 90, "hundred" to 100, "one hundred" to 100,
        "full" to 100, "max" to 100, "maximum" to 100
    )

    private fun clean(s: String): String = s.replace(';', ' ').replace('|', ' ').trim()

    private fun parsePercent(raw: String): Int? {
        val norm = raw.trim().lowercase(Locale.US).replace(Regex("\\s+"), " ")
        norm.toIntOrNull()?.let { return it.takeIf { v -> v in 0..100 } }
        NUMBER_WORDS[norm]?.let { return it }
        val parts = norm.split(' ')
        if (parts.size == 2) {
            val tens = NUMBER_WORDS[parts[0]]
            val ones = when (parts[1]) {
                "one" -> 1; "two" -> 2; "three" -> 3; "four" -> 4; "five" -> 5
                "six" -> 6; "seven" -> 7; "eight" -> 8; "nine" -> 9
                else -> null
            }
            if (tens != null && ones != null && tens in 20..90 && tens % 10 == 0) {
                return (tens + ones).coerceIn(0, 100)
            }
        }
        return null
    }

    private fun resolveAppPkg(rawLabel: String): String? {
        val raw = rawLabel.trim().lowercase(Locale.US)
        if (raw.isEmpty()) return null
        val cand = APP_ALIASES[raw] ?: raw
        val labels = CommandRegistry.installedAppLabels
        labels[cand]?.let { return it }
        labels[raw]?.let { return it }
        if (cand.length >= 3) {
            labels["google $cand"]?.let { return it }
            labels.entries.firstOrNull { it.key.endsWith(" $cand") }?.value?.let { return it }
        }
        return null
    }

    private fun searchAppForOpenOp(op: String): String? {
        if (!op.startsWith("O:")) return null
        val pkg = op.substring(2).lowercase(Locale.US)
        return when {
            pkg.contains("youtube.music") -> "yt music"
            pkg.contains("youtube") -> "youtube"
            pkg.contains("vending") || pkg.contains("play") -> "play"
            pkg.contains("brave") -> "brave"
            pkg.contains("chrome") -> "chrome"
            pkg.contains("maps") -> "maps"
            else -> null
        }
    }

    private fun resolveToggle(what: String, mode: String): String = when {
        what.startsWith("flash") || what == "torch" -> when (mode) {
            "on", "enable" -> "K:TORCH_ON"
            "off", "disable" -> "K:TORCH_OFF"
            else -> "K:TORCH_TOGGLE"
        }
        what.startsWith("wi") -> if (mode == "on" || mode == "enable") "K:WIFI_ON" else "K:WIFI_OFF"
        else -> if (mode == "on" || mode == "enable") "K:BT_ON" else "K:BT_OFF"
    }

    private fun resolve(seg: String): String? {
        val s = seg.trim().lowercase(Locale.US)
        if (s.isEmpty() || CONDITIONAL_RE.containsMatchIn(s)) return null
        when (s) {
            "go home", "home", "press home", "go to home", "home screen" -> return "H"
            "go back", "back", "press back" -> return "B"
            "open recents", "recent apps", "recents", "app switcher" -> return "K:GLOBAL_RECENTS"
            "open notifications", "notifications", "notification shade", "pull down notifications" -> return "K:GLOBAL_NOTIFICATIONS"
            "open quick settings", "quick settings", "control center" -> return "K:GLOBAL_QUICK_SETTINGS"
            "close shade", "dismiss shade", "close notifications", "close quick settings" -> return "K:GLOBAL_DISMISS_SHADE"
            "power menu", "open power menu", "power dialog" -> return "K:GLOBAL_POWER_DIALOG"
            "take a screenshot", "take screenshot", "screenshot", "take a screen shot", "capture screen" -> return "K:GLOBAL_SCREENSHOT"
            "lock screen", "lock phone", "lock the phone", "lock device" -> return "K:GLOBAL_LOCK"
            "volume up", "increase volume", "raise volume", "turn up volume", "louder" -> return "K:VOLUME_UP"
            "volume down", "decrease volume", "lower volume", "turn down volume", "quieter" -> return "K:VOLUME_DOWN"
            "mute", "mute volume", "mute media", "silence" -> return "K:VOLUME_MUTE"
            "unmute", "unmute volume", "unmute media" -> return "K:VOLUME_UNMUTE"
            "brightness up", "increase brightness", "raise brightness", "brighter" -> return "K:BRIGHTNESS_UP"
            "brightness down", "decrease brightness", "lower brightness", "dimmer", "dim screen" -> return "K:BRIGHTNESS_DOWN"
            "play music", "resume music", "resume playback", "resume", "media play" -> return "K:MEDIA_PLAY"
            "pause", "pause music", "pause video", "pause playback", "media pause" -> return "K:MEDIA_PAUSE"
            "play pause", "toggle playback" -> return "K:MEDIA_PLAY_PAUSE"
            "next song", "next track", "skip song", "skip track", "media next" -> return "K:MEDIA_NEXT"
            "previous song", "previous track", "prev song", "last song", "media previous" -> return "K:MEDIA_PREVIOUS"
            "stop music", "stop playback", "media stop" -> return "K:MEDIA_STOP"
            "copy", "copy text", "copy that" -> return "K:CLIP_COPY"
            "paste", "paste text" -> return "K:CLIP_PASTE"
            "cut", "cut text" -> return "K:CLIP_CUT"
            "select all" -> return "K:CLIP_SELECT_ALL"
            "clear text", "delete all text" -> return "K:CLEAR_TEXT"
            "press enter", "hit enter", "enter" -> return "K:KEY_ENTER"
            "backspace", "press delete", "delete letter" -> return "K:KEY_DELETE"
        }
        TOGGLE_A_RE.matchEntire(s)?.let { m ->
            return resolveToggle(m.groupValues[2], m.groupValues[1])
        }
        TOGGLE_B_RE.matchEntire(s)?.let { m ->
            return resolveToggle(m.groupValues[1], m.groupValues[2])
        }
        TOGGLE_C_RE.matchEntire(s)?.let { m ->
            return resolveToggle(m.groupValues[2], m.groupValues[1])
        }
        VOLUME_SET_RE.matchEntire(s)?.let { m ->
            parsePercent(m.groupValues[1])?.let { return "K:VOLUME_SET|music|$it" }
        }
        BRIGHT_SET_RE.matchEntire(s)?.let { m ->
            parsePercent(m.groupValues[1])?.let { return "K:BRIGHTNESS_SET||$it" }
        }
        SCROLL_RE.matchEntire(s)?.let { m ->
            val verb = m.groupValues[1]
            val dir = m.groupValues[2]
            val code = when {
                verb == "scroll" && dir == "down" -> "u"
                verb == "scroll" && dir == "up" -> "d"
                dir == "up" -> "u"
                dir == "down" -> "d"
                dir == "left" -> "l"
                else -> "r"
            }
            return "S:$code"
        }
        WAIT_RE.matchEntire(s)?.let { m ->
            val n = m.groupValues[1].toLongOrNull() ?: return null
            val unit = m.groupValues[2]
            val ms = if (unit.startsWith("m")) n else n * 1000L
            return "W:${ms.coerceIn(20L, 1500L)}"
        }
        SEARCH_ON_RE.matchEntire(s)?.let { m ->
            val q = clean(m.groupValues[1])
            if (q.isEmpty()) return null
            return when (m.groupValues[2]) {
                "maps", "google maps" -> "K:MAPS_SEARCH|$q"
                "youtube music", "yt music" -> "Q:yt music|$q"
                "youtube", "yt" -> "Q:youtube|$q"
                "play store", "playstore" -> "Q:play|$q"
                else -> "Q:${m.groupValues[2]}|$q"
            }
        }
        ROUTE_FROM_RE.matchEntire(s)?.let { m ->
            val a = clean(m.groupValues[1])
            val b = clean(m.groupValues[2])
            return if (a.isNotEmpty() && b.isNotEmpty()) "M:$a to $b" else null
        }
        ROUTE_TO_RE.matchEntire(s)?.let { m ->
            val dest = clean(m.groupValues[1])
            return if (dest.isNotEmpty()) "M:$dest" else null
        }
        URL_RE.matchEntire(s)?.let { m ->
            val url = clean(m.groupValues[1])
            return if (url.isNotEmpty()) "U:$url" else null
        }
        CALL_RE.matchEntire(s)?.let { m ->
            val digits = m.groupValues[1].filter { it.isDigit() || it == '+' }
            return if (digits.length >= 3) "K:DIRECT_CALL|$digits" else null
        }
        PLAY_SONG_RE.matchEntire(s)?.let { m ->
            val q = clean(m.groupValues[1])
            val firstWord = q.substringBefore(' ')
            if (q.isNotEmpty() && firstWord !in PLAY_NON_SONG_FIRST && q !in PLAY_NON_SONG_WHOLE) {
                return if (WorkflowPreferenceStore.isBraveYoutubeSongPref()) {
                    "Q:brave youtube|$q"
                } else {
                    "Q:song|$q"
                }
            }
        }
        OPEN_RE.matchEntire(s)?.let { m ->
            resolveAppPkg(m.groupValues[1])?.let { return "O:$it" }
        }
        return null
    }

    private fun resolveInAppAction(seg: String): String? {
        val s = seg.trim().lowercase(Locale.US)
        if (s.isEmpty() || CONDITIONAL_RE.containsMatchIn(s)) return null
        val label = IN_APP_TAP_RE.matchEntire(s)?.groupValues?.get(1)
            ?: IN_APP_OPEN_RE.matchEntire(s)?.groupValues?.get(1)
            ?: return null
        val cleaned = clean(label)
        val words = cleaned.split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty() || words.size > 3) return null
        if (words.any { it in DYNAMIC_TAP_WORDS }) return null
        return "E:$cleaned"
    }

    private fun peelPrefixOp(seg: String): Pair<String, String>? {
        val low = seg.trim().lowercase(Locale.US)
        for ((prefix, _) in PREFIX_SYSTEM_OPS) {
            if (low.startsWith("$prefix ") && low.length > prefix.length + 2) {
                return prefix to low.substring(prefix.length).trim()
            }
        }
        return null
    }

    private fun peelOpen(seg: String): Pair<String, String>? {
        val m = OPEN_PREFIX_RE.matchEntire(seg.trim().lowercase(Locale.US)) ?: return null
        val words = m.groupValues[1].split(' ').filter { it.isNotEmpty() }
        for (n in minOf(3, words.size - 1) downTo 1) {
            val label = words.take(n).joinToString(" ")
            if (resolveAppPkg(label) != null) {
                return "open $label" to words.drop(n).joinToString(" ")
            }
        }
        return null
    }

    fun plan(phrase: String): Plan? {
        val rawSegs = SPLIT_RE.split(phrase.trim()).map { it.trim() }.filter { it.isNotEmpty() }
        if (rawSegs.isEmpty()) return null

        val expanded = ArrayList<String>(rawSegs.size + 4)
        for (s in rawSegs) {
            if (resolve(s) != null) {
                expanded.add(s)
                continue
            }
            val sysPeeled = peelPrefixOp(s)
            if (sysPeeled != null) {
                expanded.add(sysPeeled.first)
                expanded.add(sysPeeled.second)
                continue
            }
            val openPeeled = peelOpen(s)
            if (openPeeled != null) {
                expanded.add(openPeeled.first)
                expanded.add(openPeeled.second)
            } else {
                expanded.add(s)
            }
        }

        val multiSeg = expanded.size > 1
        val segs = ArrayList<String>(expanded.size)
        val ops = ArrayList<String?>(expanded.size)
        var appOpenInChain = false

        for (s in expanded) {
            val prevOp = ops.lastOrNull()
            // Fuse "open <searchApp>" + "search <query>" -> 1-step OS deep-link Q: / MAPS_SEARCH
            val bareSearch = BARE_SEARCH_RE.matchEntire(s.lowercase(Locale.US))
            if (bareSearch != null && prevOp != null) {
                val searchApp = searchAppForOpenOp(prevOp)
                val q = clean(bareSearch.groupValues[1])
                if (searchApp != null && q.isNotEmpty() && !CONDITIONAL_RE.containsMatchIn(q)) {
                    val fusedOp = if (searchApp == "maps") "K:MAPS_SEARCH|$q" else "Q:$searchApp|$q"
                    segs[segs.lastIndex] = "${segs.last()} $s"
                    ops[ops.lastIndex] = fusedOp
                    appOpenInChain = true
                    continue
                }
            }

            val direct = resolve(s)
            if (direct != null) {
                // Drop redundant preceding O:maps when followed directly by M: or K:MAPS_SEARCH
                if ((direct.startsWith("M:") || direct.startsWith("K:MAPS_SEARCH|")) &&
                    prevOp != null && searchAppForOpenOp(prevOp) == "maps"
                ) {
                    segs[segs.lastIndex] = "${segs.last()} $s"
                    ops[ops.lastIndex] = direct
                    appOpenInChain = true
                    continue
                }
                segs.add(s)
                ops.add(direct)
                if (direct.startsWith("O:") || direct.startsWith("Q:") || direct.startsWith("M:") || direct.startsWith("U:")) {
                    appOpenInChain = true
                } else if (direct == "H") {
                    appOpenInChain = false
                }
                continue
            }

            val inApp = if (multiSeg && appOpenInChain) resolveInAppAction(s) else null
            segs.add(s)
            ops.add(inApp)
        }

        if (segs.isEmpty()) return null
        var a = 0
        while (a < segs.size && ops[a] != null) a++
        if (a == segs.size) return Plan(ops.filterNotNull(), "", emptyList())
        var b = segs.size
        while (b > a && ops[b - 1] != null) b--
        if (a == 0 && b == segs.size) return null
        return Plan(
            ops.subList(0, a).filterNotNull(),
            segs.subList(a, b).joinToString(" then "),
            ops.subList(b, segs.size).filterNotNull()
        )
    }

    suspend fun execute(ops: List<String>): Pair<Boolean, List<MacroStep>> {
        if (ops.isEmpty()) return true to emptyList()
        var allOk = true
        val done = ArrayList<MacroStep>(ops.size + 2)
        val pending = ArrayList<String>(ops.size)
        val shizukuReady = ShizukuShell.isReady()

        suspend fun flush(isFinal: Boolean) {
            if (pending.isEmpty()) return
            val last = pending.last()
            val parsed = OpcodeIrEngine.parseOpcodeProgram(pending.joinToString(";"))
            pending.clear()
            if (parsed.steps.isEmpty()) return
            val sigBefore = FastAccessibilityActuator.domSignature(FastAccessibilityActuator.lastDomSnapshot)
            val (ok, list) = FastAccessibilityActuator.executeFastBatch(parsed.steps)
            if (!ok) allOk = false
            done.addAll(list)
            val lastStep = list.lastOrNull()
            if (lastStep is MacroStep.OpenApp) {
                val tgt = lastStep.packageName.ifBlank { lastStep.appLabel }
                val up = FastAccessibilityActuator.waitForAppWindow(tgt, timeoutMs = 500L)
                if (!up && isFinal) {
                    FastAccessibilityActuator.executeFastBatch(listOf<MacroStep>(MacroStep.Home, lastStep))
                    FastAccessibilityActuator.waitForAppWindow(tgt, timeoutMs = 450L)
                }
            } else if (last.startsWith("Q:") || last.startsWith("M:") || last.startsWith("U:")) {
                FastAccessibilityActuator.awaitUiChangedFast(sigBefore, maxMs = if (isFinal) 140L else 110L)
            }
        }

        var panelToggled = false
        var hasDirectInPending = false
        for (op in ops) {
            if (!shizukuReady && (op.startsWith("K:WIFI") || op.startsWith("K:BT"))) {
                panelToggled = true
            }
            if (panelToggled && op.startsWith("O:")) {
                pending.add("H")
                panelToggled = false
            }
            // Flush before O:/H/B after a direct deep-link (Q:/M:/U:) so sawDirect won't swallow O:
            if (hasDirectInPending && (op.startsWith("O:") || op == "H" || op == "B")) {
                flush(isFinal = false)
                hasDirectInPending = false
            }
            pending.add(op)
            if (op.startsWith("Q:") || op.startsWith("M:") || op.startsWith("U:")) {
                hasDirectInPending = true
            }
        }
        flush(isFinal = true)
        Log.i(TAG, "LOCAL-EXEC ${ops.size} ops -> ${done.size} steps ok=$allOk (0 gemini)")
        return allOk to done
    }
}
