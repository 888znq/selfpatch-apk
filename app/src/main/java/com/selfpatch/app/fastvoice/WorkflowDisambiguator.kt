package com.selfpatch.app.fastvoice

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.Locale

/**
 * Lightweight state controller for self-healing workflow disambiguation + Hindi/Hinglish intent helpers.
 * Holds an active disambiguation question for up to 18s so even a 1-word spoken reply ("Brave", "क्रोम")
 * routes straight back to GeminiLiveVoiceSession to save the preference and finish the original task.
 */
object WorkflowDisambiguator {

    private const val TAG = "GeminiLearner"
    private const val TIMEOUT_MS = 25_000L

    data class PendingDisambiguation(
        val intent: String,
        val questionHi: String,
        val optionsCsv: String,
        val pendingTask: String,
        val turnGen: Long,
        val expiresAtMs: Long
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var pending: PendingDisambiguation? = null
    private var timeoutRunnable: Runnable? = null

    private val CANCEL_PHRASES = setOf(
        "cancel", "stop", "abort", "never mind", "forget it",
        "chhodo", "chodo", "rehne do", "rahne do", "mat karo", "nahi", "band karo",
        "छोड़ो", "रहने दो", "मत करो", "नहीं", "बंद करो", "कैंसल", "रद्द"
    )

    private val HINGLISH_ACTION_WORDS = setOf(
        "kholo", "khol", "kholna", "kholiye", "chalao", "chala", "chalana",
        "bajao", "baja", "lagao", "laga", "bhejo", "bhej", "bhejna",
        "karo", "kar", "karna", "dikhao", "dikha", "batao", "bata",
        "dhundo", "dhoondho", "dhundh", "likho", "likh", "chalu", "band",
        "badhao", "ghatao", "roko", "milao", "dekho", "padho", "sunao",
        "mangao", "mangwao", "book", "order", "pay", "transfer", "message",
        "email", "watch", "listen", "browse", "visit", "edit", "share",
        "shop", "buy", "chat", "note", "add", "plus", "minus", "multiply",
        "divide", "jodo", "jod", "ghata", "guna", "bhag", "calculate",
        "hamesha", "always", "default", "prefer"
    )

    private val SEMANTIC_NOUN_WORDS = setOf(
        "website", "site", "link", "browser", "chrome", "brave", "youtube",
        "gaana", "gana", "song", "music", "maps", "rasta", "location",
        "setting", "settings", "whatsapp", "telegram", "message", "msg",
        "call", "phone", "search", "google", "wikipedia", "amazon", "flipkart",
        "instagram", "spotify", "gmail", "mail", "email", "video", "photo",
        "alarm", "timer", "cab", "taxi", "ride", "auto", "food", "khana",
        "upi", "paise", "payment", "notes", "note", "shopping", "movie", "news",
        "calculator", "calc", "hisab", "sum", "total"
    )

    private val GENERIC_PKG_SEGMENTS = setOf(
        "com", "org", "net", "io", "in", "co", "app", "apps", "android", "mobile", "free", "pro"
    )

    /**
     * Queries PackageManager directly for all launchable apps and keeps duplicate-named apps
     * (e.g., 3 apps all named "Calculator") as distinct entries so Gemini can disambiguate them.
     */
    fun listInstalledLauncherApps(ctx: Context, limit: Int = 180, forceRefresh: Boolean = false): String {
        val now = SystemClock.elapsedRealtime()
        if (!forceRefresh && cachedLauncherApps.isNotEmpty() && (now - cachedLauncherAppsAtMs) < 300_000L) {
            return cachedLauncherApps
        }
        val pm = ctx.packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = runCatching {
            pm.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
        }.getOrNull().orEmpty()
        if (activities.isEmpty()) return ""

        val seenPkgs = LinkedHashSet<String>(activities.size)
        val rows = ArrayList<Pair<String, String>>(activities.size)
        val labelCounts = HashMap<String, Int>()

        for (ri in activities) {
            val pkg = ri.activityInfo?.packageName?.trim().orEmpty()
            if (pkg.isEmpty() || pkg == ctx.packageName || !seenPkgs.add(pkg)) continue
            val rawLabel = runCatching { ri.loadLabel(pm)?.toString() }.getOrNull().orEmpty().trim()
            val label = rawLabel.lowercase(Locale.US).ifBlank { pkg.substringAfterLast('.') }
            rows.add(label to pkg)
            labelCounts[label] = (labelCounts[label] ?: 0) + 1
        }

        val sb = StringBuilder(rows.size * 34)
        var added = 0
        for ((label, pkg) in rows) {
            if (added >= limit) break
            if (added > 0) sb.append(", ")
            val displayLabel = if ((labelCounts[label] ?: 0) > 1) {
                val hint = pkg.split('.')
                    .firstOrNull { seg ->
                        val low = seg.lowercase(Locale.US)
                        low.length >= 2 && low !in GENERIC_PKG_SEGMENTS && low != label
                    }
                    ?: pkg.substringAfterLast('.')
                "$label ($hint)"
            } else {
                label
            }
            sb.append(displayLabel).append('=').append(pkg)
            added++
        }
        val built = sb.toString()
        cachedLauncherApps = built
        cachedLauncherAppsAtMs = now
        return built
    }

    private val AMBIG_STOPWORDS = setOf(
        "google", "moto", "motorola", "android", "mobile", "free", "lite", "plus",
        "smart", "simple", "fast", "super", "easy", "best", "real", "live", "home",
        "play", "apps", "tool", "tools", "manager", "system", "service", "services",
        "studio", "helper", "mini", "beta", "offline", "online", "india", "indian"
    )

    @Volatile private var cachedLauncherApps: String = ""
    @Volatile private var cachedLauncherAppsAtMs: Long = 0L
    @Volatile private var cachedAmbigGroupsLine: String = ""
    @Volatile private var cachedAmbigGroupsAtMs: Long = 0L
    @Volatile private var cachedHasMultipleBrowsers: Boolean? = null
    @Volatile private var lastLauncherSignature: Int = 0
    @Volatile private var lastSigCheckAtMs: Long = 0L

    private fun computeLauncherSignature(ctx: Context): Int {
        val pm = ctx.packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = runCatching {
            pm.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
        }.getOrNull().orEmpty()
        var h = 17
        val pkgs = activities.mapNotNull { it.activityInfo?.packageName?.trim() }
            .filter { it.isNotEmpty() && it != ctx.packageName }
            .distinct()
            .sorted()
        for (p in pkgs) h = h * 31 + p.hashCode()
        return h * 31 + pkgs.size
    }

    /**
     * Detects newly installed or uninstalled launchable apps so standby WS and AMBIG_GROUPS refresh automatically.
     */
    fun refreshIfAppsChanged(ctx: Context): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (lastLauncherSignature != 0 && (now - lastSigCheckAtMs) < 60_000L) return false
        lastSigCheckAtMs = now
        val sig = computeLauncherSignature(ctx)
        if (lastLauncherSignature == 0) {
            lastLauncherSignature = sig
            return false
        }
        if (sig != lastLauncherSignature) {
            lastLauncherSignature = sig
            cachedLauncherAppsAtMs = 0L
            cachedAmbigGroupsAtMs = 0L
            cachedHasMultipleBrowsers = null
            getAmbiguousAppGroupsWire(ctx, forceRefresh = true)
            Log.i(TAG, "DISAMBIG app inventory changed -> invalidated cached AMBIG_GROUPS")
            return true
        }
        return false
    }

