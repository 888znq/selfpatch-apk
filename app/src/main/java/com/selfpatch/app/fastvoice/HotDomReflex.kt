package com.selfpatch.app.fastvoice

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.util.Log
import java.util.Locale

/**
 * Local <20ms Hot Cache reflex layer (DOM taps + scroll + global nav + direct typing).
 * Executes basic UI interactions completely offline so Gemini only handles reasoning.
 */
object HotDomReflex {

    private const val TAG = "CommandRouter"

    data class Match(
        val element: FastAccessibilityActuator.DomElement,
        val query: String,
        val matchedLabel: String,
        val score: Int
    )

    sealed class ReflexAction {
        data class TapDom(val match: Match) : ReflexAction()
        data class Scroll(val swipeDir: String, val label: String) : ReflexAction()
        data class GlobalNav(val actionId: Int, val label: String) : ReflexAction()
        data class HardwareControl(
            val op: SystemOp,
            val target: String = "",
            val value: String = "",
            val label: String = op.label
        ) : ReflexAction()
        data class ClipboardOp(val op: String, val label: String) : ReflexAction()
        data class WriteOrSearch(
            val appHint: String,
            val text: String,
            val isSearch: Boolean,
            val submit: Boolean,
            val label: String
        ) : ReflexAction()
        data class TypeText(val text: String, val submit: Boolean) : ReflexAction()
        data object ClearText : ReflexAction()
        data object PressEnter : ReflexAction()
        data object Backspace : ReflexAction()
    }

    private val SCROLL_DOWN_EXACT = setOf(
        "scroll down", "swipe up", "page down", "move down",
        "neeche scroll", "neeche scroll karo", "niche scroll", "niche scroll karo",
        "scroll neeche", "scroll niche", "upar swipe", "upar swipe karo",
        "neeche karo", "niche karo", "neeche jao", "niche jao",
        "नीचे स्क्रॉल करो", "नीचे स्क्रॉल", "नीचे करो", "ऊपर स्वाइप करो"
    )
    private val SCROLL_UP_EXACT = setOf(
        "scroll up", "swipe down", "page up", "move up",
        "upar scroll", "upar scroll karo", "scroll upar",
        "neeche swipe", "neeche swipe karo", "niche swipe",
        "upar karo", "upar jao",
        "ऊपर स्क्रॉल करो", "ऊपर स्क्रॉल", "ऊपर करो", "नीचे स्वाइप करो"
    )
    private val SCROLL_LEFT_EXACT = setOf(
        "scroll left", "swipe left", "left swipe", "slide left",
        "left scroll", "baaye swipe", "left karo", "बाएं स्वाइप", "बाएं स्वाइप करो"
    )
    private val SCROLL_RIGHT_EXACT = setOf(
        "scroll right", "swipe right", "right swipe", "slide right",
        "right scroll", "daaye swipe", "right karo", "दाएं स्वाइप", "दाएं स्वाइप करो"
    )

    private val BACK_MULTI_EXACT = setOf(
        "go back", "back karo", "back kardo", "back jao", "go previous",
        "peeche jao", "piche jao", "wapas jao", "vapas jao",
        "बैक करो", "पीछे जाओ", "वापस जाओ"
    )
    private val BACK_SINGLE_EXACT = setOf("back", "peeche", "piche", "wapas", "बैक", "वापस", "पीछे")

    private val HOME_MULTI_EXACT = setOf(
        "go home", "go to home", "home screen", "home jao", "ghar jao",
        "होम जाओ", "होम स्क्रीन"
    )
    private val HOME_SINGLE_EXACT = setOf("home", "होम")

    private val RECENTS_EXACT = setOf(
        "recent apps", "open recents", "show recents", "switch apps", "recent kholo",
        "recents", "रीसेंट ऐप्स", "रीसेंट"
    )
    private val SCREENSHOT_MULTI_EXACT = setOf(
        "take screenshot", "take a screenshot", "capture screen",
        "screenshot lo", "screenshot lelo", "स्क्रीनशॉट लो"
    )
    private val SCREENSHOT_SINGLE_EXACT = setOf("screenshot", "स्क्रीनशॉट")

