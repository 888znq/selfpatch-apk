package com.selfpatch.app.vani

import java.text.Normalizer
import java.util.Locale

object LocalControls {
    data class Control(val tool: String, val args: Map<String, String>, val say: String)

    private fun sys(key: String, value: String = "", say: String = "") =
        Control("system_action", mapOf("key" to key, "value" to value), say)

    private fun glob(action: String, say: String) =
        Control("global_action", mapOf("action" to action), say)

    private val hindi: List<Pair<String, String>> = listOf(
        "वाईफाई" to "wifi", "वाई फाई" to "wifi", "वाइफाई" to "wifi", "वाइ फाइ" to "wifi",
        "ब्लूटूथ" to "bluetooth", "ब्लू टूथ" to "bluetooth", "ब्लुटूथ" to "bluetooth",
        "हॉटस्पॉट" to "hotspot", "हॉट स्पॉट" to "hotspot", "हॉटस्पोट" to "hotspot",
        "मोबाइल डेटा" to "mobile data", "मोबाइल डाटा" to "mobile data", "इंटरनेट डेटा" to "mobile data",
        "डेटा" to "mobile data", "डाटा" to "mobile data", "इंटरनेट" to "mobile data",
        "एयरप्लेन मोड" to "airplane mode", "एरोप्लेन मोड" to "airplane mode", "फ्लाइट मोड" to "flight mode", "एयरप्लेन" to "airplane",
        "एनएफसी" to "nfc", "लोकेशन" to "location", "जीपीएस" to "gps",
        "डार्क मोड" to "dark mode", "डार्क थीम" to "dark theme", "डार्क" to "dark",
        "बैटरी सेवर" to "battery saver", "बैटरी" to "battery",
        "ब्राइटनेस" to "brightness", "चमक" to "brightness",
        "वॉल्यूम" to "volume", "वोल्यूम" to "volume", "आवाज" to "awaaz",
        "अनम्यूट" to "unmute", "म्यूट" to "mute", "साइलेंट" to "silent", "वाइब्रेशन" to "vibration", "वाइब्रेट" to "vibrate",
        "स्क्रीन शॉट" to "screenshot", "स्क्रीनशॉट" to "screenshot", "स्क्रॉल" to "scroll",
        "होम स्क्रीन" to "home screen", "होम" to "home",
        "नोटिफिकेशंस" to "notifications", "नोटिफिकेशन" to "notifications",
        "टाइमर" to "timer", "अलार्म" to "alarm",
        "गाना" to "gaana", "गाने" to "gaana", "संगीत" to "music",
        "स्क्रीन लॉक" to "lock screen", "लॉक" to "lock",
        "कैमरा" to "camera", "सेल्फी" to "selfie", "फोटो" to "photo",
        "कॉपी" to "copy", "पेस्ट" to "paste", "सेटिंग्स" to "settings", "सेटिंग" to "settings",
        "चालू" to "chalu", "ऑन" to "on", "ओन" to "on", "जलाओ" to "jalao",
        "बंद" to "band", "ऑफ" to "off", "ओफ" to "off", "बुझाओ" to "bujhao",
        "बढ़ाओ" to "badhao", "कम" to "kam", "घटाओ" to "ghatao",
        "खोलो" to "open", "खोल दो" to "open", "पीछे" to "peeche", "वापस" to "peeche",
        "करो" to "karo", "कर दो" to "kar do", "दो" to "do", "जाओ" to "jao", "हटा दो" to "hata do", "साफ" to "saaf",
    )

    private val noise = setOf(
        "turn", "switch", "set", "the", "my", "please", "pls", "mode",
        "kar", "karo", "do", "dena", "de", "ko", "ka", "ki", "phone", "hai", "toggle", "a", "to", "now",
    )
    private val onW = setOf("on", "enable", "start", "chalu", "chalao", "jalao", "jala", "activate")
    private val offW = setOf("off", "disable", "band", "bandh", "bujhao", "bujha", "deactivate", "stop")