    fun warmCache(ctx: Context) {
        val app = ctx.applicationContext
        hasMultipleBrowsers(app)
        listInstalledLauncherApps(app, limit = 180, forceRefresh = false)
        getAmbiguousAppGroupsWire(app, forceRefresh = false)
    }

    private fun stemGroupToken(tok: String): String {
        val low = tok.lowercase(Locale.US)
        if (low.startsWith("calc") && low.length >= 4) return "calculator"
        if (low.length >= 5 && low.endsWith("s") && !low.endsWith("ss")) return low.dropLast(1)
        return low
    }

    /**
     * Dynamically discovers all categories with 2+ installed launchable apps (zero hardcoded app lists):
     * 1) Standard Android intent handlers (browser, email, sms, maps, dialer)
     * 2) Shared launcher-label tokens across all installed apps (e.g., 3 calculators, 2+ note apps, etc.)
     */
    fun getAmbiguousAppGroupsWire(ctx: Context, forceRefresh: Boolean = false): String {
        val now = SystemClock.elapsedRealtime()
        if (!forceRefresh && cachedAmbigGroupsAtMs > 0L && (now - cachedAmbigGroupsAtMs) < 300_000L) {
            return cachedAmbigGroupsLine
        }
        val pm = ctx.packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = runCatching {
            pm.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
        }.getOrNull().orEmpty()

        val pkgToRawLabel = LinkedHashMap<String, String>(activities.size)
        val labelCounts = HashMap<String, Int>()
        for (ri in activities) {
            val pkg = ri.activityInfo?.packageName?.trim().orEmpty()
            if (pkg.isEmpty() || pkg == ctx.packageName || pkgToRawLabel.containsKey(pkg)) continue
            val rawLabel = runCatching { ri.loadLabel(pm)?.toString() }.getOrNull().orEmpty().trim()
                .ifBlank { pkg.substringAfterLast('.') }
            pkgToRawLabel[pkg] = rawLabel
            val low = rawLabel.lowercase(Locale.US)
            labelCounts[low] = (labelCounts[low] ?: 0) + 1
        }

        fun displayName(pkg: String): String {
            val raw = pkgToRawLabel[pkg] ?: pkg.substringAfterLast('.')
            val low = raw.lowercase(Locale.US)
            return if ((labelCounts[low] ?: 0) > 1) {
                val hint = pkg.split('.')
                    .firstOrNull { seg ->
                        val s = seg.lowercase(Locale.US)
                        s.length >= 2 && s !in GENERIC_PKG_SEGMENTS && s != low
                    }
                    ?: pkg.substringAfterLast('.')
                "$raw ($hint)"
            } else {
                raw
            }
        }

        val groups = LinkedHashMap<String, LinkedHashSet<String>>()

        // 1) OS-standard intent probes
        val intentProbes = listOf(
            "browser" to Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")),
            "image_editor" to Intent(Intent.ACTION_EDIT).setType("image/*"),
            "video_editor" to Intent(Intent.ACTION_EDIT).setType("video/*"),
            "gallery" to Intent(Intent.ACTION_VIEW).setType("image/*"),
            "email" to Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:test@example.com")),
            "sms" to Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:12345")),
            "maps" to Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=test")),
            "dialer" to Intent(Intent.ACTION_DIAL, Uri.parse("tel:12345"))
        )
        for ((groupKey, probe) in intentProbes) {
            val matches = runCatching {
                pm.queryIntentActivities(probe, PackageManager.MATCH_ALL)
                    .mapNotNull { it.activityInfo?.packageName?.trim() }
                    .filter { it.isNotEmpty() && it != ctx.packageName && pkgToRawLabel.containsKey(it) }
                    .distinct()
            }.getOrNull().orEmpty()
            if (groupKey == "browser") cachedHasMultipleBrowsers = matches.size >= 2
            if (matches.size >= 2) {
                groups.getOrPut(groupKey) { LinkedHashSet() }.addAll(matches.take(5))
            }
        }

        // 2) Generic shared-token grouping across all installed launcher apps
        val tokenBuckets = LinkedHashMap<String, LinkedHashSet<String>>()
        for ((pkg, rawLabel) in pkgToRawLabel) {
            val tokens = Regex("[a-zA-Z]{4,}").findAll(rawLabel)
                .map { stemGroupToken(it.value) }
                .filter { it.length >= 4 && it !in AMBIG_STOPWORDS }
                .toSet()
            for (tok in tokens) {
                tokenBuckets.getOrPut(tok) { LinkedHashSet() }.add(pkg)
            }
        }
        val seenPkgSets = HashSet<Set<String>>()
        for (pkgs in groups.values) seenPkgSets.add(pkgs.toSet())
        for ((tok, pkgs) in tokenBuckets) {
            if (pkgs.size < 2) continue
            val setKey = pkgs.toSet()
            if (!seenPkgSets.add(setKey)) continue
            groups.getOrPut(tok) { LinkedHashSet() }.addAll(pkgs.take(5))
        }

        val sb = StringBuilder(420)
        if (groups.isNotEmpty()) {
            sb.append("AMBIG_GROUPS:")
            var count = 0
            for ((gKey, pkgs) in groups) {
                if (pkgs.size < 2) continue
                val entry = buildString {
                    append(gKey).append('(')
                    append(pkgs.joinToString(",") { p -> "${displayName(p).replace(',', ' ').replace(';', ' ')}=$p" })
                    append(')')
                }
                if (sb.length + entry.length + 2 > 700) break
                if (count > 0) sb.append(';')
                sb.append(entry)
                count++
            }
            if (count == 0) sb.setLength(0)
        }
        val built = sb.toString()
        cachedAmbigGroupsLine = built
        cachedAmbigGroupsAtMs = now
        if (lastLauncherSignature == 0) {
            var h = 17
            val sortedPkgs = pkgToRawLabel.keys.sorted()
            for (p in sortedPkgs) h = h * 31 + p.hashCode()
            lastLauncherSignature = h * 31 + sortedPkgs.size
        }
        return built
    }