    private val LOCK_EXACT = setOf(
        "lock screen", "lock phone", "screen lock", "phone lock karo",
        "screen lock karo", "स्क्रीन लॉक", "फोन लॉक करो"
    )

    private val ENTER_EXACT = setOf(
        "press enter", "hit enter", "enter dabao", "press search", "press go",
        "एंटर दबाओ"
    )
    private val CLEAR_TEXT_EXACT = setOf(
        "clear text", "erase text", "delete text", "clear box", "text clear karo", "टेक्स्ट क्लियर करो"
    )
    private val BACKSPACE_EXACT = setOf(
        "backspace", "delete letter", "erase letter", "back space"
    )

    private val VOL_UP_EXACT = setOf(
        "volume up", "increase volume", "raise volume", "louder", "sound up",
        "volume badhao", "awaz badhao", "aawaz badhao", "volume jyada karo", "awaz tez karo",
        "आवाज़ बढ़ाओ", "आवाज बढ़ाओ", "वॉल्यूम बढ़ाओ"
    )
    private val VOL_DOWN_EXACT = setOf(
        "volume down", "decrease volume", "lower volume", "quieter", "sound down",
        "volume kam", "volume kam karo", "awaz kam", "awaz kam karo", "aawaz kam karo", "awaz dheere karo",
        "आवाज़ कम करो", "आवाज कम करो", "वॉल्यूम कम करो"
    )
    private val VOL_MAX_EXACT = setOf(
        "volume full", "full volume", "volume max", "max volume", "maximum volume",
        "awaz full", "awaz full karo", "volume hundred", "आवाज़ फुल करो", "वॉल्यूम फुल"
    )
    private val VOL_HALF_EXACT = setOf(
        "volume half", "half volume", "volume medium", "medium volume", "volume 50"
    )
    private val VOL_LOW_EXACT = setOf(
        "volume low", "low volume", "volume min", "min volume", "minimum volume"
    )
    private val VOL_MUTE_EXACT = setOf(
        "mute volume", "mute audio", "mute sound", "awaz band", "awaz band karo", "aawaz band karo",
        "आवाज़ बंद करो", "आवाज बंद करो"
    )
    private val VOL_UNMUTE_EXACT = setOf(
        "unmute volume", "unmute audio", "unmute sound", "awaz chalu", "awaz chalu karo", "aawaz chalu karo",
        "आवाज़ चालू करो"
    )

    private val BRIGHT_UP_EXACT = setOf(
        "brightness up", "increase brightness", "brighter", "more brightness",
        "brightness badhao", "roshni badhao", "light badhao",
        "ब्राइटनेस बढ़ाओ", "रोशनी बढ़ाओ"
    )
    private val BRIGHT_DOWN_EXACT = setOf(
        "brightness down", "decrease brightness", "dim screen", "dimmer", "less brightness",
        "brightness kam", "brightness kam karo", "roshni kam", "roshni kam karo",
        "ब्राइटनेस कम करो", "रोशनी कम करो"
    )
    private val BRIGHT_MAX_EXACT = setOf(
        "brightness full", "full brightness", "brightness max", "max brightness", "maximum brightness",
        "brightness hundred", "ब्राइटनेस फुल"
    )
    private val BRIGHT_HALF_EXACT = setOf(
        "brightness half", "half brightness", "brightness medium", "medium brightness", "brightness 50"
    )
    private val BRIGHT_LOW_EXACT = setOf(
        "brightness low", "low brightness", "brightness min", "min brightness", "minimum brightness",
        "brightness minimum", "ब्राइटनेस कम"
    )