    private val toggles: Map<String, Pair<String, String>> = buildMap {
        for (n in listOf("wifi", "wi fi")) put(n, "wifi" to "toggle")
        for (n in listOf("bluetooth", "bt", "blue tooth")) put(n, "bluetooth" to "toggle")
        for (n in listOf("mobile data", "data", "cellular data", "net", "internet")) put(n, "mobile_data" to "toggle")
        for (n in listOf("airplane", "aeroplane", "flight", "airplane mode", "flight mode")) put(n, "airplane" to "toggle")
        put("nfc", "nfc" to "toggle")
        for (n in listOf("location", "gps")) put(n, "location" to "toggle")
        for (n in listOf("dnd", "do not disturb", "dont disturb", "do not disturb mode")) put(n, "dnd" to "on")
        for (n in listOf("rotation", "auto rotate", "autorotate", "auto rotation", "screen rotation", "rotate")) put(n, "rotation" to "auto")
        for (n in listOf("hotspot", "hot spot", "tethering")) put(n, "hotspot" to "toggle")
        for (n in listOf("battery saver", "power saving", "power saver", "battery saving")) put(n, "battery_saver" to "toggle")
        for (n in listOf("dark", "dark theme", "dark mode")) put(n, "dark_mode" to "on")
    }

    private val pages = mapOf(
        "wifi" to "wifi", "wi fi" to "wifi", "bluetooth" to "bluetooth", "airplane" to "airplane",
        "airplane mode" to "airplane", "flight mode" to "airplane",
        "display" to "display", "brightness" to "display", "sound" to "sound", "sounds" to "sound",
        "volume" to "volume", "sound and vibration" to "sound",
        "battery" to "battery", "battery optimization" to "battery_optimization",
        "apps" to "apps", "app" to "apps", "default apps" to "default_apps",
        "location" to "location", "security" to "security", "storage" to "storage",
        "date" to "date", "date and time" to "date", "time" to "date",
        "language" to "language", "languages" to "language", "about" to "about", "about phone" to "about",
        "developer" to "developer", "developer options" to "developer",
        "vpn" to "vpn", "data" to "data", "mobile data" to "data", "data usage" to "data",
        "accessibility" to "accessibility", "nfc" to "nfc", "internet" to "internet", "network" to "internet",
        "usage access" to "usage_access", "notification access" to "notification_access",
    )