    fun appendAmbigGroupsWire(ctx: Context, packet: String, forceRefresh: Boolean = false): String {
        val wire = getAmbiguousAppGroupsWire(ctx, forceRefresh = forceRefresh)
        if (wire.isEmpty()) return packet
        return if (packet.isEmpty()) wire else "$packet\n$wire"
    }

    private val KNOWN_BROWSER_HINTS = setOf(
        "chrome", "brave", "firefox", "opera", "edge", "duckduckgo",
        "samsung internet", "via", "kiwi", "uc browser", "tor", "vivaldi", "browser"
    )

    fun hasMultipleBrowsersCached(ctx: Context): Boolean {
        cachedHasMultipleBrowsers?.let { return it }
        val fromRegistry = CommandRegistry.installedAppLabels.entries.count { (label, pkg) ->
            val low = "$label $pkg".lowercase(Locale.US)
            KNOWN_BROWSER_HINTS.any { low.contains(it) }
        }
        return fromRegistry >= 2
    }

    fun hasMultipleBrowsers(ctx: Context): Boolean {
        cachedHasMultipleBrowsers?.let { return it }
        val fromPm = runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com"))
            ctx.packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
                .mapNotNull { it.activityInfo?.packageName }
                .distinct()
                .size
        }.getOrDefault(0)
        val result = if (fromPm >= 2) {
            true
        } else {
            val fromRegistry = CommandRegistry.installedAppLabels.entries.count { (label, pkg) ->
                val low = "$label $pkg".lowercase(Locale.US)
                KNOWN_BROWSER_HINTS.any { low.contains(it) }
            }
            fromRegistry >= 2
        }
        cachedHasMultipleBrowsers = result
        return result
    }

    private val PREF_OVERRIDE_RE = Regex(
        "\\b(aage\\s+se|ab\\s+se|hamesha|always|by\\s+default|default\\s+(?:app|browser|player))\\b",
        RegexOption.IGNORE_CASE
    )

    fun arm(
        intent: String,
        questionHi: String,
        optionsCsv: String,
        pendingTask: String,
        turnGen: Long
    ) {
        val key = WorkflowPreferenceStore.sanitizeIntentKey(intent).ifBlank { "GENERAL_ACTION" }
        val item = PendingDisambiguation(
            intent = key,
            questionHi = questionHi.trim(),
            optionsCsv = optionsCsv.trim(),
            pendingTask = pendingTask.trim(),
            turnGen = turnGen,
            expiresAtMs = SystemClock.elapsedRealtime() + TIMEOUT_MS
        )
        pending = item
        timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            val cur = pending
            if (cur === item) {
                pending = null
                Log.i(TAG, "DISAMBIG timed out for ${item.intent}")
                GeminiLearnerService.cancelSession(stopLive = true, speakFeedback = false)
            }
        }
        timeoutRunnable = r
        mainHandler.postDelayed(r, TIMEOUT_MS)
        Log.i(TAG, "DISAMBIG armed intent=$key q='${item.questionHi}' opts='${item.optionsCsv}'")
    }

    fun current(): PendingDisambiguation? {
        val cur = pending ?: return null
        if (SystemClock.elapsedRealtime() >= cur.expiresAtMs) {
            clear()
            return null
        }
        return cur
    }

    fun isAwaitingReply(): Boolean = current() != null

    fun consumeForReply(): PendingDisambiguation? {
        val cur = current() ?: return null
        clear()
        return cur
    }

    fun clear() {
        pending = null
        timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        timeoutRunnable = null
    }

    fun formatReplyPacket(replyText: String, cur: PendingDisambiguation, nextGen: Long): String {
        val cleanReply = normalizePreserveIndic(replyText).replace('"', '\'').take(160)
        val cleanPending = cur.pendingTask.replace('"', '\'').take(240)
        val cleanOpts = cur.optionsCsv.replace('\n', ' ').take(280)
        val packet = "G:$nextGen DISAMBIG_REPLY:\"$cleanReply\" INTENT:${cur.intent} PENDING:\"$cleanPending\" OPTIONS:$cleanOpts"
        return WorkflowPreferenceStore.appendPrefsWire(packet)
    }

    fun containsDevanagari(text: String): Boolean {
        for (ch in text) {
            if (ch in '\u0900'..'\u097F') return true
        }
        return false
    }

    /**
     * Normalizes text while preserving Devanagari (Hindi), ASCII alphanumerics, and URL/package punctuation.
     */
    fun normalizePreserveIndic(raw: String): String {
        val sb = StringBuilder(raw.length)
        var lastSpace = true
        for (ch in raw.trim()) {
            val keep = (ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9') ||
                (ch in '\u0900'..'\u097F') || ch == '.' || ch == '/' || ch == '-' ||
                ch == '_' || ch == ':' || ch == '+' || ch == '@' || ch == '*' ||
                ch == '=' || ch == '%' || ch == '×' || ch == '÷'
            if (keep) {
                sb.append(if (ch in 'A'..'Z') (ch.code + 32).toChar() else ch)
                lastSpace = false
            } else if (!lastSpace) {
                sb.append(' ')
                lastSpace = true
            }
        }
        return sb.toString().trim()
    }

    private val DANGLING_PARTIAL_ENDINGS = setOf(
        "add", "plus", "minus", "multiply", "divide", "calculate", "sum",
        "open", "search", "play", "send", "message", "call", "book", "order",
        "pay", "navigate", "route", "compose", "email", "mail", "gmail", "subject",
        "body", "write", "type", "at", "dot", "com", "to", "from", "on", "in",
        "for", "with", "and", "or", "by", "times", "into", "over", "aur", "ko",
        "se", "pe", "par", "me", "mein", "ka", "ki", "ke"
    )

    private val MATH_START_WORDS = setOf(
        "add", "plus", "minus", "multiply", "divide", "calculate", "sum", "jodo", "hisab"
    )

    fun hasPreservedPunctuation(raw: String): Boolean {
        var hasDigit = false
        var hasMinus = false
        for (ch in raw) {
            if (ch == '+' || ch == '*' || ch == '/' || ch == '=' || ch == '×' || ch == '÷' || ch == '.') {
                return true
            }
            if (ch in '0'..'9') hasDigit = true
            if (ch == '-') hasMinus = true
        }
        return hasDigit && hasMinus
    }

    private val BARE_OPEN_EN_RE = Regex("^(?:open|launch|start|go\\s+to)\\s+(?:the\\s+)?([a-z0-9 ._+-]{1,36}?)(?:\\s+app)?$")
    private val BARE_OPEN_HI_RE = Regex("^(.{1,36}?)\\s+(?:kholo|khol\\s+do|kholna|kholiye|open\\s+karo|chalao|chalu\\s+karo|खोलो|खोलना|खोल\\s+दो)$")
    private val IN_APP_ACTION_WORDS = setOf(
        "add", "plus", "minus", "multiply", "divide", "calculate", "sum", "total",
        "search", "find", "type", "write", "send", "message", "msg", "call", "dial",
        "create", "new", "make", "book", "order", "pay", "transfer", "play", "watch",
        "compose", "email", "mail", "move", "copy", "delete", "rename", "folder",
        "jodo", "jod", "ghata", "guna", "bhag", "hisab", "bhejo", "bhej", "likho", "dhundo",
        "banao", "bajao", "mangao", "jao", "dalo", "daalo", "and", "then", "aur", "phir"
    )
    private val SEND_ACTION_WORDS = setOf("send", "bhejo", "bhej", "bhejna", "भेजो", "भेज")

    /**
     * True when a turn only ran a single OpenApp or mailto: compose step
     * even though the user's command requires in-app steps (e.g. "add 4 + 4", "open gmail and send ...").
     */
    fun needsInAppContinuation(taskPhrase: String, executedSteps: List<MacroStep>): Boolean {
        if (executedSteps.size != 1) return false
        val first = executedSteps[0]
        val norm = normalizePreserveIndic(taskPhrase)
        if (norm.length < 3) return false
        if (first is MacroStep.SystemAction &&
            first.op == SystemOp.OPEN_URL &&
            first.target.startsWith("mailto:", ignoreCase = true)
        ) {
            val words = norm.split(' ').filter { it.isNotEmpty() }
            return words.any { it in SEND_ACTION_WORDS }
        }
        if (first !is MacroStep.OpenApp) return false
        if (norm.any { it.isDigit() } || hasPreservedPunctuation(norm)) return true
        val words = norm.split(' ').filter { it.isNotEmpty() }
        if (words.any { it in IN_APP_ACTION_WORDS }) return true
        if (BARE_OPEN_EN_RE.matches(norm) && words.size <= 4) return false
        if (BARE_OPEN_HI_RE.matches(norm) && words.size <= 4) return false
        return words.size >= 2
    }

    fun isIncompletePartial(seg: String): Boolean {
        val norm = normalizePreserveIndic(seg)
        if (norm.isEmpty()) return true
        val words = norm.split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return true
        val last = words.last()
        if (last in DANGLING_PARTIAL_ENDINGS) return true
        if (last.endsWith("+") || last.endsWith("-") || last.endsWith("*") || last.endsWith("/") ||
            last.endsWith("×") || last.endsWith("÷")
        ) return true
        // e.g. "add 2" is waiting for "plus 2" / "and 2"
        if (words.size == 2 && words[0] in MATH_START_WORDS && last.all { it.isDigit() }) {
            return true
        }
        return false
    }

    fun isCancelReply(raw: String): Boolean {
        val norm = normalizePreserveIndic(raw)
        if (norm.isEmpty()) return false
        return norm in CANCEL_PHRASES || CANCEL_PHRASES.any { norm.startsWith("$it ") }
    }

    fun isHindiOrSemanticCommand(raw: String): Boolean {
        val norm = normalizePreserveIndic(raw)
        if (norm.length < 3) return false
        if (containsDevanagari(norm)) return true
        if (PREF_OVERRIDE_RE.containsMatchIn(norm)) return true
        val words = norm.split(' ').filter { it.isNotEmpty() }
        if (words.size < 2) return false
        if (words.any { it in HINGLISH_ACTION_WORDS }) return true
        val hasSemanticNoun = words.any { it in SEMANTIC_NOUN_WORDS }
        val hasUrlDot = words.any { it.contains('.') && it.length >= 4 }
        return hasSemanticNoun || hasUrlDot
    }
}