    private val MEDIA_PLAY_EXACT = setOf(
        "play music", "play song", "resume music", "resume song", "music play", "song play",
        "gaana chalao", "gana chalao", "music chalao", "music chalu", "गाना चलाओ", "म्यूजिक चलाओ"
    )
    private val MEDIA_PAUSE_EXACT = setOf(
        "pause music", "pause song", "stop music", "stop song", "music pause", "song pause", "music stop",
        "gaana roko", "gana roko", "gaana band", "gana band", "music band", "गाना रोको", "गाना बंद करो"
    )
    private val MEDIA_TOGGLE_MULTI = setOf("play pause", "pause video", "play video", "resume video")
    private val MEDIA_TOGGLE_SINGLE = setOf("pause", "resume", "रोको")
    private val MEDIA_NEXT_EXACT = setOf(
        "next song", "next track", "next music", "skip song", "skip track", "next video",
        "agla gana", "agla gaana", "next gana", "अगला गाना"
    )
    private val MEDIA_PREV_EXACT = setOf(
        "previous song", "previous track", "previous music", "last song", "prev song", "previous video",
        "pichla gana", "pichla gaana", "पिछला गाना"
    )

    private val CLIP_PASTE_MULTI = setOf("paste it", "paste text", "paste karo", "paste kardo", "पेस्ट करो")
    private val CLIP_PASTE_SINGLE = setOf("paste", "पेस्ट")
    private val CLIP_COPY_MULTI = setOf("copy it", "copy text", "copy all", "copy karo", "copy kardo", "कॉपी करो")
    private val CLIP_COPY_SINGLE = setOf("copy", "कॉपी")
    private val CLIP_CUT_EXACT = setOf("cut text", "cut it", "cut all", "cut karo")
    private val CLIP_SELECT_ALL_EXACT = setOf("select all", "select all text", "sab select karo")

    private val POWER_MENU_EXACT = setOf("power menu", "power dialog", "shutdown menu", "restart menu")
    private val DISMISS_SHADE_EXACT = setOf("close notifications", "hide notifications", "close shade", "dismiss notifications")

    private val VOL_NUM_REGEX = Regex("^(?:set\\s+)?volume(?:\\s+to)?\\s+(\\d{1,3})(?:\\s*percent)?$")
    private val BRIGHT_NUM_REGEX = Regex("^(?:set\\s+)?brightness(?:\\s+to)?\\s+(\\d{1,3})(?:\\s*percent)?$")
    private val DOMAIN_REGEX = Regex("^[a-z0-9][a-z0-9\\-]{0,61}\\.(?:com|in|org|net|io|ai|app|dev|co|gov|edu|tv|me)(?:/\\S*)?$")
    private val COMPOUND_APP_SEARCH_REGEX = Regex(
        "^(?:open\\s+|launch\\s+)?([a-z0-9 +]+?)\\s+(?:and\\s+|aur\\s+)?(search for|search|type|write|find|route|directions)\\s+(.+)$",
        RegexOption.IGNORE_CASE
    )
    private val MAPS_ROUTE_REGEX = Regex(
        "^(?:navigate(?:\\s+to)?|directions(?:\\s+to|\\s+from)?|route(?:\\s+to|\\s+from)?|maps?)\\s+(.+)$",
        RegexOption.IGNORE_CASE
    )
    private val KNOWN_SEARCH_APPS = setOf(
        "maps", "map", "google maps", "youtube", "yt", "youtube music", "yt music",
        "brave", "chrome", "google", "play store", "playstore", "whatsapp", "settings", "contacts", "gmail"
    )

    private val TYPE_PREFIXES_SUBMIT = listOf(
        "type and search ", "type and enter ", "type and send ", "type and go ",
        "write and send ", "write and enter ", "search for ", "search ",
        "सर्च करो ", "सर्च "
    )
    private val TYPE_PREFIXES_PLAIN = listOf(
        "type text ", "enter text ", "type ", "write ", "input ",
        "likho ", "likh do ", "लिखो ", "लिख दो "
    )
    private val TYPE_SUFFIXES_SUBMIT = listOf(" search karo", " सर्च करो")
    private val TYPE_SUFFIXES_PLAIN = listOf(" likho", " likh do", " लिखो", " लिख दो")

    private val LEADING_PREFIXES = listOf(
        "click on the ", "click on ", "click the ", "click at ", "click ",
        "tap on the ", "tap on ", "tap the ", "tap at ", "tap ",
        "press on the ", "press on ", "press the ", "press ",
        "touch on ", "touch the ", "touch ",
        "select the ", "select ",
        "hit the ", "hit ",
        "क्लिक करो ", "क्लिक ", "टैप करो ", "टैप ", "दबाओ "
    )