    fun normalize(raw: String): String {
        var s = Normalizer.normalize(raw, Normalizer.Form.NFD).replace("\u093C", "")
        s = Normalizer.normalize(s, Normalizer.Form.NFC)
        for ((hi, en) in hindi) {
            if (s.contains(hi)) s = s.replace(hi, " $en ")
        }
        s = s.lowercase(Locale.US)
            .replace(Regex("[^\\p{L}\\p{N}.:% ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        s = s.replace(Regex("^(?:hey |ok |okay |please |pls )*(?:vani|ext os|extos)\\s+"), "")
            .replace(Regex("^(?:please |pls )+"), "")
            .trim()
        return s
    }
    private fun streamOf(w: String?): String = when (w) {
        "ring", "ringer" -> "ring"
        "alarm" -> "alarm"
        "notification" -> "notification"
        "call" -> "call"
        else -> "music"
    }

    private fun unitSeconds(n: Double, u: String): Int =
        (n * when (u.take(1)) { "h" -> 3600; "m" -> 60; else -> 1 }).toInt()

    private fun hhmm(h0: Int, m: Int, ap: String?): String? {
        var h = h0
        val a = ap?.replace(" ", "")
        if (a == "pm" && h < 12) h += 12
        if (a == "am" && h == 12) h = 0
        if (h !in 0..23 || m !in 0..59) return null
        return String.format(Locale.US, "%02d:%02d", h, m)
    }

    fun match(c: String): Control? {
        when (c.trim().lowercase(Locale.US)) {
            "flash on" -> return sys("flash", "on", "Flash on.")
            "flash off" -> return sys("flash", "off", "Flash off.")
        }
        if (c.isBlank() || c.length > 90) return null

        when {
            Regex("""^(?:go )?home(?: screen)?$|^go to home$""").matches(c) -> return glob("home", "Home.")
            Regex("""^(?:go )?back$|^peeche(?: jao)?$""").matches(c) -> return glob("back", "Back.")
            Regex("""^(?:recents?|recent apps|show recent apps|open recent apps|overview|app switcher)$""").matches(c) -> return glob("recents", "Recent apps.")
            Regex("""^(?:open |show |pull down )?(?:the )?notifications?(?: panel| shade| bar)?$""").matches(c) -> return glob("notifications", "Notifications.")
            Regex("""^(?:open |show |pull down )?(?:the )?quick settings(?: panel)?$""").matches(c) -> return glob("quick_settings", "Quick settings.")
            Regex("""^(?:close|dismiss|hide) (?:the )?(?:notifications?|shade|panel|quick settings)$""").matches(c) -> return glob("dismiss_shade", "Closed.")
            Regex("""^(?:open |show )?(?:the )?power (?:menu|dialog)$""").matches(c) -> return glob("power_dialog", "Power menu.")
            Regex("""^(?:lock(?: the)?(?: phone| screen)?|screen off|turn off(?: the)? screen|sleep|screen band(?: karo)?)$""").matches(c) -> return glob("lock_screen", "Screen off.")
            Regex("""^(?:take (?:a )?)?screen ?shot(?: lo| le)?$""").matches(c) -> return glob("screenshot", "Screenshot taken.")
            Regex("""^(?:split screen|split the screen)$""").matches(c) -> return glob("split_screen", "Split screen.")
            Regex("""^(?:all apps|app drawer|open app drawer|show all apps)$""").matches(c) -> return glob("all_apps", "All apps.")
        }

        Regex("""^(copy|cut|paste)(?: this| it| that| text)?$""").find(c)?.let {
            return Control("clipboard", mapOf("action" to it.groupValues[1]), "Done.")
        }
        if (Regex("""^select all$""").matches(c)) return Control("select_text", mapOf("op" to "all"), "Selected.")
        Regex("""^scroll (up|down|left|right)$""").find(c)?.let {
            return Control("scroll", mapOf("direction" to it.groupValues[1]), "")
        }
        Regex("""^scroll (?:to )?(?:the )?(top|bottom)$""").find(c)?.let {
            return Control(
                "scroll",
                mapOf("direction" to if (it.groupValues[1] == "top") "up" else "down", "mode" to it.groupValues[1]),
                "",
            )
        }

        Regex("""^(?:set )?(?:(media|music|ring|ringer|alarm|notification|call) )?volume(?: to| at)? (up|down|max|maximum|full|min|minimum|mute|\d{1,3})(?: percent|%)?$""").find(c)?.let { m ->
            val w = m.groupValues[2]
            val st = streamOf(m.groupValues[1].ifBlank { null })
            val v = when (w) {
                "max", "maximum", "full" -> "max"
                "min", "minimum", "mute" -> "min"
                "up", "down" -> w
                else -> w.toInt().coerceIn(0, 100).toString() + "%"
            }
            return sys("volume", "$st:$v")
        }
        Regex("""^(increase|raise|turn up|decrease|lower|reduce|turn down)(?: the)?(?: (media|music|ring|ringer|alarm|notification|call))? volume$""").find(c)?.let { m ->
            val up = m.groupValues[1] in setOf("increase", "raise", "turn up")
            return sys("volume", streamOf(m.groupValues[2].ifBlank { null }) + ":" + if (up) "up" else "down")
        }
        if (Regex("""^(?:louder|volume badhao|awaaz badhao|volume up kar(?:o)?|volume increase)$""").matches(c)) return sys("volume", "music:up")
        if (Regex("""^(?:quieter|softer|volume kam kar(?:o)?|awaaz kam kar(?:o)?|volume ghatao|volume decrease)$""").matches(c)) return sys("volume", "music:down")
        Regex("""^(mute|unmute)(?: the)?(?: phone| sound| volume| music| media)?$""").find(c)?.let {
            return sys("mute", if (it.groupValues[1] == "mute") "on" else "off", if (it.groupValues[1] == "mute") "Muted." else "Unmuted.")
        }
        Regex("""^(?:(?:turn on|switch to|set|put(?: the phone)? (?:on|in)|go (?:on|to)|enable) )?(silent|vibrate|vibration|normal|general)(?: mode)?$""").find(c)?.let {
            return sys("ringer", it.groupValues[1].let { w -> if (w == "general") "normal" else w })
        }
        Regex("""^(play|pause|resume|stop|next|skip|previous)(?: the)?(?: song| track| music| video| audio| playback)?$|^(?:gana|gaana|song|music) (?:band|ruko|roko|rok do|chalu|chalao)(?: karo| kar do)?$""").find(c)?.let { m ->
            val w = m.groupValues[1].ifBlank { if (c.contains("chalu") || c.contains("chalao")) "play" else "pause" }
            val v = when (w) {
                "next", "skip" -> "next"
                "previous" -> "previous"
                "play", "resume" -> "play"
                else -> "pause"
            }
            return sys("media", v, "")
        }

        if (Regex("""^(?:clear|dismiss|remove|delete|hata do|hatao|saaf karo)(?: all| sab| saare| sare)?(?: the)? notifications?(?: clear| hata do| hatao)?$|^notifications? (?:clear|hatao|hata do|saaf karo)(?: karo)?$""").matches(c)) {
            return sys("clear_notifications", "", "")
        }

        Regex("""^(?:set )?brightness(?: to| at)? (\d{1,3})(?: percent|%)?$""").find(c)?.let {
            return sys("brightness", it.groupValues[1].toInt().coerceIn(0, 100).toString())
        }
        Regex("""^(?:set )?brightness(?: to)? (max|maximum|full|min|minimum|low|auto|up|down)$""").find(c)?.let { m ->
            return sys("brightness", when (m.groupValues[1]) { "maximum" -> "max"; "minimum" -> "min"; else -> m.groupValues[1] })
        }
        Regex("""^(increase|raise|turn up|decrease|lower|reduce|turn down) (?:the )?brightness$""").find(c)?.let { m ->
            return sys("brightness", if (m.groupValues[1] in setOf("increase", "raise", "turn up")) "up" else "down")
        }
        if (Regex("""^(?:auto brightness|automatic brightness)(?: on)?$""").matches(c)) return sys("brightness", "auto")

        Regex("""^(?:set |start )?(?:a |an )?(\d+(?:\.\d+)?) ?(second|sec|minute|min|hour|hr)s? timer$""").find(c)?.let { m ->
            return sys("timer", unitSeconds(m.groupValues[1].toDouble(), m.groupValues[2]).toString(), "Timer set.")
        }
        Regex("""^(?:set |start )?(?:a |an )?timer(?: for| of)? (\d+(?:\.\d+)?) ?(second|sec|minute|min|hour|hr)s?$""").find(c)?.let { m ->
            return sys("timer", unitSeconds(m.groupValues[1].toDouble(), m.groupValues[2]).toString(), "Timer set.")
        }
        Regex("""^(?:set |make )?(?:an? )?alarm(?: for| at)? (\d{1,2})(?:[: ](\d{2}))?\s*(a m|am|p m|pm)?$|^wake me(?: up)?(?: at)? (\d{1,2})(?:[: ](\d{2}))?\s*(a m|am|p m|pm)?$""").find(c)?.let { m ->
            val g = m.groupValues
            val h = g[1].ifBlank { g[4] }.toInt()
            val mi = g[2].ifBlank { g[5] }.ifBlank { "0" }.toInt()
            val ap = g[3].ifBlank { g[6] }.ifBlank { null }
            hhmm(h, mi, ap)?.let { t -> return sys("alarm", t, "Alarm set for $t.") }
        }
        if (Regex("""^(?:show|open) (?:my )?alarms$""").matches(c)) return sys("show_alarms", "", "Alarms.")
        if (Regex("""^(?:show|open) (?:my )?timers$""").matches(c)) return sys("show_timers", "", "Timers.")
        if (Regex("""^(?:what(?: s| is)?(?: the)? )?(?:my )?(?:battery(?: level| percentage| status| left)?|how much battery(?: is left| do i have)?)$|^kitni battery(?: hai| bachi hai)?$""").matches(c)) return sys("battery")
        if (Regex("""^(?:what(?: s| is)?(?: the)? )?(?:current )?time(?: is it| now)?$|^what time is it$|^kitne baje(?: hain?)?$""").matches(c)) return sys("time")
        if (Regex("""^(?:what(?: s| is)?(?: the)? )?(?:today s |todays |current )?date(?: today)?$|^what day is it(?: today)?$""").matches(c)) return sys("date")

        Regex("""^(?:take|click|capture) (?:a |an )?(photo|picture|pic|selfie)$""").find(c)?.let {
            return sys("camera", if (it.groupValues[1] == "selfie") "selfie" else "still")
        }
        if (Regex("""^(?:record|shoot|take) (?:a )?video$""").matches(c)) return sys("camera", "video")
        Regex("""^(?:call|dial) ((?:\d ?){5,15})$""").find(c)?.let {
            return Control("call", mapOf("number" to it.groupValues[1].replace(" ", "")), "")
        }

        Regex("""^(?:open |show |go to |take me to )?(?:the )?(.+?) settings?$""").find(c)?.let { m ->
            pages[m.groupValues[1].trim()]?.let { p ->
                return Control("open_settings", mapOf("page" to p), "Opening $p settings.")
            }
        }

        val toks = c.split(" ")
        if (toks.size <= 7) {
            val on = toks.any { it in onW }
            val off = toks.any { it in offW }
            val rem = toks.filter { it !in noise && it !in onW && it !in offW }.joinToString(" ")
            toggles[rem]?.let { (key, def) ->
                val v = when {
                    on && !off -> "on"
                    off && !on -> "off"
                    else -> def
                }
                return sys(key, v)
            }
        }

        Regex("""^(?:open|launch|start) (.+)$""").find(c)?.let { m ->
            val q = m.groupValues[1].trim()
            if (q.isNotBlank() && q.split(" ").size <= 4) {
                return Control("launch_app", mapOf("appName" to q), "Opening $q.")
            }
        }
        Regex("""^(.+?) (?:open|kholo|khol do)$""").find(c)?.let { m ->
            val q = m.groupValues[1].trim()
            if (q.isNotBlank() && q.split(" ").size <= 3) {
                return Control("launch_app", mapOf("appName" to q), "Opening $q.")
            }
        }
        Regex("""^(?:close|force close|kill|stop) (.+)$""").find(c)?.let { m ->
            val q = m.groupValues[1].trim()
            if (q.isNotBlank() && q.split(" ").size <= 4) {
                return Control("close_app", mapOf("appName" to q), "Closed $q.")
            }
        }
        Regex("""^(.+?) (?:close|band|band karo|band kar do)$""").find(c)?.let { m ->
            val q = m.groupValues[1].trim()
            if (q.isNotBlank() && q.split(" ").size <= 3) {
                return Control("close_app", mapOf("appName" to q), "Closed $q.")
            }
        }

        return null
    }
}