    private val TRAILING_SUFFIXES = listOf(
        " par click karo", " pe click karo", " ko click karo", " click karo", " click kardo",
        " par tap karo", " pe tap karo", " ko tap karo", " tap karo", " tap kardo",
        " par dabao", " pe dabao", " ko dabao", " dabao", " daba do", " daba",
        " पर क्लिक करो", " पे क्लिक करो", " को क्लिक करो", " क्लिक करो",
        " पर टैप करो", " पे टैप करो", " टैप करो",
        " पर दबाओ", " पे दबाओ", " को दबाओ", " दबाओ"
    )

    private val TRAILING_NOISE_WORDS = setOf(
        "button", "icon", "option", "tab", "bar", "box", "field", "please", "karo", "kardo"
    )

    private val STOP_TARGETS = setOf(
        "on", "the", "a", "an", "it", "this", "that", "here", "there",
        "par", "pe", "ko", "mein", "me", "karo", "kardo", "kro", "button", "icon", "option",
        "पर", "पे", "को", "करो"
    )

    fun extractTargetQuery(rawPhrase: String): String? {
        val norm = TwoStepVoiceMatcher.normalizeSpoken(rawPhrase)
        if (norm.length < 4) return null

        var target: String? = null
        for (prefix in LEADING_PREFIXES) {
            if (norm.startsWith(prefix)) {
                target = norm.substring(prefix.length).trim()
                break
            }
        }
        if (target == null) {
            for (suffix in TRAILING_SUFFIXES) {
                if (norm.endsWith(suffix)) {
                    target = norm.substring(0, norm.length - suffix.length).trim()
                    break
                }
            }
        }
        if (target.isNullOrEmpty()) return null

        val cleaned = stripNoiseTail(target)
        if (cleaned.isEmpty()) return null
        if (cleaned.length == 1 && !cleaned[0].isDigit()) return null
        if (STOP_TARGETS.contains(cleaned)) return null
        val words = cleaned.split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty() || words.size > 5) return null
        return cleaned
    }

    /**
     * Unified <1ms local reflex matcher:
     * 1) Scroll / Swipe (up/down/left/right)
     * 2) Global Navigation (back, home, recents, screenshot, lock)
     * 3) Direct text entry / enter / clear (only on final/stable phrase when an editable box is active)
     * 4) In-RAM Hot DOM element tap
     */
    fun matchAction(rawPhrase: String, allowFuzzy: Boolean, contextAppHint: String = ""): ReflexAction? {
        val norm = TwoStepVoiceMatcher.normalizeSpoken(rawPhrase)
        if (norm.length < 3) return null

        matchHardwareOrMedia(rawPhrase, norm, allowSingleWord = allowFuzzy)?.let { return it }
        matchNavOrScroll(norm, allowSingleWord = allowFuzzy)?.let { return it }

        if (allowFuzzy) {
            matchDirectTextAction(rawPhrase, norm, contextAppHint)?.let { return it }
        }

        match(rawPhrase, allowFuzzy)?.let { return ReflexAction.TapDom(it) }
        return null
    }

    private fun matchHardwareOrMedia(rawPhrase: String, norm: String, allowSingleWord: Boolean): ReflexAction? {
        when {
            // Volume controls
            VOL_UP_EXACT.contains(norm) -> return ReflexAction.HardwareControl(SystemOp.VOLUME_UP, label = "Volume +")
            VOL_DOWN_EXACT.contains(norm) -> return ReflexAction.HardwareControl(SystemOp.VOLUME_DOWN, label = "Volume -")
            VOL_MAX_EXACT.contains(norm) -> return ReflexAction.HardwareControl(SystemOp.VOLUME_SET, value = "100", label = "Volume 100%")
            VOL_HALF_EXACT.contains(norm) -> return ReflexAction.HardwareControl(SystemOp.VOLUME_SET, value = "50", label = "Volume 50%")
            VOL_LOW_EXACT.contains(norm) -> return ReflexAction.HardwareControl(SystemOp.VOLUME_SET, value = "15", label = "Volume 15%")
            VOL_MUTE_EXACT.contains(norm) -> return ReflexAction.HardwareControl(SystemOp.VOLUME_MUTE, label = "Volume Mute")
            VOL_UNMUTE_EXACT.contains(norm) -> return ReflexAction.HardwareControl(SystemOp.VOLUME_UNMUTE, label = "Volume Unmute")

            // Brightness controls
            BRIGHT_UP_EXACT.contains(norm) -> return ReflexAction.HardwareControl(SystemOp.BRIGHTNESS_UP, label = "Brightness +")
            BRIGHT_DOWN_EXACT.contains(norm) -> return ReflexAction.HardwareControl(SystemOp.BRIGHTNESS_DOWN, label = "Brightness -")
            BRIGHT_MAX_EXACT.contains(norm) -> return ReflexAction.HardwareControl(SystemOp.BRIGHTNESS_SET, value = "100", label = "Brightness 100%")
            BRIGHT_HALF_EXACT.contains(norm) -> return ReflexAction.HardwareControl(SystemOp.BRIGHTNESS_SET, value = "50", label = "Brightness 50%")
            BRIGHT_LOW_EXACT.contains(norm) -> return ReflexAction.HardwareControl(SystemOp.BRIGHTNESS_SET, value = "8", label = "Brightness 8%")

            // Media controls (<2ms via AudioManager.dispatchMediaKeyEvent)
            MEDIA_PLAY_EXACT.contains(norm) -> return ReflexAction.HardwareControl(SystemOp.MEDIA_PLAY, label = "Play Media")
            MEDIA_PAUSE_EXACT.contains(norm) -> return ReflexAction.HardwareControl(SystemOp.MEDIA_PAUSE, label = "Pause Media")
            MEDIA_TOGGLE_MULTI.contains(norm) || (allowSingleWord && MEDIA_TOGGLE_SINGLE.contains(norm)) ->
                return ReflexAction.HardwareControl(SystemOp.MEDIA_PLAY_PAUSE, label = "Play / Pause")
            MEDIA_NEXT_EXACT.contains(norm) -> return ReflexAction.HardwareControl(SystemOp.MEDIA_NEXT, label = "Next Track")
            MEDIA_PREV_EXACT.contains(norm) -> return ReflexAction.HardwareControl(SystemOp.MEDIA_PREVIOUS, label = "Previous Track")

            // Quick system controls
            POWER_MENU_EXACT.contains(norm) -> return ReflexAction.HardwareControl(SystemOp.GLOBAL_POWER_DIALOG, label = "Power Menu")
            DISMISS_SHADE_EXACT.contains(norm) -> return ReflexAction.HardwareControl(SystemOp.GLOBAL_DISMISS_SHADE, label = "Close Shade")

            // Clipboard & editing reflex
            CLIP_PASTE_MULTI.contains(norm) || (allowSingleWord && CLIP_PASTE_SINGLE.contains(norm)) ->
                return ReflexAction.ClipboardOp("paste", "Paste")
            CLIP_COPY_MULTI.contains(norm) || (allowSingleWord && CLIP_COPY_SINGLE.contains(norm)) ->
                return ReflexAction.ClipboardOp("copy", "Copy")
            CLIP_CUT_EXACT.contains(norm) -> return ReflexAction.ClipboardOp("cut", "Cut")
            CLIP_SELECT_ALL_EXACT.contains(norm) -> return ReflexAction.ClipboardOp("select_all", "Select All")
            BACKSPACE_EXACT.contains(norm) && allowSingleWord -> return ReflexAction.Backspace
        }

        // Exact numeric percentage volume/brightness ("volume 70", "set brightness 30")
        if (allowSingleWord) {
            VOL_NUM_REGEX.matchEntire(norm)?.let { m ->
                val pct = (m.groupValues[1].toIntOrNull() ?: 50).coerceIn(0, 100)
                return ReflexAction.HardwareControl(SystemOp.VOLUME_SET, value = pct.toString(), label = "Volume $pct%")
            }
            BRIGHT_NUM_REGEX.matchEntire(norm)?.let { m ->
                val pct = (m.groupValues[1].toIntOrNull() ?: 50).coerceIn(5, 100)
                return ReflexAction.HardwareControl(SystemOp.BRIGHTNESS_SET, value = pct.toString(), label = "Brightness $pct%")
            }

            // Direct bare-metal URL open ("open chatgpt.com", "go to github.com")
            val rawLow = rawPhrase.trim().lowercase(Locale.US)
            val urlTail = when {
                rawLow.startsWith("open ") -> rawLow.substring(5).trim()
                rawLow.startsWith("go to ") -> rawLow.substring(6).trim()
                rawLow.startsWith("visit ") -> rawLow.substring(6).trim()
                else -> ""
            }
            if (urlTail.isNotEmpty() && !urlTail.contains(' ') && DOMAIN_REGEX.matches(urlTail)) {
                return ReflexAction.HardwareControl(SystemOp.OPEN_URL, target = urlTail, label = "Open $urlTail")
            }
        }
        return null
    }

    private fun matchNavOrScroll(norm: String, allowSingleWord: Boolean): ReflexAction? {
        when {
            SCROLL_DOWN_EXACT.contains(norm) -> return ReflexAction.Scroll("up", "Scroll down")
            SCROLL_UP_EXACT.contains(norm) -> return ReflexAction.Scroll("down", "Scroll up")
            SCROLL_LEFT_EXACT.contains(norm) -> return ReflexAction.Scroll("left", "Swipe left")
            SCROLL_RIGHT_EXACT.contains(norm) -> return ReflexAction.Scroll("right", "Swipe right")
            BACK_MULTI_EXACT.contains(norm) || (allowSingleWord && BACK_SINGLE_EXACT.contains(norm)) ->
                return ReflexAction.GlobalNav(AccessibilityService.GLOBAL_ACTION_BACK, "Go back")
            HOME_MULTI_EXACT.contains(norm) || (allowSingleWord && HOME_SINGLE_EXACT.contains(norm)) ->
                return ReflexAction.GlobalNav(AccessibilityService.GLOBAL_ACTION_HOME, "Go home")
            RECENTS_EXACT.contains(norm) && (allowSingleWord || norm.contains(' ')) ->
                return ReflexAction.GlobalNav(AccessibilityService.GLOBAL_ACTION_RECENTS, "Recents")
            (SCREENSHOT_MULTI_EXACT.contains(norm) || (allowSingleWord && SCREENSHOT_SINGLE_EXACT.contains(norm))) &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ->
                return ReflexAction.GlobalNav(AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT, "Screenshot")
            LOCK_EXACT.contains(norm) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ->
                return ReflexAction.GlobalNav(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN, "Lock screen")
        }
        return null
    }

    private fun matchDirectTextAction(rawPhrase: String, norm: String, contextAppHint: String): ReflexAction? {
        if (ENTER_EXACT.contains(norm) && FastAccessibilityActuator.hasEditableFieldFast()) {
            return ReflexAction.PressEnter
        }
        if (CLEAR_TEXT_EXACT.contains(norm) && FastAccessibilityActuator.hasEditableFieldFast()) {
            return ReflexAction.ClearText
        }

        val trimmedRaw = rawPhrase.trim()
        val lowRaw = trimmedRaw.lowercase(Locale.US)

        // 1) Compound "<open> <app> search/type <query>" (e.g. "open maps search ranchi to chaibasa")
        COMPOUND_APP_SEARCH_REGEX.matchEntire(trimmedRaw)?.let { m ->
            val appPart = m.groupValues[1].trim().lowercase(Locale.US)
            val verbPart = m.groupValues[2].trim().lowercase(Locale.US)
            val queryPart = m.groupValues[3].trim()
            val isKnownApp = KNOWN_SEARCH_APPS.contains(appPart) ||
                CommandRegistry.installedAppLabels.containsKey(appPart)
            if (isKnownApp && queryPart.length >= 2) {
                val isSearch = verbPart.contains("search") || verbPart == "find" || verbPart == "route" || verbPart == "directions"
                Log.i(TAG, "HOT-COMPOUND-SEARCH app='$appPart' verb='$verbPart' q='$queryPart'")
                return ReflexAction.WriteOrSearch(
                    appHint = appPart,
                    text = queryPart,
                    isSearch = isSearch,
                    submit = isSearch,
                    label = "${appPart.replaceFirstChar { it.uppercaseChar() }}: ${queryPart.take(22)}"
                )
            }
        }

        // 2) Direct Maps route / navigation ("navigate to chaibasa", "directions ranchi to chaibasa", "maps ranchi to chaibasa")
        MAPS_ROUTE_REGEX.matchEntire(trimmedRaw)?.let { m ->
            val q = m.groupValues[1].trim()
            val isRoutePhrase = lowRaw.startsWith("navigate") || lowRaw.startsWith("directions") ||
                lowRaw.startsWith("route") || q.contains(" to ", ignoreCase = true)
            if (q.length >= 2 && isRoutePhrase) {
                Log.i(TAG, "HOT-MAPS-ROUTE q='$q'")
                return ReflexAction.HardwareControl(SystemOp.MAPS_ROUTE, target = q, label = "Maps: ${q.take(24)}")
            }
        }

        // 3) Direct search / type / write (works in ANY app — auto-clicks search/input bar or uses deep-link intent!)
        var textToType: String? = null
        var submit = false
        var isSearch = false

        for (p in TYPE_PREFIXES_SUBMIT) {
            if (lowRaw.startsWith(p)) {
                textToType = trimmedRaw.substring(p.length).trim()
                submit = true
                isSearch = p.contains("search") || p.contains("सर्च")
                break
            }
        }
        if (textToType == null) {
            for (p in TYPE_PREFIXES_PLAIN) {
                if (lowRaw.startsWith(p)) {
                    textToType = trimmedRaw.substring(p.length).trim()
                    break
                }
            }
        }
        if (textToType == null) {
            for (s in TYPE_SUFFIXES_SUBMIT) {
                if (lowRaw.endsWith(s)) {
                    textToType = trimmedRaw.substring(0, trimmedRaw.length - s.length).trim()
                    submit = true
                    isSearch = true
                    break
                }
            }
        }
        if (textToType == null) {
            for (s in TYPE_SUFFIXES_PLAIN) {
                if (lowRaw.endsWith(s)) {
                    textToType = trimmedRaw.substring(0, trimmedRaw.length - s.length).trim()
                    break
                }
            }
        }

        var cleanText = textToType?.trim().orEmpty()
        if (cleanText.isEmpty()) return null

        val lowText = cleanText.lowercase(Locale.US)
        for (tail in listOf(" and enter", " and search", " and send", " press enter")) {
            if (lowText.endsWith(tail) && cleanText.length > tail.length + 1) {
                cleanText = cleanText.substring(0, cleanText.length - tail.length).trim()
                submit = true
                break
            }
        }
        if (cleanText.isEmpty()) return null

        Log.i(TAG, "HOT-WRITE-CACHE appHint='$contextAppHint' search=$isSearch text='$cleanText' submit=$submit")
        return ReflexAction.WriteOrSearch(
            appHint = contextAppHint,
            text = cleanText,
            isSearch = isSearch,
            submit = submit || isSearch,
            label = "${if (isSearch) "Search" else "Type"} \"${cleanText.take(20)}\""
        )
    }

    /**
     * Lock-free <1ms in-RAM scan over the Hot DOM cache.
     * - allowFuzzy=false (streaming partial): requires exact label match (score >= 100) on clickable/editable node.
     * - allowFuzzy=true (stable partial / final): allows word-boundary, token-overlap, and prefix matches (score >= 78).
     */
    fun match(rawPhrase: String, allowFuzzy: Boolean): Match? {
        val query = extractTargetQuery(rawPhrase) ?: return null
        val snap = FastAccessibilityActuator.getHotDomFast(maxAgeMs = 850L, maxElements = 120)
        if (snap.elements.isEmpty()) return null

        val qWords = query.split(' ').filter { it.isNotEmpty() }
        val minScore = if (allowFuzzy) 78 else 100

        var bestEl: FastAccessibilityActuator.DomElement? = null
        var bestLabel = ""
        var bestScore = -1

        for (el in snap.elements) {
            val interactiveBonus = if (el.clickable || el.editable) 12 else 0
            val candidates = collectElementLabels(el)
            for (cand in candidates) {
                val base = scoreCandidate(query, qWords, cand, allowFuzzy)
                if (base <= 0) continue
                val total = base + interactiveBonus
                if (total > bestScore) {
                    bestScore = total
                    bestEl = el
                    bestLabel = cand
                }
            }
        }

        val hit = bestEl ?: return null
        if (bestScore < minScore) return null
        if (!allowFuzzy && !(hit.clickable || hit.editable)) return null
        Log.i(TAG, "HOT-DOM MATCH score=$bestScore q='$query' -> #${hit.index} '${hit.shortCode}' @(${hit.cx},${hit.cy})")
        return Match(hit, query, bestLabel, bestScore)
    }

    private fun stripNoiseTail(raw: String): String {
        val parts = raw.split(' ').filter { it.isNotEmpty() }.toMutableList()
        while (parts.size > 1 && TRAILING_NOISE_WORDS.contains(parts.last())) {
            parts.removeAt(parts.lastIndex)
        }
        return parts.joinToString(" ").trim()
    }

    private fun collectElementLabels(el: FastAccessibilityActuator.DomElement): List<String> {
        val out = ArrayList<String>(4)
        fun addNorm(s: String) {
            if (s.isBlank()) return
            val n = TwoStepVoiceMatcher.normalizeSpoken(s)
            if (n.isNotEmpty() && !out.contains(n)) out.add(n)
        }
        addNorm(el.text)
        addNorm(el.contentDesc)
        addNorm(el.hintText)
        addNorm(humanizeCodeName(el.shortCode))
        return out
    }

    private fun humanizeCodeName(raw: String): String {
        if (raw.isBlank()) return ""
        val sb = StringBuilder(raw.length + 6)
        var prevLower = false
        for (ch in raw) {
            when {
                ch == '_' || ch == '-' || ch == ':' || ch == '/' || ch == '.' -> {
                    sb.append(' ')
                    prevLower = false
                }
                ch.isUpperCase() && prevLower -> {
                    sb.append(' ').append(ch.lowercaseChar())
                    prevLower = true
                }
                else -> {
                    sb.append(ch.lowercaseChar())
                    prevLower = ch.isLowerCase()
                }
            }
        }
        return sb.toString().trim()
    }

    private fun scoreCandidate(query: String, qWords: List<String>, cand: String, allowFuzzy: Boolean): Int {
        if (cand == query) return 100
        if (!allowFuzzy) {
            // On live streaming partials, also allow exact match when element label has a single trailing noun like "search button"
            if (cand.startsWith("$query ") && cand.length <= query.length + 10) return 92
            return 0
        }

        // Exact phrase as whole words inside candidate label (e.g. "top charts" in "top charts tab")
        if (cand.startsWith("$query ") || cand.endsWith(" $query") || cand.contains(" $query ")) {
            val extraWords = (cand.count { it == ' ' } + 1) - qWords.size
            return (90 - extraWords * 3).coerceAtLeast(78)
        }

        // All query words appear as whole words or >=4-char prefixes inside candidate tokens
        val cWords = cand.split(' ').filter { it.isNotEmpty() }
        if (cWords.isEmpty()) return 0
        var matched = 0
        var prefixOnly = 0
        for (qw in qWords) {
            if (cWords.contains(qw)) {
                matched++
            } else if (qw.length >= 4 && cWords.any { it.startsWith(qw) }) {
                matched++
                prefixOnly++
            }
        }
        if (matched == qWords.size) {
            val extra = (cWords.size - qWords.size).coerceAtLeast(0)
            return (86 - prefixOnly * 5 - extra * 3).coerceAtLeast(76)
        }

        // Single-word prefix match on primary label (e.g. "notif" -> "notifications")
        if (qWords.size == 1 && query.length >= 4 && cand.startsWith(query)) {
            return 80
        }

        return 0
    }
}
